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

package ai.tock.bot.mongo

import ai.tock.bot.admin.dataset.Dataset
import ai.tock.bot.admin.dataset.DatasetQuestion
import ai.tock.bot.admin.dataset.DatasetQuestionJudgement
import ai.tock.bot.admin.dataset.DatasetQuestionJudgementState
import ai.tock.bot.admin.dataset.DatasetRun
import ai.tock.bot.admin.dataset.DatasetRunJudgement
import ai.tock.bot.admin.dataset.DatasetRunJudgementState
import ai.tock.bot.admin.dataset.DatasetRunQuestionResult
import ai.tock.bot.admin.dataset.DatasetRunQuestionResultState
import ai.tock.bot.admin.dataset.DatasetRunState
import ai.tock.bot.admin.dataset.JudgementSkipReason
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DatasetMongoDAOTest : AbstractTest() {
    private val namespace = "dataset-dao-test"
    private val botId = "bot"

    @AfterEach
    fun cleanup() {
        DatasetMongoDAO.deleteByNamespaceAndBotId(namespace, botId)
    }

    @Test
    fun `two workers cannot claim the same queued run`() {
        val run = run(DatasetRunState.QUEUED)
        val claims = (1..2).map { CompletableFuture.supplyAsync { DatasetMongoDAO.claimNextQueuedRun() } }.map { it.get() }
        assertEquals(listOf(run._id), claims.mapNotNull { it?._id })
        assertEquals(DatasetRunState.RUNNING, DatasetMongoDAO.getRunById(run._id)?.state)
    }

    @Test
    fun `completion cannot overwrite cancellation or recreate a deleted run`() {
        val run = run()
        DatasetMongoDAO.finishRun(run._id, DatasetRunState.CANCELLED, Instant.now())
        assertNull(DatasetMongoDAO.finishRun(run._id, DatasetRunState.COMPLETED, Instant.now()))
        assertEquals(DatasetRunState.CANCELLED, DatasetMongoDAO.getRunById(run._id)?.state)
        DatasetMongoDAO.deleteRun(run._id)
        assertNull(DatasetMongoDAO.finishRun(run._id, DatasetRunState.COMPLETED, Instant.now()))
        assertNull(DatasetMongoDAO.getRunById(run._id))
    }

    @Test
    fun `notes survive claiming and concurrent completion and can be cleared`() {
        val run = run(DatasetRunState.QUEUED)
        DatasetMongoDAO.updateRunNote(run._id, "Compressor OFF")
        assertEquals("Compressor OFF", DatasetMongoDAO.claimNextQueuedRun()?.note)
        val endTime = Instant.parse("2026-10-16T12:00:00Z")
        val finish = CompletableFuture.runAsync { DatasetMongoDAO.finishRun(run._id, DatasetRunState.COMPLETED, endTime) }
        val edit = CompletableFuture.runAsync { DatasetMongoDAO.updateRunNote(run._id, "Compressor ON") }
        CompletableFuture.allOf(finish, edit).get()

        val completed = DatasetMongoDAO.getRunById(run._id)!!
        assertEquals("Compressor ON", completed.note)
        assertEquals(DatasetRunState.COMPLETED, completed.state)
        assertEquals(endTime, completed.endTime)
        assertEquals(completed.copy(note = null), DatasetMongoDAO.updateRunNote(run._id, null))
    }

    @Test
    fun `editing a note cannot recreate a deleted run`() {
        val run = run()
        DatasetMongoDAO.deleteRun(run._id)
        assertNull(DatasetMongoDAO.updateRunNote(run._id, "Compressor OFF"))
        assertNull(DatasetMongoDAO.getRunById(run._id))
    }

    @Test
    fun `late answer cannot overwrite cancelled results or recreate deleted results`() {
        val run = run()
        val result = result(run)
        DatasetMongoDAO.saveQuestionResults(listOf(result))
        DatasetMongoDAO.finishActiveQuestionResults(run._id, DatasetRunQuestionResultState.CANCELLED, Instant.now())
        val lateAnswer = result.copy(state = DatasetRunQuestionResultState.COMPLETED, userActionId = "late-answer")
        assertNull(DatasetMongoDAO.updateActiveQuestionResult(lateAnswer))
        assertEquals(DatasetRunQuestionResultState.CANCELLED, DatasetMongoDAO.getQuestionResultsByRunId(run._id).single().state)
        DatasetMongoDAO.deleteQuestionResultsByRunId(run._id)
        assertNull(DatasetMongoDAO.updateActiveQuestionResult(lateAnswer))
        DatasetMongoDAO.updateQuestionResultAnswer(lateAnswer)
        assertEquals(emptyList(), DatasetMongoDAO.getQuestionResultsByRunId(run._id))
    }

    @Test
    fun `bulk cancellation preserves completed results and persisted answer statistics`() {
        val run = run()
        val completed = result(run).copy(state = DatasetRunQuestionResultState.COMPLETED, isRagAnswer = true, ragAnswerStatus = "found_in_context", ragDurationSeconds = 2.375)
        val pending = result(run).copy(questionId = "pending")
        DatasetMongoDAO.saveQuestionResults(listOf(completed, pending))
        DatasetMongoDAO.finishActiveQuestionResults(run._id, DatasetRunQuestionResultState.CANCELLED, Instant.now())
        val results = DatasetMongoDAO.getQuestionResultsByRunId(run._id).associateBy { it._id }
        assertEquals(completed, results[completed._id])
        assertEquals(DatasetRunQuestionResultState.CANCELLED, results[pending._id]?.state)
    }

    @Test
    fun `caching answer references cannot clear an already recorded RAG duration`() {
        val run = run()
        val completed = result(run).copy(state = DatasetRunQuestionResultState.COMPLETED, isRagAnswer = true)
        DatasetMongoDAO.saveQuestionResults(listOf(completed))
        DatasetMongoDAO.updateQuestionResultAnswer(completed.copy(ragDurationSeconds = 2.375))
        DatasetMongoDAO.updateQuestionResultAnswer(completed)
        assertEquals(2.375, DatasetMongoDAO.getQuestionResultsByRunId(run._id).single().ragDurationSeconds)
    }

    @Test
    fun `dataset deletion also removes question results without a parent run`() {
        val run = run()
        DatasetMongoDAO.saveQuestionResults(listOf(result(run)))
        // Simulate an interrupted creation with results referencing an unpublished run.
        val orphan = result(run).copy(runId = org.litote.kmongo.newId(), questionId = "orphan")
        DatasetMongoDAO.saveQuestionResults(listOf(orphan))
        DatasetMongoDAO.delete(run.datasetId)
        assertEquals(emptyList(), DatasetMongoDAO.getQuestionResultsByRunId(orphan.runId))
        assertEquals(emptyList(), DatasetMongoDAO.getQuestionResultsByRunId(run._id))
    }

    @Test
    fun `a judgement is claimed once, judged question by question and completed`() {
        val run = run(DatasetRunState.COMPLETED)
        val judgement = judgement(run)
        DatasetMongoDAO.createJudgement(judgement, listOf(questionJudgement(judgement, "q1"), questionJudgement(judgement, "q2")))

        val claimed = DatasetMongoDAO.claimNextQueuedJudgement()
        assertEquals(judgement._id, claimed?._id)
        assertEquals(DatasetRunJudgementState.RUNNING, claimed?.state)
        assertNull(DatasetMongoDAO.claimNextQueuedJudgement())
        assertEquals(listOf(claimed), DatasetMongoDAO.getActiveJudgementsByRunId(run._id))

        val first = DatasetMongoDAO.getQuestionJudgements(judgement._id).first { it.questionId == "q1" }
        val done = first.copy(state = DatasetQuestionJudgementState.COMPLETED, verdict = JudgeVerdict.FAITHFUL)
        assertEquals(done, DatasetMongoDAO.updatePendingQuestionJudgement(done))
        // A judged question can no longer be replaced.
        assertNull(DatasetMongoDAO.updatePendingQuestionJudgement(done.copy(verdict = JudgeVerdict.NOT_FAITHFUL)))

        DatasetMongoDAO.failPendingQuestionJudgements(judgement._id, Instant.now(), "boom")
        val states = DatasetMongoDAO.getQuestionJudgements(judgement._id).associate { it.questionId to it.state }
        assertEquals(mapOf("q1" to DatasetQuestionJudgementState.COMPLETED, "q2" to DatasetQuestionJudgementState.FAILED), states)

        assertEquals(DatasetRunJudgementState.COMPLETED, DatasetMongoDAO.finishJudgement(judgement._id, DatasetRunJudgementState.COMPLETED, Instant.now())?.state)
        assertNull(DatasetMongoDAO.finishJudgement(judgement._id, DatasetRunJudgementState.CANCELLED, Instant.now()))
        assertEquals(emptyList(), DatasetMongoDAO.getActiveJudgementsByRunId(run._id))
    }

    @Test
    fun `a queued or orphaned running judgement can be cancelled`() {
        val run = run(DatasetRunState.COMPLETED)
        val queued = judgement(run)
        DatasetMongoDAO.createJudgement(queued, emptyList())
        assertEquals(DatasetRunJudgementState.CANCELLED, DatasetMongoDAO.finishJudgement(queued._id, DatasetRunJudgementState.CANCELLED, Instant.now())?.state)

        val running = judgement(run).copy(state = DatasetRunJudgementState.RUNNING)
        DatasetMongoDAO.createJudgement(running, emptyList())
        assertEquals(DatasetRunJudgementState.CANCELLED, DatasetMongoDAO.finishJudgement(running._id, DatasetRunJudgementState.CANCELLED, Instant.now())?.state)
    }

    @Test
    fun `the latest judgement of a run is the most recent one`() {
        val run = run(DatasetRunState.COMPLETED)
        val older = judgement(run).copy(createdAt = Instant.now().minusSeconds(60))
        val newer = judgement(run)
        DatasetMongoDAO.createJudgement(newer, emptyList())
        DatasetMongoDAO.createJudgement(older, emptyList())

        assertEquals(newer._id, DatasetMongoDAO.getLatestJudgementByRunId(run._id)?._id)
    }

    @Test
    fun `the latest judgements of several runs are read at once, with question summaries`() {
        val run = run(DatasetRunState.COMPLETED)
        val otherRun = run(DatasetRunState.COMPLETED)
        val older = judgement(run).copy(createdAt = Instant.now().minusSeconds(60))
        val newer = judgement(run)
        val other = judgement(otherRun)
        DatasetMongoDAO.createJudgement(older, emptyList())
        DatasetMongoDAO.createJudgement(newer, listOf(questionJudgement(newer, "q1").copy(rawOutput = "{raw}", condensingRawOutput = "raw")))
        DatasetMongoDAO.createJudgement(other, emptyList())

        val latest = DatasetMongoDAO.getLatestJudgementsByRunIds(listOf(run._id, otherRun._id)).associate { it.runId to it._id }
        assertEquals(mapOf(run._id to newer._id, otherRun._id to other._id), latest)
        assertEquals(emptyList(), DatasetMongoDAO.getLatestJudgementsByRunIds(emptyList()))

        val summary = DatasetMongoDAO.getQuestionJudgementSummaries(listOf(newer._id)).single()
        assertEquals("q1", summary.questionId)
        assertNull(summary.rawOutput)
        assertNull(summary.condensingRawOutput)
    }

    @Test
    fun `the pending questions of a cancelled judgement are skipped`() {
        val run = run(DatasetRunState.COMPLETED)
        val judgement = judgement(run)
        DatasetMongoDAO.createJudgement(judgement, listOf(questionJudgement(judgement, "q1"), questionJudgement(judgement, "q2")))
        val first = DatasetMongoDAO.getQuestionJudgements(judgement._id).first { it.questionId == "q1" }
        DatasetMongoDAO.updatePendingQuestionJudgement(first.copy(state = DatasetQuestionJudgementState.COMPLETED))

        DatasetMongoDAO.skipPendingQuestionJudgements(judgement._id, Instant.now(), JudgementSkipReason.CANCELLED)

        val byQuestion = DatasetMongoDAO.getQuestionJudgements(judgement._id).associateBy { it.questionId }
        assertEquals(DatasetQuestionJudgementState.COMPLETED, byQuestion["q1"]?.state)
        assertEquals(DatasetQuestionJudgementState.SKIPPED, byQuestion["q2"]?.state)
        assertEquals(JudgementSkipReason.CANCELLED, byQuestion["q2"]?.skipReason)
    }

    @Test
    fun `only running judgements without recent activity are failed as inactive`() {
        val run = run(DatasetRunState.COMPLETED)
        val now = Instant.now()
        val stale = judgement(run).copy(state = DatasetRunJudgementState.RUNNING, startTime = now.minusSeconds(3600), lastActivityAt = now.minusSeconds(1800))
        val legacy = judgement(run).copy(state = DatasetRunJudgementState.RUNNING, startTime = now.minusSeconds(3600))
        val active = judgement(run).copy(state = DatasetRunJudgementState.RUNNING, startTime = now.minusSeconds(3600))
        val queued = judgement(run).copy(createdAt = now.minusSeconds(3600))
        listOf(stale, legacy, active, queued).forEach { DatasetMongoDAO.createJudgement(it, emptyList()) }
        DatasetMongoDAO.recordJudgementActivity(active._id, now)

        // Restricted to this test: the database may hold other evaluations.
        val ids = setOf(stale._id, legacy._id, active._id, queued._id)
        val failed = DatasetMongoDAO.failInactiveJudgements(now.minusSeconds(900), now, "interrupted").map { it._id }.filter { it in ids }

        assertEquals(setOf(stale._id, legacy._id), failed.toSet())
        assertEquals(DatasetRunJudgementState.FAILED, DatasetMongoDAO.getJudgementById(stale._id)?.state)
        assertEquals("interrupted", DatasetMongoDAO.getJudgementById(legacy._id)?.error)
        assertEquals(DatasetRunJudgementState.RUNNING, DatasetMongoDAO.getJudgementById(active._id)?.state)
        assertEquals(DatasetRunJudgementState.QUEUED, DatasetMongoDAO.getJudgementById(queued._id)?.state)
        assertEquals(emptyList(), DatasetMongoDAO.failInactiveJudgements(now.minusSeconds(900), now, "interrupted").map { it._id }.filter { it in ids })
    }

    @Test
    fun `deleting a run or a dataset deletes its judgements`() {
        val run = run(DatasetRunState.COMPLETED)
        val judgement = judgement(run)
        DatasetMongoDAO.createJudgement(judgement, listOf(questionJudgement(judgement, "q1")))
        DatasetMongoDAO.deleteRun(run._id)
        assertNull(DatasetMongoDAO.getJudgementById(judgement._id))
        assertEquals(emptyList(), DatasetMongoDAO.getQuestionJudgements(judgement._id))

        val otherRun = run(DatasetRunState.COMPLETED)
        val other = judgement(otherRun)
        DatasetMongoDAO.createJudgement(other, listOf(questionJudgement(other, "q1")))
        DatasetMongoDAO.delete(otherRun.datasetId)
        assertNull(DatasetMongoDAO.getJudgementById(other._id))
        assertEquals(emptyList(), DatasetMongoDAO.getQuestionJudgements(other._id))
    }

    private fun judgement(run: DatasetRun) =
        DatasetRunJudgement(
            namespace = namespace,
            botId = botId,
            datasetId = run.datasetId,
            runId = run._id,
            state = DatasetRunJudgementState.QUEUED,
            promptVersion = 1,
            promptSnapshot = "template",
            llmModel = "model",
            startedBy = "test",
            createdAt = Instant.now(),
        )

    private fun questionJudgement(
        judgement: DatasetRunJudgement,
        questionId: String,
    ) = DatasetQuestionJudgement(
        namespace = namespace,
        botId = botId,
        datasetId = judgement.datasetId,
        runId = judgement.runId,
        judgementId = judgement._id,
        questionId = questionId,
    )

    private fun run(state: DatasetRunState = DatasetRunState.RUNNING): DatasetRun {
        val dataset =
            Dataset(namespace = namespace, botId = botId, name = "dataset", description = "", questions = listOf(DatasetQuestion(question = "question")), createdAt = Instant.now(), createdBy = "test")
        DatasetMongoDAO.save(dataset)
        return DatasetMongoDAO.saveRun(DatasetRun(namespace = namespace, botId = botId, datasetId = dataset._id, state = state, startTime = Instant.now(), startedBy = "test"))
    }

    private fun result(run: DatasetRun) = DatasetRunQuestionResult(namespace = namespace, botId = botId, datasetId = run.datasetId, runId = run._id, questionId = "question", userIdModifier = "test")
}
