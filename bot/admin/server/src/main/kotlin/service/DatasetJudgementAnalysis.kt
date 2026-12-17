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

import ai.tock.bot.admin.dataset.DatasetQuestion
import ai.tock.bot.admin.dataset.DatasetQuestionJudgement
import ai.tock.bot.admin.dataset.DatasetQuestionJudgementState
import ai.tock.bot.admin.dataset.DatasetRunQuestionResult
import ai.tock.bot.admin.dataset.DatasetRunQuestionResultState
import ai.tock.bot.admin.dataset.JudgementProbableCause
import ai.tock.bot.admin.dataset.JudgementSkipReason
import ai.tock.bot.admin.model.dataset.DatasetRunActionState
import ai.tock.bot.admin.model.dataset.DatasetRunJudgementStatsDTO
import ai.tock.bot.engine.message.Sentence
import ai.tock.bot.engine.message.SentenceWithFootnotes
import ai.tock.genai.orchestratorclient.responses.JudgeCondensationResult
import ai.tock.genai.orchestratorclient.responses.JudgeFactImportance
import ai.tock.genai.orchestratorclient.responses.JudgeFactStatus
import ai.tock.genai.orchestratorclient.responses.JudgeOutput
import ai.tock.genai.orchestratorclient.responses.JudgeStatusCheckResult
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict

private const val RAG_TECHNICAL_ERROR_STATUS = "technical_error"
private const val RAG_NOT_FOUND_STATUS = "not_found_in_context"

/** Statuses the answering LLM decides from the subject of the question alone, before assessing the retrieved context. */
private val RAG_SCOPE_STATUSES = setOf("out_of_scope", "small_talk")

/**
 * Why a question of a run cannot be judged, decided from its run result only (without loading its dialog).
 */
internal fun DatasetRunQuestionResult.judgementSkipReason(): JudgementSkipReason? =
    when {
        state != DatasetRunQuestionResultState.COMPLETED -> JudgementSkipReason.EXECUTION_ERROR
        ragAnswerStatus == RAG_TECHNICAL_ERROR_STATUS -> JudgementSkipReason.TECHNICAL_ERROR
        isRagAnswer == false -> JudgementSkipReason.NOT_RAG
        else -> null
    }

/** The material given to the judge for one question. */
internal data class JudgedQuestionInputs(
    val userQuestion: String,
    val condensation: RagCondensation,
    val groundTruth: String,
    val answer: String,
    val status: String,
    val answeringPrompt: String,
) {
    /** Inputs of the judge prompt template; keywords is always a list. */
    fun toPromptInputs(): Map<String, Any> =
        mapOf(
            "user_question" to userQuestion,
            "condensed_question" to (condensation.condensedQuestion ?: ""),
            "keywords" to condensation.keywords,
            "ground_truth" to groundTruth,
            "answer" to answer,
            "status" to status,
            "answering_prompt" to answeringPrompt,
        )

    fun length(): Long =
        listOf(userQuestion, condensation.condensedQuestion.orEmpty(), groundTruth, answer, status, answeringPrompt)
            .sumOf { it.length.toLong() } + condensation.keywords.sumOf { it.length.toLong() + 2 }

    val groundTruthMissing: Boolean get() = groundTruth.isBlank()
}

internal sealed interface QuestionPreparation {
    data class Ready(
        val inputs: JudgedQuestionInputs,
    ) : QuestionPreparation

    data class Skipped(
        val reason: JudgementSkipReason,
    ) : QuestionPreparation

    data class Failed(
        val error: String,
    ) : QuestionPreparation
}

/**
 * Check that a question can be judged and gather what the judge needs from its run result,
 * its resolved bot answer and the dataset question.
 */
