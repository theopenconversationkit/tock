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

package ai.tock.nlp.core

import ai.tock.nlp.core.NlpEngineType.Companion.opennlp
import java.util.Locale

/**
 *
 */
data class CallContext(
    val application: Application,
    val language: Locale,
    val engineType: NlpEngineType = opennlp,
    val evaluationContext: EntityEvaluationContext = EntityEvaluationContext(),
    /** Engine type used for entity-related calls. Defaults to [engineType] so a single engine is used unless overridden. */
    @OptIn(ExperimentalVersionOverloading::class)
    @IntroducedAt("26.9.4")
    val entityEngineType: NlpEngineType = engineType,
)
