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

import ai.tock.bot.connector.ConnectorCallbackBase
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.event.MetadataEvent
import ai.tock.bot.engine.event.hasStreamMetadata
import ai.tock.shared.booleanProperty
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

private val mergeStreamResponse: Boolean =
    booleanProperty("tock_web_connector_merge_stream_response", true)

/**
 * The callback of a web request: the answer of the bot is the response of the request, sent once.
 *
 * The request is answered even when the bot sends no last answer: an event skipped (the user is locked by a
 * previous message) or answered without a last answer gets the actions sent so far, maybe none, and an event whose
 * processing failed gets an error.
 */
internal class WebConnectorCallback(
    applicationId: String,
    errorListener: ((Throwable) -> Unit)?,
    val locale: Locale,
    private val responder: WebResponder?,
    private val actions: MutableList<Action> = CopyOnWriteArrayList(),
    private val metadata: MutableMap<String, String> = ConcurrentHashMap(),
    private val webMapper: ObjectMapper,
    private val eventId: String,
    private val messageProcessor: WebMessageProcessor,
    internal val streamedResponse: Boolean,
) : ConnectorCallbackBase(applicationId, webConnectorType, errorListener) {
    /** Whether the JSON response is sent, or the request failed: the request is answered once. */
    private val answered = AtomicBoolean(false)

    /** Whether a server-sent event of a streamed response is sent: the stream is then open. */
    private val streamStarted = AtomicBoolean(false)

    fun addAction(action: Action) {
        actions.add(action)
    }

    fun addMetadata(metadata: MetadataEvent) {
        this.metadata[metadata.type] = metadata.value
        if (metadata.isStreamMetadata()) {
            WebRequestInfosByEvent.get(eventId)?.clearStreamedResponse()
        }
    }

    fun createResponse(actions: List<Action>): WebConnectorResponse {
        val messages =
            actions.mapNotNull { a ->
                val action =
                    if (a is SendSentence && metadata.hasStreamMetadata() && mergeStreamResponse) {
                        WebRequestInfosByEvent.getOrPut(eventId).addStreamedResponse(a, webConnectorType)
                    } else {
                        a
                    }
                messageProcessor.process(action)
            }

        return WebConnectorResponse(messages, metadata.toMap()) // clone the metadata
    }

    fun sendResponse() {
        if (!answered.compareAndSet(false, true)) return
        WebRequestInfosByEvent.invalidate(eventId)
        responder?.json(webMapper.writeValueAsString(createResponse(actions)))
    }

    fun sendStreamedResponse(action: Action) {
        streamStarted.set(true)
        responder?.sse(webMapper.writeValueAsString(createResponse(listOf(action))))
        if (action.metadata.lastAnswer) responder?.endOfAnswer()
    }

    override fun eventSkipped(event: Event) {
        super.eventSkipped(event)
        sendResponse()
    }

    override fun eventAnswered(event: Event) {
        super.eventAnswered(event)
        // a streamed response is made of events: there is no JSON response to send
        if (streamedResponse) responder?.endOfAnswer() else sendResponse()
    }

    override fun exceptionThrown(
        event: Event,
        throwable: Throwable,
    ) {
        super.exceptionThrown(event, throwable)
        // a started stream has already sent the error message of the bot: it stays open, as on master, rather than
        // being aborted after it
        if (streamStarted.get()) {
            responder?.endOfAnswer()
            return
        }
        if (answered.compareAndSet(false, true)) {
            WebRequestInfosByEvent.invalidate(eventId)
            responder?.fail(throwable)
        }
    }
}
