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

package ai.tock.bot.connector.whatsapp.cloud

import ai.tock.bot.connector.ConnectorBase
import ai.tock.bot.connector.ConnectorCallback
import ai.tock.bot.connector.ConnectorData
import ai.tock.bot.connector.ConnectorMessage
import ai.tock.bot.connector.ConnectorQueue
import ai.tock.bot.connector.whatsapp.cloud.model.template.WhatsappTemplate
import ai.tock.bot.connector.whatsapp.cloud.model.webhook.Change
import ai.tock.bot.connector.whatsapp.cloud.model.webhook.Entry
import ai.tock.bot.connector.whatsapp.cloud.model.webhook.WebHookEventReceiveMessage
import ai.tock.bot.connector.whatsapp.cloud.model.webhook.message.WhatsAppCloudMessage
import ai.tock.bot.connector.whatsapp.cloud.services.SendActionConverter
import ai.tock.bot.connector.whatsapp.cloud.services.WhatsAppCloudApiService
import ai.tock.bot.connector.whatsapp.cloud.spi.TemplateGenerationContext
import ai.tock.bot.connector.whatsapp.cloud.spi.TemplateManagementContext
import ai.tock.bot.connector.whatsapp.cloud.spi.WhatsappTemplateProvider
import ai.tock.bot.definition.DialogContext
import ai.tock.bot.definition.IntentAware
import ai.tock.bot.definition.StoryStepDef
import ai.tock.bot.engine.BotBus
import ai.tock.bot.engine.BotRepository
import ai.tock.bot.engine.ConnectorController
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.ActionNotificationType
import ai.tock.bot.engine.action.SendChoice
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.monitoring.logError
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType.bot
import ai.tock.bot.engine.user.UserPreferences
import ai.tock.shared.Executor
import ai.tock.shared.booleanProperty
import ai.tock.shared.error
import ai.tock.shared.http.HttpRequest
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.http.HttpRoutes
import ai.tock.shared.injector
import ai.tock.shared.jackson.mapper
import ai.tock.shared.listProperty
import ai.tock.shared.security.HttpRequestFilter
import ai.tock.shared.security.sha256Uuid
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.salomonbrys.kodein.instance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mu.KotlinLogging
import java.util.ServiceLoader

