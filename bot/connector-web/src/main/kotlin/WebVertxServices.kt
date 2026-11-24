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

import ai.tock.bot.connector.web.WebConnector.Companion.CONNECTOR_ID_CONTEXT_KEY
import ai.tock.bot.connector.web.WebConnector.Companion.CONNECTOR_PUBLIC_PATH_CONTEXT_KEY
import ai.tock.bot.connector.web.sse.SseEndpoint
import ai.tock.bot.definition.DialogContext
import ai.tock.bot.engine.ConnectorController
import ai.tock.shared.http.HttpRoutes
import ai.tock.shared.injector
import ai.tock.shared.provide
import ai.tock.shared.security.auth.spi.TOCK_USER_ID
import ai.tock.shared.security.auth.spi.WebSecurityHandler
import ai.tock.shared.security.auth.spi.WebSecurityMode
import ai.tock.shared.vertx.WebSecurityCookiesHandler
import ai.tock.shared.vertx.WebSecurityEncryptedCookiesHandler
import ai.tock.shared.vertx.WebSecurityPassthroughHandler
import ai.tock.shared.vertx.setupSSE
import io.vertx.core.Context
import io.vertx.core.Vertx
import io.vertx.core.http.HttpMethod
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import io.vertx.ext.web.handler.CorsHandler
import io.vertx.kotlin.coroutines.CoroutineRouterSupport
import mu.KotlinLogging

/**
 * The Vert.x routes of a [WebConnector]: the former behaviour, kept when the project binds its own
 * [WebSecurityHandler], and for the server-sent events of tock-bot-connector-web-sse (`tock_web_sse`).
 */
internal object WebVertxServices {
    private val logger = KotlinLogging.logger {}

    /** The server-sent events of tock-bot-connector-web-sse: created only when they are enabled. */
    private val sseEndpoint by lazy { SseEndpoint(WebConnector.webMapper) }

    private val tockHandlers = setOf(WebSecurityCookiesHandler::class, WebSecurityEncryptedCookiesHandler::class, WebSecurityPassthroughHandler::class)

    /**
     * The security of the Vert.x routes: with the server-sent events of tock-bot-connector-web-sse ([sse]), or when
     * the Vert.x handler bound for [mode] is not one of Tock (a handler of the project); null otherwise.
     */
    fun security(
        mode: WebSecurityMode,
        sse: Boolean,
    ): WebConnectorSecurity.Vertx? {
        val handler = boundHandler(mode)
        return when {
            sse -> WebConnectorSecurity.Vertx(handler ?: error("no WebSecurityHandler for $mode"))
            handler != null && handler::class !in tockHandlers -> WebConnectorSecurity.Vertx(handler)
            else -> null
        }
    }

    /** Sends a response to the server-sent events channel of the user (tock-bot-connector-web-sse). */
    fun sendSse(
        connectorId: String,
        recipientId: String,
        response: WebConnectorResponseContract,
    ) {
        sseEndpoint.sendResponse(connectorId, recipientId, response)
    }

    /** Whether the user has a server-sent events channel on this instance (tock-bot-connector-web-sse). */
    fun isSseConnected(
        connectorId: String,
        recipientId: String,
    ): Boolean = sseEndpoint.isConnected(connectorId, recipientId)

    /** Sends a partial response to the server-sent events channel of the user (tock-bot-connector-web-sse). */
    fun sendTransientSse(
        connectorId: String,
        recipientId: String,
        response: WebConnectorResponseContract,
    ) {
        sseEndpoint.sendTransientResponse(connectorId, recipientId, response)
    }

    /** The [WebStreamScheduler] of the frames of the server-sent events channel. */
    fun streamScheduler(): WebStreamScheduler = streamScheduler(ai.tock.shared.vertx.vertx)

    /** The [WebStreamScheduler] of the frames of the server-sent events channel, on [vertx]. */
    fun streamScheduler(vertx: Vertx): WebStreamScheduler = StreamScheduler(vertx)

    /**
     * Writes the frames on one fixed Vert.x context: token callbacks run on a foreign thread, and a Vert.x response
     * written from it is not flushed until the next event loop activity.
     */
    private class StreamScheduler(
        private val vertx: Vertx,
    ) : WebStreamScheduler {
        private val context: Context by lazy { vertx.getOrCreateContext() }

        override fun runInOrder(block: () -> Unit) {
            context.runOnContext { block() }
        }

        override fun schedule(
            delayMs: Long,
            block: () -> Unit,
        ): Long = vertx.setTimer(delayMs) { block() }

        override fun cancel(id: Long) {
            vertx.cancelTimer(id)
        }
    }

    private fun boundHandler(mode: WebSecurityMode): WebSecurityHandler? =
        try {
            injector.provide<WebSecurityHandler>(tag = mode.name)
        } catch (_: Exception) {
            null
        }

