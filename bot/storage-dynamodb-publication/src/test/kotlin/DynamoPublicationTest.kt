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

package ai.tock.storage.dynamodb.publication

import ai.tock.bot.admin.answer.AnswerConfigurationType
import ai.tock.bot.admin.answer.SimpleAnswer
import ai.tock.bot.admin.answer.SimpleAnswerConfiguration
import ai.tock.bot.admin.bot.BotApplicationConfiguration
import ai.tock.bot.admin.bot.BotApplicationConfigurationDAO
import ai.tock.bot.admin.bot.BotConfiguration
import ai.tock.bot.admin.indicators.Indicator
import ai.tock.bot.admin.story.StoryDefinitionConfiguration
import ai.tock.bot.admin.story.StoryDefinitionConfigurationDAO
import ai.tock.bot.connector.ConnectorType
import ai.tock.bot.definition.IntentWithoutNamespace
import ai.tock.bot.engine.feature.FeatureDAO
import ai.tock.bot.engine.feature.FeatureState
import ai.tock.nlp.core.DictionaryData
import ai.tock.nlp.front.shared.config.ApplicationDefinition
import ai.tock.nlp.front.shared.config.Classification
import ai.tock.nlp.front.shared.config.ClassifiedSentence
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.inbox
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.model
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.validated
import ai.tock.nlp.front.shared.config.EntityTypeDefinition
import ai.tock.nlp.front.shared.config.IntentDefinition
import ai.tock.nlp.front.shared.config.SentencesQuery
import ai.tock.nlp.front.shared.config.SentencesQueryResult
import ai.tock.nlp.front.shared.namespace.NamespaceConfiguration
import ai.tock.nlp.front.shared.namespace.NamespaceSharingConfiguration
import ai.tock.nlp.front.storage.dynamodb.ClassifiedSentenceDynamoDAO
import ai.tock.nlp.front.storage.dynamodb.DynamoApplicationRuntimeConfiguration
import ai.tock.nlp.front.storage.dynamodb.EntityTypeDefinitionDynamoDAO
import ai.tock.nlp.front.storage.dynamodb.NamespaceConfigurationDynamoDAO
import ai.tock.shared.injector
import ai.tock.shared.provide
import ai.tock.shared.service.BotAdditionalModulesService
import ai.tock.shared.tockInternalInjector
import ai.tock.storage.dynamodb.BotApplicationConfigurationDynamoDAO
import ai.tock.storage.dynamodb.DynamoChanges
import ai.tock.storage.dynamodb.DynamoStore
import ai.tock.storage.dynamodb.FeatureDynamoDAO
import ai.tock.storage.dynamodb.I18nDynamoDAO
import ai.tock.storage.dynamodb.IndicatorDynamoDAO
import ai.tock.storage.dynamodb.PK
import ai.tock.storage.dynamodb.PublicationManifest
import ai.tock.storage.dynamodb.SK
import ai.tock.storage.dynamodb.StoryDefinitionConfigurationDynamoDAO
import ai.tock.translator.I18nDAO
import ai.tock.translator.I18nLabel
import ai.tock.translator.I18nLabelValue
import ai.tock.translator.I18nLocalizedLabel
import ai.tock.translator.UserInterfaceType.textChat
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import com.github.salomonbrys.kodein.bind
import com.github.salomonbrys.kodein.provider
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.litote.kmongo.Id
import org.litote.kmongo.toId
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.util.Locale
import java.util.ServiceLoader
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The publication of an admin (DAOs in memory) to DynamoDB Local.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DynamoPublicationTest {
    private val dynamo = GenericContainer("amazon/dynamodb-local:2.6.1").withExposedPorts(8000).waitingFor(Wait.forListeningPort())

    // the admin: its documents, and the listeners of its change streams
    private val applications = CopyOnWriteArrayList<BotApplicationConfiguration>()
    private val bots = CopyOnWriteArrayList<BotConfiguration>()
    private val stories = CopyOnWriteArrayList<StoryDefinitionConfiguration>()
    private val features = CopyOnWriteArrayList<Pair<String, FeatureState>>()
    private val labels = CopyOnWriteArrayList<I18nLabel>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val applicationDAO =
        mockk<BotApplicationConfigurationDAO> {
            every { getConfigurations() } answers { applications.toList() }
            every { getBotConfigurations() } answers { bots.toList() }
            every { listenChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
            every { listenBotChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
        }
    private val storyDAO =
        mockk<StoryDefinitionConfigurationDAO> {
            every { getStoryDefinitionsByNamespaceAndBotId(any(), any()) } answers { stories.filter { it.namespace == firstArg() && it.botId == secondArg() } }
            every { listenChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
        }
    private val featureDAO =
        mockk<FeatureDAO> {
            coEvery { getFeatures(any(), any()) } answers { features.filter { it.first == firstArg<String>() }.map { it.second } }
        }
    private val i18nDAO =
        mockk<I18nDAO> {
            every { getLabels(any(), any()) } answers { labels.filter { it.namespace == firstArg() } }
            every { listenI18n(any()) } answers {
                val listener = firstArg<(Id<I18nLabel>) -> Unit>()
                listeners += { listener("x".toId()) }
            }
        }

    private val businessRules = CopyOnWriteArrayList<ai.tock.bot.admin.bot.businessrules.BotBusinessRulesConfiguration>()
    private val indicators = CopyOnWriteArrayList<ai.tock.bot.admin.indicators.Indicator>()
    private val businessRulesDAO =
        mockk<ai.tock.bot.admin.bot.businessrules.BotBusinessRulesConfigurationDAO> {
            every { findByNamespaceAndBotId(any(), any()) } answers { businessRules.firstOrNull { it.namespace == firstArg() && it.botId == secondArg() } }
            every { listenChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
        }
    private val indicatorDAO =
        mockk<ai.tock.bot.admin.indicators.IndicatorDAO> {
            every { findAllByBotId(any(), any()) } answers { indicators.filter { it.namespace == firstArg() && it.botId == secondArg() } }
        }

    private val publication =
        DynamoPublication(
            applicationDAO,
            storyDAO,
            featureDAO,
            i18nDAO,
            settings = BotSettingsSources(businessRules = businessRulesDAO),
            indicators = indicatorDAO,
            interval = Duration.ofHours(1),
            debounce = Duration.ofMillis(100),
        )

    // the NLP of the admin
    private val nlpApplications = CopyOnWriteArrayList<ApplicationDefinition>()
    private val intents = CopyOnWriteArrayList<IntentDefinition>()
    private val entityTypes = CopyOnWriteArrayList<EntityTypeDefinition>()
    private val dictionaries = CopyOnWriteArrayList<DictionaryData>()
    private val sentences = CopyOnWriteArrayList<ClassifiedSentence>()
    private val sentenceListeners = CopyOnWriteArrayList<(ClassifiedSentence) -> Unit>()
    private val namespaceConfigurations = CopyOnWriteArrayList<NamespaceConfiguration>()
    private val nlpSources =
        NlpSources(
            applications =
                mockk {
                    every { getApplications() } answers { nlpApplications.toList() }
                    every { listenApplicationDefinitionChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
                },
            intents =
                mockk {
                    every { getIntentsByApplicationId(any()) } answers { intents.filter { firstArg<Id<ApplicationDefinition>>() in it.applications } }
                    every { listenIntentDefinitionChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
                },
            entityTypes =
                mockk {
                    every { getEntityTypes() } answers { entityTypes.toList() }
                    every { getAllDictionaryData() } answers { dictionaries.toList() }
                    every { listenEntityTypeChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
                    every { listenDictionaryDataChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
                },
            sentences =
                mockk {
                    every { getSentences(null, null, any()) } answers { sentences.filter { it.status == thirdArg() } }
                    every { listenSentenceChanges(any()) } answers { sentenceListeners += firstArg<(ClassifiedSentence) -> Unit>() }
                    // the incremental publication: the sentences of an application modified after a date
                    every { search(any()) } answers {
                        val query = firstArg<SentencesQuery>()
                        val result =
                            sentences.filter { sentence ->
                                sentence.applicationId == query.applicationId &&
                                    query.modifiedAfter?.let { sentence.updateDate.isAfter(it.toInstant()) } != false
                            }
                        SentencesQueryResult(result.size.toLong(), result)
                    }
                },
            namespaces =
                mockk {
                    every { getNamespaceConfiguration(any()) } answers { namespaceConfigurations.firstOrNull { it.namespace == firstArg() } }
                    every { listenNamespaceConfigurationChanges(any()) } answers { listeners += firstArg<() -> Unit>() }
                },
        )

    private val nlpPublication =
        DynamoPublication(
            applicationDAO,
            storyDAO,
            featureDAO,
            i18nDAO,
            nlp = nlpSources,
            interval = Duration.ofHours(1),
            debounce = Duration.ofMillis(100),
            sentenceCompleteInterval = Duration.ofHours(1),
        )

    @BeforeAll
    fun start() {
        dynamo.start()
        System.setProperty("tock_dynamodb_endpoint", "http://${dynamo.host}:${dynamo.getMappedPort(8000)}")
        System.setProperty("aws.accessKeyId", "x")
        System.setProperty("aws.secretAccessKey", "x")
        // the features read by the runtime are not cached: the test reads them right after their publication
        System.setProperty("tock_dynamodb_feature_cache_ttl_in_ms", "0")
    }

    @BeforeEach
    @AfterEach
    fun cleanup() {
        publication.stop()
        nlpPublication.stop()
        listOf(applications, bots, stories, features, labels, listeners, businessRules, indicators).forEach { it.clear() }
        listOf(nlpApplications, intents, entityTypes, dictionaries, sentences, namespaceConfigurations).forEach { it.clear() }
        DynamoStore.client.listTables().tableNames().forEach { table ->
            DynamoStore.client.scanPaginator { it.tableName(table) }.items().forEach { item ->
                DynamoStore.client.deleteItem { it.tableName(table).key(mapOf(PK to item.getValue(PK), SK to item.getValue(SK))) }
            }
        }
    }

    private fun application(
        applicationId: String = "whatsapp",
        path: String? = "/$applicationId",
    ) = BotApplicationConfiguration(
        applicationId = applicationId,
        botId = "bot",
        namespace = "app",
        nlpModel = "bot",
        connectorType = ConnectorType("test"),
        path = path,
    )

    private fun story(
        storyId: String,
        intent: String = storyId,
        label: String = "hello",
    ) = StoryDefinitionConfiguration(
        storyId = storyId,
        botId = "bot",
        intent = IntentWithoutNamespace(intent),
        currentType = AnswerConfigurationType.simple,
        answers = listOf(SimpleAnswerConfiguration(listOf(SimpleAnswer(I18nLabelValue("key_$storyId", "app", "test", label))))),
        namespace = "app",
        userSentenceLocale = Locale.FRENCH,
    )

    private fun label(
        id: String,
        text: String,
    ) = I18nLabel(
        _id = id.toId(),
        namespace = "app",
        category = "test",
        i18n = linkedSetOf(I18nLocalizedLabel(Locale.ENGLISH, textChat, text, true)),
        defaultLabel = text,
    )

    private fun feature(
        name: String,
        enabled: Boolean,
        startDate: ZonedDateTime? = null,
    ) = "bot" to FeatureState("category", name, enabled, startDate, null, null)

    private fun givenAnAdmin() {
        applications += application()
        bots += BotConfiguration("bot", "bot", "app", "bot")
        stories += story("greetings")
        stories += story("goodbye")
        features += feature("enabled", true, ZonedDateTime.now().minusDays(1))
        features += feature("disabled", false)
        labels += label("app_test_hello", "hello")
    }

    private fun runtimeStories() = StoryDefinitionConfigurationDynamoDAO.getStoryDefinitionsByNamespaceAndBotId("app", "bot")

    @Test
    fun `GIVEN an admin WHEN it is published THEN the runtime reads its configuration, and a second publication writes nothing`() {
        givenAnAdmin()

        val report = publication.publishAll()
        assertEquals(
            mapOf(DynamoPublication.Kind.STORY to 2, DynamoPublication.Kind.FEATURE to 2),
            report.written.filterKeys {
                it in
                    setOf(DynamoPublication.Kind.STORY, DynamoPublication.Kind.FEATURE)
            },
        )
        assertEquals(emptyMap(), report.failed)

        assertEquals(applications.toList(), BotApplicationConfigurationDynamoDAO.getConfigurations())
        assertEquals(bots.toList(), BotApplicationConfigurationDynamoDAO.getBotConfigurations())
        assertEquals(stories.toSet(), runtimeStories().toSet())
        assertEquals(labels.toList(), I18nDynamoDAO.getLabels("app"))
        runBlocking {
            assertTrue(FeatureDynamoDAO.isEnabled("bot", "app", "category", "enabled"))
            assertFalse(FeatureDynamoDAO.isEnabled("bot", "app", "category", "disabled", default = true))
        }

        val second = publication.publishAll()
        assertTrue(second.isEmpty, "nothing changed: $second")
    }

    /** The ids read from MongoDB: another class than the ids read from DynamoDB, which are not equal to them. */
    private data class MongoId<T>(
        val id: String,
    ) : Id<T> {
        override fun toString(): String = id
    }

    @Test
    fun `GIVEN an admin with ids of MongoDB WHEN it is published again THEN nothing is written, and the runtimes are not notified`() {
        applications += application().copy(_id = MongoId("65a000000000000000000001"))
        bots += BotConfiguration("bot", "bot", "app", "bot")
        stories += story("greetings").copy(_id = MongoId("65a000000000000000000003"))
        val nlpApplicationId = MongoId<ApplicationDefinition>("65a000000000000000000004")
        val intentIds = (10..40).map { MongoId<IntentDefinition>("65a0000000000000000000$it") }
        nlpApplications += ApplicationDefinition("bot", namespace = "app", intents = intentIds.toSet(), _id = nlpApplicationId)
        intents += intentIds.map { IntentDefinition("intent$it", "app", setOf(nlpApplicationId), emptySet(), _id = it) }
        entityTypes += EntityTypeDefinition("app:entity", _id = MongoId("65a000000000000000000005"))
        businessRules +=
            ai.tock.bot.admin.bot.businessrules
                .BotBusinessRulesConfiguration(MongoId("65a000000000000000000006"), "app", "bot", coveredTopics = listOf("trains"))
        val notified = CopyOnWriteArrayList<Collection<String>>()

        fun admin() =
            DynamoPublication(
                applicationDAO,
                storyDAO,
                featureDAO,
                i18nDAO,
                settings = BotSettingsSources(businessRules = businessRulesDAO),
                nlp = nlpSources,
                notify = { notified += it },
            )
        val first = admin().publishAll()
        assertEquals(emptyMap(), first.failed)
        assertEquals(31, first.written[DynamoPublication.Kind.NLP_INTENT])
        assertEquals(1, notified.size)

        val second = admin().publishAll()
        assertTrue(second.isEmpty, "nothing changed: $second")
        assertEquals(1, notified.size)

        stories.replaceAll { it.copy(name = "renamed") }
        assertEquals(mapOf(DynamoPublication.Kind.STORY to 1), admin().publishAll().written)
    }

    @Test
    fun `GIVEN a published admin WHEN items change or are deleted in the admin THEN the runtime follows, and keeps its own items`() {
        givenAnAdmin()
        publication.publishAll()
        // the runtime creates its own items: a built-in story, a label, a feature
        StoryDefinitionConfigurationDynamoDAO.createBuiltInStoriesIfNotExist(listOf(story("builtin")))
        I18nDynamoDAO.save(label("app_test_runtime", "runtime"))
        runBlocking { FeatureDynamoDAO.isEnabled("bot", "app", "category", "registered", default = true) }

        stories.removeIf { it.storyId == "goodbye" }
        stories.replaceAll { if (it.storyId == "greetings") it.copy(name = "renamed") else it }
        labels.clear()
        features.removeIf { it.second.name == "disabled" }
        val report = publication.publishAll()
        assertEquals(1, report.deleted[DynamoPublication.Kind.STORY])
        assertEquals(1, report.written[DynamoPublication.Kind.STORY])

        assertEquals(setOf("greetings" to "renamed", "builtin" to "builtin"), runtimeStories().map { it.storyId to it.name }.toSet())
        assertEquals(listOf("app_test_runtime"), I18nDynamoDAO.getLabels("app").map { it._id.toString() })
        assertEquals(
            setOf("enabled", "registered"),
            runBlocking { FeatureDynamoDAO.getFeatures("bot", "app") }.map { it.name }.toSet(),
        )
    }

    @Test
    fun `GIVEN a listening runtime WHEN a story changes in the admin THEN the runtime is notified of the stories only, once`() {
        givenAnAdmin()
        publication.publishAll()
        DynamoChanges.reset()
        val notified = CopyOnWriteArrayList<String>()
        listOf(DynamoChanges.BOT_APPLICATION, DynamoChanges.BOT_CONFIGURATION, DynamoChanges.STORY, DynamoChanges.LABEL).forEach { channel ->
            DynamoChanges.listen(channel) { notified += channel }
        }
        try {
            stories.replaceAll { if (it.storyId == "greetings") it.copy(name = "renamed") else it }
            publication.publishAll()
            DynamoChanges.check(force = true)
            assertEquals(listOf(DynamoChanges.STORY), notified)

            // nothing changed: the runtime is not notified
            publication.publishAll()
            DynamoChanges.check(force = true)
            assertEquals(listOf(DynamoChanges.STORY), notified)
        } finally {
            DynamoChanges.reset()
        }
    }

    @Test
    fun `GIVEN runtimes that cannot be notified of a publication WHEN the next one finds no change THEN they are notified`() {
        givenAnAdmin()
        publication.publishAll()
        val notified = CopyOnWriteArrayList<Collection<String>>()
        var available = false
        val publication =
            DynamoPublication(applicationDAO, storyDAO, featureDAO, i18nDAO, notify = {
                check(available) { "throttled" }
                notified += it
            })
        stories.replaceAll { if (it.storyId == "greetings") it.copy(name = "renamed") else it }
        assertEquals(1, publication.publishAll().written[DynamoPublication.Kind.STORY])
        assertEquals(emptyList(), notified)

        available = true
        assertTrue(publication.publishAll().isEmpty)
        assertEquals(listOf<Collection<String>>(setOf(DynamoChanges.STORY)), notified)

        publication.publishAll()
        assertEquals(1, notified.size, "notified once")
    }

    @Test
    fun `GIVEN a started publication WHEN the settings of a bot change in the admin THEN they are published at once`() {
        givenAnAdmin()
        val settingsListeners = CopyOnWriteArrayList<() -> Unit>()
        every { businessRulesDAO.listenChanges(any()) } answers { settingsListeners += firstArg<() -> Unit>() }
        val dao = ai.tock.storage.dynamodb.BotBusinessRulesConfigurationDynamoDAO
        val indicator = Indicator(name = "satisfaction", label = "Satisfaction", namespace = "app", botId = "bot", values = emptySet())
        indicators += indicator
        publication.start()
        // the indicators are published after the settings: the first publication does not see the change
        waitUntil { IndicatorDynamoDAO.findByNameAndBotId("satisfaction", "app", "bot") == indicator }

        val rules =
            ai.tock.bot.admin.bot.businessrules
                .BotBusinessRulesConfiguration(org.litote.kmongo.newId(), "app", "bot", coveredTopics = listOf("trains"))
        businessRules += rules
        // the next periodic publication is in one hour
        settingsListeners.single()()

        waitUntil { dao.findByNamespaceAndBotId("app", "bot") == rules }
    }

    @Test
    fun `GIVEN a published admin WHEN the manifest is read THEN it has the items of the admin, and not the ones of the runtime`() {
        givenAnAdmin()
        publication.publishAll()
        val builtin = story("builtin")
        StoryDefinitionConfigurationDynamoDAO.createBuiltInStoriesIfNotExist(listOf(builtin))

        with(PublicationManifest) {
            assertTrue(isPublished(APPLICATION, keyOf(applications.single())))
            assertTrue(isPublished(BOT, keyOf(bots.single())))
            assertTrue(stories.all { isPublished(STORY, keyOf(it)) })
            assertTrue(features.all { (botId, state) -> isPublished(FEATURE, keyOf(botId, "app", state)) })
            assertTrue(isPublished(LABEL, keyOf(labels.single())))
            assertFalse(isPublished(STORY, keyOf(builtin)))
        }
    }

    @Test
    fun `GIVEN items of the runtime with the unique keys of items of the admin WHEN the admin is published THEN the items of the admin replace them`() {
        // installed by the serverless runtime before the publication: other ids, same intent and same application
        StoryDefinitionConfigurationDynamoDAO.createBuiltInStoriesIfNotExist(listOf(story("greetings")))
        BotApplicationConfigurationDynamoDAO.save(application())
        givenAnAdmin()

        val report = publication.publishAll()
        assertEquals(emptyMap(), report.failed)
        assertEquals(stories.toSet(), runtimeStories().toSet())
        assertEquals(applications.toList(), BotApplicationConfigurationDynamoDAO.getConfigurations())
    }

    @Test
    fun `GIVEN a started publication WHEN the admin reports a change THEN the change is published`() {
        givenAnAdmin()
        publication.start()
        waitUntil { runtimeStories().size == 2 }

        stories += story("third")
        listeners.forEach { it() }
        waitUntil { runtimeStories().size == 3 }
    }

    @Test
    fun `GIVEN a publication stopped before a requested change is published WHEN it starts again THEN it publishes the next changes`() {
        givenAnAdmin()
        publication.start()
        waitUntil { runtimeStories().size == 2 }
        listeners.forEach { it() }
        publication.stop()

        listeners.clear()
        publication.start()
        stories += story("third")
        listeners.forEach { it() }
        waitUntil { runtimeStories().size == 3 }
        stories += story("fourth")
        listeners.forEach { it() }
        waitUntil { runtimeStories().size == 4 }
    }

    private fun startedThreads(): Set<Thread> =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.name == "tock-dynamodb-publication" }
            .toSet()

    @Test
    fun `GIVEN the publication enabled WHEN the modules of the admin are injected THEN the publication starts`() {
        givenAnAdmin()
        val initialInjector = tockInternalInjector
        System.setProperty("tock_dynamodb_publication_enabled", "true")
        try {
            val service = ServiceLoader.load(BotAdditionalModulesService::class.java).filterIsInstance<DynamoPublicationModulesService>().single()
            val previousThreads = startedThreads()
            // as the admin: the modules are ready before the global injector is injected, and the DAOs read this injector
            tockInternalInjector = KodeinInjector()
            injector.inject(
                Kodein {
                    bind<BotApplicationConfigurationDAO>() with
                        provider {
                            injector.provide<FeatureDAO>()
                            applicationDAO
                        }
                    bind<StoryDefinitionConfigurationDAO>() with provider { storyDAO }
                    bind<FeatureDAO>() with provider { featureDAO }
                    bind<I18nDAO>() with provider { i18nDAO }
                    // loaded by BotIoc and by FrontIoc
                    repeat(2) { service.customModules().forEach { import(it) } }
                },
            )
            val started = assertNotNull(DynamoPublicationModulesService.publication)
            try {
                assertEquals(1, (startedThreads() - previousThreads).size, "started once")
                waitUntil { runtimeStories().size == 2 }
            } finally {
                started.stop()
            }
        } finally {
            tockInternalInjector = initialInjector
            System.clearProperty("tock_dynamodb_publication_enabled")
        }
    }

    @Test
    fun `GIVEN the publication disabled WHEN the modules are injected THEN nothing is added`() {
        assertNull(System.getProperty("tock_dynamodb_publication_enabled"))
        assertEquals(emptySet(), DynamoPublicationModulesService().customModules())
    }

    @Test
    fun `GIVEN bot settings and indicators in the admin WHEN they are published THEN the runtime reads them, and their deletion follows`() {
        givenAnAdmin()
        val rules =
            ai.tock.bot.admin.bot.businessrules
                .BotBusinessRulesConfiguration(org.litote.kmongo.newId(), "app", "bot", coveredTopics = listOf("trains"))
        businessRules += rules
        val indicator =
            ai.tock.bot.admin.indicators.Indicator(
                name = "satisfaction",
                label = "Satisfaction",
                namespace = "app",
                botId = "bot",
                values =
                    setOf(
                        ai.tock.bot.admin.indicators
                            .IndicatorValue("yes", "Yes"),
                    ),
            )
        indicators += indicator

        publication.publishAll()
        assertEquals(
            rules,
            ai.tock.storage.dynamodb.BotBusinessRulesConfigurationDynamoDAO
                .findByNamespaceAndBotId("app", "bot"),
        )
        assertEquals(
            indicator,
            ai.tock.storage.dynamodb.IndicatorDynamoDAO
                .findByNameAndBotId("satisfaction", "app", "bot"),
        )
        assertTrue(publication.publishAll().isEmpty)

        businessRules.clear()
        indicators.clear()
        publication.publishAll()
        assertNull(
            ai.tock.storage.dynamodb.BotBusinessRulesConfigurationDynamoDAO
                .findByNamespaceAndBotId("app", "bot"),
        )
        assertNull(
            ai.tock.storage.dynamodb.IndicatorDynamoDAO
                .findByNameAndBotId("satisfaction", "app", "bot"),
        )
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timeout" }
            Thread.sleep(50)
        }
    }

    // ---------------------------------------------------------------- NLP

    private val nlpApplication = ApplicationDefinition("nlp", namespace = "app", supportedLocales = setOf(Locale.FRENCH))

    private fun sentence(
        text: String,
        status: ClassifiedSentenceStatus = validated,
        intent: String = "greetings",
        updateDate: Instant = Instant.now(),
    ) = ClassifiedSentence(
        text = text,
        language = Locale.FRENCH,
        applicationId = nlpApplication._id,
        creationDate = updateDate,
        updateDate = updateDate,
        status = status,
        classification = Classification(intent.toId(), emptyList()),
        lastIntentProbability = 1.0,
        lastEntityProbability = 1.0,
    )

    private fun exact(text: String) =
        DynamoApplicationRuntimeConfiguration
            .search(SentencesQuery(nlpApplication._id, Locale.FRENCH, search = text, status = setOf(validated, model), onlyExactMatch = true))
            .sentences
            .singleOrNull()

    @Test
    fun `GIVEN an NLP configuration in the admin WHEN it is published THEN the runtime reads it, keeps its own entity types, and follows the deletions`() {
        nlpApplications += nlpApplication
        val intent = IntentDefinition("greetings", "app", setOf(nlpApplication._id), emptySet())
        intents += intent
        intents += IntentDefinition("other_app", "app", setOf("other".toId()), emptySet())
        entityTypes += EntityTypeDefinition("app:city", "a city")
        dictionaries += DictionaryData("app", "city", onlyValues = true)
        // the application imports the model intents of another namespace
        val namespaceConfiguration = NamespaceConfiguration("app", namespaceImportConfiguration = mapOf("shared" to NamespaceSharingConfiguration(model = true)))
        namespaceConfigurations += namespaceConfiguration
        // created by the runtime
        EntityTypeDefinitionDynamoDAO.save(EntityTypeDefinition("app:runtime", "created by the runtime"))

        val report = nlpPublication.publishAll()
        assertEquals(emptyMap(), report.failed)
        assertEquals(listOf(nlpApplication), DynamoApplicationRuntimeConfiguration.getApplications())
        assertEquals(listOf(intent), DynamoApplicationRuntimeConfiguration.getIntentsByApplicationId(nlpApplication._id))
        assertEquals(intent._id, DynamoApplicationRuntimeConfiguration.getIntentIdByQualifiedName("app:greetings"))
        assertEquals(setOf("app:city", "app:runtime"), EntityTypeDefinitionDynamoDAO.getEntityTypes().map { it.name }.toSet())
        assertEquals(dictionaries.toList(), EntityTypeDefinitionDynamoDAO.getAllDictionaryData())
        assertEquals(namespaceConfiguration, NamespaceConfigurationDynamoDAO.getNamespaceConfiguration("app"))
        assertTrue(nlpPublication.publishAll().isEmpty)

        namespaceConfigurations.clear()
        intents.clear()
        entityTypes.clear()
        dictionaries.clear()
        nlpPublication.publishAll()
        assertEquals(emptyList(), DynamoApplicationRuntimeConfiguration.getIntentsByApplicationId(nlpApplication._id))
        assertEquals(listOf("app:runtime"), EntityTypeDefinitionDynamoDAO.getEntityTypes().map { it.name })
        assertEquals(emptyList(), EntityTypeDefinitionDynamoDAO.getAllDictionaryData())
        assertEquals(null, NamespaceConfigurationDynamoDAO.getNamespaceConfiguration("app"))
    }

    @Test
    fun `GIVEN validated sentences in the admin WHEN they are published THEN the parser finds them, and the inbox of the runtime does not replace them`() {
        nlpApplications += nlpApplication
        sentences += sentence("bonjour")
        sentences += sentence("salut", model)
        sentences += sentence("dans l'inbox", inbox)

        val report = nlpPublication.publishAll()
        assertEquals(2, report.written[DynamoPublication.Kind.NLP_SENTENCE])
        assertEquals("bonjour", exact("bonjour")?.text)
        assertEquals("salut", exact("salut")?.text)
        assertNull(exact("dans l'inbox"))
        assertNull(DynamoStore.getItem(DynamoStore.sentenceTable, ClassifiedSentenceDynamoDAO.keyOf(sentences[2]).pk, "dans l'inbox"))

        // the parser had not found it before the publication
        DynamoApplicationRuntimeConfiguration.save(sentence("bonjour", inbox, intent = "unknown"), null)
        assertEquals(validated, exact("bonjour")?.status)
        assertEquals("greetings", exact("bonjour")?.classification?.intentId?.toString())

        // nothing changed: nothing is written, even by a new admin that reads the fingerprints in DynamoDB
        assertEquals(null, nlpPublication.publishAll().written[DynamoPublication.Kind.NLP_SENTENCE])
        val restarted = DynamoPublication(applicationDAO, storyDAO, featureDAO, i18nDAO, nlp = nlpSources)
        assertEquals(null, restarted.publishAll().written[DynamoPublication.Kind.NLP_SENTENCE])
    }

    @Test
    fun `GIVEN published sentences WHEN they are modified in the admin THEN the incremental publication follows, and the complete one finds the deletions`() {
        nlpApplications += nlpApplication
        val old = Instant.now().minusSeconds(3600)
        sentences += sentence("bonjour", updateDate = old)
        sentences += sentence("salut", updateDate = old)
        sentences += sentence("au revoir", updateDate = old)
        sentences += sentence("supprimée", updateDate = old)
        nlpPublication.publishAll()

        // the usage counters do not change the published content
        sentences.replaceAll { if (it.text == "salut") it.copy(usageCount = 10, updateDate = Instant.now()) else it }
        // another intent, and back to the inbox
        sentences.replaceAll { if (it.text == "bonjour") it.copy(classification = Classification("goodbye".toId(), emptyList()), updateDate = Instant.now()) else it }
        sentences.replaceAll { if (it.text == "au revoir") it.copy(status = inbox, updateDate = Instant.now()) else it }
        // deleted from MongoDB, without a trace for the incremental publication
        sentences.removeIf { it.text == "supprimée" }

        val incremental = nlpPublication.publish(setOf(DynamoPublication.Kind.NLP_SENTENCE))
        assertEquals(1, incremental.written[DynamoPublication.Kind.NLP_SENTENCE])
        assertEquals(1, incremental.deleted[DynamoPublication.Kind.NLP_SENTENCE])
        assertEquals("goodbye", exact("bonjour")?.classification?.intentId?.toString())
        assertNull(exact("au revoir"))
        assertNotNull(exact("supprimée"))

        // a deleted intent or entity: the next publication of the sentences is complete
        nlpPublication.start()
        listeners.forEach { it() }
        waitUntil { exact("supprimée") == null }
        assertNotNull(exact("salut"))
    }

    @Test
    fun `GIVEN a started publication WHEN a sentence is validated in the admin THEN it is published at once, and the inbox does not trigger a publication`() {
        nlpApplications += nlpApplication
        sentences += sentence("bonjour")
        // another instance: it keeps the fingerprints of the sentences in memory
        val publication =
            DynamoPublication(applicationDAO, storyDAO, featureDAO, i18nDAO, nlp = nlpSources, interval = Duration.ofHours(1), debounce = Duration.ofMillis(100))
        publication.start()
        waitUntil { exact("bonjour") != null }

        fun saved(sentence: ClassifiedSentence) {
            sentences.removeIf { it.text == sentence.text }
            sentences += sentence
            sentenceListeners.forEach { it(sentence) }
        }
        saved(sentence("salut"))
        waitUntil { exact("salut") != null }
        saved(sentence("salut", inbox))
        waitUntil { exact("salut") == null }

        // neither a sentence of the inbox nor a new usage of a published one
        clearMocks(nlpSources.sentences, answers = false)
        saved(sentence("dans l'inbox", inbox))
        saved(sentence("bonjour").copy(usageCount = 10))
        Thread.sleep(500)
        verify(exactly = 0) { nlpSources.sentences.search(any()) }
        publication.stop()
    }

    @Test
    fun `GIVEN a requested complete publication that fails WHEN the sentences are published again THEN it is complete`() {
        nlpApplications += nlpApplication
        sentences += sentence("bonjour", updateDate = Instant.now().minusSeconds(3600))
        var available = true
        val sources =
            NlpSources(
                applications = nlpSources.applications,
                intents = nlpSources.intents,
                entityTypes = nlpSources.entityTypes,
                sentences =
                    mockk {
                        every { getSentences(any(), any(), any()) } answers {
                            check(available) { "throttled" }
                            sentences.filter { it.status == thirdArg() }
                        }
                        every { search(any()) } answers { nlpSources.sentences.search(firstArg()) }
                    },
            )
        val publication = SentencePublication(sources, Duration.ofHours(1))
        publication.publish()

        // the intent is deleted: its sentences are switched without a new update date
        sentences.replaceAll { it.copy(classification = Classification("goodbye".toId(), emptyList())) }
        publication.requestComplete()
        available = false
        assertFailsWith<IllegalStateException> { publication.publish() }

        available = true
        assertEquals(1, publication.publish().written)
        assertEquals("goodbye", exact("bonjour")?.classification?.intentId?.toString())
    }
}
