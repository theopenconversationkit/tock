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
import ai.tock.bot.admin.dataset.DatasetDAO
import ai.tock.bot.admin.dataset.DatasetQuestionJudgement
import ai.tock.bot.admin.dataset.DatasetQuestionJudgementState
import ai.tock.bot.admin.dataset.DatasetRun
import ai.tock.bot.admin.dataset.DatasetRunDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgement
import ai.tock.bot.admin.dataset.DatasetRunJudgementDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgementState
import ai.tock.bot.admin.dataset.DatasetRunQuestionResult
import ai.tock.bot.admin.dataset.DatasetRunQuestionResultState
import ai.tock.bot.admin.dataset.DatasetRunState
import ai.tock.bot.admin.dataset.JudgementSkipReason
import ai.tock.shared.ensureIndex
import ai.tock.shared.ensureUniqueIndex
import ai.tock.shared.error
import com.mongodb.client.model.Accumulators.first
import com.mongodb.client.model.Aggregates.replaceRoot
import com.mongodb.client.model.FindOneAndReplaceOptions
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Sorts.ascending
import com.mongodb.client.model.Updates.combine
import com.mongodb.client.model.Updates.set
import mu.KotlinLogging
import org.litote.kmongo.Id
import org.litote.kmongo.aggregate
import org.litote.kmongo.and
import org.litote.kmongo.ascendingSort
import org.litote.kmongo.deleteMany
import org.litote.kmongo.deleteOneById
import org.litote.kmongo.descending
import org.litote.kmongo.descendingSort
import org.litote.kmongo.eq
import org.litote.kmongo.exclude
import org.litote.kmongo.find
import org.litote.kmongo.findOneById
import org.litote.kmongo.getCollection
import org.litote.kmongo.group
import org.litote.kmongo.`in`
import org.litote.kmongo.lt
import org.litote.kmongo.match
import org.litote.kmongo.or
import org.litote.kmongo.save
import org.litote.kmongo.sort
import java.time.Instant

private const val LATEST_JUDGEMENT_FIELD = "latestJudgement"

internal object DatasetMongoDAO : DatasetDAO, DatasetRunDAO, DatasetRunJudgementDAO {
    private val logger = KotlinLogging.logger {}

    private val datasetCol = MongoBotConfiguration.database.getCollection<Dataset>("dataset")
    private val datasetRunCol = MongoBotConfiguration.database.getCollection<DatasetRun>("dataset_run")
    private val datasetRunQuestionResultCol =
        MongoBotConfiguration.database.getCollection<DatasetRunQuestionResult>("dataset_run_question_result")
    internal val datasetRunJudgementCol =
        MongoBotConfiguration.database.getCollection<DatasetRunJudgement>("dataset_run_judgement")
    internal val datasetQuestionJudgementCol =
        MongoBotConfiguration.database.getCollection<DatasetQuestionJudgement>("dataset_question_judgement")

    init {
        try {
            datasetCol.ensureIndex(Dataset::namespace, Dataset::botId)
            datasetCol.ensureIndex(Dataset::namespace, Dataset::botId, Dataset::name)

            datasetRunCol.ensureIndex(DatasetRun::namespace, DatasetRun::botId)
            datasetRunCol.ensureIndex(DatasetRun::datasetId)
            datasetRunCol.ensureIndex(DatasetRun::datasetId, DatasetRun::state)
            datasetRunCol.ensureIndex(DatasetRun::datasetId, DatasetRun::startTime)
            datasetRunCol.ensureIndex(DatasetRun::state, DatasetRun::startTime)

            datasetRunQuestionResultCol.ensureIndex(DatasetRunQuestionResult::namespace, DatasetRunQuestionResult::botId)
            datasetRunQuestionResultCol.ensureIndex(DatasetRunQuestionResult::datasetId, DatasetRunQuestionResult::runId)
            datasetRunQuestionResultCol.ensureUniqueIndex(
                DatasetRunQuestionResult::runId,
                DatasetRunQuestionResult::questionId,
            )

            datasetRunJudgementCol.ensureIndex(DatasetRunJudgement::namespace, DatasetRunJudgement::botId)
            datasetRunJudgementCol.ensureIndex(DatasetRunJudgement::datasetId)
            datasetRunJudgementCol.ensureIndex(DatasetRunJudgement::runId, DatasetRunJudgement::createdAt)
            datasetRunJudgementCol.ensureIndex(DatasetRunJudgement::state, DatasetRunJudgement::createdAt)

            datasetQuestionJudgementCol.ensureIndex(DatasetQuestionJudgement::namespace, DatasetQuestionJudgement::botId)
            datasetQuestionJudgementCol.ensureIndex(DatasetQuestionJudgement::datasetId)
            datasetQuestionJudgementCol.ensureIndex(DatasetQuestionJudgement::runId)
            datasetQuestionJudgementCol.ensureUniqueIndex(
                DatasetQuestionJudgement::judgementId,
                DatasetQuestionJudgement::questionId,
            )
        } catch (e: Exception) {
            logger.error(e)
        }
    }

