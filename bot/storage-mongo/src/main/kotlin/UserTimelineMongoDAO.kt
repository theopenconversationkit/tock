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

import ai.tock.bot.admin.annotation.BotAnnotation
import ai.tock.bot.admin.annotation.BotAnnotationEvent
import ai.tock.bot.admin.annotation.BotAnnotationEventType
import ai.tock.bot.admin.annotation.BotAnnotationState
import ai.tock.bot.admin.dialog.AnnotationReportQuery
import ai.tock.bot.admin.dialog.AnnotationReportQueryResult
import ai.tock.bot.admin.dialog.CountByDateResult
import ai.tock.bot.admin.dialog.CountResult
import ai.tock.bot.admin.dialog.DialogRating
import ai.tock.bot.admin.dialog.DialogReport
import ai.tock.bot.admin.dialog.DialogReportDAO
import ai.tock.bot.admin.dialog.DialogReportQuery
import ai.tock.bot.admin.dialog.DialogReportQueryResult
import ai.tock.bot.admin.dialog.DialogStatsQuery
import ai.tock.bot.admin.dialog.DialogStatsQueryResult
import ai.tock.bot.admin.dialog.DialogUsageStats
import ai.tock.bot.admin.dialog.IntentTypeEnum
import ai.tock.bot.admin.dialog.RatingReportQueryResult
import ai.tock.bot.admin.evaluation.Evaluation
import ai.tock.bot.admin.user.AnalyticsQuery
import ai.tock.bot.admin.user.UserAnalytics
import ai.tock.bot.admin.user.UserReportDAO
import ai.tock.bot.admin.user.UserReportQuery
import ai.tock.bot.admin.user.UserReportQueryResult
import ai.tock.bot.connector.ConnectorMessage
import ai.tock.bot.definition.BotDefinition
import ai.tock.bot.definition.RAGStoryDefinition.Companion.RAG_STORY_NAME
import ai.tock.bot.definition.StoryDefinition
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.FeedbackVote
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.dialog.ArchivedEntityValue
import ai.tock.bot.engine.dialog.Dialog
import ai.tock.bot.engine.dialog.EntityStateValue
import ai.tock.bot.engine.dialog.Snapshot
import ai.tock.bot.engine.dialog.SortDirection
import ai.tock.bot.engine.nlp.NlpCallStats
import ai.tock.bot.engine.nlp.NlpStats
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.bot.engine.user.UserTimeline
import ai.tock.bot.engine.user.UserTimelineDAO
import ai.tock.bot.mongo.BotApplicationConfigurationMongoDAO.getApplicationIds
import ai.tock.bot.mongo.BotApplicationConfigurationMongoDAO.getConfigurationsByNamespaceAndNlpModel
import ai.tock.bot.mongo.ClientIdCol_.Companion.UserIds
import ai.tock.bot.mongo.DialogCol_.Companion.GroupId
import ai.tock.bot.mongo.DialogCol_.Companion.PlayerIds
import ai.tock.bot.mongo.DialogCol_.Companion.Stories
import ai.tock.bot.mongo.DialogCol_.Companion.Test
import ai.tock.bot.mongo.DialogCol_.Companion._id
import ai.tock.bot.mongo.DialogTextCol_.Companion.Date
import ai.tock.bot.mongo.DialogTextCol_.Companion.DialogId
import ai.tock.bot.mongo.DialogTextCol_.Companion.Text
import ai.tock.bot.mongo.MongoBotConfiguration.asyncDatabase
import ai.tock.bot.mongo.NlpStatsCol_.Companion.AppNamespace
import ai.tock.bot.mongo.UserTimelineCol_.Companion.ApplicationIds
import ai.tock.bot.mongo.UserTimelineCol_.Companion.LastUpdateDate
import ai.tock.bot.mongo.UserTimelineCol_.Companion.LastUserActionDate
import ai.tock.bot.mongo.UserTimelineCol_.Companion.Namespace
import ai.tock.bot.mongo.UserTimelineCol_.Companion.PlayerId
import ai.tock.bot.mongo.UserTimelineCol_.Companion.TemporaryIds
import ai.tock.shared.booleanProperty
import ai.tock.shared.coroutines.fireAndForget
import ai.tock.shared.coroutines.waitForIO
import ai.tock.shared.defaultCountOptions
import ai.tock.shared.error
import ai.tock.shared.intProperty
import ai.tock.shared.jackson.AnyValueWrapper
import ai.tock.shared.longProperty
import com.mongodb.ReadPreference.secondaryPreferred
import com.mongodb.client.model.Accumulators.sum
import com.mongodb.client.model.Aggregates.sample
import com.mongodb.client.model.Filters.elemMatch
import com.mongodb.client.model.Filters.eq
import com.mongodb.client.model.Filters.gte
import com.mongodb.client.model.Filters.`in`
import com.mongodb.client.model.Filters.lte
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import org.bson.Document
import org.bson.conversions.Bson
import org.litote.kmongo.Id
import org.litote.kmongo.MongoOperator.and
import org.litote.kmongo.MongoOperator.gt
import org.litote.kmongo.MongoOperator.or
import org.litote.kmongo.MongoOperator.type
import org.litote.kmongo.addEachToSet
import org.litote.kmongo.addToSet
import org.litote.kmongo.and
import org.litote.kmongo.ascending
import org.litote.kmongo.avg
import org.litote.kmongo.bson
import org.litote.kmongo.combine
import org.litote.kmongo.coroutine.aggregate
import org.litote.kmongo.coroutine.ascendingSort
import org.litote.kmongo.coroutine.deleteOneById
import org.litote.kmongo.coroutine.descendingSort
import org.litote.kmongo.coroutine.distinct
import org.litote.kmongo.coroutine.ensureIndex
import org.litote.kmongo.coroutine.ensureUniqueIndex
import org.litote.kmongo.coroutine.find
import org.litote.kmongo.coroutine.findOne
import org.litote.kmongo.coroutine.findOneById
import org.litote.kmongo.coroutine.save
import org.litote.kmongo.coroutine.toList
import org.litote.kmongo.coroutine.updateOneById
import org.litote.kmongo.descending
import org.litote.kmongo.div
import org.litote.kmongo.eq
import org.litote.kmongo.first
import org.litote.kmongo.from
import org.litote.kmongo.group
import org.litote.kmongo.gt
import org.litote.kmongo.gte
import org.litote.kmongo.`in`
import org.litote.kmongo.json
import org.litote.kmongo.limit
import org.litote.kmongo.lt
import org.litote.kmongo.lte
import org.litote.kmongo.match
import org.litote.kmongo.not
import org.litote.kmongo.orderBy
import org.litote.kmongo.project
import org.litote.kmongo.pull
import org.litote.kmongo.push
import org.litote.kmongo.regex
import org.litote.kmongo.replaceUpsert
import org.litote.kmongo.setValue
import org.litote.kmongo.sort
import org.litote.kmongo.sum
import org.litote.kmongo.toId
import org.litote.kmongo.toList
import org.litote.kmongo.unwind
import org.litote.kmongo.upsert
import java.time.Instant
import java.time.Instant.now
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit.DAYS
import kotlin.reflect.KProperty1
import com.mongodb.client.model.Filters.and as filtersAnd
import com.mongodb.client.model.Filters.or as filtersOr
import com.mongodb.client.model.Filters.regex as filtersRegex

/**
 *
 */