class WhatsAppConnectorCloudConnector internal constructor(
    val connectorId: String,
    private val phoneNumberId: String,
    private val whatsAppBusinessAccountId: String,
    private val metaApplicationId: String?,
    private val path: String,
    private val verifyToken: String?,
    private val requestFilter: HttpRequestFilter,
    client: WhatsAppCloudApiClient,
) : ConnectorBase(whatsAppCloudConnectorType) {
    companion object {
        private const val WEBHOOK_SUBSCRIBE_MODE = "subscribe"

        private val logger = KotlinLogging.logger {}
        private val syncTemplates = booleanProperty("tock_whatsapp_sync_templates", false)
        private val restrictedPhoneNumbers =
            listProperty("tock_whatsapp_cloud_restricted_phone_numbers", emptyList())
                .toSet()
                .takeIf { it.isNotEmpty() }

        // Business-Scoped User IDs (BSUIDs) allowed to interact with a restricted bot, in addition
        // to (or instead of) phone numbers, since a message may only carry a BSUID.
        private val restrictedUserIds =
            listProperty("tock_whatsapp_cloud_restricted_user_ids", emptyList())
                .toSet()
                .takeIf { it.isNotEmpty() }
        private val templateProviders: List<WhatsappTemplateProvider> by lazy {
            ServiceLoader.load(WhatsappTemplateProvider::class.java).toList()
        }
    }

    private val whatsAppCloudApiService: WhatsAppCloudApiService = WhatsAppCloudApiService(client)
    private val executor: Executor by injector.instance()
    private val messageQueue = ConnectorQueue(executor)

    override fun register(controller: ConnectorController) {
        logger.info("deploy rest whatsapp connector cloud services for root path $path ")
        controller.registerRoutes(path, routes(controller))

        if (syncTemplates && metaApplicationId != null) {
            executor.executeBlocking {
                generateAndSyncTemplates(
                    TemplateGenerationContext(
                        connectorId,
                        whatsAppBusinessAccountId,
                        metaApplicationId,
                        whatsAppCloudApiService,
                    ),
                )
            }
        }
    }

    /**
     * The webhook routes: the verification of the subscription, the messages, and the creation of templates.
     * They answer as the former Vert.x handlers did: a body without content type, 403 for a refused request,
     * 500 when the verification fails.
     */
    internal fun routes(controller: ConnectorController): HttpRoutes =
        HttpRoutes {
            get(path) { request ->
                try {
                    val modeHub = request.queryParameter("hub.mode")
                    val verifyTokenMeta = request.queryParameter("hub.verify_token")
                    val challenge = request.queryParameter("hub.challenge")
                    if (modeHub == WEBHOOK_SUBSCRIBE_MODE && verifyToken == verifyTokenMeta) {
                        logger.info { "WhatsApp Cloud API webhook verified for $connectorId" }
                        HttpResponse(200, body = checkNotNull(challenge).toByteArray())
                    } else {
                        HttpResponse(body = "Invalid verify token".toByteArray())
                    }
                } catch (e: Throwable) {
                    logger.error(e)
                    HttpResponse.status(500)
                }
            }

            post(path) { request ->
                if (!requestFilter.accept(request)) {
                    return@post HttpResponse.status(403)
                }
                val requestTimerData = BotRepository.requestTimer.start("whatsapp_cloud_webhook")
                try {
                    val requestBody = mapper.readValue<WebHookEventReceiveMessage>(request.bodyAsString)

                    handleWebHook(requestBody, controller)
                } catch (e: Throwable) {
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

            // under the path of the connector, so that each connector creates the templates of its own account
            post("$path/create_template") { request -> createTemplate(request) }
            // the former path, shared by all the connectors: the first registered connector answers it
            post("/create_template") { request ->
                logger.warn { "/create_template is deprecated, use $path/create_template" }
                createTemplate(request)
            }
        }

    private suspend fun createTemplate(request: HttpRequest): HttpResponse {
        if (!requestFilter.accept(request)) {
            return HttpResponse.status(403)
        }
        val requestTimerData = BotRepository.requestTimer.start("whatsapp_cloud_create_template")
        try {
            val body = request.bodyAsString
            logger.debug { "creating template: $body" }
            val requestBody = mapper.readValue<WhatsappTemplate>(body)

            // a blocking call to the WhatsApp API: not on the event loop of the server
            withContext(Dispatchers.IO) { whatsAppCloudApiService.createOrUpdateTemplate(requestBody) }
        } catch (e: Throwable) {
            logger.logError(e, requestTimerData)
        } finally {
            try {
                BotRepository.requestTimer.end(requestTimerData)
            } catch (e: Throwable) {
                logger.error(e)
            }
        }
        return HttpResponse.status()
    }

    private fun generateAndSyncTemplates(context: TemplateGenerationContext) {
        for (templateName in gatherDeletedTemplates(context)) {
            executor.executeBlocking {
                whatsAppCloudApiService.deleteTemplate(templateName)
            }
        }
        for (template in gatherAddedTemplates(context)) {
            executor.executeBlocking {
                whatsAppCloudApiService.createOrUpdateTemplate(template)
            }
        }
    }

    private fun gatherAddedTemplates(context: TemplateGenerationContext) =
        templateProviders.flatMap {
            try {
                it.createTemplates(context)
            } catch (e: Exception) {
                logger.error(e) { "Failed to get added templates from $it" }
                emptyList()
            }
        }

    private fun gatherDeletedTemplates(context: TemplateManagementContext) =
        templateProviders.flatMapTo(mutableSetOf()) {
            try {
                it.getRemovedTemplateNames(context)
            } catch (e: Exception) {
                logger.error(e) { "Failed to get removed templates from $it" }
                emptyList()
            }
        }

    private fun handleWebHook(
        requestBody: WebHookEventReceiveMessage,
        controller: ConnectorController,
    ) {
        requestBody.entry.forEach { entry: Entry ->
            entry.changes
                .filter {
                    it.value.metadata.phoneNumberId == phoneNumberId
                }.forEach { change: Change ->
                    change.value.messages
                        .filter { message ->
                            // Restriction can be based on the phone number and/or the BSUID: a message
                            // is accepted if it satisfies the restriction for whichever identifier(s) it
                            // carries, so BSUID-only testers can also be allow-listed.
                            val phoneNumberAllowed =
                                message.from?.let { from -> restrictedPhoneNumbers?.contains(from) } ?: true
                            val userIdAllowed =
                                message.fromUserId?.let { userId -> restrictedUserIds?.contains(userId) } ?: true
                            phoneNumberAllowed && userIdAllowed
                        }.forEach { message: WhatsAppCloudMessage ->
                            logger.debug { "received message $message" }
                            executor.executeBlocking {
                                // The Business-Scoped User ID (BSUID) is carried on the contact entry, not on
                                // the message itself, so it must be resolved before converting to an Event.
                                val contact =
                                    change.value.contacts.find {
                                        message.fromUserId != null && it.userId == message.fromUserId
                                    }
                                val userId = message.fromUserId ?: contact?.userId
                                val event = WebhookActionConverter.toEvent(message, connectorId, whatsAppCloudApiService, userId)
                                if (event != null) {
                                    whatsAppCloudApiService.sendTypingIndicator(phoneNumberId, message.id)
                                    controller.handle(
                                        event,
                                        ConnectorData(
                                            WhatsAppConnectorCloudCallback(
                                                applicationId = event.connectorId,
                                                userId = userId,
                                                username = contact?.profile?.name,
                                            ),
                                            priorUserId = message.from?.let { PlayerId(sha256Uuid(it).toString()) },
                                        ),
                                    )
                                } else {
                                    logger.warn("unable to convert $message to event")
                                }
                            }
                        }
                }
        }
    }

    override fun send(
        event: Event,
        callback: ConnectorCallback,
        delayInMs: Long,
    ) {
        if (event is Action) {
            messageQueue.add(event, delayInMs, prepare = { action ->
                SendActionConverter.toBotMessage(whatsAppCloudApiService, action)
            }, send = {
                whatsAppCloudApiService.sendMessage(phoneNumberId, it)
            })
        }
    }

    override suspend fun notify(
        controller: ConnectorController,
        recipientId: PlayerId,
        intent: IntentAware,
        step: StoryStepDef?,
        parameters: Map<String, String>,
        transientContext: DialogContext,
        notificationType: ActionNotificationType?,
        errorListener: (Throwable) -> Unit,
    ) {
        controller.handleUserEvent(
            SendChoice(
                recipientId,
                connectorId,
                PlayerId(connectorId, bot),
                intent.wrappedIntent().name,
                step,
                parameters,
            ),
            ConnectorData(
                WhatsAppConnectorCloudCallback(connectorId),
                transientContext = transientContext,
            ),
        )
    }

    override fun loadProfile(
        callback: ConnectorCallback,
        userId: PlayerId,
    ): UserPreferences? =
        (callback as? WhatsAppConnectorCloudCallback)
            ?.run { UserPreferences(username = username) }

    override fun addSuggestions(
        text: CharSequence,
        suggestions: List<CharSequence>,
    ): BotBus.() -> ConnectorMessage? = { whatsAppCloudReplyButtonMessage(text.toString(), suggestions.map { whatsAppCloudNlpQuickReply(it) }) }
}
