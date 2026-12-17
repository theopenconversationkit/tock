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

import ai.tock.bot.admin.dataset.DatasetDAO
import ai.tock.bot.admin.dataset.DatasetQuestion
import ai.tock.bot.admin.dataset.DatasetQuestionJudgement
import ai.tock.bot.admin.dataset.DatasetQuestionJudgementState
import ai.tock.bot.admin.dataset.DatasetRun
import ai.tock.bot.admin.dataset.DatasetRunDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgement
import ai.tock.bot.admin.dataset.DatasetRunJudgementDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgementState
import ai.tock.bot.admin.dataset.DatasetRunQuestionResult
import ai.tock.genai.orchestratorclient.requests.JudgeRequest
import ai.tock.genai.orchestratorclient.requests.PromptTemplate
import ai.tock.genai.orchestratorclient.responses.JudgeStatus
import ai.tock.genai.orchestratorclient.retrofit.GenAIOrchestratorBusinessError
import ai.tock.genai.orchestratorclient.services.JudgeService
import ai.tock.genai.orchestratorcore.models.llm.LLMSetting
import ai.tock.genai.orchestratorcore.models.observability.ObservabilitySetting
import ai.tock.shared.Executor
import ai.tock.shared.injector
import ai.tock.shared.longProperty
import ai.tock.shared.provide
import mu.KotlinLogging
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

private const val DATASET_JUDGE_WORKER_POLL_INTERVAL_PROPERTY = "tock_dataset_judge_worker_poll_interval_ms"
private const val DEFAULT_DATASET_JUDGE_WORKER_POLL_INTERVAL_MS = 2000L
private val MIN_JUDGE_TIMER_DELAY: Duration = Duration.ofMillis(1)
private const val DATASET_JUDGE_INACTIVITY_TIMEOUT_PROPERTY = "tock_dataset_judge_inactivity_timeout_minutes"

/**
 * A RUNNING evaluation without any judged question for this long is considered interrupted (e.g. by an admin restart).
 * Kept well above the longest judge call, retries on provider rate limits included.
 */
private const val DEFAULT_DATASET_JUDGE_INACTIVITY_TIMEOUT_MINUTES = 15L

/** Interrupted evaluations are looked for at most this often, not on every poll. */
private val INACTIVE_JUDGEMENT_CHECK_INTERVAL: Duration = Duration.ofMinutes(1)
internal const val INTERRUPTED_JUDGEMENT_ERROR = "The judgement was interrupted (no progress for too long, e.g. after an admin restart)."

/** The model and observability settings an evaluation runs with. */
data class DatasetJudgeSettings(
    val llmSetting: LLMSetting,
    val observabilitySetting: ObservabilitySetting?,
)

private fun defaultJudgeSettings(
    namespace: String,
    botId: String,
): DatasetJudgeSettings? =
    JudgeConfigurationService
        .getConfiguration(namespace, botId)
        ?.let { JudgeConfigurationService.resolveLlmSetting(it) }
        ?.let {
            DatasetJudgeSettings(
                llmSetting = it,
                observabilitySetting = ObservabilityService.getObservabilityConfiguration(namespace, botId, enabled = true)?.setting,
            )
        }

/**
 * Executes the queued evaluations: one judge call per question, sequentially.
 * An error on a question fails that question only; an unexpected error fails the remaining questions and the evaluation.
 */
