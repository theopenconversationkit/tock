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

import ai.tock.bot.admin.bot.judge.BotJudgeConfiguration
import ai.tock.bot.admin.dataset.Dataset
import ai.tock.bot.admin.dataset.DatasetQuestionJudgement
import ai.tock.bot.admin.dataset.DatasetQuestionJudgementState
import ai.tock.bot.admin.dataset.DatasetRun
import ai.tock.bot.admin.dataset.DatasetRunDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgement
import ai.tock.bot.admin.dataset.DatasetRunJudgementDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgementState
import ai.tock.bot.admin.dataset.DatasetRunState
import ai.tock.bot.admin.dataset.JudgementSkipReason
import ai.tock.bot.admin.model.dataset.DatasetQuestionJudgementDTO
import ai.tock.bot.admin.model.dataset.DatasetRunJudgementDTO
import ai.tock.bot.admin.model.dataset.DatasetRunJudgementEstimateDTO
import ai.tock.bot.admin.model.dataset.DatasetRunJudgementSummaryDTO
import ai.tock.genai.orchestratorcore.models.llm.LLMSetting
import ai.tock.shared.injector
import ai.tock.shared.provide
import mu.KotlinLogging
import org.litote.kmongo.Id
import org.litote.kmongo.toId
import java.time.Instant

/**
 * LLM judge evaluations of completed dataset runs: estimate, start, cancel and read.
 * The evaluation itself is executed by the [DatasetJudgeWorker].
 */
object DatasetJudgementService {
    private val logger = KotlinLogging.logger {}
    private val judgementDAO: DatasetRunJudgementDAO get() = injector.provide()
    private val datasetRunDAO: DatasetRunDAO get() = injector.provide()

    fun estimate(
        namespace: String,
        botId: String,
        datasetId: String,
        runId: String,
    ): DatasetRunJudgementEstimateDTO {
        val (dataset, run) = getJudgeableRun(namespace, botId, datasetId, runId)
        val (configuration, llmSetting) = getJudgeSettings(namespace, botId)

        val questionResults = datasetRunDAO.getQuestionResultsByRunId(run._id)
        val answers = DatasetService.resolveRunAnswers(run, questionResults.filter { it.judgementSkipReason() == null })
        val questionsById = dataset.questions.associateBy { it.id }
        val preparations = questionResults.map { prepareQuestion(it, answers[it.questionId], questionsById[it.questionId]) }
        val skipped = preparations.filterIsInstance<QuestionPreparation.Skipped>()
        val ready = preparations.filterIsInstance<QuestionPreparation.Ready>()

        return DatasetRunJudgementEstimateDTO(
            judgeableQuestions = preparations.size - skipped.size,
            skipReasonCounts = JudgementSkipReason.entries.associateWith { reason -> skipped.count { it.reason == reason } },
            estimatedInputTokens = ready.sumOf { configuration.prompt.template.length + it.inputs.length() } / 4,
            promptVersion = configuration.promptVersion,
            llmModel = JudgeConfigurationService.modelLabel(llmSetting),
        )
    }

    fun start(
        namespace: String,
        botId: String,
        datasetId: String,
        runId: String,
        userLogin: String,
    ): DatasetRunJudgementSummaryDTO {
        val (_, run) = getJudgeableRun(namespace, botId, datasetId, runId)
        if (judgementDAO.getActiveJudgementsByRunId(run._id).isNotEmpty()) {
            throw DatasetError.JudgementConflict(runId)
        }
        val (configuration, llmSetting) = getJudgeSettings(namespace, botId)

        val now = Instant.now()
        val judgement =
            DatasetRunJudgement(
                namespace = namespace,
                botId = botId,
                datasetId = run.datasetId,
                runId = run._id,
                state = DatasetRunJudgementState.QUEUED,
                promptVersion = configuration.promptVersion,
                promptSnapshot = configuration.prompt.template,
                llmModel = JudgeConfigurationService.modelLabel(llmSetting),
                startedBy = userLogin,
                createdAt = now,
            )
        val questionJudgements =
            datasetRunDAO.getQuestionResultsByRunId(run._id).map { questionResult ->
                val skipReason = questionResult.judgementSkipReason()
                DatasetQuestionJudgement(
                    namespace = namespace,
                    botId = botId,
                    datasetId = run.datasetId,
                    runId = run._id,
                    judgementId = judgement._id,
                    questionId = questionResult.questionId,
                    state = if (skipReason == null) DatasetQuestionJudgementState.PENDING else DatasetQuestionJudgementState.SKIPPED,
                    skipReason = skipReason,
                    endedAt = skipReason?.let { now },
                )
            }

        logger.info { "Queuing the judgement of dataset run ${run._id} (prompt v${configuration.promptVersion}, model ${JudgeConfigurationService.modelLabel(llmSetting)})." }
        judgementDAO.createJudgement(judgement, questionJudgements)
        return judgement.toSummaryDTO(questionJudgements)
    }

