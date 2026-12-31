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

package ai.tock.serverless

import ai.tock.shared.Executor
import ai.tock.shared.http.DeferredHttpResponse
import ai.tock.shared.http.HttpRoutes
import ai.tock.shared.injector
import ai.tock.shared.provide
import ai.tock.shared.tockInternalInjector
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A streamed response of the serverless runtime: the chunks reach the client at once, the work is awaited at the end. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServerlessStreamingTest {
    private lateinit var server: ServerlessHttpServer
    private val workDone = AtomicBoolean()
    private val firstChunkRead = CountDownLatch(1)
    private val firstChunkReadBeforeSecond = AtomicBoolean()

    @BeforeAll
    fun start() {
        injector.inject(Kodein { import(ServerlessBotLauncher.serverlessModule) })
        ServerlessRequestHandler.configure(null)
        ServerlessBotServer.registerRoutes(
            "streaming_test",
            HttpRoutes {
                get("/stream") {
                    val response = DeferredHttpResponse()
                    response.startStream(prelude = "first\n")
                    // the work of the request feeds the stream, then goes on after its end
                    injector.provide<Executor>().executeBlocking {
                        // the second chunk is written once the client has read the first one
                        firstChunkReadBeforeSecond.set(firstChunkRead.await(10, TimeUnit.SECONDS))
                        response.write("second\n")
                        response.close()
                        Thread.sleep(300)
                        workDone.set(true)
                    }
                    response.await()
                }
                get("/failure") {
                    val response = DeferredHttpResponse()
                    response.startStream(prelude = "first\n")
                    injector.provide<Executor>().executeBlocking { response.fail(IllegalStateException("the bot fails")) }
                    response.await()
                }
            },
        )
        server = ServerlessHttpServer(0).start()
    }

    @AfterAll
    fun stop() {
        server.stop()
        tockInternalInjector = KodeinInjector()
    }

    @Test
    fun `GIVEN a stream that fails WHEN it is read THEN the response is interrupted rather than ended normally`() {
        val response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI("http://localhost:${server.port}/failure")).build(), BodyHandlers.ofInputStream())
        val reader = response.body().bufferedReader()

        assertEquals("first", reader.readLine())
        assertFailsWith<IOException> { reader.readLine() }
    }

    @Test
    fun `GIVEN a streamed response WHEN it is read THEN the first chunk comes at once, and the response ends after the work`() {
        val response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI("http://localhost:${server.port}/stream")).build(), BodyHandlers.ofInputStream())
        val reader = response.body().bufferedReader()

        assertEquals("first", reader.readLine())
        firstChunkRead.countDown()
        assertEquals("second", reader.readLine())
        assertEquals(null, reader.readLine())

        assertTrue(firstChunkReadBeforeSecond.get(), "the first chunk reaches the client before the second one is written")
        assertTrue(workDone.get(), "the response ends once the work of the request is done")
    }
}
