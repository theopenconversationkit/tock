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

import ai.tock.bot.connector.ConnectorCallbackBase
import ai.tock.bot.connector.ConnectorType
import ai.tock.bot.connector.rest.RestConnector.Companion.checkNlpStats
import ai.tock.bot.connector.rest.model.MessageResponse
import ai.tock.bot.definition.TestBehaviour
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.SendDebug
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.action.SendSentenceWithFootnotes
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.message.DebugMessage
import ai.tock.bot.engine.message.Message
import ai.tock.shared.jackson.mapper
import mu.KotlinLogging
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Sends the answer of a [RestConnector] request, whatever the server.
 */
internal interface RestResponder {
    /** Answers the JSON of the [MessageResponse]. */
    fun answer(json: String)

    /** Fails the request: no answer is available. */
    fun fail(throwable: Throwable)

    /**
     * Sends a server-sent event of a streamed request. It may be called from a thread
     * that is not the one of the request (the tokens of the orchestrator).
     */
    fun sendEvent(
        event: String,
        data: String,
    ): Unit = throw UnsupportedOperationException("not a streamed request")

    /** Ends the server-sent events of a streamed request. */
    fun endEvents(): Unit = throw UnsupportedOperationException("not a streamed request")
}

/**
 * [ConnectorCallback] for [RestConnector].
 */
internal class RestConnectorCallback(
    applicationId: String,
    connectorType: ConnectorType,
    val responder: RestResponder,
    val testContext: TestBehaviour?,
    val locale: Locale,
    private val userAction: Action,
    val actions: MutableList<Action> = CopyOnWriteArrayList(),
    val streaming: Boolean = false,
) : ConnectorCallbackBase(applicationId, connectorType) {
    companion object {
        private val logger = KotlinLogging.logger {}
    }

    private fun writeSseEvent(
        event: String,
        data: String,
    ) {
        responder.sendEvent(event, data)
    }

    private fun endSse() {
        responder.endEvents()
    }

    override fun sendStreamedToken(content: String) {
        if (!streaming) return
        try {
            val data = mapper.writeValueAsString(mapOf("content" to content))
            writeSseEvent("token", data)
        } catch (e: Exception) {
            logger.error(e) { "Error writing streamed token" }
        }
    }

    override fun eventSkipped(event: Event) {
        super.eventSkipped(event)
        sendAnswer()
    }

    override fun eventAnswered(event: Event) {
        super.eventAnswered(event)
        sendAnswer()
    }

    override fun exceptionThrown(
        event: Event,
        throwable: Throwable,
    ) {
        super.exceptionThrown(event, throwable)
        sendAnswer(throwable)
    }

    private fun sendAnswer(throwable: Throwable? = null) {
        if (streaming) {
            sendStreamingAnswer(throwable)
        } else {
            sendClassicAnswer(throwable)
        }
    }

    private fun sendClassicAnswer(throwable: Throwable?) {
        if (actions.isEmpty()) {
            responder.fail(throwable ?: IllegalStateException("no response available"))
        } else {
            val nlpStats = if (checkNlpStats) (userAction as? SendSentence)?.nlpStats else null
            val ragDebug = actions.filterIsInstance<SendSentenceWithFootnotes>().lastOrNull()?.ragDebug
            val r =
                mapper.writeValueAsString(
                    MessageResponse(
                        actions.flatMap { it.toRestMessages(userAction.metadata.debugEnabled) },
                        applicationId,
                        userAction.id.toString(),
                        nlpStats?.locale ?: locale,
                        userAction is SendSentence,
                        ragDebug,
                    ),
                )
            logger.debug { "response : $r" }
            responder.answer(r)
        }
    }

    private fun sendStreamingAnswer(throwable: Throwable?) {
        if (throwable != null) {
            try {
                logger.error(throwable) { "Error in streaming response" }
                val errorJson = mapper.writeValueAsString(mapOf("error" to (throwable.message ?: "Unknown error")))
                writeSseEvent("error", errorJson)
                endSse()
            } catch (e: Exception) {
                logger.error(e) { "Error writing streaming error" }
            }
        } else if (actions.isEmpty()) {
            try {
                val errorJson = mapper.writeValueAsString(mapOf("error" to "no response available"))
                writeSseEvent("error", errorJson)
                endSse()
            } catch (e: Exception) {
                logger.error(e) { "Error writing streaming error" }
            }
        } else {
            try {
                val nlpStats = if (checkNlpStats) (userAction as? SendSentence)?.nlpStats else null
                val ragDebug = actions.filterIsInstance<SendSentenceWithFootnotes>().lastOrNull()?.ragDebug
                val response =
                    actions
                        .filter {
                            if (!userAction.metadata.debugEnabled) it !is SendDebug else true
                        }.map { it.toMessage() }
                val jsonData =
                    mapper.writeValueAsString(
                        MessageResponse(
                            response,
                            applicationId,
                            userAction.id.toString(),
                            nlpStats?.locale ?: locale,
                            userAction is SendSentence,
                            ragDebug,
                        ),
                    )
                writeSseEvent("answer", jsonData)
                endSse()
            } catch (e: Exception) {
                logger.error(e) { "Error writing streaming answer" }
            }
        }
    }
}

internal fun Action.toRestMessages(debugEnabled: Boolean): List<Message> =
    when {
        this is SendDebug && !debugEnabled -> {
            emptyList()
        }

        // RAG debug is stored on the action, but REST test clients consume debug messages.
        this is SendSentenceWithFootnotes && debugEnabled && ragDebug != null -> {
            listOf(DebugMessage("RAG", ragDebug), toMessage())
        }

        else -> {
            listOf(toMessage())
        }
    }
