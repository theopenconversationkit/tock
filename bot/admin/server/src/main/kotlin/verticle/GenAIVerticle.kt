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

package ai.tock.bot.admin.verticle

import ai.tock.bot.admin.indicators.metric.MetricFilter
import ai.tock.bot.admin.model.genai.BotBusinessRulesConfigurationDTO
import ai.tock.bot.admin.model.genai.BotDocumentCompressorConfigurationDTO
import ai.tock.bot.admin.model.genai.BotJudgeConfigurationDTO
import ai.tock.bot.admin.model.genai.BotJudgePromptVersionDTO
import ai.tock.bot.admin.model.genai.BotObservabilityConfigurationDTO
import ai.tock.bot.admin.model.genai.BotRAGConfigurationDTO
import ai.tock.bot.admin.model.genai.BotSentenceGenerationConfigurationDTO
import ai.tock.bot.admin.model.genai.BotSentenceGenerationInfoDTO
import ai.tock.bot.admin.model.genai.BotVectorStoreConfigurationDTO
import ai.tock.bot.admin.model.genai.PlaygroundRequest
import ai.tock.bot.admin.model.genai.SentenceGenerationRequest
import ai.tock.bot.admin.model.genai.VectorStoreDeleteChunkRequestDTO
import ai.tock.bot.admin.model.genai.VectorStoreEmbeddingModelRequestDTO
import ai.tock.bot.admin.model.genai.VectorStoreIndexRequestDTO
import ai.tock.bot.admin.model.genai.VectorStoreInspectionCondenseRequestDTO
import ai.tock.bot.admin.model.genai.VectorStoreInspectionDocumentsRequestDTO
import ai.tock.bot.admin.model.genai.VectorStoreInspectionSearchRequestDTO
import ai.tock.bot.admin.service.BusinessRulesService
import ai.tock.bot.admin.service.CompletionService
import ai.tock.bot.admin.service.DocumentCompressorService
import ai.tock.bot.admin.service.JudgeConfigurationService
import ai.tock.bot.admin.service.KnowledgeBaseService
import ai.tock.bot.admin.service.ObservabilityService
import ai.tock.bot.admin.service.RAGService
import ai.tock.bot.admin.service.SentenceGenerationService
import ai.tock.bot.admin.service.VectorStoreInspectionAdminService
import ai.tock.bot.admin.service.VectorStoreManagementAdminService
import ai.tock.bot.admin.service.VectorStoreService
import ai.tock.genai.orchestratorclient.responses.CompletionResponse
import ai.tock.genai.orchestratorclient.responses.TokenEvent
import ai.tock.genai.orchestratorclient.services.CompletionStreamListener
import ai.tock.shared.jackson.mapper
import ai.tock.shared.security.TockUserRole.admin
import ai.tock.shared.security.TockUserRole.botUser
import ai.tock.shared.security.TockUserRole.nlpUser
import ai.tock.shared.vertx.WebVerticle
import io.vertx.core.http.HttpMethod.POST
import io.vertx.ext.web.RoutingContext

/**
 * [GenAIVerticle] contains all the routes and actions associated with the AI tasks
 */