internal object UserTimelineMongoDAO : UserTimelineDAO, UserReportDAO, DialogReportDAO {
    private val addNamespaceToTimelineId: Boolean = booleanProperty("tock_bot_add_namespace_to_timeline_id", false)
    internal var maxActionsByDialog = intProperty("tock_bot_max_actions_by_dialog", 1000)
    private val dialogFlowStatEnabled = booleanProperty("tock_bot_dialog_flow_stat", true)
    private val dialogMaxValidityInSeconds = longProperty("tock_bot_dialog_max_validity_in_seconds", 60 * 60 * 24)

    // wrapper to workaround the 1024 chars limit for String indexes
    private fun textKey(text: String): String = if (text.length > 512) text.take(512) else text

    private val logger = KotlinLogging.logger {}

    private val db = asyncDatabase
    val userTimelineCol = db.getCollection<UserTimelineCol>("user_timeline")
    val dialogCol = db.getCollection<DialogCol>("dialog")
    internal val dialogTextCol = db.getCollection<DialogTextCol>("dialog_text")
    private val clientIdCol = db.getCollection<ClientIdCol>("client_id")
    internal val connectorMessageCol = db.getCollection<ConnectorMessageCol>("connector_message")
    internal val nlpStatsCol = db.getCollection<NlpStatsCol>("action_nlp_stats")
    internal val snapshotCol = db.getCollection<SnapshotCol>("dialog_snapshot")
    internal val archivedEntityValuesCol = db.getCollection<ArchivedEntityValuesCol>("archived_entity_values")

    init {
        runBlocking {
            try {
                val ttlIndexOptions =
                    IndexOptions().expireAfter(longProperty("tock_bot_dialog_index_ttl_days", 7), DAYS)

                if (addNamespaceToTimelineId) {
                    userTimelineCol.ensureUniqueIndex(PlayerId.id, Namespace)
                } else {
                    userTimelineCol.ensureUniqueIndex(PlayerId.id)
                }

                userTimelineCol.ensureIndex(TemporaryIds)
                userTimelineCol.ensureIndex(
                    LastUpdateDate,
                    indexOptions =
                        IndexOptions()
                            .expireAfter(longProperty("tock_bot_timeline_index_ttl_days", 365), DAYS),
                )
                userTimelineCol.ensureIndex(
                    Namespace,
                    ApplicationIds,
                    UserTimelineCol_.UserPreferences.test,
                    LastUpdateDate,
                )
                dialogCol.ensureIndex(PlayerIds.id, Namespace)
                dialogCol.ensureIndex(PlayerIds.clientId)
                dialogCol.ensureIndex(ApplicationIds, Test, DialogCol_.LastUpdateDate)
                dialogCol.ensureIndex(
                    DialogCol_.LastUpdateDate,
                    indexOptions = ttlIndexOptions,
                )
                dialogCol.ensureIndex(
                    DialogCol_.ApplicationIds,
                    DialogCol_.Namespace,
                    DialogCol_.Rating,
                    Test,
                )
                dialogCol.ensureIndex(
                    orderBy(
                        mapOf(
                            PlayerIds.id to true,
                            LastUpdateDate to false,
                        ),
                    ),
                )
                dialogCol.ensureIndex(GroupId)
                dialogCol.createIndex(DialogUsageAggregation.index)

                dialogTextCol.ensureUniqueIndex(Text, DialogId)
                dialogTextCol.ensureIndex(
                    Date,
                    indexOptions = ttlIndexOptions,
                )
                connectorMessageCol.ensureIndex(
                    "{date:1}",
                    ttlIndexOptions,
                )
                connectorMessageCol.ensureIndex("{'_id.dialogId':1}")
                nlpStatsCol.ensureIndex(
                    Date,
                    indexOptions = ttlIndexOptions,
                )
                nlpStatsCol.ensureIndex(NlpStatsCol_._id.actionId, AppNamespace)
                snapshotCol.ensureIndex(
                    SnapshotCol_.LastUpdateDate,
                    indexOptions = ttlIndexOptions,
                )
                archivedEntityValuesCol.ensureIndex(
                    ArchivedEntityValuesCol_.LastUpdateDate,
                    indexOptions = ttlIndexOptions,
                )
            } catch (e: Exception) {
                logger.error(e)
            }
        }
    }

    override suspend fun save(
        userTimeline: UserTimeline,
        namespace: String,
    ) {
        save(userTimeline, namespace, null)
    }

    override suspend fun save(
        userTimeline: UserTimeline,
        botDefinition: BotDefinition,
        asynchronousProcess: Boolean,
    ) {
        save(userTimeline, botDefinition.namespace, botDefinition, asynchronousProcess)
    }

    private fun timelineId(
        userId: String,
        namespace: String,
    ): String = if (addNamespaceToTimelineId) "_${namespace}_$userId" else userId

    private suspend fun save(
        userTimeline: UserTimeline,
        namespace: String,
        botDefinition: BotDefinition?,
        asynchronousProcess: Boolean = true,
    ) {
        logger.debug { "start to save timeline $userTimeline" }
        val timelineId = timelineId(userTimeline.playerId.id, namespace)
        val oldTimeline = userTimelineCol.findOneById(timelineId)
        logger.debug { "load old timeline $userTimeline" }
        val newTimeline = UserTimelineCol(timelineId, namespace, userTimeline, oldTimeline)
        logger.debug { "create new timeline $newTimeline" }
        userTimelineCol.save(newTimeline)
        logger.debug { "timeline saved $userTimeline" }
        // create a new dialog if actions number limit reached
        val lastDialog = userTimeline.currentDialog
        if (lastDialog != null && lastDialog.actionsSize > maxActionsByDialog) {
            userTimeline.dialogs.add(Dialog.initFromDialog(lastDialog))
        }
        for (dialog in userTimeline.dialogs) {
            val dialogToSave = DialogCol(dialog, newTimeline)
            logger.debug { "dialog to save created $userTimeline" }
            try {
                dialogCol.save(dialogToSave)
            } catch (e: Exception) {
                logger.error(e)
                logger.error("Dialog save failure: $dialogToSave")
            }
            logger.debug { "dialog saved $userTimeline" }
        }

        val saveProcessing: suspend () -> Unit = {
            val clientId = userTimeline.playerId.clientId
            if (clientId != null) {
                clientIdCol.updateOneById(
                    clientId,
                    addEachToSet(
                        UserIds,
                        listOf(userTimeline.playerId.id),
                    ),
                    upsert(),
                )
            }
            var lastSnapshot: SnapshotCol? = null
            for (dialog in userTimeline.dialogs) {
                lastSnapshot = addSnapshot(dialog)
                addArchivedValues(dialog)

                dialog.allActions().forEach {
                    when (it) {
                        is SendSentenceNotYetLoaded -> {
                            // an action of the previous dialog, when it has just been split: its data must be loaded and copied
                            val moved = it.dialogId != dialog.id
                            if ((moved || it.messageLoaded) && it.messages.isNotEmpty()) {
                                saveConnectorMessage(it.toActionId(), dialog.id, it.messages)
                            }
                            if (moved || it.nlpStatsLoaded) {
                                it.nlpStats?.let { nlpStats -> saveNlpStats(it.toActionId(), dialog.id, nlpStats) }
                            }
                        }

                        is SendSentence -> {
                            if (it.messages.isNotEmpty()) {
                                saveConnectorMessage(it.toActionId(), dialog.id, it.messages)
                            }
                            it.nlpStats?.let { nlpStats -> saveNlpStats(it.toActionId(), dialog.id, nlpStats) }
                        }

                        else -> {
                            // do nothing
                        }
                    }
                }
            }
            val lastUserAction = lastDialog?.allActions()?.lastOrNull { it.playerId.type == PlayerType.user }
            lastUserAction?.let { action ->
                val s = (action as? SendSentence)?.stringText
                if (s != null) {
                    val text = textKey(s)
                    dialogTextCol.replaceOne(
                        and(Text eq text, DialogId eq lastDialog.id),
                        DialogTextCol(text, lastDialog.id),
                        replaceUpsert(),
                    )
                }
            }
            if (dialogFlowStatEnabled && botDefinition != null && lastDialog != null && lastSnapshot != null && lastUserAction != null) {
                waitForIO { DialogFlowMongoDAO.addFlowStat(userTimeline, botDefinition, lastUserAction, lastDialog, lastSnapshot) }
            }
        }

        if (asynchronousProcess) {
            fireAndForget(saveProcessing)
        } else {
            saveProcessing()
        }

        logger.debug { "end saving timeline $userTimeline" }
    }