    fun register(
        connector: WebConnector,
        controller: ConnectorController,
        security: WebConnectorSecurity.Vertx,
    ) {
        val webSecurityHandler = security.handler
        val path = connector.path
        controller.coRegisterServices(path) { router ->
            logger.debug("deploy web connector services for root path $path ")

            if (webSecurityHandler is WebSecurityCookiesHandler && WebConnector.corsPattern == WebConnector.WILDCARD_CORS_PATTERN) {
                logger.warn { "CORS config is allowing any website, requests are susceptible to CSRF!! Please set ${WebConnector.CORS_PATTERN_PROPERTY} to match only the domains you trust." }
            }

            val corsHandler = corsHandler(credentials = webSecurityHandler is WebSecurityCookiesHandler)

            router
                .routeWithRegex("${Regex.escape(path)}(/.*)?")
                .order(-10)
                // Apply CORS Handler for all paths and all methods (OPTIONS handled automatically)
                .handler(corsHandler)
                // add context for additional handlers
                .handler { context ->
                    context.put(CONNECTOR_PUBLIC_PATH_CONTEXT_KEY, connector.publicPath)
                    context.put(CONNECTOR_ID_CONTEXT_KEY, connector.connectorId)
                    context.next()
                }

            if (WebConnector.sseEnabled) {
                sseEndpoint.configureRoute(router, "$path/sse", connector.connectorId, webSecurityHandler)
            }

            if (WebConnector.directSseEnabled) {
                router
                    .route("$path/sse/direct")
                    .coHandler { context ->
                        try {
                            val body =
                                context.request().getHeader("message")
                                    ?: context.body().asString() ?: error("message is mandatory and is missing")
                            context.response().setupSSE()

                            connector.handleRequest(controller, WebRequestInfos(context.request()), body, DialogContext.EMPTY, VertxWebResponder(context))
                        } catch (t: Throwable) {
                            context.fail(t)
                        }
                    }
            }

            // Main connector endpoint
            router
                .post(path)
                .handler(webSecurityHandler)
                .coHandler { context ->
                    // Override the user on the request body
                    val tockUserId: String? = context.get<String>(TOCK_USER_ID)
                    val transientContext: DialogContext = context.get(WebSecurityHandler.TRANSIENT_DIALOG_CONTEXT_KEY) ?: DialogContext.EMPTY
                    val body =
                        tockUserId?.let {
                            val jsonBody = context.body().asJsonObject() ?: JsonObject()
                            jsonBody.put("userId", tockUserId)
                            jsonBody.toString()
                        } ?: context.body().asString()

                    // Handle the request
                    connector.handleRequest(controller, WebRequestInfos(context.request()), checkNotNull(body), transientContext, VertxWebResponder(context))
                }
        }
    }

    /** The CORS rules of the Vert.x routes; [credentials] when the security sets cookies. */
    private fun corsHandler(credentials: Boolean): CorsHandler =
        CorsHandler
            .create()
            .addOriginWithRegex(WebConnector.corsPattern)
            .allowedMethod(HttpMethod.POST)
            .run {
                if (WebConnector.sseEnabled || WebConnector.directSseEnabled) allowedMethod(HttpMethod.GET) else this
            }.allowedHeader("Access-Control-Allow-Origin")
            .allowedHeader("Content-Type")
            .allowedHeader("X-Requested-With")
            .apply {
                webConnectorExtraHeaders.forEach {
                    this.allowedHeader(it)
                }
            }
            // browsers do not send or save cookies unless credentials are allowed
            .allowCredentials(credentials)

    /**
     * The former catch-all route of the connector path, installed by a Vert.x server before the server independent
     * [routes] of [connector]: the routes a project adds under this path (with [ConnectorController.registerServices])
     * keep the CORS rules and the context keys ([CONNECTOR_PUBLIC_PATH_CONTEXT_KEY], [CONNECTOR_ID_CONTEXT_KEY]).
     * It answers the preflight requests, as before; the other requests of [routes] get their own CORS rules.
     */
    fun catchAllRoute(
        connector: WebConnector,
        routes: HttpRoutes,
        credentials: Boolean,
    ): CoroutineRouterSupport.(Router) -> Unit {
        val path = connector.path
        return { router ->
            val corsHandler = corsHandler(credentials)
            router
                .routeWithRegex("${Regex.escape(path)}(/.*)?")
                .order(-10)
                .handler { context ->
                    context.put(CONNECTOR_PUBLIC_PATH_CONTEXT_KEY, connector.publicPath)
                    context.put(CONNECTOR_ID_CONTEXT_KEY, connector.connectorId)
                    if (context.hasOwnCors(routes)) context.next() else corsHandler.handle(context)
                }
        }
    }

    /** Whether a route of [routes] answers this request, with its own CORS rules: every request but the preflight ones. */
    private fun RoutingContext.hasOwnCors(routes: HttpRoutes): Boolean {
        val method = request().method()
        return method != HttpMethod.OPTIONS && routes.routes.any { it.method.name == method.name() && it.match(it.method, normalizedPath()) != null }
    }
}
