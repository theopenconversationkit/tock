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

package ai.tock.genai.orchestratorclient.responses

import com.fasterxml.jackson.annotation.JsonProperty

enum class JudgeStatus {
    OK,
    PARSE_ERROR,
}

/**
 * Result of a judgement: [output] is set when [status] is [JudgeStatus.OK];
 * [rawOutput] always holds the LLM text.
 */
data class JudgeResponse(
    val status: JudgeStatus,
    val output: JudgeOutput? = null,
    val rawOutput: String,
    val error: String? = null,
    val observabilityInfo: ObservabilityInfo? = null,
)

/** Mirror of the orchestrator JudgeOutput (strict JSON schema). */
data class JudgeOutput(
    val subQuestions: List<JudgeSubQuestion>,
    val condensationCheck: JudgeCondensationCheck,
    val conclusions: JudgeConclusions,
    val groundTruthFacts: List<JudgeGroundTruthFact>,
    val extraFactsInAnswer: List<JudgeExtraFact>,
    val statusCheck: JudgeStatusCheck,
    val justification: String,
    val verdict: JudgeVerdict,
    val groundTruthReviewNeeded: Boolean,
    val unsupportedExtraFacts: Boolean,
)

data class JudgeSubQuestion(
    val subQuestion: String,
    val addressedByGroundTruth: Boolean,
    val addressedByAnswer: Boolean,
)

data class JudgeCondensationCheck(
    val result: JudgeCondensationResult,
    val issues: List<JudgeCondensationIssue>,
    val explanation: String,
)

enum class JudgeCondensationResult {
    @JsonProperty("ok")
    OK,

    @JsonProperty("issue")
    ISSUE,
}

enum class JudgeCondensationIssue {
    @JsonProperty("answered_instead")
    ANSWERED_INSTEAD,

    @JsonProperty("intent_changed")
    INTENT_CHANGED,

    @JsonProperty("writing_task")
    WRITING_TASK,

    @JsonProperty("wrong_language")
    WRONG_LANGUAGE,

    @JsonProperty("poor_keywords")
    POOR_KEYWORDS,
}

data class JudgeConclusions(
    val groundTruth: String,
    val answer: String,
    val polarityIssue: Boolean,
)

data class JudgeGroundTruthFact(
    val fact: String,
    val importance: JudgeFactImportance,
    val status: JudgeFactStatus,
    val inContext: Boolean,
)

enum class JudgeFactImportance {
    @JsonProperty("essential")
    ESSENTIAL,

    @JsonProperty("secondary")
    SECONDARY,
}

enum class JudgeFactStatus {
    @JsonProperty("stated")
    STATED,

    @JsonProperty("omitted")
    OMITTED,

    @JsonProperty("contradicted")
    CONTRADICTED,
}

data class JudgeExtraFact(
    val fact: String,
    val contradictsGroundTruth: Boolean,
    val inContext: Boolean,
)

data class JudgeStatusCheck(
    val result: JudgeStatusCheckResult,
    val explanation: String,
)

enum class JudgeStatusCheckResult {
    @JsonProperty("consistent")
    CONSISTENT,

    @JsonProperty("inconsistent")
    INCONSISTENT,

    @JsonProperty("not_evaluable")
    NOT_EVALUABLE,
}

enum class JudgeVerdict {
    FAITHFUL,
    PARTIALLY_FAITHFUL,
    NOT_FAITHFUL,
    NOT_EVALUABLE,
}