    override suspend fun updatePlayerId(
        namespace: String,
        oldPlayerId: PlayerId,
        newPlayerId: PlayerId,
    ): Long {
        val oldTimelineId = timelineId(oldPlayerId.id, namespace)
        val newTimelineId = timelineId(newPlayerId.id, namespace)
        val oldTimeline = userTimelineCol.findOneById(oldTimelineId)
        val timelineUpdated: Long =
            oldTimeline?.let {
                userTimelineCol.save(it.copy(_id = newTimelineId.toId(), playerId = newPlayerId))
                if (oldTimelineId != newTimelineId) {
                    userTimelineCol.deleteOneById(oldTimelineId)
                }
                1
            } ?: 0
        val dialogFilter =
            and(
                Namespace eq namespace,
                eq("playerIds.id", oldPlayerId.id),
            )
        val dialogResult =
            dialogCol.updateMany(
                dialogFilter,
                Updates.combine(
                    Updates.set("stories.\$[].actions.\$[player].playerId", newPlayerId),
                    Updates.set("stories.\$[].actions.\$[recipient].recipientId", newPlayerId),
                ),
                UpdateOptions().arrayFilters(
                    listOf(
                        eq("player.playerId.id", oldPlayerId.id),
                        eq("recipient.recipientId.id", oldPlayerId.id),
                    ),
                ),
            )
        dialogCol.updateMany(dialogFilter, addToSet(PlayerIds, newPlayerId))
        dialogCol.updateMany(dialogFilter, pull(PlayerIds, oldPlayerId))
        val newClientId = newPlayerId.clientId
        if (newClientId != null) {
            clientIdCol.updateOneById(
                newClientId,
                addToSet(
                    UserIds,
                    newPlayerId.id,
                ),
                upsert(),
            )
        }
        return timelineUpdated + dialogResult.matchedCount
    }

    private suspend fun removeDialogDependencies(dialogs: List<DialogCol>) {
        val dialogIds = dialogs.map { it._id }
        if (dialogIds.isEmpty()) return

        val actionIds = dialogs.flatMap { dialog -> dialog.stories.flatMap { it.actions }.map { it.id } }.toSet()
        val sharedActionIds =
            if (actionIds.isEmpty()) {
                emptySet()
            } else {
                dialogCol
                    .find(Stories.actions.id `in` actionIds)
                    .toList()
                    .asSequence()
                    .filterNot { it._id in dialogIds }
                    .flatMap { dialog ->
                        dialog.stories
                            .asSequence()
                            .flatMap { it.actions.asSequence() }
                            .map { it.id }
                    }.filter { it in actionIds }
                    .toSet()
            }

        dialogTextCol.deleteMany(DialogId `in` dialogIds)
        connectorMessageCol.deleteMany(ConnectorMessageCol::_id / ConnectorMessageColId::dialogId `in` dialogIds)
        nlpStatsCol.deleteMany(NlpStatsCol::_id / NlpStatsColId::dialogId `in` dialogIds)
        snapshotCol.deleteMany(SnapshotCol::_id `in` dialogIds)
        EvaluationMongoDAO.col.deleteMany(Evaluation::dialogId `in` dialogIds)

        val exclusivelyOwnedActionIds = actionIds - sharedActionIds
        if (exclusivelyOwnedActionIds.isNotEmpty()) {
            archivedEntityValuesCol
                .find(ArchivedEntityValuesCol::values / ArchivedEntityValuesCol.ArchivedEntityValueWrapper::actionId `in` exclusivelyOwnedActionIds)
                .toList()
                .forEach { archivedValues ->
                    val remainingValues = archivedValues.values.filterNot { it.actionId in exclusivelyOwnedActionIds }
                    if (remainingValues.isEmpty()) {
                        archivedEntityValuesCol.deleteOneById(archivedValues._id)
                    } else {
                        archivedEntityValuesCol.save(archivedValues.copy(values = remainingValues))
                    }
                }
        }
    }

    override suspend fun remove(
        namespace: String,
        playerId: PlayerId,
        clearLock: Boolean,
    ): Long {
        val dialogs = dialogCol.find(and(PlayerIds.id eq playerId.id, Namespace eq namespace)).toList()
        removeDialogDependencies(dialogs)
        val deletedDialogs = dialogCol.deleteMany(and(PlayerIds.id eq playerId.id, Namespace eq namespace))
        val deletedTimelines = userTimelineCol.deleteOne(and(PlayerId.id eq playerId.id, Namespace eq namespace))
        if (clearLock) {
            MongoUserLock.deleteLock(playerId.id)
        }
        return deletedTimelines.deletedCount + deletedDialogs.deletedCount
    }

    private suspend fun saveConnectorMessage(
        actionId: Id<Action>,
        dialogId: Id<Dialog>,
        messages: List<ConnectorMessage>,
    ) {
        connectorMessageCol.save(
            ConnectorMessageCol(
                ConnectorMessageColId(actionId, dialogId),
                messages.map { AnyValueWrapper(it) },
            ),
        )
    }

    internal suspend fun loadConnectorMessage(
        actionId: Id<Action>,
        dialogId: Id<Dialog>,
    ): List<ConnectorMessage> =
        try {
            connectorMessageCol
                .findOneById(ConnectorMessageColId(actionId, dialogId))
                ?.messages
                ?.mapNotNull { it?.value as? ConnectorMessage }
                ?: emptyList()
        } catch (e: Exception) {
            logger.error(e)
            emptyList()
        }

    internal suspend fun loadConnectorMessages(ids: List<ConnectorMessageColId>): Map<ConnectorMessageColId, List<ConnectorMessage>> =
        try {
            if (ids.isEmpty()) {
                emptyMap()
            } else {
                connectorMessageCol
                    .find(ConnectorMessageCol::_id `in` ids)
                    .toList()
                    .associate { m -> m._id to m.messages.mapNotNull { it?.value as? ConnectorMessage } }
            }
        } catch (e: Exception) {
            logger.error(e)
            emptyMap()
        }

    private suspend fun saveNlpStats(
        actionId: Id<Action>,
        dialogId: Id<Dialog>,
        nlpCallStats: NlpCallStats,
    ) {
        nlpStatsCol.save(
            NlpStatsCol(
                NlpStatsColId(actionId, dialogId),
                nlpCallStats,
                nlpCallStats.nlpQuery.namespace,
            ),
        )
    }

    internal suspend fun loadNlpStats(
        actionId: Id<Action>,
        dialogId: Id<Dialog>,
    ): NlpCallStats? =
        try {
            nlpStatsCol.findOneById(NlpStatsColId(actionId, dialogId))?.stats
        } catch (e: Exception) {
            logger.error(e)
            null
        }

