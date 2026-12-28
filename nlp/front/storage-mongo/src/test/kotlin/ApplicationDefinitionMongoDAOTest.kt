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

package ai.tock.nlp.front.storage.mongo

import ai.tock.nlp.core.NlpEngineType
import ai.tock.nlp.front.shared.config.ApplicationDefinition
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import org.bson.Document
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.litote.kmongo.toId
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ApplicationDefinitionMongoDAOTest : AbstractTest() {
    private val app =
        ApplicationDefinition(
            name = "app",
            namespace = "namespace",
            supportedLocales = setOf(Locale.ENGLISH),
            nlpEngineType = NlpEngineType.systemone,
            entityNlpEngineType = NlpEngineType.opennlp,
            _id = "appId".toId(),
        )

    @AfterEach
    fun cleanup() {
        ApplicationDefinitionMongoDAO.deleteApplicationById(app._id)
    }

    @Test
    fun `entity engine is persisted`() {
        ApplicationDefinitionMongoDAO.save(app)

        assertEquals(app, ApplicationDefinitionMongoDAO.getApplicationById(app._id))
        assertEquals(app, ApplicationDefinitionMongoDAO.getApplicationByNamespaceAndName("namespace", "app"))
    }

    @Test
    fun `effective entity engine is not persisted`() {
        ApplicationDefinitionMongoDAO.save(app)

        val document =
            ApplicationDefinitionMongoDAO.col
                .withDocumentClass(Document::class.java)
                .find()
                .first()
        assertEquals("opennlp", document.get("entityNlpEngineType", Document::class.java)["name"])
        assertNull(document["effectiveEntityNlpEngineType"])
    }

    @Test
    fun `application saved before the entity engine was added is loaded with the intent engine`() {
        ApplicationDefinitionMongoDAO.save(app)
        ApplicationDefinitionMongoDAO.col.updateOne(Filters.eq("_id", "appId"), Updates.unset("entityNlpEngineType"))

        val loaded = assertNotNull(ApplicationDefinitionMongoDAO.getApplicationById(app._id))
        assertNull(loaded.entityNlpEngineType)
        assertEquals(NlpEngineType.systemone, loaded.effectiveEntityNlpEngineType)
    }
}
