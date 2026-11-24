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

package ai.tock.bot.connector.rest

import ai.tock.bot.engine.ConnectorController
import ai.tock.shared.security.RequestFilter
import ai.tock.shared.vertx.blocking
import ai.tock.shared.vertx.sendSseEvent
import io.vertx.ext.web.RoutingContext

/**
 * The Vert.x routes of a [RestConnector] created with a Vert.x [RequestFilter]: the former behaviour.
 */
internal object RestVertxServices {
    fun register(
        connector: RestConnector,
        controller: ConnectorController,
        path: String,
        requestFilter: RequestFilter,
    ) {
        controller.registerServices(path) { router ->
            router.post("$path/:locale").blocking { context ->
                if (!requestFilter.accept(context.request())) {
                    context.response().setStatusCode(403).end()
                    return@blocking
                }
                connector.handleMessage(
                    controller,
                    checkNotNull(context.body().asString()),
                    checkNotNull(context.pathParam("locale")),
                    VertxResponder(context),
                )
            }

            // Streaming endpoint for SSE responses
            router.post("$path/:locale/stream").blocking { context ->
                if (!requestFilter.accept(context.request())) {
                    context.response().setStatusCode(403).end()
                    return@blocking
                }
                // Configure response for Server-Sent Events.
                // setChunked(true) is required so each write() is flushed to the socket
                // immediately instead of being buffered until end() (progressive streaming).
                context
                    .response()
                    .setChunked(true)
                    .putHeader("Content-Type", "text/event-stream")
                    .putHeader("Cache-Control", "no-cache")
                    .putHeader("Connection", "keep-alive")
                connector.handleMessage(
                    controller,
                    checkNotNull(context.body().asString()),
                    checkNotNull(context.pathParam("locale")),
                    VertxResponder(context),
                    streaming = true,
                )
            }
        }
    }

    private class VertxResponder(
        private val context: RoutingContext,
    ) : RestResponder {
        override fun answer(json: String) {
            context.response().end(json)
        }

        override fun fail(throwable: Throwable) {
            context.fail(throwable)
        }

        /**
         * Writes a raw SSE chunk on the Vert.x event loop.
         *
         * Token callbacks run on a foreign thread (the orchestrator SSE background thread);
         * writing a Vert.x response from a non-event-loop thread does not get flushed until the
         * next event-loop activity, which batches all tokens together. Marshalling every SSE
         * write onto the context serializes them in order and flushes each chunk immediately.
         */
        override fun sendEvent(
            event: String,
            data: String,
        ) {
            context.vertx().runOnContext {
                if (!context.response().ended()) {
                    context.response().sendSseEvent(event, data)
                }
            }
        }

        override fun endEvents() {
            context.vertx().runOnContext {
                if (!context.response().ended()) {
                    context.response().end()
                }
            }
        }
    }
}
