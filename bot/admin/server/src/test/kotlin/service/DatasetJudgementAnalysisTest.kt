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
import ai.tock.bot.admin.dataset.DatasetRunQuestionResultState
import ai.tock.bot.admin.dataset.JudgementProbableCause
import ai.tock.bot.admin.dataset.JudgementSkipReason
import ai.tock.bot.admin.model.dataset.DatasetRunActionState
import ai.tock.bot.admin.service.DatasetJudgementFixtures.ANSWERING_PROMPT
import ai.tock.bot.admin.service.DatasetJudgementFixtures.fact
import ai.tock.bot.admin.service.DatasetJudgementFixtures.output
import ai.tock.bot.admin.service.DatasetJudgementFixtures.questionResult
import ai.tock.bot.admin.service.DatasetJudgementFixtures.ragAnswer
import ai.tock.bot.admin.service.DatasetJudgementFixtures.ragDebug
import ai.tock.bot.admin.service.DatasetJudgementFixtures.resolved
import ai.tock.genai.orchestratorclient.responses.JudgeCondensationResult
import ai.tock.genai.orchestratorclient.responses.JudgeExtraFact
import ai.tock.genai.orchestratorclient.responses.JudgeFactImportance
import ai.tock.genai.orchestratorclient.responses.JudgeFactStatus
import ai.tock.genai.orchestratorclient.responses.JudgeStatusCheckResult
import ai.tock.genai.orchestratorclient.responses.JudgeSubQuestion
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict
import org.junit.jupiter.api.Test
import org.litote.kmongo.newId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DatasetJudgementAnalysisTest {
    private val datasetQuestion = DatasetQuestion(id = "q1", question = "Days for a move?", groundTruth = "One day.")

    @Test
    fun `skip reasons are decided from the run result`() {
        assertEquals(JudgementSkipReason.EXECUTION_ERROR, questionResult("q", state = DatasetRunQuestionResultState.FAILED).judgementSkipReason())
        assertEquals(JudgementSkipReason.TECHNICAL_ERROR, questionResult("q", ragStatus = "technical_error").judgementSkipReason())
        assertEquals(JudgementSkipReason.NOT_RAG, questionResult("q", isRag = false).judgementSkipReason())
        assertNull(questionResult("q", isRag = null).judgementSkipReason())
        assertNull(questionResult("q", ragStatus = "small_talk").judgementSkipReason())
    }

    @Test
    fun `a ready question carries the seven judge inputs`() {
        val preparation = prepareQuestion(questionResult("q1"), resolved(ragAnswer()), datasetQuestion)

        val inputs = assertIs<QuestionPreparation.Ready>(preparation).inputs.toPromptInputs()
        assertEquals("How many days for a house move?", inputs["user_question"])
        assertEquals("Leave for a house move?", inputs["condensed_question"])
        assertEquals(listOf("leave", "move"), inputs["keywords"])
        assertEquals("One day.", inputs["ground_truth"])
        assertEquals("One day.", inputs["answer"])
        assertEquals("found_in_context", inputs["status"])
        assertEquals(ANSWERING_PROMPT, inputs["answering_prompt"])
    }

    @Test
    fun `missing condensation data gives an empty question and an empty keyword list`() {
        val preparation = prepareQuestion(questionResult("q1"), resolved(ragAnswer(ragDebug = mapOf("question_answering_prompt" to "p"))), null)

        val inputs = assertIs<QuestionPreparation.Ready>(preparation).inputs.toPromptInputs()
        assertEquals("", inputs["condensed_question"])
        assertEquals(emptyList<String>(), inputs["keywords"])
        assertEquals("", inputs["ground_truth"])
    }

    @Test
    fun `purged dialogs, non RAG answers and missing debug data are not judged`() {
        assertEquals(
            QuestionPreparation.Skipped(JudgementSkipReason.DIALOG_PURGED),
            prepareQuestion(questionResult("q1"), resolved(null), datasetQuestion),
        )
        assertEquals(
            QuestionPreparation.Skipped(JudgementSkipReason.NOT_RAG),
            prepareQuestion(questionResult("q1", isRag = null), resolved(ragAnswer(isRag = false)), datasetQuestion),
        )
        assertIs<QuestionPreparation.Failed>(
            prepareQuestion(questionResult("q1"), resolved(ragAnswer(ragDebug = ragDebug(answeringPrompt = null))), datasetQuestion),
        )
        assertIs<QuestionPreparation.Failed>(
            prepareQuestion(questionResult("q1"), ResolvedRunAction(DatasetRunActionState.FAILED, null, error = "unresolved"), datasetQuestion),
        )
    }

    @Test
    fun `a condensation fallback ignores the judge condensation check`() {
        val flags = analyzeJudgement(output(condensation = JudgeCondensationResult.ISSUE), condensationFallback = true, answerStatus = "found_in_context")

        assertFalse(flags.condensationIssue)
        assertTrue(flags.condensationFallback)
    }

    @Test
    fun `flags are copied from the judge output`() {
        val flags =
            analyzeJudgement(
                output(
                    verdict = JudgeVerdict.PARTIALLY_FAITHFUL,
                    condensation = JudgeCondensationResult.ISSUE,
                    status = JudgeStatusCheckResult.INCONSISTENT,
                    polarityIssue = true,
                    groundTruthReviewNeeded = true,
                    unsupportedExtraFacts = true,
                ),
                condensationFallback = false,
                answerStatus = "found_in_context",
            )

        assertEquals(JudgeVerdict.PARTIALLY_FAITHFUL, flags.verdict)
        assertTrue(flags.condensationIssue && flags.statusInconsistent && flags.polarityIssue)
        assertTrue(flags.groundTruthReviewNeeded && flags.unsupportedExtraFacts)
    }

    @Test
    fun `without a ground truth the judge review flag is ignored`() {
        val missing = prepareQuestion(questionResult("q1"), resolved(ragAnswer()), datasetQuestion.copy(groundTruth = " "))
        assertTrue(assertIs<QuestionPreparation.Ready>(missing).inputs.groundTruthMissing)

        val judged = output(verdict = JudgeVerdict.NOT_EVALUABLE, facts = emptyList(), groundTruthReviewNeeded = true)
        assertFalse(analyzeJudgement(judged, false, "found_in_context", groundTruthMissing = true).groundTruthReviewNeeded)
        assertTrue(analyzeJudgement(judged, false, "found_in_context", groundTruthMissing = false).groundTruthReviewNeeded)
    }

    @Test
    fun `answer grounding counts the stated ground truth facts and the extra facts`() {
        val judged =
            output(
                facts =
                    listOf(
                        fact(status = JudgeFactStatus.STATED, inContext = true),
                        fact(status = JudgeFactStatus.STATED, inContext = false),
                        fact(status = JudgeFactStatus.OMITTED, inContext = true),
                    ),
            ).copy(extraFactsInAnswer = listOf(JudgeExtraFact("extra", false, true), JudgeExtraFact("unsupported", false, false)))

        assertEquals(AnswerGrounding(answerFacts = 4, groundedFacts = 2), judged.answerGrounding())
    }

    @Test
    fun `context coverage counts the essential ground truth facts found in the retrieved documents`() {
        val judged =
            output(
                facts =
                    listOf(
                        fact(status = JudgeFactStatus.OMITTED, inContext = true),
                        fact(status = JudgeFactStatus.STATED, inContext = false),
                        fact(status = JudgeFactStatus.CONTRADICTED, inContext = true),
                        fact(importance = JudgeFactImportance.SECONDARY, inContext = false),
                    ),
            )

        assertEquals(ContextCoverage(essentialFacts = 3, essentialFactsInContext = 2), judged.contextCoverage())
        assertNull(output(facts = listOf(fact(importance = JudgeFactImportance.SECONDARY))).contextCoverage())
        assertNull(output(facts = emptyList()).contextCoverage())
    }

    @Test
    fun `an answer is incomplete when it addresses some sub-questions but not all`() {
        val addressed = JudgeSubQuestion("a", addressedByGroundTruth = false, addressedByAnswer = true)
        val ignored = JudgeSubQuestion("b", addressedByGroundTruth = false, addressedByAnswer = false)

        assertFalse(output().copy(subQuestions = listOf(addressed)).incompleteAnswer())
        assertTrue(output().copy(subQuestions = listOf(addressed, ignored)).incompleteAnswer())
        // A refusal addresses nothing: it is not an incomplete answer.
        assertFalse(output().copy(subQuestions = listOf(ignored)).incompleteAnswer())
    }

    @Test
    fun `probable cause rules`() {
        fun cause(
            vararg facts: ai.tock.genai.orchestratorclient.responses.JudgeGroundTruthFact,
            condensationProblem: Boolean = false,
            statusInconsistent: Boolean = false,
            answerStatus: String = "found_in_context",
        ) = probableCause(output(facts = facts.toList()), condensationProblem, statusInconsistent, answerStatus)

        val omittedOutOfContext = fact(status = JudgeFactStatus.OMITTED, inContext = false)
        val contradictedInContext = fact(status = JudgeFactStatus.CONTRADICTED, inContext = true)
        val statedInContext = fact()
        val statedOutOfContext = fact(inContext = false)

        // A wrong scope classification comes first: it is decided before the context is read.
        assertEquals(
            JudgementProbableCause.SCOPE,
            cause(omittedOutOfContext, condensationProblem = true, statusInconsistent = true, answerStatus = "out_of_scope"),
        )
        assertEquals(JudgementProbableCause.SCOPE, cause(statusInconsistent = true, answerStatus = "small_talk"))
        assertEquals(JudgementProbableCause.RETRIEVAL, cause(omittedOutOfContext, answerStatus = "out_of_scope"))
        assertEquals(JudgementProbableCause.CONDENSATION, cause(omittedOutOfContext, condensationProblem = true))
        assertEquals(JudgementProbableCause.CONDENSATION, cause(statedInContext, condensationProblem = true, statusInconsistent = true))
        assertEquals(JudgementProbableCause.RETRIEVAL, cause(omittedOutOfContext))
        assertEquals(JudgementProbableCause.RETRIEVAL, cause(omittedOutOfContext, contradictedInContext))
        assertEquals(JudgementProbableCause.GENERATION, cause(contradictedInContext))
        assertEquals(JudgementProbableCause.GENERATION, cause(contradictedInContext, condensationProblem = true))
        assertEquals(
            JudgementProbableCause.GENERATION,
            cause(statedInContext, statusInconsistent = true, answerStatus = "not_found_in_context"),
        )
        // A stated fact missing from the context is not a failure of the chain.
        assertNull(cause(statedOutOfContext, condensationProblem = true))
        assertNull(cause(fact(importance = JudgeFactImportance.SECONDARY, status = JudgeFactStatus.OMITTED, inContext = false)))
        assertNull(cause())
    }

    @Test
    fun `statistics count verdicts, skips and flags`() {
        val judgementId = newId<ai.tock.bot.admin.dataset.DatasetRunJudgement>()

        fun judged(
            verdict: JudgeVerdict,
            cause: JudgementProbableCause? = null,
        ) = questionJudgement(judgementId).copy(
            state = DatasetQuestionJudgementState.COMPLETED,
            verdict = verdict,
            probableCause = cause,
            groundTruthReviewNeeded = verdict == JudgeVerdict.NOT_FAITHFUL,
        )

        val stats =
            listOf(
                judged(JudgeVerdict.FAITHFUL),
                judged(JudgeVerdict.NOT_FAITHFUL, JudgementProbableCause.RETRIEVAL),
                questionJudgement(judgementId).copy(state = DatasetQuestionJudgementState.SKIPPED, skipReason = JudgementSkipReason.NOT_RAG),
                questionJudgement(judgementId).copy(state = DatasetQuestionJudgementState.FAILED, condensationFallback = true),
                questionJudgement(judgementId),
            ).toJudgementStats()

        assertEquals(5, stats.totalQuestions)
        assertEquals(2, stats.judgedQuestions)
        assertEquals(1, stats.pendingQuestions)
        assertEquals(1, stats.skippedQuestions)
        assertEquals(1, stats.failedQuestions)
        assertEquals(1, stats.verdictCounts[JudgeVerdict.FAITHFUL])
        assertEquals(0, stats.verdictCounts[JudgeVerdict.PARTIALLY_FAITHFUL])
        assertEquals(1, stats.skipReasonCounts[JudgementSkipReason.NOT_RAG])
        assertEquals(1, stats.groundTruthReviewNeeded)
        assertEquals(1, stats.condensationFallbacks)
        assertEquals(1, stats.probableCauseCounts[JudgementProbableCause.RETRIEVAL])
    }

    private fun questionJudgement(judgementId: org.litote.kmongo.Id<ai.tock.bot.admin.dataset.DatasetRunJudgement>) =
        DatasetQuestionJudgement(
            namespace = "ns",
            botId = "bot",
            datasetId = newId(),
            runId = newId(),
            judgementId = judgementId,
            questionId = "q",
        )
}