internal class DatasetJudgementProcessor(
    private val judgementDAO: DatasetRunJudgementDAO = injector.provide(),
    private val datasetDAO: DatasetDAO = injector.provide(),
    private val datasetRunDAO: DatasetRunDAO = injector.provide(),
    private val judgeService: JudgeService = injector.provide(),
    private val runAnswers: (DatasetRun, List<DatasetRunQuestionResult>) -> Map<String, ResolvedRunAction> = DatasetService::resolveRunAnswers,
    private val judgeSettings: (String, String) -> DatasetJudgeSettings? = ::defaultJudgeSettings,
    private val clock: Clock = Clock.systemUTC(),
    private val inactivityTimeout: Duration =
        Duration.ofMinutes(longProperty(DATASET_JUDGE_INACTIVITY_TIMEOUT_PROPERTY, DEFAULT_DATASET_JUDGE_INACTIVITY_TIMEOUT_MINUTES)),
) {
    private val logger = KotlinLogging.logger {}

    /**
     * Fails the RUNNING evaluations without progress for [inactivityTimeout] and their pending questions.
     * Safe with several admin instances: an evaluation still processed by a slow instance is failed, and the
     * later writes of that instance are ignored (they require a RUNNING evaluation or a PENDING question).
     * @return the number of failed evaluations
     */
    fun failInactiveJudgements(): Int {
        val now = now()
        val failed = judgementDAO.failInactiveJudgements(now.minus(inactivityTimeout), now, INTERRUPTED_JUDGEMENT_ERROR)
        failed.forEach { judgement ->
            logger.warn { "Judgement ${judgement._id} of dataset run ${judgement.runId} made no progress since ${judgement.lastActivityAt ?: judgement.startTime}; marked as failed." }
            judgementDAO.failPendingQuestionJudgements(judgement._id, now, INTERRUPTED_JUDGEMENT_ERROR)
        }
        return failed.size
    }

    fun processNextQueuedJudgement(): Boolean {
        val judgement = judgementDAO.claimNextQueuedJudgement() ?: return false
        logger.info { "Starting the judgement ${judgement._id} of dataset run ${judgement.runId}." }
        try {
            processJudgement(judgement)
        } catch (e: Exception) {
            logger.error(e) { "Judgement ${judgement._id} failed; marking unfinished questions as failed." }
            val error = e.message ?: "Judgement execution failed"
            judgementDAO.failPendingQuestionJudgements(judgement._id, now(), error)
            judgementDAO.finishJudgement(judgement._id, DatasetRunJudgementState.FAILED, now(), error)
        }
        return true
    }

    internal fun processJudgement(judgement: DatasetRunJudgement) {
        val run = datasetRunDAO.getRunById(judgement.runId) ?: error("Dataset run ${judgement.runId} no longer exists")
        val settings =
            judgeSettings(judgement.namespace, judgement.botId)
                ?: error("The judge configuration or its model is no longer available")
        val questionsById =
            datasetDAO
                .getDatasetById(run.datasetId)
                ?.questions
                ?.associateBy { it.id }
                .orEmpty()
        val resultsById = datasetRunDAO.getQuestionResultsByRunId(run._id).associateBy { it.questionId }
        val pending = judgementDAO.getQuestionJudgements(judgement._id).filter { it.state == DatasetQuestionJudgementState.PENDING }
        val answers = runAnswers(run, pending.mapNotNull { resultsById[it.questionId] })

        pending.forEach { questionJudgement ->
            if (judgementDAO.getJudgementById(judgement._id)?.state != DatasetRunJudgementState.RUNNING) {
                logger.info { "Judgement ${judgement._id} is no longer running; stopping." }
                return
            }
            judgementDAO.updatePendingQuestionJudgement(
                judgeQuestion(
                    judgement = judgement,
                    questionJudgement = questionJudgement,
                    questionResult = resultsById[questionJudgement.questionId],
                    answer = answers[questionJudgement.questionId],
                    datasetQuestion = questionsById[questionJudgement.questionId],
                    settings = settings,
                ),
            )
            judgementDAO.recordJudgementActivity(judgement._id, now())
        }

        if (judgementDAO.finishJudgement(judgement._id, DatasetRunJudgementState.COMPLETED, now()) != null) {
            logger.info { "Completed the judgement ${judgement._id}." }
        }
    }

    private fun judgeQuestion(
        judgement: DatasetRunJudgement,
        questionJudgement: DatasetQuestionJudgement,
        questionResult: DatasetRunQuestionResult?,
        answer: ResolvedRunAction?,
        datasetQuestion: DatasetQuestion?,
        settings: DatasetJudgeSettings,
    ): DatasetQuestionJudgement {
        fun failed(
            error: String,
            base: DatasetQuestionJudgement = questionJudgement,
        ) = base.copy(state = DatasetQuestionJudgementState.FAILED, error = error, endedAt = now())

        questionResult ?: return failed("No run result was found for this question.")
        val inputs =
            when (val preparation = prepareQuestion(questionResult, answer, datasetQuestion)) {
                is QuestionPreparation.Skipped -> {
                    return questionJudgement.copy(
                        state = DatasetQuestionJudgementState.SKIPPED,
                        skipReason = preparation.reason,
                        endedAt = now(),
                    )
                }

                is QuestionPreparation.Failed -> {
                    return failed(preparation.error)
                }

                is QuestionPreparation.Ready -> {
                    preparation.inputs
                }
            }

        val withCondensation =
            questionJudgement.copy(
                condensationFallback = inputs.condensation.isFallback,
                condensingRawOutput = inputs.condensation.rawOutput,
            )
        val response =
            try {
                judgeService.judge(
                    JudgeRequest(
                        llmSetting = settings.llmSetting,
                        prompt = PromptTemplate(template = judgement.promptSnapshot, inputs = inputs.toPromptInputs()),
                        observabilitySetting = settings.observabilitySetting,
                    ),
                ) ?: return failed("The judge returned an empty response.", withCondensation)
            } catch (e: Exception) {
                logger.warn(e) { "Judgement ${judgement._id}, question ${questionJudgement.questionId} failed." }
                return failed(e.toJudgeErrorMessage(), withCondensation)
            }

        val output = response.output
        if (response.status != JudgeStatus.OK || output == null) {
            return failed(
                "Unreadable judge output: ${response.error ?: "no output"}",
                withCondensation.copy(rawOutput = response.rawOutput),
            )
        }

        val flags = analyzeJudgement(output, inputs.condensation.isFallback, inputs.status, inputs.groundTruthMissing)
        return withCondensation.copy(
            state = DatasetQuestionJudgementState.COMPLETED,
            verdict = flags.verdict,
            groundTruthMissing = inputs.groundTruthMissing,
            groundTruthReviewNeeded = flags.groundTruthReviewNeeded,
            unsupportedExtraFacts = flags.unsupportedExtraFacts,
            statusInconsistent = flags.statusInconsistent,
            condensationIssue = flags.condensationIssue,
            polarityIssue = flags.polarityIssue,
            probableCause = flags.probableCause,
            output = output,
            rawOutput = response.rawOutput,
            endedAt = now(),
        )
    }

    /** The provider message when there is one (e.g. a request refused by an LLM gateway). */
    private fun Exception.toJudgeErrorMessage(): String =
        when (this) {
            is GenAIOrchestratorBusinessError -> {
                listOfNotNull(error.message, error.detail, error.info.cause)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(" - ")
            }

            else -> {
                message ?: this::class.simpleName ?: "Judge call failed"
            }
        }

    private fun now(): Instant = Instant.now(clock)
}

