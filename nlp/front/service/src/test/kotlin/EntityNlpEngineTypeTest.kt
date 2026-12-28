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
import ai.tock.nlp.front.shared.codec.ApplicationDump
import ai.tock.nlp.front.shared.config.ApplicationDefinition
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EntityNlpEngineTypeTest : AbstractTest() {
    @BeforeEach
    fun before() {
        every { context.core.supportedEntityNlpEngineTypes() } returns setOf(NlpEngineType.opennlp)
    }

    private fun supported(
        intentEngine: NlpEngineType,
        entityEngine: NlpEngineType?,
    ): Boolean =
        ApplicationConfigurationService.isEntityNlpEngineTypeSupported(
            app.copy(nlpEngineType = intentEngine, entityNlpEngineType = entityEngine),
        )

    @Test
    fun `an engine is always supported with itself`() {
        assertTrue(supported(NlpEngineType.rasa, null))
        assertTrue(supported(NlpEngineType.rasa, NlpEngineType.rasa))
    }

    @Test
    fun `only standalone entity engines are supported with another intent engine`() {
        assertTrue(supported(NlpEngineType.systemone, NlpEngineType.opennlp))
        assertFalse(supported(NlpEngineType.systemone, NlpEngineType.rasa))
    }

    @Test
    fun `import keeps the entity engine only if it is supported`() {
        val dump = ApplicationDump(app.copy(nlpEngineType = NlpEngineType.systemone, entityNlpEngineType = NlpEngineType.opennlp))
        every { context.config.getApplicationByNamespaceAndName(any(), any()) } returns null
        every { context.config.save(any<ApplicationDefinition>()) } answers { firstArg() }

        every { context.config.isEntityNlpEngineTypeSupported(any()) } returns true
        assertTrue(ApplicationCodecService.import(namespace, dump).errorMessages.isEmpty())
        verify { context.config.save(match<ApplicationDefinition> { it.entityNlpEngineType == NlpEngineType.opennlp }) }

        every { context.config.isEntityNlpEngineTypeSupported(any()) } returns false
        val report = ApplicationCodecService.import(namespace, dump)
        assertTrue(report.success)
        assertTrue(report.errorMessages.single().contains("opennlp"))
        verify {
            context.config.save(
                match<ApplicationDefinition> { it.nlpEngineType == NlpEngineType.systemone && it.entityNlpEngineType == null },
            )
        }
    }
}
