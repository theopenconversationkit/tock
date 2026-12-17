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

package ai.tock.bot.mongo

import ai.tock.bot.admin.bot.judge.BotJudgeConfiguration
import ai.tock.bot.admin.bot.judge.BotJudgeConfigurationDAO
import ai.tock.bot.admin.bot.judge.BotJudgePromptVersion
import ai.tock.bot.mongo.MongoBotConfiguration.database
import ai.tock.shared.ensureUniqueIndex
import ai.tock.shared.error
import mu.KotlinLogging
import org.litote.kmongo.deleteMany
import org.litote.kmongo.descendingSort
import org.litote.kmongo.eq
import org.litote.kmongo.find
import org.litote.kmongo.findOne
import org.litote.kmongo.getCollection
import org.litote.kmongo.save

internal object BotJudgeConfigurationMongoDAO : BotJudgeConfigurationDAO {
    private val logger = KotlinLogging.logger {}

    internal val col = database.getCollection<BotJudgeConfiguration>("bot_judge_configuration")
    internal val versionCol = database.getCollection<BotJudgePromptVersion>("bot_judge_prompt_version")

    init {
        try {
            col.ensureUniqueIndex(BotJudgeConfiguration::namespace, BotJudgeConfiguration::botId)
            versionCol.ensureUniqueIndex(
                BotJudgePromptVersion::namespace,
                BotJudgePromptVersion::botId,
                BotJudgePromptVersion::version,
            )
        } catch (e: Exception) {
            logger.error(e)
        }
    }

    override fun save(conf: BotJudgeConfiguration): BotJudgeConfiguration {
        col.save(conf)
        return conf
    }

    override fun findByNamespaceAndBotId(
        namespace: String,
        botId: String,
    ): BotJudgeConfiguration? =
        col.findOne(
            BotJudgeConfiguration::namespace eq namespace,
            BotJudgeConfiguration::botId eq botId,
        )

    override fun savePromptVersion(version: BotJudgePromptVersion): BotJudgePromptVersion {
        versionCol.save(version)
        return version
    }

    override fun findPromptVersions(
        namespace: String,
        botId: String,
    ): List<BotJudgePromptVersion> =
        versionCol
            .find(
                BotJudgePromptVersion::namespace eq namespace,
                BotJudgePromptVersion::botId eq botId,
            ).descendingSort(BotJudgePromptVersion::version)
            .toList()

    override fun deleteByNamespaceAndBotId(
        namespace: String,
        botId: String,
    ) {
        col.deleteMany(
            BotJudgeConfiguration::namespace eq namespace,
            BotJudgeConfiguration::botId eq botId,
        )
        versionCol.deleteMany(
            BotJudgePromptVersion::namespace eq namespace,
            BotJudgePromptVersion::botId eq botId,
        )
    }
}
