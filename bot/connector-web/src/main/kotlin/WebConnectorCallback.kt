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
import ai.tock.bot.engine.BotRepository
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.event.MetadataEvent
import ai.tock.bot.engine.event.MetadataEvent.Companion.REQUEST_ID_METADATA
import ai.tock.bot.engine.event.MetadataEvent.Companion.STREAM_DISCARD_METADATA
import ai.tock.bot.engine.event.MetadataEvent.Companion.STREAM_PARTIAL_METADATA
import ai.tock.bot.engine.event.MetadataEvent.Companion.STREAM_REPLACE_METADATA
import ai.tock.bot.engine.event.MetadataEvent.Companion.STREAM_RESPONSE_METADATA
import ai.tock.bot.engine.event.hasStreamMetadata
import ai.tock.bot.engine.monitoring.RequestTimerData
import ai.tock.shared.booleanProperty
import ai.tock.shared.longProperty
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Metadata of a partial frame that only carries the end of the rendered text (instead of the whole text so far):
 * the client keeps the first TOCK_STREAM_KEEP characters of the current message and appends the frame text.
 * The rendered text is the same as in the default mode, only the common prefix is not sent again.
 */
const val STREAM_MODE_METADATA = "TOCK_STREAM_MODE"
const val STREAM_MODE_DELTA = "delta"
const val STREAM_KEEP_METADATA = "TOCK_STREAM_KEEP"

private val mergeStreamResponse: Boolean =
    booleanProperty("tock_web_connector_merge_stream_response", true)

/** Minimum delay between two partial frames; tokens received in between are only buffered (0 = every token). */
internal val streamMinFrameIntervalMs: Long =
    longProperty("tock_web_connector_stream_min_interval_ms", 100)

/**
 * Orders the frames sent on the server-sent events channel of tock-bot-connector-web-sse, and delays the trailing
 * ones; on Vert.x, one fixed context of its event loop.
 */
internal interface WebStreamScheduler {
    /** Runs [block] after the blocks already given, in order. */
    fun runInOrder(block: () -> Unit)

    /** Runs [block] once [delayMs] milliseconds have elapsed, and returns the id to [cancel] it (never 0). */
    fun schedule(
        delayMs: Long,
        block: () -> Unit,
    ): Long

    /** Cancels a block given to [schedule]. */
    fun cancel(id: Long)
}