    override fun save(dataset: Dataset): Dataset {
        datasetCol.save(dataset)
        return dataset
    }

    override fun getDatasetById(id: Id<Dataset>): Dataset? = datasetCol.findOneById(id)

    override fun getDatasetsByNamespaceAndBotId(
        namespace: String,
        botId: String,
    ): List<Dataset> =
        datasetCol
            .find(
                Dataset::namespace eq namespace,
                Dataset::botId eq botId,
            ).ascendingSort(Dataset::name)
            .toList()

    override fun delete(id: Id<Dataset>) {
        datasetCol.deleteOneById(id)
        deleteRunsByDatasetId(id)
    }

    override fun deleteByNamespaceAndBotId(
        namespace: String,
        botId: String,
    ) {
        datasetCol.deleteMany(
            Dataset::namespace eq namespace,
            Dataset::botId eq botId,
        )
        deleteRunsByNamespaceAndBotId(namespace, botId)
    }

    override fun saveRun(run: DatasetRun): DatasetRun {
        datasetRunCol.save(run)
        return run
    }

    override fun updateRunNote(
        id: Id<DatasetRun>,
        note: String?,
    ): DatasetRun? =
        datasetRunCol.findOneAndUpdate(
            DatasetRun::_id eq id,
            set(DatasetRun::note.name, note),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
        )

    override fun finishRun(
        id: Id<DatasetRun>,
        state: DatasetRunState,
        endTime: Instant,
    ): DatasetRun? {
        require(state == DatasetRunState.COMPLETED || state == DatasetRunState.CANCELLED)
        val previousStates = if (state == DatasetRunState.COMPLETED) listOf(DatasetRunState.RUNNING) else listOf(DatasetRunState.QUEUED, DatasetRunState.RUNNING)
        return datasetRunCol.findOneAndUpdate(
            and(DatasetRun::_id eq id, DatasetRun::state `in` previousStates),
            combine(set(DatasetRun::state.name, state), set(DatasetRun::endTime.name, endTime)),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
        )
    }

    override fun claimNextQueuedRun(): DatasetRun? =
        datasetRunCol.findOneAndUpdate(
            DatasetRun::state eq DatasetRunState.QUEUED,
            set(DatasetRun::state.name, DatasetRunState.RUNNING),
            FindOneAndUpdateOptions()
                .sort(ascending(DatasetRun::startTime.name))
                .returnDocument(ReturnDocument.AFTER),
        )

    override fun getRunById(id: Id<DatasetRun>): DatasetRun? = datasetRunCol.findOneById(id)

    override fun getRunsByDatasetId(datasetId: Id<Dataset>): List<DatasetRun> =
        datasetRunCol
            .find(DatasetRun::datasetId eq datasetId)
            .descendingSort(DatasetRun::startTime)
            .toList()

    override fun getActiveRunsByDatasetId(datasetId: Id<Dataset>): List<DatasetRun> =
        datasetRunCol
            .find(
                DatasetRun::datasetId eq datasetId,
                DatasetRun::state `in` listOf(DatasetRunState.QUEUED, DatasetRunState.RUNNING),
            ).toList()

    override fun deleteRun(id: Id<DatasetRun>) {
        datasetRunCol.deleteOneById(id)
        deleteQuestionResultsByRunId(id)
        deleteJudgementsByRunId(id)
    }

