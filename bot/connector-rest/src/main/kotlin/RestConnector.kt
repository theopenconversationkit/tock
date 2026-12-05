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

import ai.tock.bot.connector.Connector
import ai.tock.bot.connector.ConnectorBase
import ai.tock.bot.connector.ConnectorCallback
import ai.tock.bot.connector.ConnectorData
import ai.tock.bot.connector.ConnectorFeature
import ai.tock.bot.connector.ConnectorMessage
import ai.tock.bot.connector.ConnectorType
import ai.tock.bot.connector.ConnectorType.Companion.rest
import ai.tock.bot.connector.media.MediaMessage
import ai.tock.bot.connector.rest.model.MessageRequest
import ai.tock.bot.connector.rest.model.MessageResponse
import ai.tock.bot.engine.BotBus
import ai.tock.bot.engine.BotRepository
import ai.tock.bot.engine.ConnectorController
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.SendChoice
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.message.Choice
import ai.tock.bot.engine.message.GenericMessage
import ai.tock.bot.engine.message.GenericMessage.Companion.TEXT_PARAM
import ai.tock.bot.engine.message.Sentence
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.bot.engine.user.UserPreferences
import ai.tock.shared.booleanProperty
import ai.tock.shared.error
import ai.tock.shared.http.DeferredHttpResponse
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.http.HttpRoutes
import ai.tock.shared.http.ServerSentEvents
import ai.tock.shared.jackson.mapper
import ai.tock.shared.longProperty
import ai.tock.shared.security.HttpRequestFilter
import ai.tock.shared.security.RequestFilter
import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mu.KotlinLogging
import java.time.Duration
import java.util.Locale

/** How long a server independent route waits for the bot to answer before a 504. */
private val responseTimeout: Duration = Duration.ofSeconds(longProperty("tock_rest_response_timeout_seconds", 300))

/**
 *
 */
