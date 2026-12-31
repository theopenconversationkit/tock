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

package ai.tock.storage.dynamodb

import ai.tock.bot.admin.bot.BotApplicationConfiguration
import ai.tock.bot.admin.bot.BotConfiguration
import ai.tock.bot.connector.ConnectorMessage
import ai.tock.bot.connector.ConnectorType
import ai.tock.bot.definition.BotDefinition
import ai.tock.bot.definition.StoryDefinition
import ai.tock.bot.definition.story
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.dialog.Dialog
import ai.tock.bot.engine.dialog.Story
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.bot.engine.user.UserTimeline
import ai.tock.shared.bytecode.BytecodeDependencies
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.litote.kmongo.newId
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.CancellationReason
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A custom message of a connector, stored apart from the dialog. */
data class TestConnectorMessage(
    val payload: String,
) : ConnectorMessage {
    override val connectorType: ConnectorType = ConnectorType("test")
}

/**
 * The DynamoDB storage, on DynamoDB Local, on a classpath without MongoDB, Vert.x nor tock-shared.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DynamoStorageTest {
    private val user = PlayerId("user", PlayerType.user)
    private val bot = PlayerId("bot", PlayerType.bot)
    private val greetings: StoryDefinition = story("greetings") {}
    private val botDefinition: BotDefinition = mockk(relaxed = true) { every { namespace } returns "app" }

    @BeforeAll
    fun start() {
        DynamoLocal.start()
    }

    private fun timelineWithDialog(player: PlayerId = user): UserTimeline {
        val timeline = UserTimeline(player)
        val dialog = Dialog(setOf(player, bot))
        val story = Story(greetings, greetings.mainIntent())
        story.actions += SendSentence(player, "connector", bot, "hello")
        story.actions += SendSentence(bot, "connector", player, null, mutableListOf<ConnectorMessage>(TestConnectorMessage("custom")))
        dialog.stories += story
        timeline.dialogs += dialog
        return timeline
    }

    @Test
    fun `the storage runs without MongoDB, Vert_x nor tock-shared`() {
        assertFailsWith<ClassNotFoundException> { Class.forName("com.mongodb.client.MongoClient") }
        assertFailsWith<ClassNotFoundException> { Class.forName("io.vertx.core.Vertx") }
        assertFailsWith<ClassNotFoundException> { Class.forName("ai.tock.shared.vertx.WebVerticle") }
        val violations =
            BytecodeDependencies.violations(BytecodeDependencies.locationOf(UserTimelineDynamoDAO::class.java), forbidden = {
                it.startsWith("com/mongodb/") || it.startsWith("org/bson/") || it.startsWith("io/vertx/")
            })
        assertEquals("", violations.joinToString("\n"))
    }

    @Test
    fun `GIVEN a timeline with a dialog WHEN it is saved and loaded THEN the dialog and the custom messages are back`() {
        val timeline = timelineWithDialog()

        runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }
        val loaded = runBlocking { UserTimelineDynamoDAO.loadWithLastValidDialog("app", user) { greetings } }

        val dialog = assertNotNull(loaded.currentDialog)
        assertEquals(timeline.currentDialog!!.id, dialog.id)
        val actions = dialog.stories.single().actions
        assertEquals("hello", (actions[0] as SendSentence).stringText)
        assertEquals(listOf<ConnectorMessage>(TestConnectorMessage("custom")), (actions[1] as SendSentence).messages)
        assertTrue(runBlocking { UserTimelineDynamoDAO.getSnapshots(dialog.id) }.isNotEmpty())
    }

    private fun load(player: PlayerId): UserTimeline = runBlocking { UserTimelineDynamoDAO.loadWithLastValidDialog("app", player) { greetings } }

    private fun customMessages(dialog: Dialog): List<Map<String, AttributeValue>> = DynamoStore.queryPartition(DynamoStore.runtimeTable, "DLG#${dialog.id}", "CM#", consistentRead = true)

    @Test
    fun `GIVEN a dialog too long WHEN it is split THEN the custom messages of its last actions follow, and the previous dialog keeps its own`() {
        val player = PlayerId("split", PlayerType.user)
        runBlocking { UserTimelineDynamoDAO.save(timelineWithDialog(player), botDefinition) }
        val timeline = load(player)
        val previous = timeline.currentDialog!!

        val max = UserTimelineDynamoDAO.maxActionsByDialog
        UserTimelineDynamoDAO.maxActionsByDialog = 1
        try {
            runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }
        } finally {
            UserTimelineDynamoDAO.maxActionsByDialog = max
        }

        val next = timeline.currentDialog!!
        assertTrue(next.id != previous.id)
        assertEquals(2, previous.actionsSize)
        assertEquals(2, next.actionsSize)
        assertEquals(1, customMessages(previous).size)
        assertEquals(1, customMessages(next).size)
    }

    @Test
    fun `GIVEN custom messages that expire soon WHEN their dialog goes on THEN they live as long as the dialog`() {
        val player = PlayerId("active", PlayerType.user)
        runBlocking { UserTimelineDynamoDAO.save(timelineWithDialog(player), botDefinition) }

        fun expiration(): Instant {
            val item = customMessages(load(player).currentDialog!!).single()
            return Instant.ofEpochSecond(item.getValue(TTL).n().toLong())
        }

        // saved again when the messages expire in [hours]: the new expiration, from now
        fun saveWithExpirationIn(hours: Long): Duration {
            val item = customMessages(load(player).currentDialog!!).single()
            val expiration = Instant.now() + Duration.ofHours(hours)
            DynamoStore.putItem(DynamoStore.runtimeTable, item + (TTL to AttributeValue.fromN("${expiration.epochSecond}")))
            runBlocking { UserTimelineDynamoDAO.save(load(player), botDefinition) }
            return Duration.between(Instant.now(), expiration())
        }

        assertTrue(saveWithExpirationIn(48) > Duration.ofDays(6))
        // not written at each turn
        assertTrue(saveWithExpirationIn(24 * 6) <= Duration.ofDays(6))
        val sentences = load(player).currentDialog!!.allActions().filterIsInstance<SendSentence>()
        val messages = sentences.flatMap { it.messages }
        assertEquals(listOf<ConnectorMessage>(TestConnectorMessage("custom")), messages)
    }

    @Test
    fun `GIVEN a configuration deleted by the admin WHEN a runtime installs the bot it has read before THEN it is not created again`() {
        val configuration = BotApplicationConfiguration("deleted", "bot", "app", "bot", ConnectorType("test"), path = "/deleted")

        assertEquals(configuration, BotApplicationConfigurationDynamoDAO.saveInstalled(configuration))

        assertTrue(BotApplicationConfigurationDynamoDAO.getConfigurations().none { it.applicationId == "deleted" })
    }

    @Test
    fun `GIVEN a saved timeline WHEN it is removed THEN a new timeline is loaded`() {
        val player = PlayerId("removed", PlayerType.user)
        val timeline = timelineWithDialog(player).apply { userState.setFlag("f", 60, "v") }
        runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }
        assertEquals("v", runBlocking { UserTimelineDynamoDAO.loadWithoutDialogs("app", player) }.userState.getFlag("f"))

        runBlocking { UserTimelineDynamoDAO.remove("app", player) }

        val reloaded = runBlocking { UserTimelineDynamoDAO.loadWithLastValidDialog("app", player) { greetings } }
        assertEquals(null, reloaded.userState.getFlag("f"))
        assertTrue(reloaded.dialogs.isEmpty())
    }

    @Test
    fun `GIVEN a saved timeline WHEN the player id changes THEN its timeline and dialogs follow`() {
        val old = PlayerId("old", PlayerType.user)
        val new = PlayerId("new", PlayerType.user)
        val timeline = timelineWithDialog(old)
        runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }

        runBlocking { UserTimelineDynamoDAO.updatePlayerId("app", old, new) }

        val moved = runBlocking { UserTimelineDynamoDAO.loadWithLastValidDialog("app", new) { greetings } }
        val dialog = assertNotNull(moved.currentDialog)
        assertEquals(timeline.currentDialog!!.id, dialog.id)
        assertTrue(new in dialog.playerIds && old !in dialog.playerIds)
        assertEquals(
            new,
            dialog.stories
                .single()
                .actions
                .first()
                .playerId,
        )
    }

    @Test
    fun `GIVEN a saved timeline WHEN a client id is added to its player THEN its dialog is kept`() {
        val player = PlayerId("same_id", PlayerType.user)
        val timeline = timelineWithDialog(player)
        runBlocking { UserTimelineDynamoDAO.save(timeline, botDefinition) }

        runBlocking { UserTimelineDynamoDAO.updatePlayerId("app", player, player.copy(clientId = "client")) }

        val updated = runBlocking { UserTimelineDynamoDAO.loadWithLastValidDialog("app", player) { greetings } }
        assertEquals(timeline.currentDialog!!.id, updated.currentDialog?.id)
    }

    @Test
    fun `GIVEN a throttled table WHEN a configuration is saved THEN the failure is thrown, unlike a unique constraint violation`() {
        val configuration = BotApplicationConfiguration("throttled", "bot", "app", "bot", ConnectorType("test"), path = "/throttled")
        val client = DynamoStore.client
        val throttled =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DynamoDbClient::class.java)) { _, method, args ->
                if (method.name == "transactWriteItems") {
                    val reason = CancellationReason.builder().code("ThrottlingError").build()
                    throw TransactionCanceledException.builder().cancellationReasons(reason).build()
                }
                method.invoke(client, *args.orEmpty())
            } as DynamoDbClient
        mockkObject(DynamoStore)
        try {
            every { DynamoStore.client } returns throttled
            assertFailsWith<TransactionCanceledException> { BotApplicationConfigurationDynamoDAO.save(configuration) }
        } finally {
            unmockkObject(DynamoStore)
        }

        // the path is unique
        BotApplicationConfigurationDynamoDAO.save(configuration)
        BotApplicationConfigurationDynamoDAO.save(configuration.copy(applicationId = "same_path", _id = newId()))
        assertTrue(BotApplicationConfigurationDynamoDAO.getConfigurations().none { it.applicationId == "same_path" })
    }

    @Test
    fun `GIVEN bot configurations WHEN they are saved THEN the runtime reads them`() {
        val configuration =
            BotApplicationConfiguration("whatsapp", "slice", "app", "slice", ConnectorType("whatsapp_cloud"), path = "/whatsapp")
        val botConfiguration = BotConfiguration("slice", "slice", "app", "slice")

        BotApplicationConfigurationDynamoDAO.save(configuration)
        BotApplicationConfigurationDynamoDAO.save(botConfiguration)

        assertEquals(listOf(configuration), BotApplicationConfigurationDynamoDAO.getConfigurations().filter { it.applicationId == "whatsapp" })
        assertEquals(botConfiguration, BotApplicationConfigurationDynamoDAO.getBotConfigurationsByNamespaceAndNameAndBotId("app", "slice", "slice"))
    }
}