    override fun deleteRunsByDatasetId(datasetId: Id<Dataset>) {
        datasetRunCol.deleteMany(DatasetRun::datasetId eq datasetId)
        datasetRunQuestionResultCol.deleteMany(DatasetRunQuestionResult::datasetId eq datasetId)
        datasetRunJudgementCol.deleteMany(DatasetRunJudgement::datasetId eq datasetId)
        datasetQuestionJudgementCol.deleteMany(DatasetQuestionJudgement::datasetId eq datasetId)
    }

    override fun deleteRunsByNamespaceAndBotId(
        namespace: String,
        botId: String,
    ) {
        datasetRunCol.deleteMany(
            DatasetRun::namespace eq namespace,
            DatasetRun::botId eq botId,
        )

        deleteQuestionResultsByNamespaceAndBotId(namespace, botId)
        datasetRunJudgementCol.deleteMany(
            DatasetRunJudgement::namespace eq namespace,
            DatasetRunJudgement::botId eq botId,
        )
        datasetQuestionJudgementCol.deleteMany(
            DatasetQuestionJudgement::namespace eq namespace,
            DatasetQuestionJudgement::botId eq botId,
        )
    }

    override fun saveQuestionResult(result: DatasetRunQuestionResult): DatasetRunQuestionResult {
        datasetRunQuestionResultCol.save(result)
        return result
    }

    override fun updateActiveQuestionResult(result: DatasetRunQuestionResult): DatasetRunQuestionResult? =
        datasetRunQuestionResultCol.findOneAndReplace(
            and(
                DatasetRunQuestionResult::_id eq result._id,
                DatasetRunQuestionResult::state `in` listOf(DatasetRunQuestionResultState.PENDING, DatasetRunQuestionResultState.RUNNING),
            ),
            result,
            FindOneAndReplaceOptions().returnDocument(ReturnDocument.AFTER),
        )

    override fun finishActiveQuestionResults(
        runId: Id<DatasetRun>,
        state: DatasetRunQuestionResultState,
        endTime: Instant,
        error: String?,
    ) {
        require(state == DatasetRunQuestionResultState.CANCELLED || state == DatasetRunQuestionResultState.FAILED)
        datasetRunQuestionResultCol.updateMany(
            and(
                DatasetRunQuestionResult::runId eq runId,
                DatasetRunQuestionResult::state `in` listOf(DatasetRunQuestionResultState.PENDING, DatasetRunQuestionResultState.RUNNING),
            ),
            combine(
                set(DatasetRunQuestionResult::state.name, state),
                set(DatasetRunQuestionResult::endedAt.name, endTime),
                set(DatasetRunQuestionResult::error.name, error),
            ),
        )
    }

    override fun updateQuestionResultAnswer(result: DatasetRunQuestionResult) {
        datasetRunQuestionResultCol.updateOne(
            and(DatasetRunQuestionResult::_id eq result._id, DatasetRunQuestionResult::state eq DatasetRunQuestionResultState.COMPLETED),
            combine(
                listOfNotNull(
                    set(DatasetRunQuestionResult::dialogId.name, result.dialogId),
                    set(DatasetRunQuestionResult::answerActionId.name, result.answerActionId),
                    set(DatasetRunQuestionResult::isRagAnswer.name, result.isRagAnswer),
                    set(DatasetRunQuestionResult::ragAnswerStatus.name, result.ragAnswerStatus),
                    result.ragDurationSeconds?.let { set(DatasetRunQuestionResult::ragDurationSeconds.name, it) },
                ),
            ),
        )
    }

    override fun saveQuestionResults(results: List<DatasetRunQuestionResult>) {
        if (results.isEmpty()) {
            return
        }
        datasetRunQuestionResultCol.insertMany(results)
    }

    override fun getQuestionResultsByRunId(runId: Id<DatasetRun>): List<DatasetRunQuestionResult> = datasetRunQuestionResultCol.find(DatasetRunQuestionResult::runId eq runId).toList()