class GenAIVerticle : AbstractNamespaceRetriever() {
    companion object {
        // Configuration
        private const val PATH_CONFIG_RAG = "/gen-ai/bots/:botId/configuration/rag"
        private const val PATH_CONFIG_RAG_INDEX_STATUS = "$PATH_CONFIG_RAG/index-status"
        private const val PATH_CONFIG_SENTENCE_GENERATION = "/gen-ai/bots/:botId/configuration/sentence-generation"
        private const val PATH_CONFIG_SENTENCE_GENERATION_INFO = "$PATH_CONFIG_SENTENCE_GENERATION/info"
        private const val PATH_CONFIG_JUDGE = "/gen-ai/bots/:botId/configuration/judge"
        private const val PATH_CONFIG_JUDGE_PROMPT_VERSIONS = "$PATH_CONFIG_JUDGE/prompt-versions"
        private const val PATH_CONFIG_VECTOR_STORE = "/gen-ai/bots/:botId/configuration/vector-store"
        private const val PATH_CONFIG_VECTOR_OBSERVABILITY = "/gen-ai/bots/:botId/configuration/observability"
        private const val PATH_CONFIG_DOCUMENT_COMPRESSOR = "/gen-ai/bots/:botId/configuration/document-compressor"
        private const val PATH_CONFIG_BUSINESS_RULES = "/gen-ai/bots/:botId/configuration/business-rules"

        // Vector store inspection
        private const val PATH_VECTOR_STORE_INSPECTION = "/gen-ai/bots/:botId/vector-store"
        private const val PATH_VECTOR_STORE_CAPABILITIES = "$PATH_VECTOR_STORE_INSPECTION/capabilities"
        private const val PATH_VECTOR_STORE_RETRIEVAL_SETTINGS = "$PATH_VECTOR_STORE_INSPECTION/retrieval-settings"
        private const val PATH_VECTOR_STORE_INDEXES = "$PATH_VECTOR_STORE_INSPECTION/indexes"
        private const val PATH_VECTOR_STORE_DOCUMENTS = "$PATH_VECTOR_STORE_INSPECTION/documents"
        private const val PATH_VECTOR_STORE_CONDENSE = "$PATH_VECTOR_STORE_INSPECTION/condense"
        private const val PATH_VECTOR_STORE_SEARCH = "$PATH_VECTOR_STORE_INSPECTION/search"

        // Completion
        private const val PATH_COMPLETION_SENTENCE_GENERATION = "/gen-ai/bots/:botId/completion/sentence-generation"
        private const val PATH_COMPLETION_PLAYGROUND = "/gen-ai/bots/:botId/completion/playground"
        private const val PATH_COMPLETION_PLAYGROUND_STREAM = "$PATH_COMPLETION_PLAYGROUND/stream"
    }

    fun configure(webVerticle: WebVerticle) {
        with(webVerticle) {
            // --------------------------------------- Config - RAG ----------------------------------------
            blockingJsonPost(
                PATH_CONFIG_RAG,
                admin,
            ) { context: RoutingContext, request: BotRAGConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Saving 'RAG' configuration..." }
                    BotRAGConfigurationDTO(
                        RAGService.saveRag(request.copy(namespace = app.namespace, botId = app.name), context.userLogin),
                    )
                }
            }

            blockingJsonGet(
                PATH_CONFIG_RAG,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'RAG' configuration..." }
                    RAGService.getRAGConfiguration(app.namespace, app.name)?.let { BotRAGConfigurationDTO(it) }
                }
            }