    override fun getNlpCallStats(
        actionId: Id<Action>,
        namespace: String,
    ): NlpCallStats? =
        runBlocking {
            try {
                nlpStatsCol.findOne(NlpStatsCol_._id.actionId eq actionId, AppNamespace eq namespace)?.stats
            } catch (e: Exception) {
                logger.error(e)
                null
            }
        }

    override fun getNlpStats(
        dialogIds: List<Id<Dialog>>,
        namespace: String,
    ): List<NlpStats> =
        runBlocking {
            nlpStatsCol
                .find(
                    and(
                        NlpStatsCol::appNamespace eq namespace,
                        NlpStatsCol::_id / NlpStatsColId::dialogId `in` dialogIds,
                    ),
                ).toList()
                .map { it.toNlpStats() }
        }

    override suspend fun loadWithLastValidDialog(
        namespace: String,
        userId: PlayerId,
        priorUserId: PlayerId?,
        groupId: String?,
        storyDefinitionProvider: (String) -> StoryDefinition,
    ): UserTimeline {
        val timeline = loadWithoutDialogs(namespace, userId)

        loadLastValidDialog(namespace, userId, groupId, storyDefinitionProvider)?.apply { timeline.dialogs.add(this) }

        if (priorUserId != null) {
            // link timeline
            timeline.temporaryIds.add(priorUserId.id)

            // copy state
            val priorTimelineId = timelineId(priorUserId.id, namespace)
            userTimelineCol
                .findOneById(priorTimelineId)
                ?.apply {
                    toUserTimeline().userState.flags.forEach {
                        timeline.userState.flags.putIfAbsent(it.key, it.value)
                    }
                }

            // copy dialog
            loadLastValidDialog(namespace, priorUserId, groupId, storyDefinitionProvider)
                ?.apply {
                    timeline.dialogs.add(
                        copy(
                            playerIds + userId,
                        ),
                    )
                }
        }

        logger.trace { "timeline for user $userId : $timeline" }
        return timeline
    }

    override suspend fun removeClient(
        namespace: String,
        clientId: String,
    ) {
        clientIdCol.findOneById(clientId)?.userIds?.forEach { remove(namespace, PlayerId(it)) }
        clientIdCol.deleteOneById(clientId)
    }

    override suspend fun loadWithoutDialogs(
        namespace: String,
        userId: PlayerId,
    ): UserTimeline {
        val timelineId = timelineId(userId.id, namespace)
        val timeline = userTimelineCol.findOneById(timelineId)?.copy(playerId = userId)
        return if (timeline == null) {
            logger.debug { "no timeline for user $userId" }
            UserTimeline(userId)
        } else {
            timeline.toUserTimeline()
        }
    }

    override suspend fun loadByTemporaryIdsWithoutDialogs(
        namespace: String,
        temporaryIds: List<String>,
    ): List<UserTimeline> =
        userTimelineCol
            .find(TemporaryIds `in` (temporaryIds), Namespace eq namespace)
            .toList()
            .map { it.toUserTimeline() }

    private suspend fun loadLastValidGroupDialogCol(
        namespace: String,
        groupId: String,
    ): DialogCol? =
        dialogCol
            .aggregate<DialogCol>(
                match(
                    Namespace eq namespace,
                    GroupId eq groupId,
                    LastUpdateDate gt now().minusSeconds(dialogMaxValidityInSeconds),
                ),
                sort(
                    descending(LastUpdateDate),
                ),
                limit(1),
            ).firstOrNull()

    private suspend fun loadLastValidDialogCol(
        namespace: String,
        userId: PlayerId,
    ): DialogCol? =
        dialogCol
            .aggregate<DialogCol>(
                match(
                    PlayerIds.id eq userId.id,
                    Namespace eq namespace,
                    LastUpdateDate gt now().minusSeconds(dialogMaxValidityInSeconds),
                ),
                sort(
                    descending(LastUpdateDate),
                ),
                limit(1),
            ).firstOrNull()

    private suspend fun loadLastValidDialog(
        namespace: String,
        userId: PlayerId,
        groupId: String? = null,
        storyDefinitionProvider: (String) -> StoryDefinition,
    ): Dialog? =
        try {
            (groupId?.let { loadLastValidGroupDialogCol(namespace, it) } ?: loadLastValidDialogCol(namespace, userId))
                ?.toDialog(storyDefinitionProvider)
        } catch (e: Exception) {
            logger.error(e)
            null
        }

    override fun search(query: UserReportQuery): UserReportQueryResult =
        runBlocking {
            with(query) {
                val applicationsIds = getApplicationIds(query.namespace, query.nlpModel)
                if (applicationsIds.isEmpty()) {
                    UserReportQueryResult(0)
                } else {
                    val filter =
                        and(
                            ApplicationIds `in` applicationsIds.filter { it.isNotEmpty() },
                            Namespace eq query.namespace,
                            name?.takeUnless { it.isBlank() }?.let {
                                UserTimelineCol_.UserPreferences.lastName.regex(it.trim(), "i")
                            },
                            if (from == null) null else LastUpdateDate gt from?.toInstant(),
                            if (to == null) null else LastUpdateDate lt to?.toInstant(),
                            if (flags.isEmpty()) {
                                null
                            } else {
                                flags
                                    .flatMap {
                                        "userState.flags.${it.key}".let { key ->
                                            listOfNotNull(
                                                it.value?.let { value -> "{'$key.value':${value.json}}" },
                                                "{$or:[{'$key.expirationDate':{$gt:${now().json}}},{'$key.expirationDate':{$type:10}}]}",
                                            )
                                        }
                                    }.joinToString(",", "{$and:[", "]}")
                                    .bson
                            },
                            if (query.displayTests) null else UserTimelineCol_.UserPreferences.test eq false,
                        )
                    logger.debug { "user search query: $filter" }
                    val c = userTimelineCol.withReadPreference(secondaryPreferred())
                    val count = c.countDocuments(filter, defaultCountOptions)
                    logger.debug { "count: $count" }
                    if (count > start) {
                        val list =
                            c
                                .find(filter)
                                .skip(start.toInt())
                                .limit(size)
                                .descendingSort(LastUpdateDate)
                                .toList()
                                .map { it.toUserReport() }
                        UserReportQueryResult(count, start, start + list.size, list)
                    } else {
                        UserReportQueryResult(0, 0, 0, emptyList())
                    }
                }
            }
        }

    override fun search(query: AnalyticsQuery): List<UserAnalytics> =
        runBlocking {
            with(query) {
                val applicationsIds = getApplicationIds(query.namespace, query.nlpModel)
                if (applicationsIds.isEmpty()) {
                    emptyList()
                } else {
                    val filter =
                        and(
                            ApplicationIds `in` applicationsIds.filter { it.isNotEmpty() },
                            Namespace eq query.namespace,
                            LastUpdateDate gt from.toInstant(ZoneOffset.UTC),
                            LastUpdateDate lt to.toInstant(ZoneOffset.UTC),
                        )
                    logger.debug { "user analytics search query: $filter" }
                    val c = userTimelineCol.withReadPreference(secondaryPreferred())
                    c
                        .find(filter)
                        .ascendingSort(LastUserActionDate)
                        .toList()
                        .map { it.toUserAnalytics() }
                }
            }
        }

