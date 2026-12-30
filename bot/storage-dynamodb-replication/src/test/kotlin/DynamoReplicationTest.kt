/*
 * Copyright (C) 2017/2025 SNCF Connect & Tech
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.tock.storage.dynamodb.replication

import ai.tock.bot.admin.answer.AnswerConfigurationType
import ai.tock.bot.admin.bot.BotApplicationConfigurationDAO
import ai.tock.bot.admin.bot.BotConfiguration
import ai.tock.bot.admin.story.StoryDefinitionConfiguration
import ai.tock.bot.admin.story.StoryDefinitionConfigurationDAO
import ai.tock.bot.connector.ConnectorMessage
import ai.tock.bot.connector.ConnectorType
import ai.tock.bot.definition.BotDefinition
import ai.tock.bot.definition.IntentWithoutNamespace
import ai.tock.bot.definition.StoryDefinition
import ai.tock.bot.definition.story
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.dialog.Dialog
import ai.tock.bot.engine.dialog.Story
import ai.tock.bot.engine.feature.FeatureDAO
import ai.tock.bot.engine.feature.FeatureState
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.bot.engine.user.UserTimeline
import ai.tock.bot.engine.user.UserTimelineDAO
import ai.tock.bot.mongo.DialogCol
import ai.tock.bot.mongo.DialogDataLoader
import ai.tock.bot.mongo.MONGO_DATABASE
import ai.tock.bot.mongo.botMongoModule
import ai.tock.nlp.front.service.storage.ClassifiedSentenceDAO
import ai.tock.nlp.front.shared.config.ApplicationDefinition
import ai.tock.nlp.front.shared.config.Classification
import ai.tock.nlp.front.shared.config.ClassifiedSentence
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.inbox
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.validated
import ai.tock.nlp.front.shared.config.SentencesQuery
import ai.tock.nlp.front.shared.monitoring.ParseRequestLog
import ai.tock.nlp.front.shared.parser.ParseQuery
import ai.tock.nlp.front.shared.parser.QueryContext
import ai.tock.nlp.front.storage.dynamodb.ClassifiedSentenceDynamoDAO
import ai.tock.nlp.front.storage.dynamodb.DynamoApplicationRuntimeConfiguration
import ai.tock.nlp.front.storage.dynamodb.ParseRequestLogDynamoDAO
import ai.tock.nlp.front.storage.mongo.frontMongoModule
import ai.tock.shared.getDatabase
import ai.tock.shared.injector
import ai.tock.shared.provide
import ai.tock.shared.sharedTestModule
import ai.tock.shared.tockInternalInjector
import ai.tock.storage.dynamodb.BotApplicationConfigurationDynamoDAO
import ai.tock.storage.dynamodb.DynamoStore
import ai.tock.storage.dynamodb.FeatureDynamoDAO
import ai.tock.storage.dynamodb.I18nDynamoDAO
import ai.tock.storage.dynamodb.PublicationManifest
import ai.tock.storage.dynamodb.StoryDefinitionConfigurationDynamoDAO
import ai.tock.storage.dynamodb.UserTimelineDynamoDAO
import ai.tock.translator.I18nDAO
import ai.tock.translator.I18nLabel
import ai.tock.translator.I18nLabelStat
import ai.tock.translator.I18nLocalizedLabel
import ai.tock.translator.UserInterfaceType.textChat
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import com.github.salomonbrys.kodein.bind
import com.github.salomonbrys.kodein.instance
import com.github.salomonbrys.kodein.provider
import com.mongodb.kotlin.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.litote.kmongo.Id
import org.litote.kmongo.eq
import org.litote.kmongo.findOne
import org.litote.kmongo.findOneById
import org.litote.kmongo.getCollection
import org.litote.kmongo.newId
import org.litote.kmongo.toId
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import software.amazon.awssdk.services.dynamodb.model.BillingMode
import software.amazon.awssdk.services.dynamodb.model.DescribeStreamRequest
import software.amazon.awssdk.services.dynamodb.model.DescribeStreamResponse
import software.amazon.awssdk.services.dynamodb.model.GetRecordsRequest
import software.amazon.awssdk.services.dynamodb.model.GetRecordsResponse
import software.amazon.awssdk.services.dynamodb.model.GetShardIteratorRequest
import software.amazon.awssdk.services.dynamodb.model.GetShardIteratorResponse
import software.amazon.awssdk.services.dynamodb.model.KeyType
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.ServiceLoader
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A custom message of a connector, stored apart from the dialog. */
data class ReplicatedConnectorMessage(
    val payload: String,
) : ConnectorMessage {
    override val connectorType: ConnectorType = ConnectorType("test")
}

