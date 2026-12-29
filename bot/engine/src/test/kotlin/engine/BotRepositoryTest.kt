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

package ai.tock.bot.engine

import ai.tock.bot.admin.bot.BotApplicationConfiguration
import ai.tock.bot.connector.Connector
import ai.tock.bot.connector.ConnectorConfiguration
import ai.tock.bot.connector.ConnectorProvider
import ai.tock.bot.connector.ConnectorType
import ai.tock.bot.definition.BotDefinition
import ai.tock.bot.definition.BotProvider
import ai.tock.shared.changes.ChangeChecks
import ai.tock.shared.defaultLocale
import ai.tock.shared.mockedVertx
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.invoke
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.vertx.core.Future
import io.vertx.core.internal.ContextInternal
import io.vertx.ext.web.Router
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.litote.kmongo.toId
import kotlin.test.assertEquals

/**
 *
 */
internal class BotRepositoryTest : BotEngineTest() {
    @BeforeEach
    fun retryAtOnce() {
        System.setProperty("tock_change_retry_interval_ms", "0")
    }

    @AfterEach
    fun cleanupRetry() {
        System.clearProperty("tock_change_retry_interval_ms")
        ChangeChecks.unregister("bot configurations")
    }

    private fun registerTestBot(connector: Connector): BotApplicationConfiguration {
        val type = ConnectorType("test")
        BotRepository.registerConnectorProvider(
            object : ConnectorProvider {
                override val connectorType: ConnectorType = type

                override fun connector(connectorConfiguration: ConnectorConfiguration): Connector = connector
            },
        )
        BotRepository.registerBotProvider(
            object : BotProvider {
                override fun botDefinition(): BotDefinition = botDefinition
            },
        )
        every { botConfDAO.save(any<BotApplicationConfiguration>()) } answers { firstArg() }
        return BotApplicationConfiguration(type.id, botDefinition.botId, botDefinition.namespace, botDefinition.nlpModelName, type)
    }

    @Test
    fun `GIVEN configurations that cannot be read at startup WHEN the changes are checked THEN the bots are installed, once`() {
        val connector: Connector = mockk(relaxed = true)
        val configuration = registerTestBot(connector)
        every { botConfDAO.getConfigurations() } throws IllegalStateException("throttled")

        BotRepository.installBots(emptyList())
        ChangeChecks.runAll()
        verify(exactly = 0) { connector.register(any()) }

        every { botConfDAO.getConfigurations() } returns listOf(configuration)
        repeat(3) { ChangeChecks.runAll() }
        verify(exactly = 1) { connector.register(any()) }
    }

    @Test
    fun `GIVEN a configuration that cannot be installed WHEN the changes are checked THEN it is installed, and the others are kept`() {
        val connector: Connector = mockk(relaxed = true)
        val configuration = registerTestBot(connector)
        val other = configuration.copy(applicationId = "other", path = "/other", _id = "other".toId())
        every { botConfDAO.getConfigurations() } returns listOf(configuration, other)
        every { botConfDAO.save(match<BotApplicationConfiguration> { it.applicationId == "other" }) } throws IllegalStateException("throttled")

        BotRepository.installBots(emptyList())
        verify(exactly = 1) { connector.register(any()) }

        every { botConfDAO.save(any<BotApplicationConfiguration>()) } answers { firstArg() }
        repeat(3) { ChangeChecks.runAll() }

        // the failed one, once: its connector was not registered the first time
        verify(exactly = 2) { connector.register(any()) }
        verify(exactly = 2) { botConfDAO.save(match<BotApplicationConfiguration> { it.applicationId == "other" }) }
    }

    @Test
    fun `installBots calls nlpClient#createApplication`() {
        BotRepository.registerBotProvider(
            object : BotProvider {
                override fun botDefinition(): BotDefinition = botDefinition
            },
        )
        BotRepository.registerConnectorProvider(
            object : ConnectorProvider {
                override val connectorType: ConnectorType = ConnectorType.none

                override fun connector(connectorConfiguration: ConnectorConfiguration): Connector = mockk(relaxed = true)
            },
        )
        BotRepository.installBots(emptyList())
        verify { nlpClient.createApplication(botDefinition.namespace, botDefinition.nlpModelName, defaultLocale) }
    }

    @Test
    fun `installBots refreshes the configuration from the stored bot configuration`() {
        val connectorType = ConnectorType("test")
        val botId = botDefinition.botId
        val botConfs =
            listOf(
                BotApplicationConfiguration(
                    connectorType.id,
                    botId,
                    botDefinition.namespace,
                    botDefinition.nlpModelName,
                    connectorType,
                    parameters = mapOf("test" to "test"),
                ),
            )
        val connectorProvider =
            object : ConnectorProvider {
                override val connectorType: ConnectorType = connectorType

                override fun connector(connectorConfiguration: ConnectorConfiguration): Connector = mockk(relaxed = true)
            }
        BotRepository.registerConnectorProvider(connectorProvider)
        BotRepository.registerBotProvider(
            object : BotProvider {
                override fun botDefinition(): BotDefinition = botDefinition
            },
        )

        every { botConfDAO.getConfigurations() } returns botConfs
        BotRepository.installBots(emptyList())
        verify { botConfDAO.save(match<BotApplicationConfiguration> { it.parameters.containsKey("test") }) }
    }