    override fun search(query: DialogReportQuery): DialogReportQueryResult =
        runBlocking {
            with(query) {
                val applicationsIds = getApplicationIds(query.namespace, query.nlpModel).filter { it.isNotEmpty() }
                if (applicationsIds.isEmpty()) {
                    DialogReportQueryResult(0)
                } else {
                    val requestedDialogId = dialogId
                    if (requestedDialogId != null) {
                        // When a single dialog is requested, only the applicationId filter is applied
                        val dialog =
                            dialogCol
                                .findOne(
                                    and(
                                        DialogCol::_id eq requestedDialogId.toId(),
                                        DialogCol::applicationIds `in` applicationsIds,
                                        DialogCol::namespace eq namespace,
                                    ),
                                )?.toDialogReport(query.evaluableActionsOnly)

                        dialog?.let(::listOf).orEmpty().let {
                            DialogReportQueryResult(1, 0, 1, it)
                        }
                    } else {
                        val queryDialogIds = query.dialogIds
                        val queryText = query.text
                        val dialogIds =
                            when {
                                !queryDialogIds.isNullOrEmpty() -> {
                                    queryDialogIds.map { it.toId<Dialog>() }.toSet()
                                }

                                queryText.isNullOrBlank() -> {
                                    emptySet()
                                }

                                query.exactMatch -> {
                                    dialogTextCol
                                        .find(Text eq textKey(queryText.trim()))
                                        .toList()
                                        .map { it.dialogId }
                                        .toSet()
                                }

                                else -> {
                                    dialogTextCol
                                        .find(Text.regex(textKey(queryText.trim()), "i"))
                                        .toList()
                                        .map { it.dialogId }
                                        .toSet()
                                }
                            }
                        if (dialogIds.isEmpty() && !query.text.isNullOrBlank()) {
                            DialogReportQueryResult(0, 0, 0, emptyList())
                        } else {
                            val filter =
                                and(
                                    DialogCol_.ApplicationIds `in` applicationsIds,
                                    Namespace eq query.namespace,
                                    if (query.playerId != null || query.displayTests) null else Test eq false,
                                    query.playerId?.let { PlayerIds.id eq it.id },
                                    if (dialogIds.isEmpty()) null else _id `in` dialogIds,
                                    connectorType?.let { Stories.actions.state.targetConnectorType.id eq it.id },
                                    if (query.intentName.isNullOrBlank()) null else Stories.currentIntent.name_ eq query.intentName,
                                    if (query.ratings.isNotEmpty()) DialogCol_.Rating `in` query.ratings.toSet() else null,
                                    if (query.applicationId.isNullOrBlank()) {
                                        null
                                    } else {
                                        DialogCol_.ApplicationIds `in`
                                            setOf(
                                                query.applicationId,
                                            )
                                    },
                                    if (query.feedback != null) eq("stories.actions.botMetadata.feedback.vote", query.feedback) else null,
                                    if (query.ragAnswerStatus != null) eq("stories.actions.ragDebug.answer.status", query.ragAnswerStatus) else null,
                                    if (query.isGenAiRagDialog == true) Stories.actions.botMetadata.isGenAiRagAnswer eq true else null,
                                    if (query.withAnnotations == true) Stories.actions.annotation.state `in` BotAnnotationState.entries else null,
                                    if (query.annotationStates.isNotEmpty()) Stories.actions.annotation.state `in` query.annotationStates else null,
                                    if (query.annotationReasons.isNotEmpty()) Stories.actions.annotation.reason `in` query.annotationReasons else null,
                                    if (annotationCreationDateFrom == null) {
                                        null
                                    } else {
                                        Stories.actions.annotation.creationDate gte annotationCreationDateFrom?.toInstant()
                                    },
                                    if (annotationCreationDateTo == null) {
                                        null
                                    } else {
                                        Stories.actions.annotation.creationDate lte annotationCreationDateTo?.toInstant()
                                    },
                                    buildDialogActivityFilter(
                                        query.dialogActivityFrom,
                                        query.dialogActivityTo,
                                    ),
                                    if (query.evaluableActionsOnly) buildEvaluableActionsFilter() else null,
                                )
                            logger.debug { "dialog search query: $filter" }
                            val c = dialogCol.withReadPreference(secondaryPreferred())
                            val count = c.countDocuments(filter, defaultCountOptions)
                            val list =
                                if (query.random) {
                                    if (count > 0) {
                                        c
                                            .aggregate<DialogCol>(
                                                listOf(
                                                    match(filter),
                                                    sample(size.coerceAtLeast(1)),
                                                ),
                                            ).toList()
                                            .map { it.toDialogReport(query.evaluableActionsOnly) }
                                    } else {
                                        emptyList()
                                    }
                                } else if (count > start) {
                                    val sortBson =
                                        when {
                                            annotationSort != null -> {
                                                if (annotationSort == SortDirection.ASC) {
                                                    ascending(Stories.actions.annotation.lastUpdateDate)
                                                } else {
                                                    descending(Stories.actions.annotation.lastUpdateDate)
                                                }
                                            }

                                            dialogSort != null -> {
                                                if (dialogSort == SortDirection.ASC) {
                                                    orderBy(mapOf(Stories.actions.date to true))
                                                } else {
                                                    orderBy(mapOf(Stories.actions.date to false))
                                                }
                                            }

                                            // If no filter is specified, we keep default filtering
                                            else -> {
                                                descending(LastUpdateDate)
                                            }
                                        }
                                    c
                                        .find(filter)
                                        .skip(start.toInt())
                                        .limit(size)
                                        .sort(sortBson)
                                        .toList()
                                        .map { it.toDialogReport(query.evaluableActionsOnly) }
                                } else {
                                    emptyList()
                                }
                            val result =
                                if (query.random) {
                                    DialogReportQueryResult(count, 0L, list.size.toLong(), list)
                                } else {
                                    DialogReportQueryResult(count, start, start + list.size, list)
                                }
                            result
                        }
                    }
                }
            }
        }

    override fun searchAnnotations(query: AnnotationReportQuery): AnnotationReportQueryResult =
        runBlocking {
            val applicationIds = getApplicationIds(query.namespace, query.nlpModel).filter { it.isNotEmpty() }.toSet()
            if (applicationIds.isEmpty() || query.annotationStates.isEmpty()) {
                AnnotationReportQueryResult(total = 0, start = query.start, end = query.start)
            } else {
                val c = dialogCol.withReadPreference(secondaryPreferred())
                val total =
                    c
                        .aggregate<Document>(
                            AnnotationReportAggregation.countPipeline(
                                query.namespace,
                                applicationIds,
                                query.annotationStates,
                                query.annotationReasons,
                            ),
                        ).firstOrNull()
                        ?.getInteger("total")
                        ?.toLong() ?: 0L
                val annotations =
                    if (total > query.start) {
                        c
                            .aggregate<AnnotationReportAggregation.AnnotationReportCol>(
                                AnnotationReportAggregation.pagePipeline(
                                    query.namespace,
                                    applicationIds,
                                    query.annotationStates,
                                    query.annotationReasons,
                                    query.start,
                                    query.size,
                                ),
                            ).toList()
                            .map { it.toReport() }
                    } else {
                        emptyList()
                    }
                AnnotationReportQueryResult(
                    total = total,
                    start = query.start,
                    end = query.start + annotations.size,
                    annotations = annotations,
                )
            }
        }

    override fun intents(
        namespace: String,
        nlpModel: String,
    ): Set<String> =
        runBlocking {
            val applicationsIds = getApplicationIds(namespace, nlpModel)

            dialogCol
                .distinct(
                    Stories.actions.state.intent as KProperty1<DialogCol, String>,
                    and(DialogCol_.ApplicationIds `in` applicationsIds.filter { it.isNotEmpty() }),
                ).toList()
                .filterNotNullTo(mutableSetOf())
        }