            blockingDelete(
                PATH_CONFIG_RAG,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Deleting 'RAG' configuration..." }
                    RAGService.deleteConfig(app.namespace, app.name)
                }
            }

            // Embedding coherence of a candidate RAG config against the collection its indexSessionId resolves to.
            blockingJsonPost(
                PATH_CONFIG_RAG_INDEX_STATUS,
                admin,
            ) { context: RoutingContext, request: BotRAGConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Checking 'RAG' index embedding coherence..." }
                    // Use the DTO's emSetting directly; resolving the entity would create/update a secret, which a
                    // read-only status check must never do.
                    val candidate = request.copy(namespace = app.namespace, botId = app.name)
                    KnowledgeBaseService.default.indexStatusFor(app.namespace, app.name, candidate.indexSessionId, candidate.emSetting)
                }
            }

            // ----------------------------------- Config - Business Rules --------------------------------
            blockingJsonPost(
                PATH_CONFIG_BUSINESS_RULES,
                admin,
            ) { context: RoutingContext, request: BotBusinessRulesConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Saving 'Business Rules' configuration..." }
                    BotBusinessRulesConfigurationDTO(
                        BusinessRulesService.saveBusinessRules(app.namespace, app.name, request, context.userLogin),
                    )
                }
            }

            blockingJsonGet(
                PATH_CONFIG_BUSINESS_RULES,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Business Rules' configuration..." }
                    BusinessRulesService
                        .getBusinessRulesConfiguration(app.namespace, app.name)
                        ?.let { BotBusinessRulesConfigurationDTO(it) }
                }
            }

            // ---------------------------------- Config - Sentence Generation -----------------------------
            blockingJsonPost(
                PATH_CONFIG_SENTENCE_GENERATION,
                admin,
            ) { context: RoutingContext, request: BotSentenceGenerationConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) {
                    logger.info { "Saving 'Sentence Generation' configuration..." }
                    BotSentenceGenerationConfigurationDTO(
                        SentenceGenerationService.saveSentenceGeneration(request),
                    )
                }
            }

            blockingJsonGet(
                PATH_CONFIG_SENTENCE_GENERATION,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Sentence Generation' configuration..." }
                    SentenceGenerationService
                        .getSentenceGenerationConfiguration(app.namespace, app.name)
                        ?.let { BotSentenceGenerationConfigurationDTO(it) }
                }
            }

            blockingJsonGet(
                PATH_CONFIG_SENTENCE_GENERATION_INFO,
                nlpUser,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Sentence Generation' configuration info..." }
                    SentenceGenerationService
                        .getSentenceGenerationConfiguration(app.namespace, app.name)
                        ?.let { BotSentenceGenerationInfoDTO(it) } ?: BotSentenceGenerationInfoDTO()
                }
            }

            blockingDelete(
                PATH_CONFIG_SENTENCE_GENERATION,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Deleting 'Sentence Generation' configuration..." }
                    SentenceGenerationService.deleteConfig(app.namespace, app.name)
                }
            }

            // ---------------------------------- Config - Dataset Judge -----------------------------------
            blockingJsonPost(
                PATH_CONFIG_JUDGE,
                admin,
            ) { context: RoutingContext, request: BotJudgeConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Saving 'Dataset Judge' configuration..." }
                    BotJudgeConfigurationDTO(
                        JudgeConfigurationService.saveConfiguration(
                            request.copy(namespace = app.namespace, botId = app.name),
                            context.userLogin,
                        ),
                    )
                }
            }

            blockingJsonGet(
                PATH_CONFIG_JUDGE,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Dataset Judge' configuration..." }
                    JudgeConfigurationService
                        .getConfiguration(app.namespace, app.name)
                        ?.let { BotJudgeConfigurationDTO(it) }
                }
            }

            blockingJsonGet(
                PATH_CONFIG_JUDGE_PROMPT_VERSIONS,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Dataset Judge' prompt versions..." }
                    JudgeConfigurationService
                        .getPromptVersions(app.namespace, app.name)
                        .map { BotJudgePromptVersionDTO(it) }
                }
            }

            // ----------------------------------- Config - Vector Store -----------------------------------
            blockingJsonPost(
                PATH_CONFIG_VECTOR_STORE,
                admin,
            ) { context: RoutingContext, request: BotVectorStoreConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Saving 'Vector Store' configuration..." }
                    BotVectorStoreConfigurationDTO(
                        VectorStoreService.saveVectorStore(request.copy(namespace = app.namespace, botId = app.name), context.userLogin),
                    )
                }
            }

            blockingJsonGet(
                PATH_CONFIG_VECTOR_STORE,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Vector Store' configuration..." }
                    VectorStoreService
                        .getVectorStoreConfiguration(app.namespace, app.name)
                        ?.let { BotVectorStoreConfigurationDTO(it) }
                }
            }

            blockingDelete(
                PATH_CONFIG_VECTOR_STORE,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Deleting 'Vector Store' configuration..." }
                    VectorStoreService.deleteConfig(app.namespace, app.name)
                }
            }

            // ----------------------------------- Config - Observability ------------------------------------
            blockingJsonPost(
                PATH_CONFIG_VECTOR_OBSERVABILITY,
                admin,
            ) { context: RoutingContext, request: BotObservabilityConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Saving 'Observability' configuration..." }
                    BotObservabilityConfigurationDTO(
                        ObservabilityService.saveObservability(request.copy(namespace = app.namespace, botId = app.name), context.userLogin),
                    )
                }
            }

            blockingJsonGet(
                PATH_CONFIG_VECTOR_OBSERVABILITY,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Observability' configuration..." }
                    ObservabilityService
                        .getObservabilityConfiguration(app.namespace, app.name)
                        ?.let { BotObservabilityConfigurationDTO(it) }
                }
            }

            blockingDelete(
                PATH_CONFIG_VECTOR_OBSERVABILITY,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Deleting 'Observability' configuration..." }
                    ObservabilityService.deleteConfig(app.namespace, app.name)
                }
            }

            // ---------------------------------- Config - Document Compressor -------------------------------
            blockingJsonPost(
                PATH_CONFIG_DOCUMENT_COMPRESSOR,
                admin,
            ) { context: RoutingContext, request: BotDocumentCompressorConfigurationDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Saving 'Document Compressor' configuration..." }
                    BotDocumentCompressorConfigurationDTO(
                        DocumentCompressorService.saveDocumentCompressor(request.copy(namespace = app.namespace, botId = app.name), context.userLogin),
                    )
                }
            }

            blockingJsonGet(
                PATH_CONFIG_DOCUMENT_COMPRESSOR,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Retrieving 'Document Compressor' configuration..." }
                    DocumentCompressorService
                        .getDocumentCompressorConfiguration(app.namespace, app.name)
                        ?.let { BotDocumentCompressorConfigurationDTO(it) }
                }
            }

            blockingDelete(
                PATH_CONFIG_DOCUMENT_COMPRESSOR,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "Deleting 'Document Compressor' configuration..." }
                    DocumentCompressorService.deleteConfig(app.namespace, app.name)
                }
            }

            blockingJsonPost("$PATH_VECTOR_STORE_INSPECTION/index-metadata", admin) { context: RoutingContext, request: VectorStoreIndexRequestDTO ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreManagementAdminService.default.metadata(app.namespace, app.name, request.indexName)
                }
            }
            blockingJsonPost("$PATH_VECTOR_STORE_INSPECTION/embedding-model", admin) { context: RoutingContext, request: VectorStoreEmbeddingModelRequestDTO ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreManagementAdminService.default.setEmbeddingModel(app.namespace, app.name, request)
                }
            }
            blockingJsonPost("$PATH_VECTOR_STORE_INSPECTION/delete-chunk", admin) { context: RoutingContext, request: VectorStoreDeleteChunkRequestDTO ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreManagementAdminService.default.deleteChunk(app.namespace, app.name, request, context.userLogin ?: "unknown")
                }
            }
            blockingJsonPost("$PATH_VECTOR_STORE_INSPECTION/delete-index", admin) { context: RoutingContext, request: VectorStoreIndexRequestDTO ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreManagementAdminService.default.deleteIndex(app.namespace, app.name, request.indexName)
                }
            }

            // ---------------------------------- Vector Store Inspection ----------------------------------
            blockingJsonGet(
                PATH_VECTOR_STORE_CAPABILITIES,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreInspectionAdminService.getCapabilities(app.namespace, app.name)
                }
            }

            blockingJsonGet(
                PATH_VECTOR_STORE_RETRIEVAL_SETTINGS,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreInspectionAdminService.getRetrievalSettings(app.namespace, app.name)
                }
            }

            blockingJsonGet(
                PATH_VECTOR_STORE_INDEXES,
                admin,
            ) { context: RoutingContext ->
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreInspectionAdminService.getIndexes(app.namespace, app.name)
                }
            }

            blockingJsonPost(
                PATH_VECTOR_STORE_DOCUMENTS,
                admin,
            ) { context: RoutingContext, request: VectorStoreInspectionDocumentsRequestDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreInspectionAdminService.getDocuments(request, app.namespace, app.name)
                }
            }

            blockingJsonPost(
                PATH_VECTOR_STORE_CONDENSE,
                admin,
            ) { context: RoutingContext, request: VectorStoreInspectionCondenseRequestDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreInspectionAdminService.condense(request, app.namespace, app.name)
                }
            }

            blockingJsonPost(
                PATH_VECTOR_STORE_SEARCH,
                admin,
            ) { context: RoutingContext, request: VectorStoreInspectionSearchRequestDTO ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    VectorStoreInspectionAdminService.search(request, app.namespace, app.name)
                }
            }

            // ------------------------------- Generation - Sentence Generation --------------------------
            blockingJsonPost(
                PATH_COMPLETION_SENTENCE_GENERATION,
                botUser,
            ) { context: RoutingContext, request: SentenceGenerationRequest ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "GEN AI - Generating sentences..." }
                    CompletionService.generateSentences(request, app.namespace, app.name)
                }
            }

            // ---------------------------------- Generation - Playground --------------------------
            blockingJsonPost(
                PATH_COMPLETION_PLAYGROUND,
                admin,
            ) { context: RoutingContext, request: PlaygroundRequest ->
                return@blockingJsonPost checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "GEN AI - Playground..." }
                    CompletionService.generate(request, app.namespace, app.name)
                }
            }

            // ------------------------- Generation - Playground (streaming SSE) --------------------
            // `blocking` and not `blockingJsonPost`: the response is written and closed on the Vert.x context by the
            // SSE listener, so no JSON body must be written when the handler returns.
            blocking(POST, PATH_COMPLETION_PLAYGROUND_STREAM, admin) { context: RoutingContext ->
                val request: PlaygroundRequest = context.readJson()
                checkNamespaceAndExecute(context, ::currentContextApp) { app ->
                    logger.info { "GEN AI - Playground (stream)..." }

                    // Configure response as Server-Sent Events.
                    // setChunked(true) flushes each write() immediately (progressive streaming).
                    context
                        .response()
                        .setChunked(true)
                        .putHeader("Content-Type", "text/event-stream")
                        .putHeader("Cache-Control", "no-cache")
                        .putHeader("Connection", "keep-alive")

                    // Listener callbacks run on the EventSource background thread; writing a Vert.x
                    // response from a non event-loop thread is not flushed until the next event-loop
                    // activity, which batches all events. Marshal each write onto the context so each
                    // SSE chunk is flushed to the browser immediately, at the rhythm tokens arrive.
                    fun writeChunk(chunk: String) {
                        context.vertx().runOnContext {
                            if (!context.response().ended()) {
                                context.response().write(chunk)
                            }
                        }
                    }

                    val listener =
                        object : CompletionStreamListener {
                            override fun onToken(token: TokenEvent) {
                                writeChunk("event: token\ndata: ${mapper.writeValueAsString(token)}\n\n")
                            }

                            override fun onAnswer(response: CompletionResponse) {
                                writeChunk("event: answer\ndata: ${mapper.writeValueAsString(response)}\n\n")
                            }

                            override fun onError(error: Throwable) {
                                logger.error(error) { "GEN AI - Playground (stream) error" }
                                val detail = error.message ?: "Unknown error"
                                writeChunk("event: error\ndata: ${mapper.writeValueAsString(mapOf("message" to detail))}\n\n")
                            }

                            override fun onComplete() {
                                context.vertx().runOnContext {
                                    if (!context.response().ended()) {
                                        context.response().end()
                                    }
                                }
                            }
                        }

                    CompletionService.generateStream(request, app.namespace, app.name, listener)
                }
            }
        }
    }

    /**
     * Merge namespace and botId on requested [MetricFilter]
     * @param namespace the namespace
     * @param botId the bot id
     * @param filter a given [MetricFilter]
     */
    private fun createFilterMetric(
        namespace: String,
        botId: String,
        filter: MetricFilter?,
    ) = filter?.copy(namespace = namespace, botId = botId) ?: MetricFilter(namespace, botId)
}
