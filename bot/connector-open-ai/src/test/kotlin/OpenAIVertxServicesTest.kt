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

package ai.tock.bot.connector.openai

import ai.tock.bot.engine.ConnectorController
import ai.tock.shared.security.auth.spi.HttpWebSecurity
import ai.tock.shared.security.auth.spi.HttpWebSecurityContext
import ai.tock.shared.security.auth.spi.HttpWebSecurityResult
import ai.tock.shared.security.auth.spi.TOCK_USER_ID
import ai.tock.shared.security.web.HttpWebSecurityPassthrough
import ai.tock.shared.vertx.http.install
import io.mockk.mockk
import io.vertx.core.Vertx
import io.vertx.ext.web.Router
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.kotlin.coroutines.CoroutineRouterSupport
import io.vertx.kotlin.coroutines.dispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import kotlin.coroutines.CoroutineContext

/** The server independent routes of the OpenAI connector on a Vert.x router, with the routes of a project. */
class OpenAIVertxServicesTest {
    private lateinit var vertx: Vertx
    private var port: Int = 0
    private val client = HttpClient.newHttpClient()
    private val controller: ConnectorController = mockk(relaxed = true)

    @BeforeEach
    fun start() {
        vertx = Vertx.vertx()
    }

    /** Starts the server, with the routes of the connector secured by [security], as by a Vert.x server. */
    private fun serve(security: HttpWebSecurity = HttpWebSecurityPassthrough) {
        val router = Router.router(vertx)
        router.route().handler(BodyHandler.create())
        val scope =
            object : CoroutineRouterSupport {
                override val coroutineContext: CoroutineContext = vertx.dispatcher()
            }
        val routes = OpenAIConnector("openai", "/openai", OpenAIConnectorSecurity.Http(security)).routes(controller, security)
        // as the Vert.x server installs them
        OpenAIVertxServices
            .catchAllRoute("/openai", routes, credentials = false, mode = null, security = security, securityContext = HttpWebSecurityContext("openai", null))
            .invoke(scope, router)
        router.install(routes, scope)
        // a route of the project under the path of the connector
        router.get("/openai/custom").handler { it.response().end("custom ${it.get<String>(TOCK_USER_ID)}") }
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

    private fun get(
        path: String,
        authorization: String? = null,
    ) = client.send(
        HttpRequest
            .newBuilder(URI("http://localhost:$port$path"))
            .header("Origin", "https://www.tock.ai")
            .apply { authorization?.let { header("Authorization", it) } }
            .GET()
            .build(),
        BodyHandlers.ofString(),
    )

    /** A security of the project without Vert.x handler, as a JWT one: it fails without token. */
    private val tokenSecurity =
        object : HttpWebSecurity {
            override fun authenticate(
                request: ai.tock.shared.http.HttpRequest,
                context: HttpWebSecurityContext,
            ): HttpWebSecurityResult = HttpWebSecurityResult(userId = checkNotNull(request.header("Authorization")) { "no token" })
        }

    @Test
    fun `GIVEN a route of the project under the path of the connector WHEN it is called from an origin THEN it gets the CORS headers`() {
        serve()
        val response = get("/openai/custom")

        assertTrue(response.body().startsWith("custom"), response.body())
        // the Vert.x CORS rules, as before: any origin with the default pattern
        assertEquals(listOf("*"), response.headers().allValues("Access-Control-Allow-Origin"))
    }

    @Test
    fun `GIVEN a route of the connector with a path parameter WHEN it is called from an origin THEN it gets its own CORS headers once`() {
        serve()
        val response = get("/openai/models/tock")

        assertEquals(200, response.statusCode(), response.body())
        assertEquals(1, response.headers().allValues("Access-Control-Allow-Origin").size)
    }

    @Test
    fun `GIVEN a security without Vert_x handler WHEN a route of the project under the path is called THEN it is authenticated as the routes of the connector`() {
        serve(tokenSecurity)

        assertEquals(500, get("/openai/custom").statusCode())
        assertEquals("custom user", get("/openai/custom", authorization = "user").body())
    }

    @Test
    fun `GIVEN a security without Vert_x handler WHEN a route under the path is called with an unknown method THEN the answer is a 405`() {
        serve(tokenSecurity)

        val response =
            client.send(
                HttpRequest
                    .newBuilder(URI("http://localhost:$port/openai/custom"))
                    .method("PROPFIND", HttpRequest.BodyPublishers.noBody())
                    .build(),
                BodyHandlers.ofString(),
            )

        assertEquals(405, response.statusCode())
    }
}