    override fun findBotDialogStats(query: DialogReportQuery): RatingReportQueryResult? =
        runBlocking {
            val applicationsIds = getApplicationIds(query.namespace, query.nlpModel)
            val matchConditions =
                and(
                    DialogCol_.ApplicationIds `in` applicationsIds.filter { it.isNotEmpty() },
                    Namespace eq query.namespace,
                    Test eq false,
                    DialogCol_.Rating `in` setOf(1, 2, 3, 4, 5),
                )
            val dialogRatingGroup =
                group(
                    DialogCol_.Rating from DialogCol_.Rating,
                    ParseRequestSatisfactionStatCol_.Count sum 1,
                    ParseRequestSatisfactionStatCol_.Rating avg ParseRequestSatisfactionStatCol_.Rating,
                )
            val dialogColAggregation =
                dialogCol.aggregate<ParseRequestSatisfactionStatCol>(match(matchConditions), dialogRatingGroup)
            val ratingStats = dialogColAggregation.toList()
            val dialogRatings = ratingStats.map { DialogRating(it.rating, it.count) }
            if (ratingStats.isNotEmpty()) {
                val nb = ratingStats.sumOf { it.count.toLong() }
                val avg = ratingStats.sumOf { it.count * it.rating } / nb
                RatingReportQueryResult(avg, nb.toInt(), dialogRatings)
            } else {
                null
            }
        }

    override fun getDialog(id: Id<Dialog>): DialogReport? =
        runBlocking {
            dialogCol.findOneById(id)?.toDialogReport()
        }

    override fun findByDialogByIds(ids: Set<Id<Dialog>>): Set<DialogReport> =
        runBlocking {
            dialogCol
                .find(_id `in` ids)
                .toList()
                .mapTo(mutableSetOf()) { it.toDialogReport() }
        }

    override suspend fun getClientDialogs(
        namespace: String,
        clientId: String,
        storyDefinitionProvider: (String) -> StoryDefinition,
    ): List<Dialog> {
        val ids = clientIdCol.findOneById(clientId)?.userIds ?: emptySet()
        return if (ids.isEmpty()) {
            emptyList()
        } else {
            dialogCol
                .find(PlayerIds.id `in` ids, Namespace eq namespace)
                .descendingSort(LastUpdateDate)
                .toList()
                .map { it.toDialog(storyDefinitionProvider) }
        }
    }

    override suspend fun getDialogsUpdatedFrom(
        namespace: String,
        from: Instant,
        storyDefinitionProvider: (String) -> StoryDefinition,
    ): List<Dialog> =
        dialogCol
            .find(and(LastUpdateDate gt from, Namespace eq namespace))
            .toList()
            .map { it.toDialog(storyDefinitionProvider) }

    private suspend fun addSnapshot(dialog: Dialog): SnapshotCol {
        val snapshot = Snapshot(dialog)
        snapshotCol.updateOneById(
            dialog.id,
            combine(
                push(SnapshotCol::snapshots, snapshot),
                setValue(SnapshotCol::lastUpdateDate, now()),
            ),
            upsert(),
        )
        return snapshotCol.findOneById(dialog.id) ?: SnapshotCol(dialog.id, listOf(snapshot))
    }

    private suspend fun addArchivedValues(dialog: Dialog) {
        dialog.state.entityValues.values
            .filter { it.hasBeanUpdatedInBus }
            .forEach {
                logger.debug { "save archived values for $it" }
                archivedEntityValuesCol.save(ArchivedEntityValuesCol(it.previousValues, it.stateValueId))
            }
    }

    override suspend fun getSnapshots(dialogId: Id<Dialog>): List<Snapshot> =
        try {
            snapshotCol.findOneById(dialogId)?.snapshots ?: emptyList()
        } catch (e: Exception) {
            logger.error(e)
            emptyList()
        }

    override suspend fun getLastStoryId(
        namespace: String,
        playerId: PlayerId,
    ): String? =
        try {
            loadLastValidDialogCol(namespace, playerId)?.stories?.lastOrNull()?.storyDefinitionId
        } catch (e: Exception) {
            logger.error(e)
            null
        }

    override fun findAnnotation(
        dialogId: String,
        actionId: String,
    ): BotAnnotation? =
        runBlocking {
            dialogCol
                .findOneById(dialogId)
                ?.stories
                ?.firstNotNullOfOrNull { story -> story.actions.find { it.id.toString() == actionId }?.annotation }
        }

    override fun insertAnnotation(
        dialogId: String,
        actionId: String,
        annotation: BotAnnotation,
    ) {
        runBlocking {
            dialogCol
                .findOneById(dialogId)
                ?.takeIf { dialog ->
                    dialog.stories.any { story ->
                        story.actions
                            .find { it.id.toString() == actionId }
                            ?.also { it.annotation = annotation } != null
                    }
                }?.let { dialogCol.save(it) }
                ?: logger.warn("Action with ID $actionId not found in dialog $dialogId")
        }
    }

    override fun annotationExists(
        dialogId: String,
        actionId: String,
    ): Boolean =
        runBlocking {
            dialogCol
                .findOneById(dialogId)
                ?.stories
                ?.any { story -> story.actions.any { it.id.toString() == actionId && it.annotation != null } }
                ?: false
        }

    override fun addAnnotationEvent(
        dialogId: String,
        actionId: String,
        event: BotAnnotationEvent,
    ) {
        runBlocking {
            dialogCol.findOneById(dialogId)?.let { dialog ->
                dialog.stories
                    .firstNotNullOfOrNull { story ->
                        story.actions.find { it.id.toString() == actionId }?.annotation
                    }?.apply {
                        events.add(event)
                        lastUpdateDate = Instant.now()
                        dialogCol.save(dialog)
                    } ?: logger.warn("Action $actionId or annotation not found in dialog $dialogId")
            } ?: logger.warn("Dialog with ID $dialogId not found")
        }
    }

    override fun getAnnotationEvent(
        dialogId: String,
        actionId: String,
        eventId: String,
    ): BotAnnotationEvent? =
        runBlocking {
            dialogCol
                .findOneById(dialogId)
                ?.stories
                ?.firstNotNullOfOrNull { story ->
                    story.actions
                        .find { it.id.toString() == actionId }
                        ?.annotation
                        ?.events
                        ?.find { it.eventId.toString() == eventId }
                }
        }

    override fun updateAnnotationEvent(
        dialogId: String,
        actionId: String,
        eventId: String,
        updatedEvent: BotAnnotationEvent,
    ) {
        runBlocking {
            dialogCol.findOneById(dialogId)?.let { dialog ->
                dialog.stories
                    .firstNotNullOfOrNull { story ->
                        story.actions.find { it.id.toString() == actionId }?.annotation
                    }?.let { annotation ->
                        annotation.events
                            .indexOfFirst { it.eventId.toString() == eventId }
                            .takeIf { it != -1 }
                            ?.let { index ->
                                annotation.events[index] = updatedEvent
                                dialogCol.save(dialog)
                            } ?: logger.warn("Event $eventId not found")
                    } ?: logger.warn("Action $actionId or annotation not found in dialog $dialogId")
            } ?: logger.warn("Dialog with ID $dialogId not found")
        }
    }