    @Test
    fun `installBots uses existing stored bot configuration`() {
        val connectorType = ConnectorType("test")
        val botId = botDefinition.botId
        val connector: Connector = mockk(relaxed = true)
        val botConfs =
            listOf(
                BotApplicationConfiguration(
                    connectorType.id,
                    botId,
                    botDefinition.namespace,
                    botDefinition.nlpModelName,
                    connectorType,
                    parameters = mapOf("test" to "test"),
                ),
            )
        val connectorProvider =
            object : ConnectorProvider {
                override val connectorType: ConnectorType = connectorType

                override fun connector(connectorConfiguration: ConnectorConfiguration): Connector = connector
            }
        BotRepository.registerConnectorProvider(connectorProvider)
        BotRepository.registerBotProvider(
            object : BotProvider {
                override fun botDefinition(): BotDefinition = botDefinition
            },
        )

        every { botConfDAO.getConfigurations() } returns botConfs
        BotRepository.installBots(emptyList())
        verify { connector.register(any()) }
    }

    @Test
    fun `installBots without configuration and connector is ok`() {
        BotRepository.registerBotProvider(
            object : BotProvider {
                override fun botDefinition(): BotDefinition = botDefinition
            },
        )

        BotRepository.installBots(emptyList())

        verify(exactly = 0) { connector.register(any()) }
    }

    @Test
    fun `install a bot with a configuration with an unknown connector provider does not crash`() {
        val connectorType = ConnectorType("unknownType")
        val botId = botDefinition.botId
        val connector: Connector = mockk(relaxed = true)
        val botConfs =
            listOf(
                BotApplicationConfiguration(
                    connectorType.id,
                    botId,
                    botDefinition.namespace,
                    botDefinition.nlpModelName,
                    connectorType,
                    parameters = mapOf("test" to "test"),
                ),
            )
        val connectorProvider =
            object : ConnectorProvider {
                override val connectorType: ConnectorType = ConnectorType("other")

                override fun connector(connectorConfiguration: ConnectorConfiguration): Connector = mockk(relaxed = true)
            }
        BotRepository.registerConnectorProvider(connectorProvider)
        BotRepository.registerBotProvider(
            object : BotProvider {
                override fun botDefinition(): BotDefinition = botDefinition
            },
        )
        every { botConfDAO.getConfigurations() } returns botConfs
        BotRepository.installBots(emptyList())
        verify(exactly = 0) { connector.register(any()) }
    }

    @Test
    fun `uninstall a configuration from an update calls controller#unregisterServices`() {
        val connectorType = ConnectorType("test")
        val botId = botDefinition.botId
        val connector: Connector = mockk(relaxed = true)
        val botConfs1 =
            listOf(
                BotApplicationConfiguration(
                    connectorType.id,
                    botId,
                    botDefinition.namespace,
                    botDefinition.nlpModelName,
                    connectorType,
                    parameters = mapOf("test" to "value1"),
                    _id = "id".toId(),
                ),
            )
        val botConfs2 =
            listOf(
                BotApplicationConfiguration(
                    connectorType.id,
                    botId,
                    botDefinition.namespace,
                    botDefinition.nlpModelName,
                    connectorType,
                    parameters = mapOf("test" to "value2"),
                    _id = "id".toId(),
                ),
            )
        val connectorProvider =
            object : ConnectorProvider {
                override val connectorType: ConnectorType = connectorType

                override fun connector(connectorConfiguration: ConnectorConfiguration): Connector = connector
            }
        BotRepository.registerConnectorProvider(connectorProvider)
        BotRepository.registerBotProvider(
            object : BotProvider {
                override fun botDefinition(): BotDefinition = botDefinition
            },
        )

        val verticleSlot: CapturingSlot<BotVerticle> = slot()
        every { mockedVertx.deployVerticle(capture(verticleSlot)) } answers {
            verticleSlot.captured.init(mockedVertx, mockk<ContextInternal>(relaxed = true))
            Future.succeededFuture()
        }

        val appSlot: CapturingSlot<BotApplicationConfiguration> = slot()
        every { botConfDAO.save(capture(appSlot)) } answers { appSlot.captured }
        // first time conf1, second time conf2
        var listenChangesCalled = false
        every { botConfDAO.getConfigurations() } answers {
            if (listenChangesCalled) {
                botConfs2
            } else {
                botConfs1
            }
        }
        // listen changes
        every { botConfDAO.listenChanges(captureLambda()) } answers {
            // first configure the verticle
            verticleSlot.captured.configure()
            // then check path is healthcheck + files + /1
            assertEquals(3, verticleSlot.captured.router.routes.size)
            assertEquals(
                "/1",
                verticleSlot.captured.router.routes[1]
                    .path,
            )
            // then call the update
            listenChangesCalled = true
            lambda<() -> Unit>().invoke()
        }
        // listen connector
        val controllerSlot: CapturingSlot<ConnectorController> = slot()

        val installer1: (Router) -> Unit = mockk()
        every { installer1(any()) } answers {
            verticleSlot.captured.router
                .route("/1")
                .handler {}
        }
        val installer2: (Router) -> Unit = mockk()
        every { installer2(any()) } answers {
            verticleSlot.captured.router
                .route("/2")
                .handler {}
        }
        every { connector.register(capture(controllerSlot)) } answers {
            controllerSlot.captured.registerServices(
                "/a",
                if (listenChangesCalled) installer2 else installer1,
            )
        }

        BotRepository.installBots(emptyList())

        // check verticle contains installer2 route (and so unregister has been called on installer1)
        assertEquals(3, verticleSlot.captured.router.routes.size)
        assertEquals(
            "/2",
            verticleSlot.captured.router.routes[2]
                .path,
        )
    }
}