    override fun deleteQuestionResultsByRunId(runId: Id<DatasetRun>) {
        datasetRunQuestionResultCol.deleteMany(DatasetRunQuestionResult::runId eq runId)
    }

    override fun deleteQuestionResultsByNamespaceAndBotId(
        namespace: String,
        botId: String,
    ) {
        datasetRunQuestionResultCol.deleteMany(
            DatasetRunQuestionResult::namespace eq namespace,
            DatasetRunQuestionResult::botId eq botId,
        )
    }

    override fun createJudgement(
        judgement: DatasetRunJudgement,
        questionJudgements: List<DatasetQuestionJudgement>,
    ): DatasetRunJudgement {
        if (questionJudgements.isNotEmpty()) {
            datasetQuestionJudgementCol.insertMany(questionJudgements)
        }
        datasetRunJudgementCol.save(judgement)
        return judgement
    }

    override fun claimNextQueuedJudgement(): DatasetRunJudgement? =
        datasetRunJudgementCol.findOneAndUpdate(
            DatasetRunJudgement::state eq DatasetRunJudgementState.QUEUED,
            Instant.now().let { now ->
                combine(
                    set(DatasetRunJudgement::state.name, DatasetRunJudgementState.RUNNING),
                    set(DatasetRunJudgement::startTime.name, now),
                    set(DatasetRunJudgement::lastActivityAt.name, now),
                )
            },
            FindOneAndUpdateOptions()
                .sort(ascending(DatasetRunJudgement::createdAt.name))
                .returnDocument(ReturnDocument.AFTER),
        )

    override fun getJudgementById(id: Id<DatasetRunJudgement>): DatasetRunJudgement? = datasetRunJudgementCol.findOneById(id)

    override fun getLatestJudgementByRunId(runId: Id<DatasetRun>): DatasetRunJudgement? =
        datasetRunJudgementCol
            .find(DatasetRunJudgement::runId eq runId)
            .descendingSort(DatasetRunJudgement::createdAt)
            .limit(1)
            .firstOrNull()

    override fun getLatestJudgementsByRunIds(runIds: Collection<Id<DatasetRun>>): List<DatasetRunJudgement> =
        if (runIds.isEmpty()) {
            emptyList()
        } else {
            datasetRunJudgementCol
                .aggregate<DatasetRunJudgement>(
                    match(DatasetRunJudgement::runId `in` runIds),
                    sort(descending(DatasetRunJudgement::createdAt)),
                    group(DatasetRunJudgement::runId, first(LATEST_JUDGEMENT_FIELD, "\$\$ROOT")),
                    replaceRoot("\$$LATEST_JUDGEMENT_FIELD"),
                ).toList()
        }

    override fun getActiveJudgementsByRunId(runId: Id<DatasetRun>): List<DatasetRunJudgement> =
        datasetRunJudgementCol
            .find(
                DatasetRunJudgement::runId eq runId,
                DatasetRunJudgement::state `in` listOf(DatasetRunJudgementState.QUEUED, DatasetRunJudgementState.RUNNING),
            ).toList()

    override fun finishJudgement(
        id: Id<DatasetRunJudgement>,
        state: DatasetRunJudgementState,
        endTime: Instant,
        error: String?,
    ): DatasetRunJudgement? {
        require(state == DatasetRunJudgementState.COMPLETED || state == DatasetRunJudgementState.FAILED || state == DatasetRunJudgementState.CANCELLED)
        val previousStates =
            if (state == DatasetRunJudgementState.CANCELLED) {
                listOf(DatasetRunJudgementState.QUEUED, DatasetRunJudgementState.RUNNING)
            } else {
                listOf(DatasetRunJudgementState.RUNNING)
            }
        return datasetRunJudgementCol.findOneAndUpdate(
            and(DatasetRunJudgement::_id eq id, DatasetRunJudgement::state `in` previousStates),
            combine(
                set(DatasetRunJudgement::state.name, state),
                set(DatasetRunJudgement::endTime.name, endTime),
                set(DatasetRunJudgement::error.name, error),
            ),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
        )
    }

    override fun getQuestionJudgements(judgementId: Id<DatasetRunJudgement>): List<DatasetQuestionJudgement> =
        datasetQuestionJudgementCol.find(DatasetQuestionJudgement::judgementId eq judgementId).toList()

