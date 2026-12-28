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

import ai.tock.nlp.front.client.FrontClient
import ai.tock.nlp.front.shared.build.ModelBuildTrigger
import ai.tock.nlp.front.shared.config.ApplicationDefinition
import ai.tock.nlp.front.shared.config.ClassifiedSentence
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.deleted
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.model
import ai.tock.nlp.front.shared.config.ClassifiedSentenceStatus.validated
import ai.tock.nlp.front.shared.config.EntityTypeDefinition
import ai.tock.shared.booleanProperty
import ai.tock.shared.error
import ai.tock.shared.namespace
import mu.KotlinLogging
import org.litote.kmongo.Id
import java.util.Locale

/**
 *
 */
class BuildModelWorker {
    data class ModelRefreshKey(
        val applicationId: Id<ApplicationDefinition>,
        val language: Locale,
    )

    companion object {
        private val logger = KotlinLogging.logger {}
        private val testModelEnabled = booleanProperty("tock_test_model_enabled", true)
        internal val cleanupModelEnabled = booleanProperty("tock_cleanup_model_enabled", true)

        private val front = FrontClient

        fun updateAllModels() {
            FrontClient.getApplications().forEach { updateApplicationModels(it) }
        }

        private fun updateApplicationModels(
            app: ApplicationDefinition,
            onlyIfNotExists: Boolean = false,
        ) {
            logger.info { "Rebuild all models for application ${app.name} and nlp engine ${app.nlpEngineType.name}" }
            val entityTypes = getEntityTypesWithSubEntities(app)
            app.supportedLocales.forEach { locale ->
                front.updateIntentsModelForApplication(emptyList(), app, locale, app.nlpEngineType, onlyIfNotExists)
                app.intents.forEach { intentId ->
                    logger.info { "start model update for ${app.name}, intent $intentId and $locale" }
                    front.updateEntityModelForIntent(
                        emptyList(),
                        app,
                        intentId,
                        locale,
                        app.effectiveEntityNlpEngineType,
                        onlyIfNotExists,
                    )
                }
                // the sentences already in the model are loaded by the updater
                updateEntityModels(app, locale, entityTypes.associateWith { emptyList() }, onlyIfNotExists)
            }
        }

        /**
         * The entity types with sub entities used by the intents of the application, at any level.
         */
        private fun getEntityTypesWithSubEntities(app: ApplicationDefinition): List<EntityTypeDefinition> {
            val entityTypes = front.getEntityTypes().associateBy { it.name }
            val used = linkedSetOf<String>()

            fun addWithSubEntities(name: String) {
                if (used.add(name)) {
                    entityTypes[name]?.subEntities?.forEach { addWithSubEntities(it.entityTypeName) }
                }
            }
            front.getIntentsByApplicationId(app._id).forEach { intent ->
                intent.entities.forEach { addWithSubEntities(it.entityTypeName) }
            }

            return used
                .mapNotNull { entityTypes[it] }
                .filter { it.subEntities.isNotEmpty() && it.name.namespace() == app.namespace }
        }

        private fun updateModel(
            key: ModelRefreshKey,
            sentences: List<ClassifiedSentence>,
            onlyIfNotExists: Boolean = false,
        ) {
            try {
                val app = front.getApplicationById(key.applicationId)
                if (app == null) {
                    logger.warn { "Unknown application : $key" }
                    return
                }
                logger.info { "Start model update for ${app.name} and ${key.language}" }
                logger.trace { "New sentences : ${sentences.map { it.text }}" }

                front.updateIntentsModelForApplication(sentences, app, key.language, app.nlpEngineType, onlyIfNotExists)
                sentences.groupBy { it.classification.intentId }.forEach { (intentId, intentSentences) ->
                    logger.info { "start model update for ${app.name}, intent $intentId and ${key.language}" }
                    front.updateEntityModelForIntent(
                        intentSentences,
                        app,
                        intentId,
                        key.language,
                        app.effectiveEntityNlpEngineType,
                        onlyIfNotExists,
                    )
                }

                updateEntityModels(app, key.language, getSentencesByEntityType(app, sentences), onlyIfNotExists)

                logger.info { "Model updated for ${app.name} and ${key.language}" }
            } catch (e: Throwable) {
                logger.error(e)
            } finally {
                logger.info { "end model update for ${key.language}" }
                front.switchSentencesStatus(sentences, model)
            }
        }

        /**
         * The entity types with sub entities found in the [sentences], with the sentences containing them.
         */
        private fun getSentencesByEntityType(
            app: ApplicationDefinition,
            sentences: List<ClassifiedSentence>,
        ): Map<EntityTypeDefinition, List<ClassifiedSentence>> =
            front
                .getEntityTypes()
                .filter { it.subEntities.isNotEmpty() }
                .filter { it.name.namespace() == app.namespace }
                .associateWith { entityType -> sentences.filter { it.classification.containsEntityOrSubEntity(entityType.name) } }
                .filterValues { it.isNotEmpty() }

        private fun updateEntityModels(
            app: ApplicationDefinition,
            locale: Locale,
            sentencesByEntityType: Map<EntityTypeDefinition, List<ClassifiedSentence>>,
            onlyIfNotExists: Boolean,
        ) {
            sentencesByEntityType.forEach { (entityType, sentences) ->
                logger.info { "start model update for ${app.name}, entity type ${entityType.name} and $locale" }
                front.updateEntityModelForEntityType(
                    sentences,
                    app,
                    entityType,
                    locale,
                    app.effectiveEntityNlpEngineType,
                    onlyIfNotExists,
                )
            }
        }

        fun buildModelWithValidatedSentences(): Boolean {
            val validatedSentences: List<ClassifiedSentence> = front.getSentences(status = validated)
            if (validatedSentences.isNotEmpty()) {
                logger.debug { "Sentences to update : ${validatedSentences.map { it.text }}" }

                val refreshKeyMap =
                    validatedSentences.groupBy { ModelRefreshKey(it.applicationId, it.language) }
                logger.info { "Model refresh keys : ${refreshKeyMap.keys}" }
                refreshKeyMap.forEach {
                    updateModel(it.key, it.value)
                }
                logger.info { "end model update" }
                return true
            }
            return false
        }

        fun buildModelWithDeletedSentences(): Boolean {
            val deletedSentences: List<ClassifiedSentence> = front.getSentences(status = deleted)
            if (deletedSentences.isNotEmpty()) {
                logger.debug { "Sentences to remove from model : ${deletedSentences.map { it.text }}" }

                val refreshKeyMap =
                    deletedSentences.map { ModelRefreshKey(it.applicationId, it.language) }.distinct()
                logger.info { "Model refresh keys : $refreshKeyMap" }
                refreshKeyMap.forEach {
                    updateModel(it, emptyList())
                }
                front.deleteSentencesByStatus(deleted)
                logger.info { "end model update" }
                return true
            }
            return false
        }

        fun buildModelForTriggeredApplication(): Boolean {
            val triggers: List<ModelBuildTrigger> = front.getTriggers()
            if (triggers.isNotEmpty()) {
                triggers[0].let { trigger ->
                    logger.info { "use trigger $trigger" }
                    front.deleteTrigger(trigger)
                    front.getApplicationById(trigger.applicationId)?.let {
                        updateApplicationModels(it, trigger.onlyIfModelNotExists)
                    } ?: logger.warn {
                        "unknown application id trigger $trigger - skipped"
                    }
                }
                return true
            }
            return false
        }

        fun testModels(): Boolean {
            if (testModelEnabled) {
                logger.info { "Start testing models" }
                front.testModels()
                return true
            }
            return false
        }

        fun completeModel() {
            logger.info { "trigger build to check not existing models" }
            front.getApplications().forEach {
                front.triggerBuild(ModelBuildTrigger(it._id, true, true))
            }
        }

        fun cleanupModel() {
            if (cleanupModelEnabled) {
                logger.debug { "remove orphan models..." }
                front.deleteOrphans()
                logger.debug { "end remove orphan models" }
            }
        }
    }
}
