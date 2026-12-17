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

package ai.tock.bot.admin.model.genai

import ai.tock.bot.admin.bot.judge.BotJudgeConfiguration
import ai.tock.bot.admin.bot.judge.BotJudgePromptVersion
import ai.tock.genai.orchestratorclient.requests.PromptTemplate
import ai.tock.genai.orchestratorcore.models.llm.LLMSettingDTO
import ai.tock.genai.orchestratorcore.models.llm.toDTO
import java.time.Instant

data class BotJudgeConfigurationDTO(
    val id: String? = null,
    val namespace: String,
    val botId: String,
    /** Dedicated judge model; null to use the question answering model of the RAG configuration. */
    val llmSetting: LLMSettingDTO? = null,
    val prompt: PromptTemplate,
    /** Read only: version of the saved prompt. */
    val promptVersion: Int = 0,
    /** Write only: true when the saved template is the default prompt of the studio. */
    val defaultPrompt: Boolean = false,
) {
    constructor(configuration: BotJudgeConfiguration) : this(
        id = configuration._id.toString(),
        namespace = configuration.namespace,
        botId = configuration.botId,
        llmSetting = configuration.llmSetting?.toDTO(),
        prompt = configuration.prompt,
        promptVersion = configuration.promptVersion,
    )
}

data class BotJudgePromptVersionDTO(
    val version: Int,
    val template: String,
    val createdAt: Instant,
    val createdBy: String,
    val defaultPrompt: Boolean,
) {
    constructor(version: BotJudgePromptVersion) : this(
        version = version.version,
        template = version.template,
        createdAt = version.createdAt,
        createdBy = version.createdBy,
        defaultPrompt = version.defaultPrompt,
    )
}
