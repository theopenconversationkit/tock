/*
 * Copyright (C) 2017/2025 SNCF Connect & Tech
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.tock.shared.vertx.http

import ai.tock.shared.http.DeferredHttpResponse
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.http.HttpRoutes
import io.vertx.core.Vertx
import io.vertx.ext.web.Router
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.kotlin.coroutines.dispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VertxHttpRoutesTest {
    private lateinit var vertx: Vertx
    private var port: Int = 0
    private val client = HttpClient.newHttpClient()
    private val pendingStarted = CompletableFuture<Unit>()
    private val pendingCancelled = CompletableFuture<Unit>()
    private val projectCloseHandlerCalled = CompletableFuture<Unit>()

    private val routes =
        HttpRoutes {
            post("/webhook/:id") { request ->
                HttpResponse
                    .json(
                        """{"id":"${request.pathParameter("id")}","q":"${request.queryParameter("q")}",""" +
                            """"signature":"${request.header("x-hub-signature")}","body":"${request.bodyAsString}"}""",
                        status = 201,
                    ).withHeader("X-Tock", "1")
            }
            get("/failure") { error("boom") }
            get("/timeout") { withTimeout(10) { CompletableDeferred<HttpResponse>().await() } }
            get("/pending") {
                pendingStarted.complete(Unit)
                try {
                    // an answer that never comes
                    CompletableDeferred<HttpResponse>().await()
                } catch (e: CancellationException) {
                    pendingCancelled.complete(Unit)
                    throw e
                }
            }
            get("/stream-failure-before-write") {
                HttpResponse(200, mapOf("Content-Type" to listOf("text/event-stream"))) { error("boom") }
            }
            get("/stream") {
                val response = DeferredHttpResponse()
                response.startStream(prelude = "first\n")
                Thread {
                    Thread.sleep(500)
                    response.write("second\n")
                    response.close()
                }.start()
                response.await()
            }
            get("/stream-failure") {
                HttpResponse(200, emptyMap()) { writer ->
                    writer.write("data: a\n\n".toByteArray())
                    error("boom")
                }
            }
        }

    @BeforeEach
    fun start() {
        vertx = Vertx.vertx()
        val router = Router.router(vertx)
        router.route().handler(BodyHandler.create())
        // a handler of the project that releases a resource when the client goes, as Vert.x Web handlers do
        router.route().handler { context ->
            context.addEndHandler { if (it.failed()) projectCloseHandlerCalled.complete(Unit) }
            context.next()
        }
        router.install(routes, CoroutineScope(vertx.dispatcher()))
        port =
            vertx
                .createHttpServer()
                .requestHandler(router)
                .listen(0)
                .toCompletionStage()
                .toCompletableFuture()
                .get()
                .actualPort()
    }

    @AfterEach
    fun stop() {
        vertx
            .close()
            .toCompletionStage()
            .toCompletableFuture()
            .get()
    }

    @Test
    fun `GIVEN installed routes WHEN a request is received THEN the handler gets the request and its response is sent`() {
        val response =
            client.send(
                HttpRequest
                    .newBuilder(URI("http://localhost:$port/webhook/42?q=x"))
                    .header("X-Hub-Signature", "sha1=abc")
                    .POST(HttpRequest.BodyPublishers.ofString("hello"))
                    .build(),
                BodyHandlers.ofString(),
            )

        assertEquals(201, response.statusCode())
        assertEquals("""{"id":"42","q":"x","signature":"sha1=abc","body":"hello"}""", response.body())
        assertEquals("application/json; charset=utf-8", response.headers().firstValue("Content-Type").get())
        assertEquals("1", response.headers().firstValue("X-Tock").get())
    }

    @Test
    fun `GIVEN a handler that fails WHEN it is called THEN the router answers 500`() {
        val response =
            client.send(HttpRequest.newBuilder(URI("http://localhost:$port/failure")).build(), BodyHandlers.ofString())

        assertEquals(500, response.statusCode())
    }

    @Test
    fun `GIVEN a handler whose timeout expires WHEN it is called THEN the router answers 500 rather than nothing`() {
        val response =
            client
                .sendAsync(HttpRequest.newBuilder(URI("http://localhost:$port/timeout")).build(), BodyHandlers.ofString())
                .get(10, TimeUnit.SECONDS)

        assertEquals(500, response.statusCode())
    }

    @Test
    fun `GIVEN a streamed response WHEN it is read THEN each chunk reaches the client when it is written`() {
        val start = System.currentTimeMillis()
        val response = client.send(HttpRequest.newBuilder(URI("http://localhost:$port/stream")).build(), BodyHandlers.ofInputStream())
        val reader = response.body().bufferedReader()

        assertEquals("first", reader.readLine())
        val first = System.currentTimeMillis() - start
        assertEquals("second", reader.readLine())
        assertTrue(first < 400, "first chunk after $first ms")
    }

    @Test
    fun `GIVEN a stream that fails WHEN it is read THEN the response is interrupted rather than ended normally`() {
        assertFailsWith<IOException> {
            client.send(HttpRequest.newBuilder(URI("http://localhost:$port/stream-failure")).build(), BodyHandlers.ofString())
        }
    }

    @Test
    fun `GIVEN a stream that fails before its first chunk WHEN it is read THEN the router answers 500 without the head of the stream`() {
        val response =
            client.send(HttpRequest.newBuilder(URI("http://localhost:$port/stream-failure-before-write")).build(), BodyHandlers.ofString())

        assertEquals(500, response.statusCode())
        assertTrue(
            response
                .headers()
                .firstValue("Content-Type")
                .map { !it.startsWith("text/event-stream") }
                .orElse(true),
        )
    }

    @Test
    fun `GIVEN a handler waiting for an answer WHEN the client closes the connection THEN the handler is cancelled and the end handlers of the other handlers are called`() {
        Socket("localhost", port).use { socket ->
            socket.getOutputStream().write("GET /pending HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            pendingStarted.get(5, TimeUnit.SECONDS)
        }

        pendingCancelled.get(5, TimeUnit.SECONDS)
        projectCloseHandlerCalled.get(5, TimeUnit.SECONDS)
    }
}
