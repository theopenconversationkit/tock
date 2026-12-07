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
import ai.tock.bot.admin.dataset.DatasetDAO
import ai.tock.bot.admin.dataset.DatasetQuestion
import ai.tock.bot.admin.dataset.DatasetQuestionJudgement
import ai.tock.bot.admin.dataset.DatasetQuestionJudgementState
import ai.tock.bot.admin.dataset.DatasetRun
import ai.tock.bot.admin.dataset.DatasetRunDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgement
import ai.tock.bot.admin.dataset.DatasetRunJudgementDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgementState
import ai.tock.bot.admin.dataset.DatasetRunState
import ai.tock.bot.admin.dataset.JudgementProbableCause
import ai.tock.bot.admin.dataset.JudgementSkipReason
import ai.tock.bot.admin.service.DatasetJudgementFixtures.fact
import ai.tock.bot.admin.service.DatasetJudgementFixtures.output
import ai.tock.bot.admin.service.DatasetJudgementFixtures.questionResult
import ai.tock.bot.admin.service.DatasetJudgementFixtures.ragAnswer
import ai.tock.bot.admin.service.DatasetJudgementFixtures.ragDebug
import ai.tock.bot.admin.service.DatasetJudgementFixtures.resolved
import ai.tock.genai.orchestratorclient.requests.JudgeRequest
import ai.tock.genai.orchestratorclient.responses.ErrorInfo
import ai.tock.genai.orchestratorclient.responses.ErrorResponse
import ai.tock.genai.orchestratorclient.responses.JudgeFactStatus
import ai.tock.genai.orchestratorclient.responses.JudgeResponse
import ai.tock.genai.orchestratorclient.responses.JudgeStatus
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict
import ai.tock.genai.orchestratorclient.retrofit.GenAIOrchestratorBusinessError
import ai.tock.genai.orchestratorclient.services.JudgeService
import ai.tock.genai.orchestratorcore.models.llm.OpenAILLMSetting
import ai.tock.shared.security.key.RawSecretKey
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.litote.kmongo.newId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DatasetJudgementProcessorTest {
    private val judgementDAO: DatasetRunJudgementDAO = mockk(relaxed = true)
    private val datasetDAO: DatasetDAO = mockk()
    private val datasetRunDAO: DatasetRunDAO = mockk()
    private val judgeService: JudgeService = mockk()
    private val clock = Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC)

    private val dataset =
        Dataset(
            namespace = "ns",
            botId = "bot",
            name = "dataset",
            description = "",
            questions = listOf(DatasetQuestion(id = "q1", question = "Days for a move?", groundTruth = "One day.")),
            createdAt = Instant.now(),
            createdBy = "user",
        )
    private val run =
        DatasetRun(
            namespace = "ns",
            botId = "bot",
            datasetId = dataset._id,
            state = DatasetRunState.COMPLETED,
            startTime = Instant.now(),
            startedBy = "user",
        )
    private val judgement =
        DatasetRunJudgement(
            namespace = "ns",
            botId = "bot",
            datasetId = dataset._id,
            runId = run._id,
            state = DatasetRunJudgementState.RUNNING,
            promptVersion = 2,
            promptSnapshot = "judge {{ user_question }}",
            llmModel = "model",
            startedBy = "user",
            createdAt = Instant.now(),
        )
    private val settings =
        DatasetJudgeSettings(
            OpenAILLMSetting(apiKey = RawSecretKey("key"), model = "model", temperature = "0", baseUrl = "https://api.openai.com/v1"),
            null,
        )

    private fun pending(questionId: String) =
        DatasetQuestionJudgement(
            namespace = "ns",
            botId = "bot",
            datasetId = dataset._id,
            runId = run._id,
            judgementId = judgement._id,
            questionId = questionId,
        )

    private fun processor(
        answers: Map<String, ResolvedRunAction>,
        judgeSettings: DatasetJudgeSettings? = settings,
    ) = DatasetJudgementProcessor(
        judgementDAO = judgementDAO,
        datasetDAO = datasetDAO,
        datasetRunDAO = datasetRunDAO,
        judgeService = judgeService,
        runAnswers = { _, _ -> answers },
        judgeSettings = { _, _ -> judgeSettings },
        clock = clock,
    )

    private fun givenRun(vararg questionIds: String) {
        every { judgementDAO.claimNextQueuedJudgement() } returns judgement
        every { judgementDAO.getJudgementById(judgement._id) } returns judgement
        every { datasetRunDAO.getRunById(run._id) } returns run
        every { datasetDAO.getDatasetById(dataset._id) } returns dataset
        every { datasetRunDAO.getQuestionResultsByRunId(run._id) } returns
            questionIds.map { questionResult(it, run._id, dataset._id) }
        every { judgementDAO.getQuestionJudgements(judgement._id) } returns questionIds.map { pending(it) }
    }

    private fun savedQuestionJudgements(): List<DatasetQuestionJudgement> {
        val saved = mutableListOf<DatasetQuestionJudgement>()
        every { judgementDAO.updatePendingQuestionJudgement(capture(saved)) } answers { firstArg() }
        return saved
    }

    @Test
    fun `a judged question stores the output, the typed fields and the probable cause`() {
        givenRun("q1")
        val saved = savedQuestionJudgements()
        val request = slot<JudgeRequest>()
        val judgeOutput = output(verdict = JudgeVerdict.NOT_FAITHFUL, facts = listOf(fact(status = JudgeFactStatus.OMITTED, inContext = false)))
        every { judgeService.judge(capture(request)) } returns JudgeResponse(JudgeStatus.OK, judgeOutput, "{raw}")

        assertTrue(processor(mapOf("q1" to resolved(ragAnswer()))).processNextQueuedJudgement())

        val result = saved.single()
        assertEquals(DatasetQuestionJudgementState.COMPLETED, result.state)
        assertEquals(JudgeVerdict.NOT_FAITHFUL, result.verdict)
        assertEquals(JudgementProbableCause.RETRIEVAL, result.probableCause)
        assertEquals(judgeOutput, result.output)
        assertEquals("{raw}", result.rawOutput)
        assertEquals("judge {{ user_question }}", request.captured.prompt.template)
        assertEquals("One day.", request.captured.prompt.inputs["ground_truth"])
        verify { judgementDAO.finishJudgement(judgement._id, DatasetRunJudgementState.COMPLETED, clock.instant(), null) }
    }

    @Test
    fun `a condensation fallback is recorded with the raw condensation output`() {
        givenRun("q1")
        val saved = savedQuestionJudgements()
        every { judgeService.judge(any()) } returns JudgeResponse(JudgeStatus.OK, output(), "{raw}")

        processor(mapOf("q1" to resolved(ragAnswer(ragDebug = ragDebug(condensationStatus = "fallback"))))).processNextQueuedJudgement()

        assertTrue(saved.single().condensationFallback)
        assertEquals("{\"condensed_question\": \"Leave for a house move?\"}", saved.single().condensingRawOutput)
    }

    @Test
    fun `a provider error fails the question with the provider message and the evaluation goes on`() {
        givenRun("q1", "q2")
        val saved = savedQuestionJudgements()
        every { judgeService.judge(any()) } throws
            GenAIOrchestratorBusinessError(
                error = ErrorResponse("code", "AI Provider API error", null, ErrorInfo("AzureOpenAIService", "BadRequestError", "Error code: 400", "")),
            ) andThen JudgeResponse(JudgeStatus.OK, output(), "{raw}")

        processor(mapOf("q1" to resolved(ragAnswer()), "q2" to resolved(ragAnswer()))).processNextQueuedJudgement()

        assertEquals(DatasetQuestionJudgementState.FAILED, saved[0].state)
        assertEquals("AI Provider API error - Error code: 400", saved[0].error)
        assertEquals(DatasetQuestionJudgementState.COMPLETED, saved[1].state)
        verify { judgementDAO.finishJudgement(judgement._id, DatasetRunJudgementState.COMPLETED, any(), null) }
    }

    @Test
    fun `an unreadable output fails the question and keeps the raw output`() {
        givenRun("q1")
        val saved = savedQuestionJudgements()
        every { judgeService.judge(any()) } returns JudgeResponse(JudgeStatus.PARSE_ERROR, null, "not json", "No JSON object found")

        processor(mapOf("q1" to resolved(ragAnswer()))).processNextQueuedJudgement()

        assertEquals(DatasetQuestionJudgementState.FAILED, saved.single().state)
        assertEquals("not json", saved.single().rawOutput)
        assertNull(saved.single().verdict)
    }

    @Test
    fun `a purged dialog is skipped without calling the judge`() {
        givenRun("q1")
        val saved = savedQuestionJudgements()

        processor(mapOf("q1" to resolved(null))).processNextQueuedJudgement()

        assertEquals(DatasetQuestionJudgementState.SKIPPED, saved.single().state)
        assertEquals(JudgementSkipReason.DIALOG_PURGED, saved.single().skipReason)
        verify(exactly = 0) { judgeService.judge(any()) }
    }

    @Test
    fun `a cancelled evaluation stops before the next question`() {
        givenRun("q1", "q2")
        every { judgementDAO.getJudgementById(judgement._id) } returns judgement.copy(state = DatasetRunJudgementState.CANCELLED)

        processor(mapOf("q1" to resolved(ragAnswer()))).processNextQueuedJudgement()

        verify(exactly = 0) { judgeService.judge(any()) }
        verify(exactly = 0) { judgementDAO.finishJudgement(any(), DatasetRunJudgementState.COMPLETED, any(), any()) }
    }

    @Test
    fun `each judged question records the activity of the evaluation`() {
        givenRun("q1", "q2")
        every { judgeService.judge(any()) } returns JudgeResponse(JudgeStatus.OK, output(), "{raw}")

        processor(mapOf("q1" to resolved(ragAnswer()), "q2" to resolved(ragAnswer()))).processNextQueuedJudgement()

        verify(exactly = 2) { judgementDAO.recordJudgementActivity(judgement._id, clock.instant()) }
    }

    @Test
    fun `inactive evaluations and their pending questions are failed`() {
        val inactive = judgement.copy(lastActivityAt = clock.instant().minusSeconds(3600))
        val inactiveSince = slot<Instant>()
        every { judgementDAO.failInactiveJudgements(capture(inactiveSince), any(), any()) } returns listOf(inactive)

        assertEquals(1, processor(emptyMap()).failInactiveJudgements())

        assertEquals(clock.instant().minus(Duration.ofMinutes(15)), inactiveSince.captured)
        verify { judgementDAO.failPendingQuestionJudgements(inactive._id, clock.instant(), INTERRUPTED_JUDGEMENT_ERROR) }
    }

    @Test
    fun `a missing judge configuration fails the remaining questions and the evaluation`() {
        givenRun("q1")

        processor(emptyMap(), judgeSettings = null).processNextQueuedJudgement()

        verify { judgementDAO.failPendingQuestionJudgements(judgement._id, any(), any()) }
        verify { judgementDAO.finishJudgement(judgement._id, DatasetRunJudgementState.FAILED, any(), any()) }
    }
}
