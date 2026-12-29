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

package ai.tock.nlp.build

import ai.tock.nlp.core.NlpEngineType
import ai.tock.nlp.front.shared.ApplicationCodec
import ai.tock.nlp.front.shared.ApplicationConfiguration
import ai.tock.nlp.front.shared.ApplicationMonitor
import ai.tock.nlp.front.shared.ModelTester
import ai.tock.nlp.front.shared.ModelUpdater
import ai.tock.nlp.front.shared.Parser
import ai.tock.nlp.front.shared.build.ModelBuildTrigger
import ai.tock.nlp.front.shared.codec.alexa.AlexaCodec
import ai.tock.nlp.front.shared.config.ApplicationDefinition
import ai.tock.nlp.front.shared.config.Classification
import ai.tock.nlp.front.shared.config.ClassifiedEntity
import ai.tock.nlp.front.shared.config.ClassifiedSentence
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus
import ai.tock.nlp.front.shared.config.EntityDefinition
import ai.tock.nlp.front.shared.config.EntityTypeDefinition
import ai.tock.nlp.front.shared.config.IntentDefinition
import ai.tock.shared.injector
import ai.tock.shared.tockInternalInjector
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import com.github.salomonbrys.kodein.bind
import com.github.salomonbrys.kodein.provider
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.litote.kmongo.toId
import java.time.Instant
import java.util.Locale

class BuildModelWorkerTest {
    companion object {
        // FrontClient keeps the first injected instances
        private val config: ApplicationConfiguration = mockk(relaxed = true)
        private val updater: ModelUpdater = mockk(relaxed = true)

        @BeforeAll
        @JvmStatic
        fun beforeAll() {
            tockInternalInjector = KodeinInjector()
            injector.inject(
                Kodein {
                    bind<ApplicationConfiguration>() with provider { config }
                    bind<ModelUpdater>() with provider { updater }
                    bind<Parser>() with provider { mockk<Parser>(relaxed = true) }
                    bind<ApplicationCodec>() with provider { mockk<ApplicationCodec>(relaxed = true) }
                    bind<AlexaCodec>() with provider { mockk<AlexaCodec>(relaxed = true) }
                    bind<ApplicationMonitor>() with provider { mockk<ApplicationMonitor>(relaxed = true) }
                    bind<ModelTester>() with provider { mockk<ModelTester>(relaxed = true) }
                },
            )
        }

        @AfterAll
        @JvmStatic
        fun afterAll() {
            tockInternalInjector = KodeinInjector()
        }
    }

    private val app =
        ApplicationDefinition(
            name = "app",
            namespace = "ns",
            intents = setOf("intent".toId()),
            supportedLocales = setOf(Locale.ENGLISH, Locale.FRENCH),
            nlpEngineType = NlpEngineType.stanford,
            _id = "app".toId(),
            entityNlpEngineType = NlpEngineType.opennlp,
        )

    private fun entityType(
        name: String,
        vararg subEntities: String,
    ) = EntityTypeDefinition(name, subEntities = subEntities.map { EntityDefinition(it, it.substringAfter(":")) })

    private val city = entityType("ns:city")
    private val place = entityType("ns:place", "ns:city")

    // a type may contain itself
    private val trip = entityType("ns:trip", "ns:place", "ns:trip")
    private val unused = entityType("ns:unused", "ns:city")
    private val otherNamespace = entityType("other:trip", "ns:city")

    @BeforeEach
    fun before() {
        clearMocks(config, updater)
        every { config.getApplicationById(app._id) } returns app
        every { config.getEntityTypes() } returns listOf(city, place, trip, unused, otherNamespace)
        every { config.getIntentsByApplicationId(app._id) } returns
            listOf(
                IntentDefinition(
                    "intent",
                    "ns",
                    setOf(app._id),
                    setOf(EntityDefinition("ns:trip", "trip"), EntityDefinition("other:trip", "other")),
                    _id = "intent".toId(),
                ),
            )
    }

    private fun trigger(onlyIfModelNotExists: Boolean) {
        every { updater.getTriggers() } returns listOf(ModelBuildTrigger(app._id, true, onlyIfModelNotExists))
        BuildModelWorker.buildModelForTriggeredApplication()
    }

    private fun checkRebuiltTypes(onlyIfNotExists: Boolean) {
        // not once per locale
        verify(exactly = 1) { config.getEntityTypes() }
        verify(exactly = 4) { updater.updateEntityModelForEntityType(any(), any(), any(), any(), any(), any()) }
        listOf(Locale.ENGLISH, Locale.FRENCH).forEach { locale ->
            listOf(trip, place).forEach { type ->
                verify(exactly = 1) {
                    updater.updateEntityModelForEntityType(emptyList(), app, type, locale, NlpEngineType.opennlp, onlyIfNotExists)
                }
            }
        }
    }

    @Test
    fun `a full rebuild updates the models of the used entity types with sub entities`() {
        trigger(onlyIfModelNotExists = false)
        checkRebuiltTypes(false)
    }

    @Test
    fun `the completion of the missing models includes the entity types with sub entities`() {
        trigger(onlyIfModelNotExists = true)
        checkRebuiltTypes(true)
    }

    @Test
    fun `an incremental build only updates the entity types found in the validated sentences`() {
        val sentence =
            ClassifiedSentence(
                "to Paris",
                Locale.ENGLISH,
                app._id,
                Instant.now(),
                Instant.now(),
                ClassifiedSentenceStatus.validated,
                Classification("intent".toId(), listOf(ClassifiedEntity(place.name, "place", 3, 8))),
                1.0,
                1.0,
            )
        every { config.getSentences(status = ClassifiedSentenceStatus.validated) } returns listOf(sentence)

        BuildModelWorker.buildModelWithValidatedSentences()

        verify(exactly = 1) { updater.updateEntityModelForEntityType(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 1) {
            updater.updateEntityModelForEntityType(listOf(sentence), app, place, Locale.ENGLISH, NlpEngineType.opennlp, false)
        }
    }
}
