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

package ai.tock.bot.admin.dataset

import ai.tock.genai.orchestratorclient.responses.JudgeOutput
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict
import org.litote.kmongo.Id
import org.litote.kmongo.newId
import java.time.Instant

enum class DatasetRunJudgementState {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

enum class DatasetQuestionJudgementState {
    PENDING,
    COMPLETED,
    SKIPPED,
    FAILED,
}

enum class JudgementSkipReason {
    /** The question failed during the run. */
    EXECUTION_ERROR,

    /** The RAG answer is a technical error. */
    TECHNICAL_ERROR,

    /** The answer does not come from the RAG (intent, story). */
    NOT_RAG,

    /** The dialog of the answer no longer exists. */
    DIALOG_PURGED,

    /** The evaluation was cancelled before the question was judged. */
    CANCELLED,
}

/** Step of the RAG chain that most likely explains a wrong answer, derived from the judge output. */
enum class JudgementProbableCause {
    /** The answering LLM classified an in-scope question as out of scope or small talk (decided before reading the context). */
    SCOPE,
    CONDENSATION,
    RETRIEVAL,
    GENERATION,
}

/**
 * An LLM judge evaluation of a completed dataset run. Statistics are computed from its
 * [DatasetQuestionJudgement]s when read.
 */
data class DatasetRunJudgement(
    val _id: Id<DatasetRunJudgement> = newId(),
    val namespace: String,
    val botId: String,
    val datasetId: Id<Dataset>,
    val runId: Id<DatasetRun>,
    val state: DatasetRunJudgementState,
    val promptVersion: Int,
    /** The judge prompt template, frozen when the evaluation is created. */
    val promptSnapshot: String,
    val llmModel: String,
    val startedBy: String,
    val createdAt: Instant,
    val startTime: Instant? = null,
    /** Last sign of progress of a RUNNING evaluation (claim or judged question), used to detect interrupted ones. */
    val lastActivityAt: Instant? = null,
    val endTime: Instant? = null,
    val error: String? = null,
)

/**
 * The judgement of one question of a dataset run.
 * The typed fields are derived from [output] (or computed by the admin) so that statistics can be computed without reading it.
 */
data class DatasetQuestionJudgement(
    val _id: Id<DatasetQuestionJudgement> = newId(),
    val namespace: String,
    val botId: String,
    val datasetId: Id<Dataset>,
    val runId: Id<DatasetRun>,
    val judgementId: Id<DatasetRunJudgement>,
    val questionId: String,
    val state: DatasetQuestionJudgementState = DatasetQuestionJudgementState.PENDING,
    val skipReason: JudgementSkipReason? = null,
    val verdict: JudgeVerdict? = null,
    /** The dataset question had no ground truth when it was judged: the verdict can only be NOT_EVALUABLE. */
    val groundTruthMissing: Boolean = false,
    val groundTruthReviewNeeded: Boolean = false,
    val unsupportedExtraFacts: Boolean = false,
    val statusInconsistent: Boolean = false,
    /** Issue reported by the judge on the question condensation (ignored on fallback). */
    val condensationIssue: Boolean = false,
    /** The condensation output was unusable and the raw question was used (computed, never asked to the judge). */
    val condensationFallback: Boolean = false,
    val polarityIssue: Boolean = false,
    val probableCause: JudgementProbableCause? = null,
    val output: JudgeOutput? = null,
    val rawOutput: String? = null,
    /** Raw output of the condensing LLM of the judged answer, for diagnosis. */
    val condensingRawOutput: String? = null,
    val error: String? = null,
    val endedAt: Instant? = null,
)