    override fun deleteAnnotationEvent(
        dialogId: String,
        actionId: String,
        eventId: String,
    ) {
        runBlocking {
            dialogCol.findOneById(dialogId)?.let { dialog ->
                dialog.stories
                    .firstNotNullOfOrNull { story ->
                        story.actions.find { it.id.toString() == actionId }?.annotation
                    }?.let { annotation ->
                        if (annotation.events.removeIf { it.eventId.toString() == eventId && it.type == BotAnnotationEventType.COMMENT }) {
                            dialogCol.save(dialog)
                        } else {
                            logger.warn("Event $eventId not found or not a comment in annotation for action $actionId")
                        }
                    } ?: logger.warn("Action $actionId or annotation not found in dialog $dialogId")
            } ?: logger.warn("Dialog with ID $dialogId not found")
        }
    }

    override suspend fun getArchivedEntityValues(
        stateValueId: Id<EntityStateValue>,
        oldActionsMap: Map<Id<Action>, Action>,
    ): List<ArchivedEntityValue> {
        logger.debug { "load archived values for $stateValueId" }
        return try {
            archivedEntityValuesCol
                .findOneById(stateValueId)
                ?.values
                ?.map { it.toArchivedEntityValue(oldActionsMap) }
                ?: emptyList()
        } catch (e: Exception) {
            logger.error(e)
            emptyList()
        }
    }

    /**
     * Counts the number of actions in the bot stories that have received a specific feedback vote.
     *
     * This function filters actions by:
     *  - bot player type (`"bot"`)
     *  - feedback vote matching the provided [vote]
     *  - optional date range between [fromDate] and [toDate]
     *
     * @param namespace the namespace to search in.
     * @param applicationIds the set of application IDs.
     * @param fromDate optional start date (inclusive).
     * @param toDate optional end date (inclusive).
     * @param vote the [FeedbackVote] to filter actions by.
     *
     * @return Counts grouped by applicationId
     */
    fun countFeedbackActions(
        namespace: String,
        applicationIds: Set<String>,
        fromDate: ZonedDateTime? = null,
        toDate: ZonedDateTime? = null,
        vote: FeedbackVote,
    ): List<CountResult> {
        val filters =
            mutableListOf<Bson>(
                eq("stories.actions.playerId.type", "bot"),
                eq("stories.actions.botMetadata.feedback.vote", vote.name),
            )
        applyDateFilters(filters, fromDate, toDate)

        return runBlocking { buildAndExecuteCountPipeline(namespace, applicationIds, filters) }
    }

    /**
     * Builds the MongoDB filters used to count user actions.
     *
     * This method centralizes all common filtering logic:
     * - filters only user actions
     * - applies optional date range filtering
     * - excludes GenAI RAG stories when requested
     * - filters by intent type (KNOWN / UNKNOWN / all)
     *
     * @param fromDate optional start date (inclusive)
     * @param toDate optional end date (inclusive)
     * @param intentType filter on intent classification
     * @param includeGenAIRag whether GenAI RAG actions should be included
     *
     * @return list of MongoDB Bson filters to apply in aggregation pipelines
     */

    private fun buildUserActionFilters(
        fromDate: ZonedDateTime?,
        toDate: ZonedDateTime?,
        intentType: IntentTypeEnum,
        includeGenAIRag: Boolean,
    ): List<Bson> {
        val filters =
            mutableListOf<Bson>(
                eq("stories.actions.playerId.type", "user"),
            )
        applyDateFilters(filters, fromDate, toDate)

        if (!includeGenAIRag) {
            filters += not(eq("stories.storyDefinitionId", RAG_STORY_NAME))
        }

        when (intentType) {
            IntentTypeEnum.UNKNOWN -> {
                filters += eq("stories.actions.state.intent", "unknown")
            }

            IntentTypeEnum.KNOWN -> {
                filters += not(eq("stories.actions.state.intent", "unknown"))
            }

            else -> {}
        }

        return filters
    }

    /**
     * Counts user actions grouped by applicationId and day.
     *
     * Each action is aggregated per application and per calendar day
     * (based on action timestamp truncated to day precision in Europe/Paris timezone).
     *
     * @param namespace the namespace
     * @param applicationIds the set of application configurations to include
     * @param fromDate optional start date (inclusive)
     * @param toDate optional end date (inclusive)
     * @param intentType filter on intent classification (KNOWN / UNKNOWN / all)
     * @param includeGenAIRag whether to include GenAI RAG user actions
     *
     * @return counts grouped by applicationId and date (yyyy-MM-dd)
     */
    fun countUserActionsByDate(
        namespace: String,
        applicationIds: Set<String>,
        fromDate: ZonedDateTime? = null,
        toDate: ZonedDateTime? = null,
        intentType: IntentTypeEnum,
        includeGenAIRag: Boolean,
    ): List<CountByDateResult> {
        val filters =
            buildUserActionFilters(
                fromDate = fromDate,
                toDate = toDate,
                intentType = intentType,
                includeGenAIRag = includeGenAIRag,
            )

        return runBlocking {
            buildAndExecuteCountByDatePipeline(
                namespace,
                applicationIds,
                filters,
            )
        }
    }

    /**
     * Counts user actions within dialogs for a given namespace and set of applications.
     *
     * Aggregation is performed per applicationId without date grouping.
     *
     * @param namespace the namespace
     * @param applicationIds the set of application configurations
     * @param fromDate optional start date (inclusive)
     * @param toDate optional end date (inclusive)
     * @param intentType filter on intent classification (KNOWN / UNKNOWN / all)
     * @param includeGenAIRag whether to include GenAI RAG user actions in the count
     *
     * @return counts grouped by applicationId
     */
    fun countUserActions(
        namespace: String,
        applicationIds: Set<String>,
        fromDate: ZonedDateTime? = null,
        toDate: ZonedDateTime? = null,
        intentType: IntentTypeEnum,
        includeGenAIRag: Boolean,
    ): List<CountResult> {
        val filters =
            buildUserActionFilters(
                fromDate = fromDate,
                toDate = toDate,
                intentType = intentType,
                includeGenAIRag = includeGenAIRag,
            )

        return runBlocking {
            buildAndExecuteCountPipeline(
                namespace,
                applicationIds,
                filters,
            )
        }
    }

    /**
     * Counts a user RAG actions within dialogs for a given namespace and set of applications.
     *
     * @param namespace the namespace
     * @param applicationIds the set of application configuration.
     * @param fromDate optional start date (inclusive).
     * @param toDate optional end date (inclusive).
     *
     * @return Counts grouped by applicationId
     */
    fun countUserRAGActions(
        namespace: String,
        applicationIds: Set<String>,
        fromDate: ZonedDateTime? = null,
        toDate: ZonedDateTime? = null,
    ): List<CountResult> {
        val filters =
            mutableListOf<Bson>(
                eq("stories.actions.playerId.type", "user"),
                eq("stories.storyDefinitionId", RAG_STORY_NAME),
            )
        applyDateFilters(filters, fromDate, toDate)

        return runBlocking { buildAndExecuteCountPipeline(namespace, applicationIds, filters) }
    }

    private fun buildCountPipeline(
        namespace: String,
        applicationIds: Set<String>,
        filters: List<Bson>,
    ): List<Bson> =
        listOf(
            match(
                and(
                    DialogCol::namespace eq namespace,
                    DialogCol::applicationIds `in` applicationIds,
                ),
            ),
            unwind("\$stories"),
            unwind("\$stories.actions"),
            match(and(filters)),
            group("\$stories.actions.applicationId", sum("total", 1L)),
        )

    private suspend fun buildAndExecuteCountPipeline(
        namespace: String,
        applicationIds: Set<String>,
        filters: List<Bson>,
    ): List<CountResult> {
        val pipeline = buildCountPipeline(namespace, applicationIds, filters)
        val result = dialogCol.aggregate<CountResult>(pipeline).toList()
        val resultByAppId =
            applicationIds.map { appId ->
                result.find { it.applicationId == appId } ?: CountResult(appId, 0)
            }
        return resultByAppId
    }