/**
 * The callback of a web request: the answer of the bot is the response of the request, sent once.
 *
 * The request is answered by the last answer of the bot. Without one, an event skipped (the user is locked by a
 * previous message) gets the actions sent so far, maybe none, and an event whose processing failed gets an error.
 * An event answered without last answer gets no response, as on master: an event listener may have passed it on
 * to a story (with `ConnectorController.handle`) that answers later; the route answers 504 past its timeout.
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
    private val sseTokenSender: ((WebConnectorResponse) -> Unit)? = null,
    private val streamDelta: Boolean = false,
    requestId: String? = null,
    private val minFrameIntervalMs: Long = 0,
    private val streamScheduler: WebStreamScheduler? = null,
    /** The `web_webhook` measure of a request whose processing is detached from the route: ended with it. */
    webhookTimerData: RequestTimerData? = null,
) : ConnectorCallbackBase(applicationId, webConnectorType, errorListener) {
    init {
        if (!requestId.isNullOrBlank()) metadata[REQUEST_ID_METADATA] = requestId
    }

    private val streamBuffer = StringBuilder()

    // Whether a frame replacing the streamed bubble was already sent on the SSE channel
    private val replacementSent = AtomicBoolean(false)

    // Guarded by streamBuffer: throttling of the partial frames
    private var lastFrameNanos = 0L

    // Guarded by streamBuffer: id of a scheduled trailing flush (0 = none), so the tokens buffered
    // during the throttle window are still displayed as a partial frame instead of only in the final response
    private var trailingFlushTimerId = 0L

    @Volatile
    private var sseStreamStarted = false

    // Guarded by streamBuffer: once the final response is queued, late partial frames are dropped
    private var sseStreamFinished = false

    // Rendered text of the previous partial frame, to send only what changed in delta mode
    private var lastRenderedText = ""

    private val webhookTimer = AtomicReference(webhookTimerData)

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

    /**
     * @param finalEnvelope true for the response of the POST, which groups all the actions of the request;
     * otherwise the response is a single-action frame sent on the SSE channel.
     */
    fun createResponse(
        actions: List<Action>,
        finalEnvelope: Boolean = false,
    ): WebConnectorResponse {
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

        // The stream flags are kept out of `metadata` so that final messages are not merged as stream chunks
        val responseMetadata =
            if (sseStreamStarted) metadata + finalStreamMetadata(messages, finalEnvelope) else metadata.toMap()
        return WebConnectorResponse(messages, responseMetadata)
    }

    /**
     * Only one final message replaces the streamed bubble: the first one with a text, designated by its `actionId`
     * (stable whatever the channel and the dedup between SSE and POST). Without such a message the bubble is discarded.
     */
    private fun finalStreamMetadata(
        messages: List<WebConnectorMessage>,
        finalEnvelope: Boolean,
    ): Map<String, String> {
        val replacement =
            messages
                .filterIsInstance<WebMessage>()
                .firstOrNull { !it.text.isNullOrEmpty() && it.actionId != null }
        val replacementId = replacement?.actionId
        val replaces = if (finalEnvelope) replacementId != null else replacementId != null && replacementSent.compareAndSet(false, true)
        return if (replaces) {
            mapOf(STREAM_RESPONSE_METADATA to "true", STREAM_REPLACE_METADATA to replacementId!!)
        } else if (finalEnvelope) {
            mapOf(STREAM_DISCARD_METADATA to "true")
        } else {
            emptyMap()
        }
    }

    /** Frame telling SSE clients to remove the streamed bubble when no final message replaced it. */
    fun discardResponse(): WebConnectorResponse? =
        if (sseStreamStarted && !replacementSent.get()) {
            WebConnectorResponse(emptyList(), metadata + (STREAM_DISCARD_METADATA to "true"))
        } else {
            null
        }

    fun sendResponse() {
        if (!answered.compareAndSet(false, true)) return
        WebRequestInfosByEvent.invalidate(eventId)
        responder?.json(webMapper.writeValueAsString(createResponse(actions, finalEnvelope = true)))
    }

    fun sendStreamedResponse(action: Action) {
        streamStarted.set(true)
        responder?.sse(webMapper.writeValueAsString(createResponse(listOf(action))))
        if (action.metadata.lastAnswer) responder?.endOfAnswer()
    }

    /** Forwards a RAG token to the client over the standard SSE channel; `/sse/direct` does not receive tokens. */
    override fun sendStreamedToken(content: String) {
        if (content.isEmpty() || streamedResponse) return
        sendStreamedTokenOverSse(content)
    }

    /**
     * Standard streaming: the accumulated text is pushed on the regular SSE channel as a message
     * flagged TOCK_STREAM_RESPONSE with the RESPONSE_ID, so that clients replace the previous version.
     */
    private fun sendStreamedTokenOverSse(content: String) {
        val sender = sseTokenSender ?: return
        synchronized(streamBuffer) {
            if (sseStreamFinished) return
            streamBuffer.append(content)
            sseStreamStarted = true
            val now = System.nanoTime()
            if (lastFrameNanos != 0L && now - lastFrameNanos < minFrameIntervalMs * 1_000_000) {
                scheduleTrailingFlush(now)
                return
            }
            emitPartialFrame(sender)
        }
    }

    /**
     * Schedules a single partial frame once the throttle window has elapsed, so that the tokens buffered during the
     * window (in particular the last ones, when no further token triggers a frame) are displayed before the final
     * response rather than only replaced by it. Must be called while holding the `streamBuffer` lock.
     */
    private fun scheduleTrailingFlush(now: Long) {
        if (trailingFlushTimerId != 0L) return
        val scheduler = streamScheduler ?: return
        val elapsedMs = (now - lastFrameNanos) / 1_000_000
        val delay = (minFrameIntervalMs - elapsedMs).coerceAtLeast(1)
        trailingFlushTimerId =
            scheduler.schedule(delay) {
                synchronized(streamBuffer) {
                    trailingFlushTimerId = 0L
                    if (sseStreamFinished) return@synchronized
                    val sender = sseTokenSender ?: return@synchronized
                    emitPartialFrame(sender)
                }
            }
    }

    /** Renders the buffered text and sends one partial frame on the SSE channel. Must hold the `streamBuffer` lock. */
    private fun emitPartialFrame(sender: (WebConnectorResponse) -> Unit) {
        lastFrameNanos = System.nanoTime()
        val rendered = messageProcessor.processText(streamBuffer.toString())
        val response =
            if (streamDelta) {
                val previous = lastRenderedText
                val renderedText = rendered.text.orEmpty()
                val keep = commonPrefixLength(previous, renderedText)
                lastRenderedText = renderedText
                if (keep == renderedText.length && keep == previous.length) return
                WebConnectorResponse(
                    listOf(WebMessage(text = renderedText.substring(keep))),
                    metadata +
                        (STREAM_RESPONSE_METADATA to "true") +
                        (STREAM_PARTIAL_METADATA to "true") +
                        (STREAM_MODE_METADATA to STREAM_MODE_DELTA) +
                        (STREAM_KEEP_METADATA to keep.toString()),
                )
            } else {
                WebConnectorResponse(
                    listOf(rendered),
                    metadata + (STREAM_RESPONSE_METADATA to "true") + (STREAM_PARTIAL_METADATA to "true"),
                )
            }
        val scheduler = streamScheduler
        if (scheduler != null) {
            scheduler.runInOrder { sender(response) }
        } else {
            sender(response)
        }
    }

    /**
     * Sends the final response on the SSE channel. When partial frames were queued, it goes through the same
     * [WebStreamScheduler] so that it is always written after them and TRK/TVK end up with the complete message.
     */
    fun sendFinalOverSse(send: () -> Unit) {
        val scheduler = streamScheduler
        val queued =
            synchronized(streamBuffer) {
                sseStreamFinished = true
                if (trailingFlushTimerId != 0L) {
                    scheduler?.cancel(trailingFlushTimerId)
                    trailingFlushTimerId = 0L
                }
                sseStreamStarted && scheduler != null
            }
        if (queued) scheduler?.runInOrder { send() } else send()
    }

    override fun eventSkipped(event: Event) {
        super.eventSkipped(event)
        endWebhookTimer()
        sendResponse()
    }

    override fun eventAnswered(event: Event) {
        super.eventAnswered(event)
        // the response waits for the last answer: an event listener may have passed the event on to a story
        endWebhookTimer()
    }

    /** Ends the `web_webhook` measure of a detached request, once: the processing of the bot is over. */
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

private fun commonPrefixLength(
    a: String,
    b: String,
): Int {
    val max = minOf(a.length, b.length)
    var i = 0
    while (i < max && a[i] == b[i]) i++
    return i
}
