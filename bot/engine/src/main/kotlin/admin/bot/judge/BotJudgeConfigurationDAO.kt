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

interface BotJudgeConfigurationDAO {
    fun save(conf: BotJudgeConfiguration): BotJudgeConfiguration

    fun findByNamespaceAndBotId(
        namespace: String,
        botId: String,
    ): BotJudgeConfiguration?

    fun savePromptVersion(version: BotJudgePromptVersion): BotJudgePromptVersion

    /** Prompt versions of the bot, most recent first. */
    fun findPromptVersions(
        namespace: String,
        botId: String,
    ): List<BotJudgePromptVersion>

    /** Delete the configuration of the bot and its prompt versions. */
    fun deleteByNamespaceAndBotId(
        namespace: String,
        botId: String,
    )
}
