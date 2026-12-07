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

package ai.tock.bot.admin.model.dataset

import ai.tock.bot.admin.dataset.DatasetQuestionJudgementState
import ai.tock.bot.admin.dataset.DatasetRunJudgementState
import ai.tock.bot.admin.dataset.JudgementProbableCause
import ai.tock.bot.admin.dataset.JudgementSkipReason
import ai.tock.genai.orchestratorclient.responses.JudgeOutput
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict
import java.time.Instant

data class DatasetRunJudgementStatsDTO(
    val totalQuestions: Int,
    val judgedQuestions: Int,
    val pendingQuestions: Int,
    val skippedQuestions: Int,
    val failedQuestions: Int,
    val verdictCounts: Map<JudgeVerdict, Int>,
    val skipReasonCounts: Map<JudgementSkipReason, Int>,
    val groundTruthMissing: Int,
    val groundTruthReviewNeeded: Int,
    val unsupportedExtraFacts: Int,
    val statusInconsistent: Int,
    val condensationIssues: Int,
    val condensationFallbacks: Int,
    val polarityIssues: Int,
    val probableCauseCounts: Map<JudgementProbableCause, Int>,
)

data class DatasetRunJudgementSummaryDTO(
    val id: String,
    val runId: String,
    val state: DatasetRunJudgementState,
    val promptVersion: Int,
    val llmModel: String,
    val startedBy: String,
    val createdAt: Instant,
    val startTime: Instant? = null,
    val endTime: Instant? = null,
    val error: String? = null,
    val stats: DatasetRunJudgementStatsDTO,
)

data class DatasetQuestionJudgementDTO(
    val questionId: String,
    val state: DatasetQuestionJudgementState,
    val skipReason: JudgementSkipReason? = null,
    val verdict: JudgeVerdict? = null,
    val groundTruthMissing: Boolean = false,
    val groundTruthReviewNeeded: Boolean,
    /** Facts of the answer listed by the judge (ground truth facts it states and extra facts); null if not judged. */
    val answerFacts: Int? = null,
    /** Facts of the answer supported by the retrieved documents; null if not judged. */
    val groundedFacts: Int? = null,
    /** Essential facts of the ground truth listed by the judge; null without ground truth or if not judged. */
    val essentialFacts: Int? = null,
    /** Essential facts of the ground truth found in the retrieved documents, whatever the answer made of them. */
    val essentialFactsInContext: Int? = null,
    /** The answer leaves a sub-question of the user question unaddressed. */
    val incompleteAnswer: Boolean = false,
    val unsupportedExtraFacts: Boolean,
    val statusInconsistent: Boolean,
    val condensationIssue: Boolean,
    val condensationFallback: Boolean,
    val polarityIssue: Boolean,
    val probableCause: JudgementProbableCause? = null,
    val output: JudgeOutput? = null,
    val rawOutput: String? = null,
    val condensingRawOutput: String? = null,
    val error: String? = null,
    val endedAt: Instant? = null,
)

data class DatasetRunJudgementDTO(
    val judgement: DatasetRunJudgementSummaryDTO,
    /** Template of the judge prompt used by this evaluation. */
    val promptSnapshot: String,
    val questions: List<DatasetQuestionJudgementDTO>,
)

/** What an evaluation of the run would cover, shown before it is started. */
data class DatasetRunJudgementEstimateDTO(
    val judgeableQuestions: Int,
    val skipReasonCounts: Map<JudgementSkipReason, Int>,
    /** Rough estimate: characters of the rendered prompts divided by 4. */
    val estimatedInputTokens: Long,
    val promptVersion: Int,
    val llmModel: String,
)