/**
 * The replication of the writes of the serverless runtime (DynamoDB Local) to the MongoDB of the admin.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DynamoReplicationTest {
    private val dynamo = GenericContainer("amazon/dynamodb-local:2.6.1").withExposedPorts(8000).waitingFor(Wait.forListeningPort())

    private val bot = PlayerId("bot", PlayerType.bot)
    private val greetings: StoryDefinition = story("greetings") {}
    private val botDefinition: BotDefinition = mockk(relaxed = true) { every { namespace } returns "app" }

    private lateinit var replication: DynamoReplication

    private val database: MongoDatabase get() = injector.provide(MONGO_DATABASE)
    private val timelines: UserTimelineDAO get() = injector.provide()
    private val labels: I18nDAO get() = injector.provide()
    private val stories: StoryDefinitionConfigurationDAO get() = injector.provide()
    private val features: FeatureDAO get() = injector.provide()
    private val sentences: ClassifiedSentenceDAO get() = injector.provide()

    @BeforeAll
    fun start() {
        dynamo.start()
        System.setProperty("tock_dynamodb_endpoint", "http://${dynamo.host}:${dynamo.getMappedPort(8000)}")
        System.setProperty("aws.accessKeyId", "x")
        System.setProperty("aws.secretAccessKey", "x")
        System.setProperty("tock_bot_encrypted_flags", "test1,test2")
        System.setProperty("tock_encrypt_pass", "dev")
        tockInternalInjector = KodeinInjector()
        tockInternalInjector.inject(
            Kodein {
                import(sharedTestModule)
                import(botMongoModule)
                import(frontMongoModule)
            },
        )
        replication = newReplication()
    }

    private fun newReplication() =
        DynamoReplication(
            database,
            injector.provide<BotApplicationConfigurationDAO>(),
            stories,
            features,
            labels,
            injector.provide<ai.tock.bot.admin.indicators.IndicatorDAO>(),
            Duration.ofHours(1),
            NlpTargets(sentences, injector.provide()),
        )

    /** The page after the last one read by the previous poll may be empty: the next poll reads the new records. */
    private fun DynamoReplication.replicateAll(): Int = replicate() + replicate()

    private fun newUser() = PlayerId("user_${UUID.randomUUID()}", PlayerType.user)

    private fun timelineWithDialog(player: PlayerId): UserTimeline {
        val timeline = UserTimeline(player)
        val dialog = Dialog(setOf(player, bot))
        val story = Story(greetings, greetings.mainIntent())
        story.actions += SendSentence(player, "connector", bot, "hello")
        story.actions += SendSentence(bot, "connector", player, null, mutableListOf<ConnectorMessage>(ReplicatedConnectorMessage("custom")))
        dialog.stories += story
        timeline.dialogs += dialog
        return timeline
    }

    @Test
    fun `GIVEN a dialog of the runtime WHEN it is replicated THEN the Studio reads it from MongoDB, with its custom messages, snapshots and text`() {
        val user = newUser()
        val timeline = timelineWithDialog(user)
        runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }

        assertTrue(replication.replicateAll() > 0)

        val dialogId = timeline.currentDialog!!.id
        val loaded = runBlocking { timelines.loadWithLastValidDialog("app", user) { greetings } }
        val dialog = assertNotNull(loaded.currentDialog)
        assertEquals(dialogId, dialog.id)
        val actions = dialog.stories.single().actions
        assertEquals("hello", (actions[0] as SendSentence).stringText)
        assertEquals(listOf<ConnectorMessage>(ReplicatedConnectorMessage("custom")), (actions[1] as SendSentence).messages)
        assertEquals(1, runBlocking { timelines.getSnapshots(dialogId) }.size)
        assertNotNull(database.getCollection<DialogTextDocument>("dialog_text").findOne(DialogTextDocument::dialogId eq dialogId))
        // the document is the one of the runtime (MongoDB stores the dates in milliseconds)
        val runtimeDocument = assertNotNull(UserTimelineDynamoDAO.loadDialogDocument(dialogId.toString())).first
        assertEquals(
            runtimeDocument.copy(lastUpdateDate = runtimeDocument.lastUpdateDate.truncatedTo(ChronoUnit.MILLIS)),
            database.getCollection<DialogCol>("dialog").findOneById(dialogId),
        )
    }

    @Test
    fun `GIVEN replicated records WHEN they are given again THEN the snapshots are not duplicated`() {
        val user = newUser()
        val timeline = timelineWithDialog(user)
        runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }
        replication.replicateAll()

        // the checkpoints are lost: the records are given again
        database.getCollection<StreamCheckpoint>("dynamodb_stream_checkpoint").drop()
        replication = newReplication()
        assertTrue(replication.replicateAll() > 0)

        assertEquals(1, runBlocking { timelines.getSnapshots(timeline.currentDialog!!.id) }.size)
    }

    @Test
    fun `GIVEN a replication WHEN it restarts THEN it goes on from its checkpoints`() {
        replication.replicateAll()
        val restarted = newReplication()
        assertEquals(0, restarted.replicateAll())

        val user = newUser()
        runBlocking { UserTimelineDynamoDAO.save(timelineWithDialog(user), botDefinition) }
        assertTrue(restarted.replicateAll() > 0)
        assertNotNull(runBlocking { timelines.loadWithLastValidDialog("app", user) { greetings } }.currentDialog)
        replication = restarted
    }

    @Test
    fun `GIVEN a replicated user WHEN the runtime removes it THEN its dialogs are removed from MongoDB`() {
        val user = newUser()
        val timeline = timelineWithDialog(user)
        runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }
        replication.replicateAll()

        runBlocking { UserTimelineDynamoDAO.remove("app", user) }
        replication.replicateAll()

        assertNull(database.getCollection<DialogCol>("dialog").findOneById(timeline.currentDialog!!.id))
        assertTrue(runBlocking { timelines.loadWithLastValidDialog("app", user) { greetings } }.dialogs.isEmpty())
    }

    @Test
    fun `GIVEN the configuration created by the runtime WHEN it is replicated THEN the admin has it, without losing its own`() {
        val suffix = UUID.randomUUID().toString().take(8)
        val namespace = "ns_$suffix"
        val created = I18nLabel("${namespace}_created".toId(), namespace, "test", linkedSetOf(I18nLocalizedLabel(Locale.ENGLISH, textChat, "created", false)))
        val edited = I18nLabel("${namespace}_edited".toId(), namespace, "test", linkedSetOf(I18nLocalizedLabel(Locale.ENGLISH, textChat, "edited in the admin", true)))
        labels.save(edited)
        I18nDynamoDAO.save(created)
        I18nDynamoDAO.save(edited.copy(i18n = linkedSetOf(I18nLocalizedLabel(Locale.ENGLISH, textChat, "default of the runtime", false))))
        val builtin =
            StoryDefinitionConfiguration(
                storyId = "builtin_$suffix",
                botId = "bot_$suffix",
                intent = IntentWithoutNamespace("builtin"),
                currentType = AnswerConfigurationType.builtin,
                answers = emptyList(),
                namespace = namespace,
            )
        StoryDefinitionConfigurationDynamoDAO.createBuiltInStoriesIfNotExist(listOf(builtin))
        runBlocking { FeatureDynamoDAO.isEnabled("bot_$suffix", namespace, "category", "registered", default = true) }
        val indicator =
            ai.tock.bot.admin.indicators.Indicator(
                name = "satisfaction",
                label = "Satisfaction",
                namespace = namespace,
                botId = "bot_$suffix",
                values =
                    setOf(
                        ai.tock.bot.admin.indicators
                            .IndicatorValue("yes", "Yes"),
                    ),
            )
        ai.tock.storage.dynamodb.IndicatorDynamoDAO
            .save(indicator)
        val metric =
            ai.tock.bot.admin.indicators.metric.Metric(
                type = ai.tock.bot.admin.indicators.metric.MetricType.STORY_HANDLED,
                emitterStoryId = "builtin",
                trackedStoryId = "builtin",
                playerIds = setOf(PlayerId("user")),
                dialogId = newId(),
                applicationId = "app",
                botId = "bot_$suffix",
                namespace = namespace,
            )
        ai.tock.storage.dynamodb.MetricDynamoDAO
            .save(metric)
        val labelId = newId<I18nLabel>()
        repeat(2) { I18nDynamoDAO.incrementLabelStat(I18nLabelStat(labelId, namespace, Locale.ENGLISH, textChat, null, count = 3)) }

        replication.replicateAll()

        assertEquals(
            "created",
            labels
                .getLabelById(created._id)
                ?.i18n
                ?.single()
                ?.label,
        )
        assertEquals(
            "edited in the admin",
            labels
                .getLabelById(edited._id)
                ?.i18n
                ?.single()
                ?.label,
        )
        assertEquals(builtin, stories.getStoryDefinitionById(builtin._id))
        assertEquals(listOf("registered" to true), runBlocking { features.getFeatures("bot_$suffix", namespace) }.map { it.name to it.enabled })
        assertEquals(6, labels.getLabelStats(namespace).single().count)
        assertEquals(indicator, injector.provide<ai.tock.bot.admin.indicators.IndicatorDAO>().findByNameAndBotId("satisfaction", namespace, "bot_$suffix"))
        assertEquals(
            metric.copy(creationDate = metric.creationDate.truncatedTo(ChronoUnit.MILLIS)),
            database.getCollection<ai.tock.bot.admin.indicators.metric.Metric>("metric").findOneById(metric._id),
        )
    }

    @Test
    fun `GIVEN items published then deleted by the admin WHEN their records are replicated THEN they are not created again`() {
        val suffix = UUID.randomUUID().toString().take(8)
        val namespace = "ns_$suffix"
        val botId = "bot_$suffix"

        fun story(id: String) =
            StoryDefinitionConfiguration(
                storyId = "${id}_$suffix",
                botId = botId,
                intent = IntentWithoutNamespace(id),
                currentType = AnswerConfigurationType.builtin,
                answers = emptyList(),
                namespace = namespace,
            )

        fun label(id: String) = I18nLabel("${namespace}_$id".toId(), namespace, "test", linkedSetOf(I18nLocalizedLabel(Locale.ENGLISH, textChat, id, true)))

        fun feature(name: String) = FeatureState("category", name, true, null, null, null)
        // deleted in the admin, and the deletion is not published yet: the items are still in the manifest
        val pendingStory = story("pending")
        val pendingLabel = label("pending")
        StoryDefinitionConfigurationDynamoDAO.save(pendingStory)
        PublicationManifest.add(PublicationManifest.STORY, PublicationManifest.keyOf(pendingStory), emptyMap())
        I18nDynamoDAO.publish(pendingLabel)
        PublicationManifest.add(PublicationManifest.LABEL, PublicationManifest.keyOf(pendingLabel), emptyMap())
        runBlocking { FeatureDynamoDAO.enable(botId, namespace, "category", "pending", null, null) }
        PublicationManifest.add(PublicationManifest.FEATURE, PublicationManifest.keyOf(botId, namespace, feature("pending")), emptyMap())
        // the deletion is published: only their records remain in the stream
        val deletedStory = story("deleted")
        val deletedLabel = label("deleted")
        StoryDefinitionConfigurationDynamoDAO.save(deletedStory)
        StoryDefinitionConfigurationDynamoDAO.delete(deletedStory)
        I18nDynamoDAO.publish(deletedLabel)
        I18nDynamoDAO.deleteByNamespaceAndId(namespace, deletedLabel._id)
        val bot = BotConfiguration("deleted", botId, namespace, "nlp")
        BotApplicationConfigurationDynamoDAO.save(bot)
        BotApplicationConfigurationDynamoDAO.delete(bot)
        // created by the runtime: replicated
        val builtin = story("builtin")
        StoryDefinitionConfigurationDynamoDAO.createBuiltInStoriesIfNotExist(listOf(builtin))

        assertTrue(replication.replicateAll() > 0)

        assertEquals(listOf(builtin), stories.getStoryDefinitionsByNamespaceAndBotId(namespace, botId))
        assertEquals(emptyList(), labels.getLabels(namespace))
        assertEquals(emptyList(), runBlocking { features.getFeatures(botId, namespace) })
        assertNull(injector.provide<BotApplicationConfigurationDAO>().getBotConfigurationsByNamespaceAndNameAndBotId(namespace, "deleted", botId))
    }

    @Test
    fun `GIVEN the storages of MongoDB and DynamoDB on the classpath of the admin WHEN the dialogs are read THEN the data of their actions comes from MongoDB`() {
        assertEquals(2, ServiceLoader.load(DialogDataLoader::class.java).count())
        assertEquals("MongoDialogDataLoader", DialogDataLoader.current::class.simpleName)
    }

    /** The streams of DynamoDB Local, with [emptyPages] pages without records before the ones of each shard. */
    private class SparseStreams(
        private val emptyPages: Int,
    ) : DynamoDbStreamsClient {
        override fun serviceName(): String = "dynamodb"

        override fun close() = Unit

        override fun describeStream(request: DescribeStreamRequest): DescribeStreamResponse = DynamoStore.streamsClient.describeStream(request)

        override fun getShardIterator(request: GetShardIteratorRequest): GetShardIteratorResponse {
            val iterator = DynamoStore.streamsClient.getShardIterator(request).shardIterator()
            return GetShardIteratorResponse.builder().shardIterator("$emptyPages@$iterator").build()
        }

        override fun getRecords(request: GetRecordsRequest): GetRecordsResponse {
            val iterator = request.shardIterator().substringAfter('@')
            val remaining = request.shardIterator().substringBefore('@', "0").toInt()
            return if (remaining > 0) {
                GetRecordsResponse
                    .builder()
                    .records(emptyList())
                    .nextShardIterator("${remaining - 1}@$iterator")
                    .build()
            } else {
                DynamoStore.streamsClient.getRecords(request.toBuilder().shardIterator(iterator).build())
            }
        }
    }

    @Test
    fun `GIVEN empty pages before the records of a stream WHEN it is polled THEN the polls go on after them, until the records`() {
        I18nDynamoDAO.publish(I18nLabel("sparse".toId(), "sparse", "test", linkedSetOf()))
        val checkpoints = database.getCollection<StreamCheckpoint>("sparse_checkpoint")

        fun reader(emptyPages: Int) = DynamoStreamReader(DynamoStore.configTable, checkpoints, maxEmptyPages = 20, streams = { SparseStreams(emptyPages) }) {}

        // skipped by one poll
        assertTrue(reader(5).poll() > 0)
        checkpoints.drop()

        // more than a poll reads: the next polls go on from the last page, without any checkpoint
        val reader = reader(23)
        assertEquals(0, reader.poll())
        assertTrue((1..5).sumOf { reader.poll() } > 0)
        assertEquals(0, reader.poll(), "the records are given once")
    }

    @Test
    fun `GIVEN two instances of the admin WHEN they poll the same stream in turn THEN each record is replicated once`() {
        val checkpoints = database.getCollection<StreamCheckpoint>("instances_checkpoint")
        val replicated = mutableListOf<String>()

        fun reader() = DynamoStreamReader(DynamoStore.configTable, checkpoints) { replicated += it.dynamodb().sequenceNumber() }
        val instances = listOf(reader(), reader())
        // both of them keep an iterator on the open shard
        repeat(2) { instances.forEach { it.poll() } }
        replicated.clear()

        repeat(2) { round ->
            I18nDynamoDAO.publish(I18nLabel("instances$round".toId(), "instances", "test", linkedSetOf()))
            // DynamoDB Local gives the records one poll later
            repeat(3) { instances.forEach { it.poll() } }
        }

        assertTrue(replicated.size >= 2)
        assertEquals(replicated.distinct(), replicated)
    }

    @Test
    fun `GIVEN an instance that is replicating a table WHEN another one polls it THEN it reads nothing, until the lease is released or has expired`() {
        val checkpoints = database.getCollection<StreamCheckpoint>("lease_checkpoint")
        I18nDynamoDAO.publish(I18nLabel("lease".toId(), "lease", "test", linkedSetOf()))
        var readByOther = -1
        val other = DynamoStreamReader(DynamoStore.configTable, checkpoints) {}
        val first = DynamoStreamReader(DynamoStore.configTable, checkpoints) { if (readByOther == -1) readByOther = other.poll() }

        assertTrue(first.poll() > 0)
        assertEquals(0, readByOther)

        // an instance that dies does not release its lease
        assertTrue(ReplicationLease(checkpoints, "expiring", Duration.ofMillis(200)).acquire())
        val next = ReplicationLease(checkpoints, "expiring")
        assertEquals(false, next.acquire())
        assertEquals(false, next.renew())
        Thread.sleep(300)
        assertTrue(next.acquire())
    }

    @Test
    fun `GIVEN a table without stream WHEN it is polled THEN it is logged once`() {
        DynamoStore.client.createTable {
            it
                .tableName("no_stream")
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions({ attribute -> attribute.attributeName("pk").attributeType(ScalarAttributeType.S) })
                .keySchema({ key -> key.attributeName("pk").keyType(KeyType.HASH) })
        }
        val logger = LoggerFactory.getLogger(DynamoStreamReader::class.java) as Logger
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(logs)
        try {
            val reader = DynamoStreamReader("no_stream", database.getCollection<StreamCheckpoint>("no_stream_checkpoint")) {}
            repeat(3) { assertEquals(0, reader.poll()) }
        } finally {
            logger.detachAppender(logs)
        }

        assertEquals(1, logs.list.count { "no_stream has no stream" in it.formattedMessage })
    }

    @Test
    fun `GIVEN an instance blocked longer than its lease WHEN another one has replicated the records THEN the first one stops`() {
        val checkpoints = database.getCollection<StreamCheckpoint>("blocked_checkpoint")
        repeat(3) { I18nDynamoDAO.publish(I18nLabel("blocked$it".toId(), "blocked", "test", linkedSetOf())) }
        val other = DynamoStreamReader(DynamoStore.configTable, checkpoints) {}
        var position = emptyList<StreamCheckpoint>()

        fun positions() = checkpoints.find().toList().filterNot { it._id.startsWith("lease|") }
        var records = 0
        val blocked =
            DynamoStreamReader(DynamoStore.configTable, checkpoints, lease = ReplicationLease(checkpoints, "lease|${DynamoStore.configTable}", Duration.ofMillis(200))) {
                if (++records == 1) {
                    Thread.sleep(300)
                    // takes the expired lease, reads everything, and releases it
                    assertTrue(other.poll() > 1)
                    position = positions()
                }
            }

        blocked.poll()

        assertEquals(1, records, "the records replicated by the other instance are not replicated again")
        assertEquals(position, positions())
    }

    private fun startedThreads(): Set<Thread> =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.name == "tock-dynamodb-replication" }
            .toSet()

    @Test
    fun `GIVEN the replication enabled WHEN the modules of the admin are injected THEN the replication starts`() {
        val initialInjector = tockInternalInjector
        System.setProperty("tock_dynamodb_replication_enabled", "true")
        try {
            val service =
                java.util.ServiceLoader
                    .load(ai.tock.shared.service.BotAdditionalModulesService::class.java)
                    .filterIsInstance<DynamoReplicationModulesService>()
                    .single()
            val previousThreads = startedThreads()
            // as the admin: the modules are ready before the global injector is injected, and the DAOs read this injector
            tockInternalInjector = KodeinInjector()
            injector.inject(
                Kodein {
                    import(sharedTestModule)
                    import(botMongoModule)
                    bind<I18nDAO>(overrides = true) with
                        provider {
                            injector.provide<FeatureDAO>()
                            initialInjector.provider<I18nDAO>().value.invoke()
                        }
                    // loaded by BotIoc and by FrontIoc
                    repeat(2) { service.customModules().forEach { import(it) } }
                },
            )
            val started = assertNotNull(DynamoReplicationModulesService.replication)
            try {
                assertEquals(1, (startedThreads() - previousThreads).size, "started once")
            } finally {
                started.stop()
            }
        } finally {
            tockInternalInjector = initialInjector
            System.clearProperty("tock_dynamodb_replication_enabled")
        }
        assertEquals(emptySet(), DynamoReplicationModulesService().customModules())
    }

    // ---------------------------------------------------------------- NLP

    private fun sentence(
        applicationId: Id<ApplicationDefinition>,
        text: String,
        status: ClassifiedSentenceStatus,
        intent: String = "greetings",
    ) = ClassifiedSentence(
        text = text,
        language = Locale.FRENCH,
        applicationId = applicationId,
        creationDate = Instant.now(),
        updateDate = Instant.now(),
        status = status,
        classification = Classification(intent.toId(), emptyList()),
        lastIntentProbability = 0.5,
        lastEntityProbability = 1.0,
    )

    private fun inMongo(
        applicationId: Id<ApplicationDefinition>,
        text: String,
    ) = sentences
        .search(SentencesQuery(applicationId, Locale.FRENCH, search = text, onlyExactMatch = true, notStatus = null))
        .sentences
        .singleOrNull()

    @Test
    fun `GIVEN sentences of the inbox and unknown counts in the runtime WHEN they are replicated THEN the Studio reads them, and the validated sentences of the admin are kept`() {
        val applicationId = newId<ApplicationDefinition>()
        DynamoApplicationRuntimeConfiguration.save(sentence(applicationId, "dans l'inbox", inbox), null)
        repeat(2) { ClassifiedSentenceDynamoDAO.incrementUnknownStat(applicationId, Locale.FRENCH, "dans l'inbox") }
        // validated in the Studio while the runtime was parsing it
        sentences.save(sentence(applicationId, "validée", validated))
        DynamoApplicationRuntimeConfiguration.save(sentence(applicationId, "validée", inbox, intent = "unknown"), null)

        replication.replicateAll()

        val replicated = assertNotNull(inMongo(applicationId, "dans l'inbox"))
        assertEquals(inbox, replicated.status)
        assertEquals("greetings", replicated.classification.intentId.toString())
        assertEquals(2, replicated.unknownCount)
        val kept = assertNotNull(inMongo(applicationId, "validée"))
        assertEquals(validated, kept.status)
        assertEquals("greetings", kept.classification.intentId.toString())
    }

    @Test
    fun `GIVEN a parse log of the runtime WHEN it is replicated THEN it is saved by the DAO of the admin`() {
        val applicationId = newId<ApplicationDefinition>()
        ParseRequestLogDynamoDAO.save(
            ParseRequestLog(applicationId, ParseQuery(listOf("bonjour"), "app", "nlp", QueryContext(Locale.FRENCH)), null, 12),
        )

        replication.replicateAll()

        val logs = getDatabase(ai.tock.nlp.front.storage.mongo.MONGO_DATABASE).getCollection<org.bson.Document>("parse_request_log")
        assertEquals(1, logs.countDocuments(org.bson.Document("applicationId", applicationId.toString())))
    }

    @Test
    fun `GIVEN a sentence of the inbox parsed several times WHEN it is replicated after its logs THEN the Studio has its usages`() {
        val applicationId = newId<ApplicationDefinition>()
        val query = ParseQuery(listOf("bonjour"), "app", "nlp", QueryContext(Locale.FRENCH, increaseQueryCounter = true))
        repeat(3) {
            // the order of the parser: the streams of the two tables are read one after the other, the logs first
            DynamoApplicationRuntimeConfiguration.save(sentence(applicationId, "bonjour", inbox), null)
            ParseRequestLogDynamoDAO.save(ParseRequestLog(applicationId, query, null, 12))
        }

        replication.replicateAll()

        val replicated = assertNotNull(inMongo(applicationId, "bonjour"))
        assertEquals(3, replicated.usageCount)
        assertNotNull(replicated.lastUsage)
    }

    @Test
    fun `GIVEN items of the admin WHEN the runtime adds a translation and locales to them THEN the admin has them, but not the translations it has deleted`() {
        val namespace = "ns_${UUID.randomUUID().toString().take(8)}"

        fun translation(
            locale: Locale,
            label: String,
        ) = I18nLocalizedLabel(locale, textChat, label, false)

        fun label(
            id: String,
            vararg translations: I18nLocalizedLabel,
        ) = I18nLabel("${namespace}_$id".toId(), namespace, "test", linkedSetOf(*translations))

        fun texts(label: I18nLabel) = labels.getLabelById(label._id)?.i18n?.associate { it.locale to it.label }

        // the Studio has a blank translation for each locale of the bot
        val translated = label("translated", translation(Locale.FRENCH, "bonjour"), translation(Locale.GERMAN, ""))
        labels.save(translated)
        I18nDynamoDAO.publish(translated)
        I18nDynamoDAO.save(
            translated.copy(i18n = LinkedHashSet(translated.i18n + translation(Locale.ENGLISH, "hello") + translation(Locale.GERMAN, "hallo"))),
        )
        // the next publication erases the translations before they are replicated
        I18nDynamoDAO.publish(translated)
        // published with a translation, that the admin has deleted since
        val reduced = label("reduced", translation(Locale.FRENCH, "au revoir"))
        labels.save(reduced)
        I18nDynamoDAO.publish(reduced)
        I18nDynamoDAO.publish(reduced.copy(i18n = LinkedHashSet(reduced.i18n + translation(Locale.ENGLISH, "bye"))))
        val configurations = injector.provide<BotApplicationConfigurationDAO>()
        val bot = BotConfiguration("bot", "bot", namespace, "nlp")
        configurations.save(bot)
        BotApplicationConfigurationDynamoDAO.save(bot.copy(supportedLocales = setOf(Locale.FRENCH)))

        replication.replicateAll()

        assertEquals(mapOf(Locale.FRENCH to "bonjour", Locale.ENGLISH to "hello", Locale.GERMAN to "hallo"), texts(translated))
        assertEquals(mapOf(Locale.FRENCH to "au revoir"), texts(reduced))
        assertEquals(
            setOf(Locale.FRENCH),
            configurations.getBotConfigurationsByNamespaceAndNameAndBotId(namespace, "bot", "bot")?.supportedLocales,
        )
    }

    /** The process of the admin stops: unlike an exception, the position is not stored. */
    private class Stopped : Error()

    @Test
    fun `GIVEN an admin that stops in the middle of a batch WHEN the replication starts again THEN the counters are added once`() {
        replication.replicateAll()
        val namespace = "ns_${UUID.randomUUID().toString().take(8)}"
        val applicationId = newId<ApplicationDefinition>()
        val labelIds = listOf("first", "second").map { "${namespace}_$it".toId<I18nLabel>() }
        labelIds.forEach { I18nDynamoDAO.incrementLabelStat(I18nLabelStat(it, namespace, Locale.ENGLISH, textChat, null, count = 1)) }
        val texts = listOf("premier", "second")
        texts.forEach {
            DynamoApplicationRuntimeConfiguration.save(sentence(applicationId, it, inbox), null)
            ClassifiedSentenceDynamoDAO.incrementUnknownStat(applicationId, Locale.FRENCH, it)
        }
        val counted = mutableListOf<String>()
        val stopped = mutableSetOf<String>()

        /** Stops once at the second item of each stream. */
        fun count(
            stream: String,
            item: String,
        ) {
            if (counted.any { it.startsWith(stream) } && stopped.add(stream)) throw Stopped()
            counted += "$stream $item"
        }
        val countingLabels =
            object : I18nDAO by labels {
                override fun incrementLabelStat(stat: I18nLabelStat) = count("label", stat.labelId.toString())
            }
        val countingSentences =
            object : ClassifiedSentenceDAO by sentences {
                override fun incrementUnknownStat(
                    applicationId: Id<ApplicationDefinition>,
                    language: Locale,
                    text: String,
                ) = count("sentence", text)
            }

        fun restarted() =
            DynamoReplication(
                database,
                injector.provide<BotApplicationConfigurationDAO>(),
                stories,
                features,
                countingLabels,
                interval = Duration.ofHours(1),
                nlp = NlpTargets(countingSentences, injector.provide()),
            )

        repeat(2) { assertFailsWith<Stopped> { restarted().replicate() } }
        restarted().replicateAll()

        assertEquals((labelIds.map { "label $it" } + texts.map { "sentence $it" }).sorted(), counted.sorted())
    }
}