object DatasetJudgeWorker {
    private val logger = KotlinLogging.logger {}
    private val started = AtomicBoolean(false)
    private val processing = AtomicBoolean(false)
    private val pollInterval =
        Duration.ofMillis(
            longProperty(
                DATASET_JUDGE_WORKER_POLL_INTERVAL_PROPERTY,
                DEFAULT_DATASET_JUDGE_WORKER_POLL_INTERVAL_MS,
            ),
        )

    private val executor: Executor by lazy { injector.provide() }

    @Volatile
    private var lastInactiveJudgementCheck: Instant = Instant.EPOCH

    fun start() {
        if (!started.compareAndSet(false, true)) {
            return
        }

        executor.setPeriodic(MIN_JUDGE_TIMER_DELAY, pollInterval) {
            triggerProcessing()
        }
    }

    private fun triggerProcessing() {
        if (!processing.compareAndSet(false, true)) {
            return
        }

        executor.executeBlocking {
            try {
                val processor = DatasetJudgementProcessor()
                val now = Instant.now()
                if (Duration.between(lastInactiveJudgementCheck, now) >= INACTIVE_JUDGEMENT_CHECK_INTERVAL) {
                    lastInactiveJudgementCheck = now
                    processor.failInactiveJudgements()
                }
                while (processor.processNextQueuedJudgement()) {
                    // Drain the queue while we own the worker slot.
                }
            } catch (e: Exception) {
                logger.error(e) { "Dataset judge worker execution failed." }
            } finally {
                processing.set(false)
            }
        }
    }
}
