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

import org.litote.kmongo.Id
import java.time.Instant

/**
 * LLM judge evaluations of dataset runs. They are deleted with their run
 * (see the delete methods of [DatasetRunDAO]).
 */
interface DatasetRunJudgementDAO {
    /** Inserts the initial question judgements, then publishes the evaluation. */
    fun createJudgement(
        judgement: DatasetRunJudgement,
        questionJudgements: List<DatasetQuestionJudgement>,
    ): DatasetRunJudgement

    /** Moves the oldest QUEUED evaluation to RUNNING and returns it. */
    fun claimNextQueuedJudgement(): DatasetRunJudgement?

    fun getJudgementById(id: Id<DatasetRunJudgement>): DatasetRunJudgement?

    /** The most recent evaluation of the run, whatever its state. */
    fun getLatestJudgementByRunId(runId: Id<DatasetRun>): DatasetRunJudgement?

    /** The most recent evaluation of each run, whatever its state; runs never judged are absent. */
    fun getLatestJudgementsByRunIds(runIds: Collection<Id<DatasetRun>>): List<DatasetRunJudgement>

    /** The QUEUED or RUNNING evaluations of the run. */
    fun getActiveJudgementsByRunId(runId: Id<DatasetRun>): List<DatasetRunJudgement>

    /**
     * Ends an evaluation: COMPLETED or FAILED from RUNNING, CANCELLED from QUEUED or RUNNING.
     * @return the updated evaluation, or null if it was not in an expected state
     */
    fun finishJudgement(
        id: Id<DatasetRunJudgement>,
        state: DatasetRunJudgementState,
        endTime: Instant,
        error: String? = null,
    ): DatasetRunJudgement?

    fun getQuestionJudgements(judgementId: Id<DatasetRunJudgement>): List<DatasetQuestionJudgement>

    /**
     * The question judgements of the evaluations without their large fields (output, rawOutput,
     * condensingRawOutput), enough to compute statistics.
     */
    fun getQuestionJudgementSummaries(judgementIds: Collection<Id<DatasetRunJudgement>>): List<DatasetQuestionJudgement>

    /**
     * Replaces a question judgement that is still PENDING.
     * @return the updated question judgement, or null if it was no longer PENDING
     */
    fun updatePendingQuestionJudgement(questionJudgement: DatasetQuestionJudgement): DatasetQuestionJudgement?

    /** Marks the PENDING question judgements of the evaluation as FAILED. */
    fun failPendingQuestionJudgements(
        judgementId: Id<DatasetRunJudgement>,
        endTime: Instant,
        error: String,
    )

    /** Marks the PENDING question judgements of the evaluation as SKIPPED with the given reason. */
    fun skipPendingQuestionJudgements(
        judgementId: Id<DatasetRunJudgement>,
        endTime: Instant,
        reason: JudgementSkipReason,
    )

    /** Records a sign of progress of a RUNNING evaluation (no-op once it has ended). */
    fun recordJudgementActivity(
        id: Id<DatasetRunJudgement>,
        at: Instant,
    )

    /**
     * Fails the RUNNING evaluations with no activity since [inactiveSince] (e.g. interrupted by an admin restart).
     * Their PENDING question judgements are left to the caller.
     * @return the failed evaluations
     */
    fun failInactiveJudgements(
        inactiveSince: Instant,
        endTime: Instant,
        error: String,
    ): List<DatasetRunJudgement>
}
