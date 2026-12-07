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

import ai.tock.bot.admin.dataset.Dataset
import ai.tock.bot.admin.dataset.DatasetRun
import ai.tock.bot.admin.dataset.DatasetRunQuestionResult
import ai.tock.bot.admin.dataset.DatasetRunQuestionResultState
import ai.tock.bot.admin.dialog.ActionReport
import ai.tock.bot.admin.model.dataset.DatasetRunActionState
import ai.tock.bot.engine.action.ActionMetadata
import ai.tock.bot.engine.message.SentenceWithFootnotes
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.genai.orchestratorclient.responses.JudgeConclusions
import ai.tock.genai.orchestratorclient.responses.JudgeCondensationCheck
import ai.tock.genai.orchestratorclient.responses.JudgeCondensationResult
import ai.tock.genai.orchestratorclient.responses.JudgeFactImportance
import ai.tock.genai.orchestratorclient.responses.JudgeFactStatus
import ai.tock.genai.orchestratorclient.responses.JudgeGroundTruthFact
import ai.tock.genai.orchestratorclient.responses.JudgeOutput
import ai.tock.genai.orchestratorclient.responses.JudgeStatusCheck
import ai.tock.genai.orchestratorclient.responses.JudgeStatusCheckResult
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict
import ai.tock.translator.UserInterfaceType
import org.litote.kmongo.Id
import org.litote.kmongo.newId
import java.time.Instant

internal object DatasetJudgementFixtures {
    const val ANSWERING_PROMPT = "CONTEXT: [{\"chunk\": \"1\", \"content\": \"One day for a house move.\"}]"

    fun ragDebug(
        status: String = "found_in_context",
        condensationStatus: String? = "ok",
        answeringPrompt: String? = ANSWERING_PROMPT,
    ): Map<String, Any?> =
        mapOf(
            "question_answering_prompt" to answeringPrompt,
            "answer" to mapOf("status" to status, "answer" to "One day."),
            "condensing_llm_answer" to mapOf("condensed_question" to "Leave for a house move?", "key_words" to listOf("leave", "move")),
            "condensation_status" to condensationStatus,
            "condensing_raw_output" to "{\"condensed_question\": \"Leave for a house move?\"}",
        )

    fun ragAnswer(
        text: String = "One day.",
        ragDebug: Any? = ragDebug(),
        isRag: Boolean = true,
    ): ActionReport =
        ActionReport(
            playerId = PlayerId("bot", PlayerType.bot),
            recipientId = PlayerId("user", PlayerType.user),
            date = Instant.now(),
            message = SentenceWithFootnotes(text),
            connectorType = null,
            userInterfaceType = UserInterfaceType.textChat,
            intent = null,
            applicationId = null,
            metadata = ActionMetadata(isGenAiRagAnswer = isRag),
            ragDebug = ragDebug,
        )

    fun resolved(
        action: ActionReport?,
        question: String? = "How many days for a house move?",
    ) = ResolvedRunAction(DatasetRunActionState.COMPLETED, action, newId(), question = question)

    fun questionResult(
        questionId: String,
        runId: Id<DatasetRun> = newId(),
        datasetId: Id<Dataset> = newId(),
        state: DatasetRunQuestionResultState = DatasetRunQuestionResultState.COMPLETED,
        isRag: Boolean? = true,
        ragStatus: String? = "found_in_context",
    ) = DatasetRunQuestionResult(
        namespace = "ns",
        botId = "bot",
        datasetId = datasetId,
        runId = runId,
        questionId = questionId,
        state = state,
        userIdModifier = "dataset_$questionId",
        isRagAnswer = isRag,
        ragAnswerStatus = ragStatus,
    )

    fun fact(
        importance: JudgeFactImportance = JudgeFactImportance.ESSENTIAL,
        status: JudgeFactStatus = JudgeFactStatus.STATED,
        inContext: Boolean = true,
    ) = JudgeGroundTruthFact("fact", importance, status, inContext)

    fun output(
        verdict: JudgeVerdict = JudgeVerdict.FAITHFUL,
        facts: List<JudgeGroundTruthFact> = listOf(fact()),
        condensation: JudgeCondensationResult = JudgeCondensationResult.OK,
        status: JudgeStatusCheckResult = JudgeStatusCheckResult.CONSISTENT,
        polarityIssue: Boolean = false,
        groundTruthReviewNeeded: Boolean = false,
        unsupportedExtraFacts: Boolean = false,
    ) = JudgeOutput(
        subQuestions = emptyList(),
        condensationCheck = JudgeCondensationCheck(condensation, emptyList(), "explanation"),
        conclusions = JudgeConclusions("one day", "one day", polarityIssue),
        groundTruthFacts = facts,
        extraFactsInAnswer = emptyList(),
        statusCheck = JudgeStatusCheck(status, "explanation"),
        justification = "justification",
        verdict = verdict,
        groundTruthReviewNeeded = groundTruthReviewNeeded,
        unsupportedExtraFacts = unsupportedExtraFacts,
    )
}
