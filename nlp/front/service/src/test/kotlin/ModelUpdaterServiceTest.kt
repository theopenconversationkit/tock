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

import ai.tock.nlp.core.ModelCore
import ai.tock.nlp.core.NlpEngineType
import ai.tock.nlp.front.shared.build.ModelBuild
import ai.tock.nlp.front.shared.config.EntityDefinition
import ai.tock.nlp.front.shared.config.EntityTypeDefinition
import ai.tock.nlp.front.shared.config.SentencesQueryResult
import ai.tock.shared.defaultLocale
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ModelUpdaterServiceTest : AbstractTest() {
    private val model: ModelCore get() = context.modelCore
    private val city = EntityTypeDefinition("namespace:city")
    private val place =
        EntityTypeDefinition("namespace:place", subEntities = listOf(EntityDefinition(city.name, "city")))

    @BeforeEach
    fun before() {
        every { context.entityTypeDefinitionDAO.getEntityTypes() } returns listOf(city, place)
        ConfigurationRepository.refreshEntityTypes()
        clearMocks(triggerDAO)
        // the service keeps the first injected DAOs: mock it instead of the sentence DAO
        mockkObject(ApplicationConfigurationService)
        every { ApplicationConfigurationService.search(any()) } returns SentencesQueryResult(1, listOf(defaultClassifiedSentence))
    }

    @AfterEach
    fun after() {
        unmockkObject(ApplicationConfigurationService)
        clearMocks(triggerDAO)
    }

    private fun update(
        modelExists: Boolean,
        onlyIfNotExists: Boolean,
    ) {
        every { model.isEntityModelExist(any(), any()) } returns modelExists
        ModelUpdaterService.updateEntityModelForEntityType(
            emptyList(),
            app,
            place,
            defaultLocale,
            NlpEngineType.opennlp,
            onlyIfNotExists,
        )
    }

    private fun checkBuilds(count: Int) {
        verify(exactly = count) { ApplicationConfigurationService.search(any()) }
        verify(exactly = count) { model.updateEntityModelForEntityType(any(), match { it.name == place.name }, any()) }
        verify(exactly = count) { triggerDAO.save(match<ModelBuild> { !it.error }) }
    }

    @Test
    fun `the sentences are not loaded and no build is saved when only missing models are requested and the model exists`() {
        update(modelExists = true, onlyIfNotExists = true)
        checkBuilds(0)
        verify(exactly = 0) { triggerDAO.save(any<ModelBuild>()) }
    }

    @Test
    fun `a missing model is built`() {
        update(modelExists = false, onlyIfNotExists = true)
        checkBuilds(1)
    }

    @Test
    fun `an existing model is rebuilt on full rebuild`() {
        update(modelExists = true, onlyIfNotExists = false)
        checkBuilds(1)
    }
}
