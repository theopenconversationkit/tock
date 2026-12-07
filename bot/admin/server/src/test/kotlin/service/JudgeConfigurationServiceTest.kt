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

import ai.tock.bot.admin.AbstractTest
import ai.tock.bot.admin.BotAdminService
import ai.tock.bot.admin.bot.judge.BotJudgeConfiguration
import ai.tock.bot.admin.bot.judge.BotJudgeConfigurationDAO
import ai.tock.bot.admin.bot.judge.BotJudgePromptVersion
import ai.tock.bot.admin.bot.observability.BotObservabilityConfigurationDAO
import ai.tock.bot.admin.bot.rag.BotRAGConfiguration
import ai.tock.bot.admin.bot.rag.BotRAGConfigurationDAO
import ai.tock.bot.admin.model.genai.BotJudgeConfigurationDTO
import ai.tock.bot.admin.story.StoryDefinitionConfigurationDAO
import ai.tock.bot.engine.user.UserLock
import ai.tock.genai.orchestratorclient.requests.PromptTemplate
import ai.tock.genai.orchestratorclient.responses.ProviderSettingStatusResponse
import ai.tock.genai.orchestratorclient.services.LLMProviderService
import ai.tock.genai.orchestratorcore.models.llm.LLMSetting
import ai.tock.genai.orchestratorcore.models.llm.OpenAILLMSetting
import ai.tock.genai.orchestratorcore.models.llm.OpenAILLMSettingDTO
import ai.tock.shared.security.key.RawSecretKey
import ai.tock.shared.tockInternalInjector
import ai.tock.translator.I18nDAO
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import com.github.salomonbrys.kodein.bind
import com.github.salomonbrys.kodein.provider
import com.github.salomonbrys.kodein.singleton
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.litote.kmongo.newId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JudgeConfigurationServiceTest : AbstractTest() {
    companion object {
        const val NAMESPACE = "namespace"
        const val BOT_ID = "app"

        private val judgeDao: BotJudgeConfigurationDAO = mockk(relaxed = true)
        private val ragDao: BotRAGConfigurationDAO = mockk()
        private val llmProviderService: LLMProviderService = mockk()

        init {
            tockInternalInjector = KodeinInjector()
            tockInternalInjector.inject(
                Kodein {
                    import(defaultModulesBinding())
                    bind<BotJudgeConfigurationDAO>() with singleton { judgeDao }
                    bind<BotRAGConfigurationDAO>() with singleton { ragDao }
                    bind<LLMProviderService>() with singleton { llmProviderService }
                    bind<BotObservabilityConfigurationDAO>() with provider { mockk(relaxed = true) }
                    // Needed by the initialization of BotAdminService.
                    bind<StoryDefinitionConfigurationDAO>() with provider { mockk(relaxed = true) }
                    bind<I18nDAO>() with provider { mockk(relaxed = true) }
                    bind<UserLock>() with provider { mockk(relaxed = true) }
                },
            )
        }

        private fun request(
            template: String,
            defaultPrompt: Boolean = false,
            llmSetting: OpenAILLMSettingDTO? = null,
        ) = BotJudgeConfigurationDTO(
            namespace = NAMESPACE,
            botId = BOT_ID,
            llmSetting = llmSetting,
            prompt = PromptTemplate(template = template, inputs = mapOf("answer" to "ignored")),
            defaultPrompt = defaultPrompt,
        )

        private fun saved(
            template: String,
            version: Int,
        ) = BotJudgeConfiguration(
            _id = newId(),
            namespace = NAMESPACE,
            botId = BOT_ID,
            llmSetting = null,
            prompt = PromptTemplate(template = template),
            promptVersion = version,
        )
    }

    @BeforeEach
    fun setUp() {
        mockkObject(BotAdminService)
        every { BotAdminService.getBotConfigurationsByNamespaceAndBotId(NAMESPACE, BOT_ID) } returns
            listOf(aApplication.copy(namespace = NAMESPACE, botId = BOT_ID))
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(BotAdminService)
        clearAllMocks()
    }

    @Test
    fun `first save creates version 1 and drops the prompt inputs`() {
        every { judgeDao.findByNamespaceAndBotId(NAMESPACE, BOT_ID) } returns null
        val version = slot<BotJudgePromptVersion>()
        every { judgeDao.savePromptVersion(capture(version)) } answers { version.captured }

        val saved = JudgeConfigurationService.saveConfiguration(request("v1", defaultPrompt = true), "admin")

        assertEquals(1, saved.promptVersion)
        assertTrue(saved.prompt.inputs.isEmpty())
        assertNull(saved.llmSetting)
        verify { judgeDao.save(saved) }
        assertEquals(1, version.captured.version)
        assertEquals("v1", version.captured.template)
        assertEquals("admin", version.captured.createdBy)
        assertTrue(version.captured.defaultPrompt)
    }

    @Test
    fun `a changed template creates the next version`() {
        val existing = saved("v2", version = 2)
        every { judgeDao.findByNamespaceAndBotId(NAMESPACE, BOT_ID) } returns existing
        val version = slot<BotJudgePromptVersion>()
        every { judgeDao.savePromptVersion(capture(version)) } answers { version.captured }

        val saved = JudgeConfigurationService.saveConfiguration(request("v3"), "admin")

        assertEquals(existing._id, saved._id)
        assertEquals(3, saved.promptVersion)
        assertEquals(3, version.captured.version)
        assertFalse(version.captured.defaultPrompt)
    }

    @Test
    fun `an unchanged template keeps the version`() {
        every { judgeDao.findByNamespaceAndBotId(NAMESPACE, BOT_ID) } returns saved("v2", version = 2)

        val saved = JudgeConfigurationService.saveConfiguration(request("v2"), "admin")

        assertEquals(2, saved.promptVersion)
        verify(exactly = 0) { judgeDao.savePromptVersion(any()) }
    }

    @Test
    fun `a dedicated model is checked before saving`() {
        every { judgeDao.findByNamespaceAndBotId(NAMESPACE, BOT_ID) } returns null
        every { llmProviderService.checkSetting(any()) } returns ProviderSettingStatusResponse(valid = true)

        val saved =
            JudgeConfigurationService.saveConfiguration(
                request(
                    "v1",
                    llmSetting =
                        OpenAILLMSettingDTO(
                            apiKey = "key",
                            model = "judge-model",
                            temperature = "0",
                            baseUrl = "https://api.openai.com/v1",
                        ),
                ),
                "admin",
            )

        assertEquals("judge-model", saved.llmSetting?.let { JudgeConfigurationService.modelLabel(it) })
        verify { llmProviderService.checkSetting(any()) }
    }

    @Test
    fun `the judge model falls back to the question answering model`() {
        val answeringModel: LLMSetting =
            OpenAILLMSetting(
                apiKey = RawSecretKey("key"),
                model = "answering-model",
                temperature = "0",
                baseUrl = "https://api.openai.com/v1",
            )
        val ragConfiguration = mockk<BotRAGConfiguration> { every { questionAnsweringLlmSetting } returns answeringModel }
        every { ragDao.findByNamespaceAndBotId(NAMESPACE, BOT_ID) } returns ragConfiguration

        assertEquals(answeringModel, JudgeConfigurationService.resolveLlmSetting(saved("v1", version = 1)))
    }
}
