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

package ai.tock.bot.admin.bot.judge

import ai.tock.genai.orchestratorclient.requests.PromptTemplate
import ai.tock.genai.orchestratorcore.models.llm.LLMSetting
import org.litote.kmongo.Id
import java.time.Instant

/**
 * Configuration of the LLM judge of the dataset runs of a bot.
 */
data class BotJudgeConfiguration(
    val _id: Id<BotJudgeConfiguration>,
    val namespace: String,
    val botId: String,
    /** Dedicated judge model; null to use the question answering model of the RAG configuration. */
    val llmSetting: LLMSetting?,
    val prompt: PromptTemplate,
    /** Version of [prompt], incremented each time its template changes. */
    val promptVersion: Int,
)

/**
 * A version of the judge prompt template, kept for the history of the settings screen.
 */
data class BotJudgePromptVersion(
    val _id: Id<BotJudgePromptVersion>,
    val namespace: String,
    val botId: String,
    val version: Int,
    val template: String,
    val createdAt: Instant,
    val createdBy: String,
    /** True when the template is the default prompt provided by the studio. */
    val defaultPrompt: Boolean,
)