    override fun getQuestionJudgementSummaries(judgementIds: Collection<Id<DatasetRunJudgement>>): List<DatasetQuestionJudgement> =
        if (judgementIds.isEmpty()) {
            emptyList()
        } else {
            datasetQuestionJudgementCol
                .find(DatasetQuestionJudgement::judgementId `in` judgementIds)
                .projection(
                    exclude(
                        DatasetQuestionJudgement::output,
                        DatasetQuestionJudgement::rawOutput,
                        DatasetQuestionJudgement::condensingRawOutput,
                    ),
                ).toList()
        }

    override fun updatePendingQuestionJudgement(questionJudgement: DatasetQuestionJudgement): DatasetQuestionJudgement? =
        datasetQuestionJudgementCol.findOneAndReplace(
            and(
                DatasetQuestionJudgement::_id eq questionJudgement._id,
                DatasetQuestionJudgement::state eq DatasetQuestionJudgementState.PENDING,
            ),
            questionJudgement,
            FindOneAndReplaceOptions().returnDocument(ReturnDocument.AFTER),
        )

    override fun failPendingQuestionJudgements(
        judgementId: Id<DatasetRunJudgement>,
        endTime: Instant,
        error: String,
    ) {
        datasetQuestionJudgementCol.updateMany(
            and(
                DatasetQuestionJudgement::judgementId eq judgementId,
                DatasetQuestionJudgement::state eq DatasetQuestionJudgementState.PENDING,
            ),
            combine(
                set(DatasetQuestionJudgement::state.name, DatasetQuestionJudgementState.FAILED),
                set(DatasetQuestionJudgement::endedAt.name, endTime),
                set(DatasetQuestionJudgement::error.name, error),
            ),
        )
    }

    override fun skipPendingQuestionJudgements(
        judgementId: Id<DatasetRunJudgement>,
        endTime: Instant,
        reason: JudgementSkipReason,
    ) {
        datasetQuestionJudgementCol.updateMany(
            and(
                DatasetQuestionJudgement::judgementId eq judgementId,
                DatasetQuestionJudgement::state eq DatasetQuestionJudgementState.PENDING,
            ),
            combine(
                set(DatasetQuestionJudgement::state.name, DatasetQuestionJudgementState.SKIPPED),
                set(DatasetQuestionJudgement::skipReason.name, reason),
                set(DatasetQuestionJudgement::endedAt.name, endTime),
            ),
        )
    }

    override fun recordJudgementActivity(
        id: Id<DatasetRunJudgement>,
        at: Instant,
    ) {
        datasetRunJudgementCol.updateOne(
            and(DatasetRunJudgement::_id eq id, DatasetRunJudgement::state eq DatasetRunJudgementState.RUNNING),
            set(DatasetRunJudgement::lastActivityAt.name, at),
        )
    }

    override fun failInactiveJudgements(
        inactiveSince: Instant,
        endTime: Instant,
        error: String,
    ): List<DatasetRunJudgement> =
        generateSequence {
            // One by one, so that each evaluation is failed by a single admin instance.
            datasetRunJudgementCol.findOneAndUpdate(
                and(
                    DatasetRunJudgement::state eq DatasetRunJudgementState.RUNNING,
                    or(
                        DatasetRunJudgement::lastActivityAt lt inactiveSince,
                        // Evaluations started before lastActivityAt existed.
                        and(DatasetRunJudgement::lastActivityAt eq null, DatasetRunJudgement::startTime lt inactiveSince),
                    ),
                ),
                combine(
                    set(DatasetRunJudgement::state.name, DatasetRunJudgementState.FAILED),
                    set(DatasetRunJudgement::endTime.name, endTime),
                    set(DatasetRunJudgement::error.name, error),
                ),
                FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
            )
        }.toList()

    private fun deleteJudgementsByRunId(runId: Id<DatasetRun>) {
        datasetRunJudgementCol.deleteMany(DatasetRunJudgement::runId eq runId)
        datasetQuestionJudgementCol.deleteMany(DatasetQuestionJudgement::runId eq runId)
    }
}