class RestConnector private constructor(
    val applicationId: String,
    private val path: String,
    private val requestFilter: RequestFilter?,
    private val httpRequestFilter: HttpRequestFilter?,
) : ConnectorBase(rest) {
    /** The connector with a Vert.x request filter: its routes are Vert.x ones. */
    constructor(
        applicationId: String,
        path: String,
        requestFilter: RequestFilter,
    ) : this(applicationId, path, requestFilter, null)

    /** The connector with server independent routes. */
    constructor(
        applicationId: String,
        path: String,
        requestFilter: HttpRequestFilter,
    ) : this(applicationId, path, null, requestFilter)

    companion object {
        private val logger = KotlinLogging.logger {}
        private val disabled = booleanProperty("tock_rest_connector_disabled", false)
        internal val checkNlpStats = booleanProperty("tock_rest_connector_check_nlp_stats", false)
    }

    override fun hasFeature(
        feature: ConnectorFeature,
        targetConnectorType: ConnectorType,
    ): Boolean = getTargetConnector(targetConnectorType)?.hasFeature(feature, targetConnectorType) ?: false

    override fun register(controller: ConnectorController) {
        if (!disabled) {
            logger.info { "deploy rest connector to $path" }
            if (requestFilter != null) {
                RestVertxServices.register(this, controller, path, requestFilter)
            } else {
                controller.registerRoutes(path, routes(controller, checkNotNull(httpRequestFilter)))
            }
        }
    }

    /**
     * The routes of the messages. The first answers as the former Vert.x handler did: 403 for a refused request, the
     * JSON of the answer once the bot has answered, and 500 when it has no answer. The second (`/stream`) answers
     * server-sent events: the tokens of the answer, then the answer or the error.
     */
    internal fun routes(
        controller: ConnectorController,
        filter: HttpRequestFilter,
    ): HttpRoutes =
        HttpRoutes {
            post("$path/:locale") { request ->
                if (!filter.accept(request)) {
                    return@post HttpResponse.status(403)
                }
                val response = DeferredHttpResponse()
                try {
                    // blocking, as the former Vert.x route: not on the event loop of the server
                    withContext(Dispatchers.IO) {
                        handleMessage(
                            controller,
                            request.bodyAsString,
                            checkNotNull(request.pathParameter("locale")),
                            object : RestResponder {
                                override fun answer(json: String) {
                                    response.complete(HttpResponse(body = json.toByteArray()))
                                }

                                override fun fail(throwable: Throwable) {
                                    logger.error(throwable)
                                    response.complete(internalServerError())
                                }
                            },
                        )
                    }
                } catch (t: Throwable) {
                    logger.error(t)
                    response.complete(internalServerError())
                }
                response.await(responseTimeout)
            }

            post("$path/:locale/stream") { request ->
                if (!filter.accept(request)) {
                    return@post HttpResponse.status(403)
                }
                val response = DeferredHttpResponse()
                try {
                    // blocking, as the former Vert.x route: not on the event loop of the server
                    withContext(Dispatchers.IO) {
                        handleMessage(
                            controller,
                            request.bodyAsString,
                            checkNotNull(request.pathParameter("locale")),
                            StreamResponder(response),
                            streaming = true,
                        )
                    }
                } catch (t: Throwable) {
                    logger.error(t)
                    response.fail(t)
                }
                response.await(responseTimeout)
            }
        }

    /**
     * The responder of the `/stream` route: the stream starts with its first event, so that the route answers 504
     * when the bot sends nothing in time.
     */
    private class StreamResponder(
        private val response: DeferredHttpResponse,
    ) : RestResponder {
        override fun answer(json: String) {
            sendEvent("answer", json)
            endEvents()
        }

        override fun fail(throwable: Throwable) {
            logger.error(throwable)
            response.fail(throwable)
        }

        override fun sendEvent(
            event: String,
            data: String,
        ) {
            response.startStream(headers = ServerSentEvents.headers)
            response.write("event: $event\ndata: $data\n\n")
        }

        override fun endEvents() {
            response.startStream(headers = ServerSentEvents.headers)
            response.close()
        }
    }

    /** The answer of a failed Vert.x route. */
    private fun internalServerError() = HttpResponse.text("Internal Server Error", 500)

    /** Handles a message, and answers it with [responder]. */
    internal fun handleMessage(
        controller: ConnectorController,
        body: String,
        localeTag: String,
        responder: RestResponder,
        streaming: Boolean = false,
    ) {
        val message: MessageRequest = mapper.readValue(body)
        val action = transformMessage(message)
        val locale = Locale.forLanguageTag(localeTag)
        action.state.sourceConnectorType = message.connectorType
        action.state.targetConnectorType = message.targetConnectorType
        action.metadata.debugEnabled = message.debugEnabled
        action.metadata.sourceWithContent = message.sourceWithContent
        action.metadata.streamedResponse = streaming
        controller.handle(
            action,
            ConnectorData(
                RestConnectorCallback(
                    applicationId,
                    message.targetConnectorType,
                    responder,
                    if (message.test) controller.botDefinition.testBehaviour else null,
                    locale,
                    action,
                    streaming = streaming,
                ),
            ),
        )
    }

    private fun transformMessage(message: MessageRequest): Action =
        with(message.message) {
            // choice nlp support
            val nlp = (this as? Choice)?.parameters?.get(SendChoice.NLP)
            val m = takeUnless { nlp != null } ?: Sentence(nlp)
            m.toAction(
                PlayerId(message.userId, PlayerType.user),
                applicationId,
                PlayerId(message.recipientId, PlayerType.bot),
            )
        }

    override fun send(
        event: Event,
        callback: ConnectorCallback,
        delayInMs: Long,
    ) {
        callback as RestConnectorCallback
        if (event is Action) {
            callback.actions.add(event)
        } else {
            logger.trace { "unsupported event: $event" }
        }
    }

    override fun loadProfile(
        callback: ConnectorCallback,
        userId: PlayerId,
    ): UserPreferences {
        callback as RestConnectorCallback
        // register user as test user if applicable
        return UserPreferences().apply {
            locale = callback.locale
            callback.testContext?.setup(this, callback.connectorType, locale)
        }
    }

    private fun getTargetConnector(targetConnectorType: ConnectorType): Connector? = BotRepository.getController { it.connectorType == targetConnectorType }?.connector

    override fun addSuggestions(
        text: CharSequence,
        suggestions: List<CharSequence>,
    ): BotBus.() -> ConnectorMessage? =
        {
            when (targetConnectorType) {
                rest -> {
                    MessageResponse(
                        listOf(
                            Sentence(
                                null,
                                mutableListOf(
                                    GenericMessage(
                                        texts = mapOf(TEXT_PARAM to text.toString()),
                                        choices = suggestions.map { Choice.fromText(it.toString()) },
                                    ),
                                ),
                            ),
                        ),
                        applicationId,
                    )
                }

                else -> {
                    getTargetConnector(targetConnectorType)?.addSuggestions(text, suggestions)?.invoke(this)
                }
            }
        }

    override fun addSuggestions(
        message: ConnectorMessage,
        suggestions: List<CharSequence>,
    ): BotBus.() -> ConnectorMessage? =
        {
            when (targetConnectorType) {
                rest -> {
                    val response = message as? MessageResponse
                    val sentence = response?.messages?.lastOrNull() as? Sentence
                    val lastMessage = sentence?.messages?.lastOrNull()
                    if (lastMessage?.choices?.isEmpty() == true) {
                        sentence.messages[sentence.messages.size - 1] =
                            lastMessage.copy(choices = suggestions.map { Choice.fromText(it.toString()) })
                    }
                    message
                }

                else -> {
                    getTargetConnector(targetConnectorType)?.addSuggestions(message, suggestions)?.invoke(this)
                }
            }
        }

    override fun toConnectorMessage(message: MediaMessage): BotBus.() -> List<ConnectorMessage> =
        {
            when (targetConnectorType) {
                rest -> {
                    listOfNotNull(
                        message.toGenericMessage()?.let {
                            MessageResponse(
                                listOf(
                                    Sentence(
                                        null,
                                        mutableListOf(it),
                                    ),
                                ),
                                applicationId,
                            )
                        },
                    )
                }

                else -> {
                    getTargetConnector(targetConnectorType)?.toConnectorMessage(message)?.invoke(this) ?: emptyList()
                }
            }
        }
}
