/*
 * Copyright (C) 2017/2026 SNCF Connect & Tech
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

package ai.tock.bot.admin.service

import ai.tock.bot.admin.BotAdminService
import ai.tock.bot.admin.bot.judge.BotJudgeConfiguration
import ai.tock.bot.admin.bot.judge.BotJudgeConfigurationDAO
import ai.tock.bot.admin.bot.judge.BotJudgePromptVersion
import ai.tock.bot.admin.model.genai.BotJudgeConfigurationDTO
import ai.tock.genai.orchestratorclient.requests.LLMProviderSettingStatusRequest
import ai.tock.genai.orchestratorclient.services.LLMProviderService
import ai.tock.genai.orchestratorcore.mappers.LLMSettingMapper
import ai.tock.genai.orchestratorcore.models.Constants
import ai.tock.genai.orchestratorcore.models.llm.AwsBedrockLLMSetting
import ai.tock.genai.orchestratorcore.models.llm.AzureOpenAILLMSetting
import ai.tock.genai.orchestratorcore.models.llm.LLMSetting
import ai.tock.genai.orchestratorcore.models.llm.OllamaLLMSetting
import ai.tock.genai.orchestratorcore.models.llm.OpenAILLMSetting
import ai.tock.genai.orchestratorcore.utils.SecurityUtils
import ai.tock.shared.exception.error.ErrorMessage
import ai.tock.shared.exception.rest.BadRequestException
import ai.tock.shared.injector
import ai.tock.shared.provide
import ai.tock.shared.vertx.WebVerticle
import mu.KLogger
import mu.KotlinLogging
import org.litote.kmongo.newId
import java.time.Instant

/**
 * Service that manages the configuration of the LLM judge of the dataset runs.
 */
object JudgeConfigurationService {
    private val logger: KLogger = KotlinLogging.logger {}
    private val judgeConfigurationDAO: BotJudgeConfigurationDAO get() = injector.provide()
    private val llmProviderService: LLMProviderService get() = injector.provide()

    fun getConfiguration(
        namespace: String,
        botId: String,
    ): BotJudgeConfiguration? = judgeConfigurationDAO.findByNamespaceAndBotId(namespace, botId)

    fun getPromptVersions(
        namespace: String,
        botId: String,
    ): List<BotJudgePromptVersion> = judgeConfigurationDAO.findPromptVersions(namespace, botId)

    /**
     * Save the judge configuration. A new prompt version is created on the first save
     * and each time the template changes.
     * @throws [BadRequestException] if the dedicated LLM setting is invalid
     */
    fun saveConfiguration(
        request: BotJudgeConfigurationDTO,
        userLogin: String,
    ): BotJudgeConfiguration {
        val namespace = request.namespace
        val botId = request.botId
        BotAdminService.getBotConfigurationsByNamespaceAndBotId(namespace, botId).firstOrNull()
            ?: WebVerticle.badRequest("No bot configuration is defined yet [namespace: $namespace, botId = $botId]")

        val existing = judgeConfigurationDAO.findByNamespaceAndBotId(namespace, botId)
        val templateChanged = existing == null || existing.prompt.template != request.prompt.template
        val promptVersion = if (templateChanged) (existing?.promptVersion ?: 0) + 1 else existing!!.promptVersion

        val configuration =
            BotJudgeConfiguration(
                _id = existing?._id ?: newId(),
                namespace = namespace,
                botId = botId,
                llmSetting =
                    request.llmSetting?.let {
                        LLMSettingMapper.toEntity(
                            namespace = namespace,
                            botId = botId,
                            feature = Constants.GEN_AI_COMPLETION_DATASET_JUDGE,
                            dto = it,
                        )
                    },
                // Inputs are computed for each judged question, never stored.
                prompt = request.prompt.copy(inputs = emptyMap()),
                promptVersion = promptVersion,
            )

        configuration.llmSetting?.let { validate(configuration, it) }

        logger.info { "Saving the judge configuration [namespace: $namespace, botId: $botId, prompt version: $promptVersion] ..." }
        judgeConfigurationDAO.save(configuration)
        if (templateChanged) {
            judgeConfigurationDAO.savePromptVersion(
                BotJudgePromptVersion(
                    _id = newId(),
                    namespace = namespace,
                    botId = botId,
                    version = promptVersion,
                    template = configuration.prompt.template,
                    createdAt = Instant.now(),
                    createdBy = userLogin,
                    defaultPrompt = request.defaultPrompt,
                ),
            )
        }

        // The dedicated model was dropped: its secret is no longer used.
        if (configuration.llmSetting == null) {
            existing?.llmSetting?.apiKey?.let { SecurityUtils.deleteSecret(it) }
        }
        return configuration
    }

    /**
     * Delete the judge configuration of a bot, its prompt versions and its secret.
     */
    fun deleteConfiguration(
        namespace: String,
        botId: String,
    ) {
        judgeConfigurationDAO.findByNamespaceAndBotId(namespace, botId)?.let { configuration ->
            logger.info { "Deleting the judge configuration [namespace: $namespace, botId: $botId] ..." }
            judgeConfigurationDAO.deleteByNamespaceAndBotId(namespace, botId)
            configuration.llmSetting?.apiKey?.let { SecurityUtils.deleteSecret(it) }
        }
    }

    /**
     * The model the judge runs with: the dedicated one, or the question answering model of the RAG configuration.
     */
    fun resolveLlmSetting(configuration: BotJudgeConfiguration): LLMSetting? =
        configuration.llmSetting
            ?: RAGService.getRAGConfiguration(configuration.namespace, configuration.botId)?.questionAnsweringLlmSetting

    /** The model name shown to users: the model, or the deployment name for Azure OpenAI. */
    fun modelLabel(llmSetting: LLMSetting): String =
        when (llmSetting) {
            is OpenAILLMSetting<*> -> llmSetting.model
            is AzureOpenAILLMSetting<*> -> llmSetting.model ?: llmSetting.deploymentName
            is OllamaLLMSetting<*> -> llmSetting.model
            is AwsBedrockLLMSetting<*> -> llmSetting.model
            else -> llmSetting.provider.name
        }

    private fun validate(
        configuration: BotJudgeConfiguration,
        llmSetting: LLMSetting,
    ) {
        val errors =
            llmProviderService
                .checkSetting(
                    LLMProviderSettingStatusRequest(
                        llmSetting,
                        ObservabilityService
                            .getObservabilityConfiguration(configuration.namespace, configuration.botId, enabled = true)
                            ?.setting,
                    ),
                )?.errors
                ?.map { ErrorMessage(message = "LLM setting check failed", params = it) }
                ?.toSet()
                .orEmpty()
        if (errors.isNotEmpty()) {
            throw BadRequestException(errors)
        }
    }
}