internal fun prepareQuestion(
    questionResult: DatasetRunQuestionResult,
    answer: ResolvedRunAction?,
    datasetQuestion: DatasetQuestion?,
): QuestionPreparation {
    questionResult.judgementSkipReason()?.let { return QuestionPreparation.Skipped(it) }
    if (answer == null || answer.state == DatasetRunActionState.FAILED) {
        return QuestionPreparation.Failed(answer?.error ?: "No bot answer was found for this question.")
    }
    val action = answer.action ?: return QuestionPreparation.Skipped(JudgementSkipReason.DIALOG_PURGED)
    if ((questionResult.isRagAnswer ?: action.metadata.isGenAiRagAnswer) != true) {
        return QuestionPreparation.Skipped(JudgementSkipReason.NOT_RAG)
    }

    val debug = action.ragDebug
    val answeringPrompt =
        extractAnsweringPrompt(debug)
            ?: return QuestionPreparation.Failed("The RAG debug data of the answer is not available (answering prompt missing).")
    val answerText =
        when (val message = action.message) {
            is SentenceWithFootnotes -> message.text
            is Sentence -> message.text
            else -> null
        } ?: return QuestionPreparation.Failed("The bot answer has no text.")

    return QuestionPreparation.Ready(
        JudgedQuestionInputs(
            userQuestion = answer.question ?: datasetQuestion?.question.orEmpty(),
            condensation = extractCondensation(debug),
            groundTruth = datasetQuestion?.groundTruth.orEmpty(),
            answer = answerText,
            status = extractAnswerStatus(debug) ?: questionResult.ragAnswerStatus.orEmpty(),
            answeringPrompt = answeringPrompt,
        ),
    )
}

/** The typed fields stored with a judged question. */
internal data class JudgementFlags(
    val verdict: JudgeVerdict,
    val groundTruthReviewNeeded: Boolean,
    val unsupportedExtraFacts: Boolean,
    val statusInconsistent: Boolean,
    val condensationIssue: Boolean,
    val condensationFallback: Boolean,
    val polarityIssue: Boolean,
    val probableCause: JudgementProbableCause?,
)

/**
 * Derive the typed fields of a judged question. On a condensation fallback, the judge's
 * condensation check is ignored: it compared the raw question with itself.
 * Without a ground truth, the judge's ground truth review flag is ignored: it reports the
 * missing ground truth itself, which [DatasetQuestionJudgement.groundTruthMissing] already tells.
 */
internal fun analyzeJudgement(
    output: JudgeOutput,
    condensationFallback: Boolean,
    answerStatus: String,
    groundTruthMissing: Boolean = false,
): JudgementFlags {
    val condensationIssue = !condensationFallback && output.condensationCheck.result == JudgeCondensationResult.ISSUE
    val statusInconsistent = output.statusCheck.result == JudgeStatusCheckResult.INCONSISTENT
    return JudgementFlags(
        verdict = output.verdict,
        groundTruthReviewNeeded = !groundTruthMissing && output.groundTruthReviewNeeded,
        unsupportedExtraFacts = output.unsupportedExtraFacts,
        statusInconsistent = statusInconsistent,
        condensationIssue = condensationIssue,
        condensationFallback = condensationFallback,
        polarityIssue = output.conclusions.polarityIssue,
        probableCause =
            probableCause(
                output = output,
                condensationProblem = condensationIssue || condensationFallback,
                statusInconsistent = statusInconsistent,
                answerStatus = answerStatus,
            ),
    )
}

/**
 * The step of the RAG chain that most likely explains a wrong answer. First match wins:
 * 0. an inconsistent out_of_scope or small_talk status → SCOPE: the answering LLM decides it from the subject
 *    of the question before assessing the context, so neither retrieval nor generation is involved;
 * 1. condensation issue or fallback, with an essential fact omitted or contradicted and missing from the context,
 *    or an inconsistent status → CONDENSATION;
 * 2. an essential fact omitted or contradicted and missing from the context → RETRIEVAL;
 * 3. an essential fact omitted or contradicted but present in the context → GENERATION;
 * 4. an inconsistent "not found" status while an essential fact is in the context → GENERATION;
 * 5. otherwise none.
 */
