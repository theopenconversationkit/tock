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

package ai.tock.bot.connector.googlechat

import ai.tock.bot.connector.ConnectorCallbackBase
import ai.tock.bot.connector.googlechat.builder.googleChatConnectorType
import ai.tock.bot.engine.user.UserTimeline
import ai.tock.shared.booleanProperty
import com.google.api.services.chat.v1.HangoutsChat
import com.google.api.services.chat.v1.model.Thread
import mu.KotlinLogging

private val sendIntroMessage: Boolean = booleanProperty("tock_api_google_chat_connector_test_send_intro_message", false)

/**
 * Note on RAG streaming: token-by-token streaming is intentionally NOT implemented for Google Chat.
 *
 * Google Chat has no streaming transport. Unlike SSE-based channels (web connector), the Chat API only
 * exposes request/response REST calls: a bot can create a message and later edit it with `spaces.messages.patch`.
 * Reproducing a "streaming" effect would therefore mean repeatedly patching the same message as tokens arrive,
 * which is not viable here:
 *  - **Write quota**: the Chat API limits write/update requests per space (around 60/minute). Editing the message
 *    at the pace of incoming tokens blows through the quota and the patches fail with HTTP 429.
 *  - **Throttling defeats the purpose**: staying under quota forces an edit interval of ~1s or more, which produces
 *    a jerky, chunked rendering (bursts of text separated by pauses), not a smooth stream.
 *  - **No partial-text rendering**: every patch replaces the whole message; the client re-renders the full bubble
 *    each time instead of appending, adding visible flicker on top of the HTTP round-trip latency of each patch.
 *
 * As a result [sendStreamedToken] is left as the no-op inherited from [ConnectorCallbackBase], and the connector
 * never sets `metadata.streamedResponse = true`. Google Chat answers are sent in a single message once the RAG
 * answer is complete (the "waiting message" is patched once with the final answer). Do not reintroduce streaming
 * here unless the Google Chat API gains a genuine incremental-delivery mechanism.
 */
data class GoogleChatConnectorCallback(
    override val applicationId: String,
    val spaceName: String,
    val threadName: String,
    private val chatService: HangoutsChat,
    private val introMessage: String?,
    val useThread: Boolean,
    private val waitingMessage: String,
    private val feedback: GoogleChatFeedback? = null,
) : ConnectorCallbackBase(applicationId, googleChatConnectorType) {
    private val logger = KotlinLogging.logger {}
    var processingMessageName: String? = null

    fun initializeProcessingMessage() {
        processingMessageName =
            sendGoogleMessageAndGetName(
                GoogleChatConnectorTextMessageOut(waitingMessage),
            )
    }

    /**
     * Called when the UserTimeline is loaded.
     * Sends the intro message if this is a new conversation (empty dialog).
     */
    override fun initialUserTimelineLoaded(userTimeline: UserTimeline) {
        if (shouldSendIntro(userTimeline) || sendIntroMessage) {
            sendIntroMessage()
            initializeProcessingMessage()
        }
    }

    /**
     * Determines if the intro message should be sent.
     * Returns true if:
     * - An intro message is configured
     * - The user timeline has no bot actions (new conversation)
     */
    private fun shouldSendIntro(userTimeline: UserTimeline): Boolean = introMessage != null && !userTimeline.containsBotAction()

    /**
     * Sends the intro message to the Google Chat space/thread.
     */
    private fun sendIntroMessage() {
        val message = introMessage ?: return
        logger.info {
            "Sending Google Chat intro message: space=$spaceName" +
                if (useThread) ", thread=$threadName" else ""
        }
        val gMessage = GoogleChatConnectorTextMessageOut(message)

        processingMessageName?.let {
            patchGoogleMessage(it, gMessage)
            processingMessageName = null
        } ?: sendGoogleMessageAndGetName(gMessage)
    }

    /**
     * Sends message to the Google Chat space/thread.
     */
    fun sendGoogleMessageAndGetName(
        message: GoogleChatConnectorMessage,
        feedbackActionId: String? = null,
    ): String? {
        var messageName: String? = null
        try {
            val googleMessage = message.toGoogleMessage().withFeedback(feedbackActionId)
            logger.debug { "Google Message content: $googleMessage" }

            if (useThread) {
                googleMessage.thread = Thread().setName(threadName)
            }

            logger.info {
                "Sending Google Chat message: space=$spaceName" +
                    if (useThread) ", thread=$threadName" else ""
            }

            val request =
                chatService
                    .spaces()
                    .messages()
                    .create(spaceName, googleMessage)

            if (useThread) {
                request.messageReplyOption = "REPLY_MESSAGE_FALLBACK_TO_NEW_THREAD"
            }

            val response = request.execute()
            messageName = response?.name

            logger.info { "Google Chat API response: $messageName" }
        } catch (e: Exception) {
            logger.error(e) {
                "Failed to send Google Chat message: " +
                    "space=$spaceName" +
                    if (useThread) ", thread=$threadName" else ""
            }
        }
        return messageName
    }

    fun patchGoogleMessage(
        messageName: String,
        message: GoogleChatConnectorMessage,
        feedbackActionId: String? = null,
    ) {
        try {
            val googleMessage = message.toGoogleMessage().withFeedback(feedbackActionId)
            chatService
                .spaces()
                .messages()
                .patch(
                    messageName,
                    googleMessage,
                ).setUpdateMask(if (googleMessage.accessoryWidgets == null) "text" else "text,accessoryWidgets")
                .execute()

            logger.info {
                "Google Chat message patched: $messageName"
            }
        } catch (e: Exception) {
            logger.error(e) {
                "Failed to patch Google Chat message: $messageName"
            }
        }
    }

    private fun com.google.api.services.chat.v1.model.Message.withFeedback(actionId: String?) =
        if (actionId == null || feedback == null) {
            this
        } else {
            feedback.addButtons(this, actionId)
        }
}