    private fun buildCountByDatePipeline(
        namespace: String,
        applicationIds: Set<String>,
        filters: List<Bson>,
    ): List<Bson> =
        listOf(
            match(
                and(
                    DialogCol::namespace eq namespace,
                    DialogCol::applicationIds `in` applicationIds,
                ),
            ),
            unwind("\$stories"),
            unwind("\$stories.actions"),
            match(and(filters)),
            group(
                Document(
                    "applicationId",
                    "\$stories.actions.applicationId",
                ).append(
                    "date",
                    Document(
                        "\$dateTrunc",
                        Document("date", "\$stories.actions.date")
                            .append("unit", "day")
                            .append("timezone", "Europe/Paris"),
                    ),
                ),
                sum("total", 1L),
            ),
            project(
                Document()
                    .append("applicationId", "\$_id.applicationId")
                    .append(
                        "date",
                        Document(
                            "\$dateToString",
                            Document("format", "%Y-%m-%d")
                                .append("date", "\$_id.date")
                                .append("timezone", "Europe/Paris"),
                        ),
                    ).append("total", "\$total"),
            ),
        )

    private suspend fun buildAndExecuteCountByDatePipeline(
        namespace: String,
        applicationIds: Set<String>,
        filters: List<Bson>,
    ): List<CountByDateResult> {
        val pipeline = buildCountByDatePipeline(namespace, applicationIds, filters)
        return dialogCol.aggregate<CountByDateResult>(pipeline).toList()
    }

    private fun applyDateFilters(
        filters: MutableList<Bson>,
        fromDate: ZonedDateTime?,
        toDate: ZonedDateTime?,
    ) {
        fromDate?.let { filters += gte("stories.actions.date", it.toInstant()) }
        toDate?.let { filters += lte("stories.actions.date", it.toInstant()) }
    }

    /**
     * Builds a filter for dialogs that had activity during the specified period.
     *
     * A dialog is included if:
     * - At least one action exists with date >= activityFrom (if set)
     * - At least one action exists with date <= activityTo (if set)
     *
     * Note: These conditions can be satisfied by different actions.
     * Both bounds are inclusive.
     *
     * @param activityFrom optional start date filter (inclusive)
     * @param activityTo optional end date filter (inclusive)
     * @return Bson filter expression, or null if both dates are null
     */
    private fun buildDialogActivityFilter(
        activityFrom: ZonedDateTime?,
        activityTo: ZonedDateTime?,
    ): Bson? {
        val conditions =
            listOfNotNull(
                activityFrom?.let { Stories.actions.date gte it.toInstant() },
                activityTo?.let { Stories.actions.date lte it.toInstant() },
            )
        return if (conditions.isEmpty()) null else and(conditions)
    }

    /**
     * Builds a filter for dialogs that contain at least one evaluable bot action.
     * Evaluable actions: Choice, Attachment, Location; Sentence/SentenceWithFootnotes with non-blank text; excludes Debug.
     * If performance becomes an issue, consider adding a multikey index on stories.actions.type and stories.actions.playerId.type.
     */
    private fun buildEvaluableActionsFilter(): Bson =
        elemMatch(
            "stories",
            elemMatch(
                "actions",
                filtersAnd(
                    eq("playerId.type", "bot"),
                    filtersOr(
                        eq("type", "choice"),
                        eq("type", "attachment"),
                        eq("type", "location"),
                        filtersAnd(
                            `in`("type", listOf("sentence", "sentenceWithFootnotes")),
                            filtersRegex("text", "\\S"),
                        ),
                    ),
                ),
            ),
        )

    override fun calculateDialogUsage(query: DialogStatsQuery): DialogUsageStats {
        val applicationIds =
            getConfigurationsByNamespaceAndNlpModel(query.namespace, query.applicationName)
                .map { it.applicationId }
                .toSet()
        if (applicationIds.isEmpty()) return DialogUsageStats()
        return runBlocking {
            val rows = dialogCol.aggregate<Document>(DialogUsageAggregation.pipeline(query, applicationIds)).toList()
            DialogUsageAggregation.result(rows)
        }
    }

    /**
     * Calculates dialog statistics for a given [DialogStatsQuery].
     *
     * This method aggregates user and bot actions over a time range and returns
     * them in a structured [DialogStatsQueryResult].
     *
     * **RAG (Retrieval-Augmented Generation)** is treated separately to distinguish
     * classical intent-based dialog from LLM-based dialog generation.
     *
     */
    override fun calculateDialogStats(query: DialogStatsQuery): DialogStatsQueryResult {
        // Get all applicationId matching the query namespace and application name.
        val applicationIds =
            getConfigurationsByNamespaceAndNlpModel(
                namespace = query.namespace,
                nlpModel = query.applicationName,
            ).map { it.applicationId }.toSet()

        // Get all user actions, including GenAI RAG interactions (by applicationId and date).
        val allUserActionsByDate =
            countUserActionsByDate(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
                intentType = IntentTypeEnum.ALL,
                includeGenAIRag = true,
            )

        val allUserActions = allUserActionsByDate.toCountResults()

        // Get all user actions, excluding GenAI RAG interactions.
        val allUserActionsExceptRag =
            countUserActions(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
                intentType = IntentTypeEnum.ALL,
                includeGenAIRag = false,
            )

        // Get all user action sent to AI RAG.
        val allUserRagActions =
            countUserRAGActions(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
            )

        // Get user actions with a known intent, excluding RAG.
        val allUserActionsOnlyKnownIntent =
            countUserActions(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
                intentType = IntentTypeEnum.KNOWN,
                includeGenAIRag = false,
            )

        // Get user actions with unknown intent, including RAG.
        val allUserActionsOnlyUnknownIntentWithAIGenRag =
            countUserActions(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
                intentType = IntentTypeEnum.UNKNOWN,
                includeGenAIRag = true,
            )

        // Get user actions with unknown intent, excluding RAG.
        val allUserActionsOnlyUnknownIntentExceptAIGenRag =
            countUserActions(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
                intentType = IntentTypeEnum.UNKNOWN,
                includeGenAIRag = false,
            )

        val allFeedbackUp =
            countFeedbackActions(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
                vote = FeedbackVote.UP,
            )

        val allFeedbackDown =
            countFeedbackActions(
                namespace = query.namespace,
                applicationIds = applicationIds,
                fromDate = query.from,
                toDate = query.to,
                vote = FeedbackVote.DOWN,
            )

        return DialogStatsQueryResult(
            allUserActions = allUserActions,
            allUserActionsByDate = allUserActionsByDate,
            allUserActionsExceptRag = allUserActionsExceptRag,
            allUserRagActions = allUserRagActions,
            knownIntentUserActions = allUserActionsOnlyKnownIntent,
            unknownIntentUserActions = allUserActionsOnlyUnknownIntentWithAIGenRag,
            unknownIntentUserActionsExceptRag = allUserActionsOnlyUnknownIntentExceptAIGenRag,
            allFeedbackUp = allFeedbackUp,
            allFeedbackDown = allFeedbackDown,
        )
    }

    fun List<CountByDateResult>.toCountResults(): List<CountResult> =
        groupBy { it.applicationId }
            .map { (applicationId, results) ->
                CountResult(
                    applicationId = applicationId,
                    total = results.sumOf { it.total },
                )
            }
}
