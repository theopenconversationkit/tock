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

package ai.tock.nlp.front.service

import ai.tock.nlp.core.NlpEngineType
import ai.tock.nlp.front.service.storage.TestModelDAO
import ai.tock.shared.injector
import ai.tock.shared.tockInternalInjector
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import com.github.salomonbrys.kodein.bind
import com.github.salomonbrys.kodein.provider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ModelTesterServiceTest : AbstractTest() {
    @BeforeEach
    fun before() {
        tockInternalInjector = KodeinInjector()
        injector.inject(
            Kodein {
                import(context.frontTestModule)
                bind<TestModelDAO>() with provider { mockk<TestModelDAO>(relaxed = true) }
            },
        )
        // the DAOs of this object are those of the first test of the JVM: mock the object itself
        mockkObject(ApplicationConfigurationService)
        every { ApplicationConfigurationService.getSentences(any(), any(), any()) } returns emptyList()
        every { context.modelCore.isModelTestSupported(any()) } answers { firstArg<NlpEngineType>() != NlpEngineType.systemone }
    }

    @AfterEach
    fun after() {
        unmockkObject(ApplicationConfigurationService)
    }

    private fun testModels(
        intentEngine: NlpEngineType,
        entityEngine: NlpEngineType? = null,
    ) {
        every { ApplicationConfigurationService.getApplications() } returns
            listOf(app.copy(nlpEngineType = intentEngine, entityNlpEngineType = entityEngine))
        ModelTesterService.testModels()
    }

    @Test
    fun `testModels loads the sentences of the applications with a trained engine`() {
        testModels(NlpEngineType.opennlp)
        verify { ApplicationConfigurationService.getSentences(any(), any(), any()) }
    }

    @Test
    fun `testModels skips the applications with an engine without training`() {
        testModels(NlpEngineType.systemone)
        testModels(NlpEngineType.systemone, NlpEngineType.opennlp)
        verify(exactly = 0) { ApplicationConfigurationService.getSentences(any(), any(), any()) }
        verify(exactly = 0) { context.modelCore.testModel(any(), any()) }
    }
}