internal fun probableCause(
    output: JudgeOutput,
    condensationProblem: Boolean,
    statusInconsistent: Boolean,
    answerStatus: String,
): JudgementProbableCause? {
    val essentialFacts = output.groundTruthFacts.filter { it.importance == JudgeFactImportance.ESSENTIAL }
    val missedFacts = essentialFacts.filter { it.status != JudgeFactStatus.STATED }
    val missedOutOfContext = missedFacts.any { !it.inContext }
    return when {
        statusInconsistent && answerStatus in RAG_SCOPE_STATUSES -> JudgementProbableCause.SCOPE
        condensationProblem && (missedOutOfContext || statusInconsistent) -> JudgementProbableCause.CONDENSATION
        missedOutOfContext -> JudgementProbableCause.RETRIEVAL
        missedFacts.any { it.inContext } -> JudgementProbableCause.GENERATION
        statusInconsistent && answerStatus == RAG_NOT_FOUND_STATUS && essentialFacts.any { it.inContext } -> JudgementProbableCause.GENERATION
        else -> null
    }
}

/**
 * How many facts of the answer the retrieved documents support: the ground truth facts it states
 * and its extra facts. Independent of the ground truth when there is none (every fact is then an extra fact).
 */
internal data class AnswerGrounding(
    val answerFacts: Int,
    val groundedFacts: Int,
)

internal fun JudgeOutput.answerGrounding(): AnswerGrounding {
    val inContext =
        groundTruthFacts.filter { it.status == JudgeFactStatus.STATED }.map { it.inContext } +
            extraFactsInAnswer.map { it.inContext }
    return AnswerGrounding(answerFacts = inContext.size, groundedFacts = inContext.count { it })
}

/**
 * How many essential facts of the ground truth the retrieved documents contain, whatever the answer made of them:
 * tells whether the information expected by the dataset reached the answering LLM. Null without an essential fact
 * (no ground truth, or nothing the judge could extract from it).
 */
internal data class ContextCoverage(
    val essentialFacts: Int,
    val essentialFactsInContext: Int,
)

internal fun JudgeOutput.contextCoverage(): ContextCoverage? {
    val essentialFacts = groundTruthFacts.filter { it.importance == JudgeFactImportance.ESSENTIAL }
    if (essentialFacts.isEmpty()) return null
    return ContextCoverage(essentialFacts = essentialFacts.size, essentialFactsInContext = essentialFacts.count { it.inContext })
}

/**
 * True when the answer addresses some sub-questions of the user question but not all of them.
 * An answer addressing none is not incomplete: it does not answer, which the verdict already tells.
 */
internal fun JudgeOutput.incompleteAnswer(): Boolean = subQuestions.any { it.addressedByAnswer } && subQuestions.any { !it.addressedByAnswer }

internal fun List<DatasetQuestionJudgement>.toJudgementStats(): DatasetRunJudgementStatsDTO {
    val judged = filter { it.state == DatasetQuestionJudgementState.COMPLETED }
    return DatasetRunJudgementStatsDTO(
        totalQuestions = size,
        judgedQuestions = judged.size,
        pendingQuestions = count { it.state == DatasetQuestionJudgementState.PENDING },
        skippedQuestions = count { it.state == DatasetQuestionJudgementState.SKIPPED },
        failedQuestions = count { it.state == DatasetQuestionJudgementState.FAILED },
        verdictCounts = JudgeVerdict.entries.associateWith { verdict -> judged.count { it.verdict == verdict } },
        skipReasonCounts = JudgementSkipReason.entries.associateWith { reason -> count { it.skipReason == reason } },
        groundTruthMissing = judged.count { it.groundTruthMissing },
        groundTruthReviewNeeded = judged.count { it.groundTruthReviewNeeded },
        unsupportedExtraFacts = judged.count { it.unsupportedExtraFacts },
        statusInconsistent = judged.count { it.statusInconsistent },
        condensationIssues = judged.count { it.condensationIssue },
        condensationFallbacks = count { it.condensationFallback },
        polarityIssues = judged.count { it.polarityIssue },
        probableCauseCounts = JudgementProbableCause.entries.associateWith { cause -> judged.count { it.probableCause == cause } },
    )
}
