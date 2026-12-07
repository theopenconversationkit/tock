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

package ai.tock.bot.mongo

import ai.tock.bot.admin.bot.judge.BotJudgeConfiguration
import ai.tock.bot.admin.bot.judge.BotJudgePromptVersion
import ai.tock.genai.orchestratorclient.requests.PromptTemplate
import ai.tock.genai.orchestratorcore.models.llm.LLMSetting
import ai.tock.genai.orchestratorcore.models.llm.OpenAILLMSetting
import ai.tock.shared.security.key.RawSecretKey
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.litote.kmongo.newId
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class BotJudgeConfigurationMongoDAOTest : AbstractTest() {
    @BeforeEach
    fun cleanup() {
        BotJudgeConfigurationMongoDAO.col.drop()
        BotJudgeConfigurationMongoDAO.versionCol.drop()
    }

    private fun configuration(
        botId: String = "botId1",
        llmSetting: LLMSetting? = null,
    ) = BotJudgeConfiguration(
        _id = newId(),
        namespace = "namespace1",
        botId = botId,
        llmSetting = llmSetting,
        prompt = PromptTemplate(template = "judge {{ answer }}"),
        promptVersion = 1,
    )

    private fun version(
        version: Int,
        botId: String = "botId1",
    ) = BotJudgePromptVersion(
        _id = newId(),
        namespace = "namespace1",
        botId = botId,
        version = version,
        template = "template v$version",
        createdAt = Instant.now().truncatedTo(ChronoUnit.MILLIS),
        createdBy = "admin",
        defaultPrompt = version == 1,
    )

    @Test
    fun `save and find a configuration without dedicated model`() {
        val config = configuration()

        BotJudgeConfigurationMongoDAO.save(config)

        assertEquals(config, BotJudgeConfigurationMongoDAO.findByNamespaceAndBotId("namespace1", "botId1"))
        assertNull(BotJudgeConfigurationMongoDAO.findByNamespaceAndBotId("namespace1", "other"))
    }

    @Test
    fun `save and find a configuration with a dedicated model`() {
        val config =
            configuration(
                llmSetting =
                    OpenAILLMSetting(
                        apiKey = RawSecretKey("apiKey1"),
                        model = "model1",
                        temperature = "0",
                        baseUrl = "https://api.openai.com/v1",
                    ),
            )

        BotJudgeConfigurationMongoDAO.save(config)

        assertEquals(config, BotJudgeConfigurationMongoDAO.findByNamespaceAndBotId("namespace1", "botId1"))
    }

    @Test
    fun `prompt versions are listed most recent first`() {
        listOf(1, 3, 2).forEach { BotJudgeConfigurationMongoDAO.savePromptVersion(version(it)) }
        BotJudgeConfigurationMongoDAO.savePromptVersion(version(4, botId = "other"))

        val versions = BotJudgeConfigurationMongoDAO.findPromptVersions("namespace1", "botId1")

        assertEquals(listOf(3, 2, 1), versions.map { it.version })
        assertEquals(version(1).copy(_id = versions.last()._id, createdAt = versions.last().createdAt), versions.last())
    }

    @Test
    fun `delete removes the configuration and its prompt versions only`() {
        BotJudgeConfigurationMongoDAO.save(configuration())
        BotJudgeConfigurationMongoDAO.save(configuration(botId = "other"))
        BotJudgeConfigurationMongoDAO.savePromptVersion(version(1))
        BotJudgeConfigurationMongoDAO.savePromptVersion(version(1, botId = "other"))

        BotJudgeConfigurationMongoDAO.deleteByNamespaceAndBotId("namespace1", "botId1")

        assertNull(BotJudgeConfigurationMongoDAO.findByNamespaceAndBotId("namespace1", "botId1"))
        assertTrue(BotJudgeConfigurationMongoDAO.findPromptVersions("namespace1", "botId1").isEmpty())
        assertEquals(1, BotJudgeConfigurationMongoDAO.findPromptVersions("namespace1", "other").size)
    }
}
