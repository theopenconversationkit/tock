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

package ai.tock.genai.orchestratorclient.requests

import ai.tock.genai.orchestratorcore.models.llm.LLMSetting
import ai.tock.genai.orchestratorcore.models.observability.ObservabilitySetting

/**
 * Review of one RAG answer by an LLM judge.
 * The prompt inputs are user_question, condensed_question, keywords (always a list),
 * ground_truth, answer, status and answering_prompt.
 */
data class JudgeRequest(
    val llmSetting: LLMSetting,
    val prompt: PromptTemplate,
    val observabilitySetting: ObservabilitySetting?,
)