    fun cancel(
        namespace: String,
        botId: String,
        datasetId: String,
        runId: String,
        judgementId: String,
    ): DatasetRunJudgementSummaryDTO {
        val run = DatasetService.getRunEntity(namespace, botId, datasetId, runId)
        val judgement = getJudgementEntity(run, judgementId)
        if (judgement.state != DatasetRunJudgementState.QUEUED && judgement.state != DatasetRunJudgementState.RUNNING) {
            throw DatasetError.JudgementStateConflict(judgementId, judgement.state)
        }
        val now = Instant.now()
        val cancelled =
            judgementDAO.finishJudgement(judgement._id, DatasetRunJudgementState.CANCELLED, now)
                ?: throw DatasetError.JudgementStateConflict(judgementId, getJudgementEntity(run, judgementId).state)
        // The questions not judged yet no longer wait: a question being judged at this time is dropped
        // (only PENDING question judgements are updated).
        judgementDAO.skipPendingQuestionJudgements(cancelled._id, now, JudgementSkipReason.CANCELLED)
        return cancelled.toSummaryDTO(judgementDAO.getQuestionJudgementSummaries(listOf(cancelled._id)))
    }

    /** The most recent evaluation of the run with its question results, or null if the run was never judged. */
    fun getLatestJudgement(
        namespace: String,
        botId: String,
        datasetId: String,
        runId: String,
    ): DatasetRunJudgementDTO? {
        val run = DatasetService.getRunEntity(namespace, botId, datasetId, runId)
        val judgement = judgementDAO.getLatestJudgementByRunId(run._id) ?: return null
        val questionJudgements = judgementDAO.getQuestionJudgements(judgement._id)
        return DatasetRunJudgementDTO(
            judgement = judgement.toSummaryDTO(questionJudgements),
            promptSnapshot = judgement.promptSnapshot,
            questions = questionJudgements.map { it.toDTO() },
        )
    }

    internal fun getLatestJudgementSummary(runId: Id<DatasetRun>): DatasetRunJudgementSummaryDTO? = getLatestJudgementSummaries(listOf(runId))[runId]

    /** The summary of the most recent evaluation of each run, read with two queries whatever the number of runs. */
    internal fun getLatestJudgementSummaries(runIds: Collection<Id<DatasetRun>>): Map<Id<DatasetRun>, DatasetRunJudgementSummaryDTO> {
        val judgements = judgementDAO.getLatestJudgementsByRunIds(runIds)
        val questionsByJudgementId = judgementDAO.getQuestionJudgementSummaries(judgements.map { it._id }).groupBy { it.judgementId }
        return judgements.associate { it.runId to it.toSummaryDTO(questionsByJudgementId[it._id].orEmpty()) }
    }

    private fun getJudgeableRun(
        namespace: String,
        botId: String,
        datasetId: String,
        runId: String,
    ): Pair<Dataset, DatasetRun> {
        val dataset = DatasetService.getDatasetEntity(namespace, botId, datasetId)
        val run = DatasetService.getRunEntity(namespace, botId, dataset._id.toString(), runId)
        when (run.state) {
            DatasetRunState.COMPLETED -> return dataset to run
            DatasetRunState.QUEUED, DatasetRunState.RUNNING -> throw DatasetError.RunNotFinished(runId, run.state)
            DatasetRunState.CANCELLED -> throw DatasetError.InvalidRequest("Run $runId was cancelled: only a completed run can be judged")
        }
    }

    private fun getJudgeSettings(
        namespace: String,
        botId: String,
    ): Pair<BotJudgeConfiguration, LLMSetting> {
        val configuration =
            JudgeConfigurationService.getConfiguration(namespace, botId)
                ?: throw DatasetError.JudgeNotConfigured()
        val llmSetting =
            JudgeConfigurationService.resolveLlmSetting(configuration)
                ?: throw DatasetError.InvalidRequest(
                    "No model available for the judge: configure a dedicated model or the RAG question answering model",
                )
        return configuration to llmSetting
    }

    private fun getJudgementEntity(
        run: DatasetRun,
        judgementId: String,
    ): DatasetRunJudgement {
        val judgement =
            judgementDAO.getJudgementById(judgementId.toId())
                ?: throw DatasetError.JudgementNotFound(judgementId)
        if (judgement.runId != run._id) {
            throw DatasetError.JudgementNotFound(judgementId)
        }
        return judgement
    }

    private fun DatasetRunJudgement.toSummaryDTO(questionJudgements: List<DatasetQuestionJudgement>): DatasetRunJudgementSummaryDTO =
        DatasetRunJudgementSummaryDTO(
            id = _id.toString(),
            runId = runId.toString(),
            state = state,
            promptVersion = promptVersion,
            llmModel = llmModel,
            startedBy = startedBy,
            createdAt = createdAt,
            startTime = startTime,
            endTime = endTime,
            error = error,
            stats = questionJudgements.toJudgementStats(),
        )

    private fun DatasetQuestionJudgement.toDTO(): DatasetQuestionJudgementDTO {
        val grounding = output?.answerGrounding()
        val coverage = output?.contextCoverage()
        return DatasetQuestionJudgementDTO(
            questionId = questionId,
            state = state,
            skipReason = skipReason,
            verdict = verdict,
            groundTruthMissing = groundTruthMissing,
            groundTruthReviewNeeded = groundTruthReviewNeeded,
            answerFacts = grounding?.answerFacts,
            groundedFacts = grounding?.groundedFacts,
            essentialFacts = coverage?.essentialFacts,
            essentialFactsInContext = coverage?.essentialFactsInContext,
            incompleteAnswer = output?.incompleteAnswer() ?: false,
            unsupportedExtraFacts = unsupportedExtraFacts,
            statusInconsistent = statusInconsistent,
            condensationIssue = condensationIssue,
            condensationFallback = condensationFallback,
            polarityIssue = polarityIssue,
            probableCause = probableCause,
            output = output,
            rawOutput = rawOutput,
            condensingRawOutput = condensingRawOutput,
            error = error,
            endedAt = endedAt,
        )
    }
}
