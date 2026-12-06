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

package ai.tock.bot.connector.web

import ai.tock.bot.connector.ConnectorData
import ai.tock.bot.connector.web.WebConnector.Companion.CONNECTOR_ID_CONTEXT_KEY
import ai.tock.bot.connector.web.WebConnector.Companion.CONNECTOR_PUBLIC_PATH_CONTEXT_KEY
import ai.tock.bot.engine.ConnectorController
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.shared.security.web.HttpWebSecurityPassthrough
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.vertx.core.Vertx
import io.vertx.ext.web.Router
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.kotlin.coroutines.CoroutineRouterSupport
import io.vertx.kotlin.coroutines.dispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import kotlin.coroutines.CoroutineContext

/** The server independent routes of the web connector on a Vert.x router, with the routes of a project. */
class WebVertxServicesTest {
    private lateinit var vertx: Vertx
    private var port: Int = 0
    private val client = HttpClient.newHttpClient()
    private val controller: ConnectorController = mockk(relaxed = true)
    private val origin = "https://www.tock.ai"

    @BeforeEach
    fun start() {
        vertx = Vertx.vertx()
        val router = Router.router(vertx)
        router.route().handler(BodyHandler.create())
        val event = slot<Event>()
        val data = slot<ConnectorData>()
        every { controller.handle(capture(event), capture(data)) } answers {
            val callback = data.captured.callback as WebConnectorCallback
            callback.addAction(SendSentence(PlayerId("bot", PlayerType.bot), "web", (event.captured as Action).playerId, "hello"))
            callback.sendResponse()
        }
        val installer = slot<CoroutineRouterSupport.(Router) -> Unit>()
        every { controller.coRegisterServices("/web", capture(installer)) } answers {
            val scope =
                object : CoroutineRouterSupport {
                    override val coroutineContext: CoroutineContext = vertx.dispatcher()
                }
            installer.captured.invoke(scope, router)
        }
        val connector = WebConnector("web", "/web", WebConnectorSecurity.Http(HttpWebSecurityPassthrough), "/public/web")
        WebVertxServices.registerRoutes(connector, controller, connector.routes(controller, HttpWebSecurityPassthrough), credentials = false)
        // a route of the project under the path of the connector
        router.get("/web/history").handler { context ->
            context.response().end("${context.get<String>(CONNECTOR_ID_CONTEXT_KEY)} ${context.get<String>(CONNECTOR_PUBLIC_PATH_CONTEXT_KEY)}")
        }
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

    private fun send(request: HttpRequest.Builder) = client.send(request.header("Origin", origin).build(), BodyHandlers.ofString())

    private fun uri(path: String) = URI("http://localhost:$port$path")

    @Test
    fun `GIVEN a route of the project under the path of the connector WHEN it is called from an origin THEN it gets the CORS headers and the context keys`() {
        val response = send(HttpRequest.newBuilder(uri("/web/history")).GET())

        assertEquals(200, response.statusCode())
        assertEquals("web /public/web", response.body())
        // the Vert.x CORS rules, as before: any origin with the default pattern
        assertEquals(listOf("*"), response.headers().allValues("Access-Control-Allow-Origin"))
    }

    @Test
    fun `GIVEN a route of the project under the path of the connector WHEN its preflight request is sent THEN the CORS rules answer it`() {
        val response =
            send(
                HttpRequest
                    .newBuilder(uri("/web/history"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Access-Control-Request-Method", "POST"),
            )

        assertEquals(204, response.statusCode())
        assertEquals(listOf("*"), response.headers().allValues("Access-Control-Allow-Origin"))
    }

    @Test
    fun `GIVEN the route of the messages WHEN a message is posted from an origin THEN the bot answers it with the CORS headers once`() {
        val response =
            send(
                HttpRequest
                    .newBuilder(uri("/web"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"query":"hi","userId":"u","locale":"fr"}""")),
            )

        assertEquals(200, response.statusCode(), response.body())
        // the CORS rules of the route only, not those of the Vert.x route too
        assertEquals(1, response.headers().allValues("Access-Control-Allow-Origin").size)
    }
}
