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

package ai.tock.nlp.model.service.engine

import ai.tock.nlp.core.NlpEngineType
import ai.tock.nlp.model.ClassifierContext
import ai.tock.nlp.model.ClassifierContextKey
import ai.tock.nlp.model.EntityCallContext
import ai.tock.nlp.model.EntityContext
import ai.tock.nlp.model.IntentContext
import ai.tock.nlp.model.TokenizerContext
import ai.tock.shared.ThreadSafe

/**
 *
 */
@ThreadSafe
internal object NlpEngineRepository {
    private val repository: Map<NlpEngineType, NlpEngineProvider> =
        SupportedNlpEnginesProvider.engines().associateBy { it.type }

    fun registeredNlpEngineTypes(): Set<NlpEngineType> = repository.keys

    fun standaloneEntityNlpEngineTypes(): Set<NlpEngineType> = repository.filterValues { it.supportStandaloneEntityExtraction }.keys

    fun configuredNlpEngineProviders(): Collection<NlpEngineProvider> = repository.values.filter { it.configured }

    internal fun getProvider(nlpEngineType: NlpEngineType): NlpEngineProvider = repository[nlpEngineType] ?: error("Unknown nlp engine type : $nlpEngineType")

    fun getTokenizer(context: IntentContext): Tokenizer =
        getProvider(context.engineType).let {
            it.getTokenizer(
                NlpModelRepository.getTokenizerModelHolder(
                    TokenizerContext(context),
                    NlpModelRepository.getConfiguration(context, it),
                ),
            )
        }

    fun getTokenizer(context: EntityContext): Tokenizer =
        getProvider(context.engineType).let {
            it.getTokenizer(
                NlpModelRepository.getTokenizerModelHolder(
                    TokenizerContext(context),
                    NlpModelRepository.getConfiguration(context, it),
                ),
            )
        }

    fun getIntentClassifier(context: IntentContext): IntentClassifier =
        getProvider(context.engineType).let {
            it.getIntentClassifier(NlpModelRepository.getIntentModelHolder(context, it))
        }

    fun getIntentClassifier(
        context: IntentContext,
        modelHolder: IntentModelHolder,
    ): IntentClassifier = getProvider(context.engineType).getIntentClassifier(modelHolder)

    fun getEntityClassifier(context: EntityCallContext): EntityClassifier? =
        getProvider(context.engineType).let { provider ->
            NlpModelRepository.getEntityModelHolder(context, provider)?.let { model ->
                provider.getEntityClassifier(model)
            }
        }

    fun getEntityClassifier(
        context: EntityCallContext,
        modelHolder: EntityModelHolder?,
    ): EntityClassifier? =
        getProvider(context.engineType).let { provider ->
            modelHolder?.let { model ->
                provider.getEntityClassifier(model)
            }
        }

    fun <T : ClassifierContextKey> getModelBuilder(context: ClassifierContext<T>): NlpEngineModelBuilder = getProvider(context.engineType).modelBuilder

    fun <T : ClassifierContextKey> getModelIo(context: ClassifierContext<T>): NlpEngineModelIo = getProvider(context.engineType).modelIo
}
