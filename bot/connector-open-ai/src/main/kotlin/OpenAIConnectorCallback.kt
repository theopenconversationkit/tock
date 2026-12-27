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

import ai.tock.bot.connector.ConnectorCallbackBase
import ai.tock.bot.engine.BotRepository
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.event.MetadataEvent
import ai.tock.bot.engine.event.hasStreamMetadata
import ai.tock.bot.engine.monitoring.RequestTimerData
import ai.tock.shared.serialization.writeJson
import io.vertx.ext.web.RoutingContext
import mu.KotlinLogging
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalAtomicApi::class)
class OpenAIConnectorCallback internal constructor(
    applicationId: String,
    val locale: Locale,
    private val responder: OpenAIResponder?,
    private val actions: MutableList<Action> = CopyOnWriteArrayList(),
    private val metadata: MutableMap<String, String> = ConcurrentHashMap(),
    private val eventId: String,
    internal val streamedResponse: Boolean,
    /** The `openai_webhook` measure of a request whose processing is detached from the route: ended with it. */
    webhookTimerData: RequestTimerData? = null,
) : ConnectorCallbackBase(applicationId, openAIConnectorType) {
    private val webhookTimer = AtomicReference(webhookTimerData)

    /** The callback of a Vert.x route: the former constructor. */
    constructor(
        applicationId: String,
        locale: Locale,
        context: RoutingContext?,
        actions: MutableList<Action> = CopyOnWriteArrayList(),
        metadata: MutableMap<String, String> = ConcurrentHashMap(),
        eventId: String,
        streamedResponse: Boolean,
    ) : this(applicationId, locale, context?.let { VertxOpenAIResponder(it) }, actions, metadata, eventId, streamedResponse)

    companion object {
        private val logger = KotlinLogging.logger {}
    }

    // to manage \n
    private val endStreaming = AtomicBoolean(false)

    /** Whether the response is sent, or the stream ended: the request is answered once. */
    private val answered = AtomicBoolean(false)

    override fun eventSkipped(event: Event) {
        super.eventSkipped(event)
        endWebhookTimer()
        answerIfPending()
    }

    override fun eventAnswered(event: Event) {
        super.eventAnswered(event)
        // the response waits for the last answer: an event listener may have passed the event on to a story
        endWebhookTimer()
    }

    /** Ends the `openai_webhook` measure of a detached request, once: the processing of the bot is over. */
    private fun endWebhookTimer(throwable: Throwable? = null) {
        webhookTimer.getAndSet(null)?.let { timerData ->
            throwable?.let { BotRepository.requestTimer.throwable(it, timerData) }
            BotRepository.requestTimer.end(timerData)
        }
    }

    override fun exceptionThrown(
        event: Event,
        throwable: Throwable,
    ) {
        super.exceptionThrown(event, throwable)
        endWebhookTimer(throwable)
        if (answered.compareAndSet(false, true)) responder?.fail(throwable)
    }

    /**
     * Answers a skipped event (the user is locked by a previous message, for example), which gets no other answer:
     * the actions sent so far, or the end of the stream.
     */
    private fun answerIfPending() {
        if (streamedResponse) {
            if (answered.compareAndSet(false, true)) responder?.end()
        } else {
            sendResponse()
        }
    }

    fun addAction(action: Action) {
        actions.add(action)
    }

    fun addMetadata(metadata: MetadataEvent) {
        this.metadata[metadata.type] = metadata.value
        endStreaming.store(metadata.isEndStreamMetadata())
    }

    fun createResponse(actions: List<Action>): OpenAIConnectorResponse {
        val messages =
            actions.mapNotNull {
                toOpenAI(it)
            }
        return OpenAIConnectorResponse(messages)
    }

    private fun toOpenAI(action: Action): OpenAIConnectorMessage? =
        when (action) {
            is SendSentence -> {
                val message = action.message(openAIConnectorType) as? OpenAIConnectorMessage
                if (message != null) {
                    message
                } else {
                    val stringText =
                        if (metadata.hasStreamMetadata()) {
                            action.stringText
                        } else {
                            "${if (endStreaming.load()) "\n" else ""}${action.stringText}\n"
                        }
                    endStreaming.store(false)

                    if (stringText != null) {
                        OpenAIConnectorMessage(stringText)
                    } else {
                        OpenAIConnectorMessage("[unsupported message]")
                    }
                }
            }

            else -> {
                OpenAIConnectorMessage("[unsupported message]")
            }
        }

    fun sendResponse() {
        if (!answered.compareAndSet(false, true)) return
        val messages = actions.mapNotNull { toOpenAI(it) }
        responder?.json(writeJson(OpenAIConnectorResponse(messages).toOpenAIResponse()))
    }

    fun sendStreamedResponse(action: Action) {
        responder?.apply {
            createResponse(listOf(action)).messages.forEach { message ->
                sse(
                    writeJson(message.toOpenAIChunk()).apply {
                        logger.debug { "send to client: $this" }
                    },
                )
            }
            if (action.metadata.lastAnswer && answered.compareAndSet(false, true)) {
                end()
            }
        }
    }
}
