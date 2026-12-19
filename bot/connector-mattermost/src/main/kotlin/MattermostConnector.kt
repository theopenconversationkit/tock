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

package ai.tock.bot.connector.mattermost

import ai.tock.bot.connector.ConnectorBase
import ai.tock.bot.connector.ConnectorCallback
import ai.tock.bot.connector.ConnectorData
import ai.tock.bot.connector.ConnectorMessage
import ai.tock.bot.connector.mattermost.model.MattermostConnectorMessage
import ai.tock.bot.connector.mattermost.model.MattermostMessageIn
import ai.tock.bot.connector.mattermost.model.MattermostMessageOut
import ai.tock.bot.connector.media.MediaCard
import ai.tock.bot.connector.media.MediaMessage
import ai.tock.bot.engine.BotBus
import ai.tock.bot.engine.BotRepository
import ai.tock.bot.engine.ConnectorController
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.monitoring.logError
import ai.tock.shared.Executor
import ai.tock.shared.error
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.http.HttpRoutes
import ai.tock.shared.injector
import ai.tock.shared.jackson.mapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.salomonbrys.kodein.instance
import mu.KotlinLogging
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration

class MattermostConnector(
    private val applicationId: String,
    private val path: String,
    private val url: String,
    private val token: String,
    private val channelId: String? = null,
    private val outgoingToken: String,
    private val tockUsername: String? = null,
    private val replyInThread: Boolean = false,
    apiToken: String? = null,
) : ConnectorBase(mattermostConnectorType) {
    companion object {
        private val logger = KotlinLogging.logger {}
    }

    private val client: MattermostClient = MattermostClient(url, token, apiToken)
    private val executor: Executor by injector.instance()

    override fun register(controller: ConnectorController) {
        logger.info { "Register mattermost service $path" }
        controller.registerRoutes(path, routes(controller))
    }

    /**
     * The route of the outgoing webhook. It answers as the former Vert.x handler did: an empty 200, and 400 for an
     * invalid token, whose event is no longer handled (the former handler answered 400 but handled it).
     */
    internal fun routes(controller: ConnectorController): HttpRoutes =
        HttpRoutes {
            post(path) { request ->
                logger.debug { "Handle mattermost request ${request.bodyAsString}" }
                // see https://developers.mattermost.com/integrate/webhooks/outgoing/
                val requestTimerData = BotRepository.requestTimer.start("mattermost_webhook")
                try {
                    // the media type, without its parameters (charset=utf-8, for example)
                    val mediaType = request.header("Content-Type")?.substringBefore(';')?.trim()
                    val body =
                        when (mediaType?.lowercase()) {
                            "application/x-www-form-urlencoded" -> mapper.writeValueAsString(formAttributes(request.bodyAsString))

                            // else consider application/json
                            else -> request.bodyAsString
                        }

                    val message: MattermostMessageIn = mapper.readValue(body)

                    if (message.token != outgoingToken) {
                        logger.error { "Failed to validate token : ${message.token}" }
                        return@post HttpResponse.status(400)
                    }

                    try {
                        val event = MattermostRequestConverter.toEvent(message, applicationId)
                        val callback =
                            MattermostConnectorCallback(applicationId, message.channelId, message.postId, client::threadRootOf)
                        controller.handle(event, ConnectorData(callback))
                    } catch (e: Throwable) {
                        logger.logError(e, requestTimerData)
                    }
                } catch (e: Exception) {
                    logger.logError(e, requestTimerData)
                } finally {
                    try {
                        BotRepository.requestTimer.end(requestTimerData)
                    } catch (e: Throwable) {
                        logger.error(e)
                    }
                }
                HttpResponse.status()
            }
        }

    /** The attributes of an URL encoded form, in their order; the last value of an attribute wins, as with the former JsonObject. */
    private fun formAttributes(body: String): Map<String, String> =
        body
            .split('&')
            .filter { it.isNotEmpty() }
            .associate { attribute ->
                URLDecoder.decode(attribute.substringBefore('='), StandardCharsets.UTF_8) to
                    URLDecoder.decode(attribute.substringAfter('=', ""), StandardCharsets.UTF_8)
            }

    override fun send(
        event: Event,
        callback: ConnectorCallback,
        delayInMs: Long,
    ) {
        logger.debug { "event: $event" }
        if (event is Action) {
            val message = MattermostMessageConverter.toMessageOut(event, channelId, tockUsername)
            if (message != null) {
                sendMessage(message, callback, delayInMs)
            }
        }
    }

    private fun sendMessage(
        message: MattermostConnectorMessage,
        callback: ConnectorCallback,
        delayInMs: Long,
    ) {
        executor.executeBlocking(Duration.ofMillis(delayInMs)) {
            val out = (message as MattermostMessageOut).inThreadOf(callback)
            if (!client.sendMessage(out) && out.rootId != null) {
                logger.warn { "Reply in thread ${out.rootId} rejected, sending it as a new post" }
                client.sendMessage(out.copy(rootId = null))
            }
        }
    }

    private fun MattermostMessageOut.inThreadOf(callback: ConnectorCallback): MattermostMessageOut {
        if (!replyInThread || callback !is MattermostConnectorCallback || callback.postId == null) {
            return this
        }
        // a thread only exists in the channel of its root post
        if (channel != null && channel != callback.channelId) {
            logger.warn { "Reply not sent in thread: channel $channel differs from channel ${callback.channelId} of post ${callback.postId}" }
            return this
        }
        return copy(rootId = callback.threadRootId)
    }

    override fun toConnectorMessage(message: MediaMessage): BotBus.() -> List<ConnectorMessage> =
        {
            val messages = mutableListOf<ConnectorMessage>()
            if (message is MediaCard) {
                val title = message.title
                val subTitle = message.subTitle
                if (message.actions.isEmpty()) {
                    if (title != null && subTitle != null) {
                        messages.add(textMessage(title, channelId, tockUsername))
                    }
                } else {
                    messages.add(
                        textMessageLinks(
                            subTitle ?: title ?: "",
                            channelId,
                            tockUsername,
                            message.actions.filterNot { it.url == null }.map { mattermostLink(it.title, it.url ?: "") },
                        ),
                    )
                }
            }
            messages
        }
}
