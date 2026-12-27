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

package ai.tock.bot.connector.alcmeon

import ai.tock.bot.connector.ConnectorCallback
import ai.tock.bot.connector.ConnectorCallbackBase
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.event.Event
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.vertx.core.http.HttpHeaders
import io.vertx.ext.web.RoutingContext
import mu.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The callback of an Alcmeon webhook: the answer of the bot is the response of the webhook.
 */
interface AlcmeonCallback : ConnectorCallback {
    /** The channel of the conversation. */
    val backend: AlcmeonBackend

    fun addAction(
        action: Action,
        delay: Long,
    )

    fun sendResponseWithoutExit()

    fun sendResponseWithExit(
        exitReason: String,
        delayInMs: Long,
    )
}

/** The JSON response of the webhook. */
internal fun alcmeonResponse(
    actions: List<DelayedAction>,
    backend: AlcmeonBackend,
    exitReason: String?,
    delayInMs: Long,
): String = jacksonObjectMapper().writeValueAsString(AlcmeonMessageConverter.toMessageOut(actions, backend, exitReason, delayInMs))

/**
 * The callback of a connector with server independent routes: [respond] sends the JSON response, once.
 *
 * The webhook is answered by the last answer of the bot. Without one, an event skipped (the user is locked by a
 * previous message) or that failed gets the actions sent so far, maybe none. An event answered without last answer
 * gets no response, as on master: an event listener may have passed it on to a story that answers later; the route
 * answers 504 past its timeout.
 */
class AlcmeonHttpConnectorCallback(
    override val applicationId: String,
    override val backend: AlcmeonBackend,
    private val respond: (String) -> Unit,
) : ConnectorCallbackBase(applicationId, alcmeonConnectorType),
    AlcmeonCallback {
    private val logger = KotlinLogging.logger {}

    private val actions = mutableListOf<DelayedAction>()

    private val responded = AtomicBoolean(false)

    override fun eventSkipped(event: Event) {
        super.eventSkipped(event)
        sendResponse()
    }

    override fun exceptionThrown(
        event: Event,
        throwable: Throwable,
    ) {
        super.exceptionThrown(event, throwable)
        sendResponse()
    }

    override fun addAction(
        action: Action,
        delay: Long,
    ) {
        actions.add(DelayedAction(action, delay))
    }

    override fun sendResponseWithoutExit() {
        sendResponse()
    }

    override fun sendResponseWithExit(
        exitReason: String,
        delayInMs: Long,
    ) {
        sendResponse(exitReason, delayInMs)
    }

    private fun sendResponse(
        exitReason: String? = null,
        delayInMs: Long = 0L,
    ) {
        if (!responded.compareAndSet(false, true)) return
        val serializedResponse = alcmeonResponse(actions, backend, exitReason, delayInMs)
        logger.info { "Alcmeon connector callback response : $serializedResponse" }
        respond(serializedResponse)
    }
}

/**
 * The callback of a connector with Vert.x routes.
 */
data class AlcmeonConnectorCallback(
    override val applicationId: String,
    override val backend: AlcmeonBackend,
    val context: RoutingContext,
) : ConnectorCallbackBase(applicationId, alcmeonConnectorType),
    AlcmeonCallback {
    private val logger = KotlinLogging.logger {}

    private val actions = mutableListOf<DelayedAction>()

    override fun addAction(
        action: Action,
        delay: Long,
    ) {
        actions.add(DelayedAction(action, delay))
    }

    override fun sendResponseWithoutExit() {
        sendResponse()
    }

    override fun sendResponseWithExit(
        exitReason: String,
        delayInMs: Long,
    ) {
        sendResponse(exitReason, delayInMs)
    }

    private fun sendResponse(
        exitReason: String? = null,
        delayInMs: Long = 0L,
    ) {
        val serializedResponse = alcmeonResponse(actions, backend, exitReason, delayInMs)
        logger.info { "Alcmeon connector callback response : $serializedResponse" }
        context
            .response()
            .putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
            .end(serializedResponse)
    }
}

data class DelayedAction(
    val action: Action,
    val delay: Long,
)
