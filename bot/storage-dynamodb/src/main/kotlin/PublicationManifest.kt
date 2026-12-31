/*
 * Copyright (C) 2017/2025 SNCF Connect & Tech
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.tock.storage.dynamodb

import ai.tock.bot.admin.bot.BotApplicationConfiguration
import ai.tock.bot.admin.bot.BotConfiguration
import ai.tock.bot.admin.indicators.Indicator
import ai.tock.bot.admin.story.StoryDefinitionConfiguration
import ai.tock.bot.engine.feature.FeatureState
import ai.tock.shared.InternalTockApi
import ai.tock.translator.I18nLabel
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.QueryRequest

/**
 * The keys published by the admin, by kind, in the partition `PUB` of the configuration table.
 *
 * Only these keys are deleted from DynamoDB when they disappear from MongoDB: the runtime also writes in DynamoDB
 * (the configurations created at the installation of a bot, the built-in stories, the registered features, the
 * created labels), and these writes must not be deleted because MongoDB does not know them yet.
 *
 * The replication to MongoDB reads it too: an item that comes from the admin is never created again there.
 */
@InternalTockApi
object PublicationManifest {
    const val APPLICATION = "APPLICATION"
    const val BOT = "BOT"
    const val STORY = "STORY"
    const val FEATURE = "FEATURE"
    const val LABEL = "LABEL"
    const val INDICATOR = "INDICATOR"

    fun keyOf(configuration: BotApplicationConfiguration): String = configuration._id.toString()

    fun keyOf(configuration: BotConfiguration): String = with(configuration) { "$namespace#$botId#$name" }

    fun keyOf(story: StoryDefinitionConfiguration): String = with(story) { "$namespace#$botId#$_id" }

    fun keyOf(label: I18nLabel): String = label._id.toString()

    fun keyOf(indicator: Indicator): String = with(indicator) { "$namespace#$botId#$name" }

    fun keyOf(
        botId: String,
        namespace: String,
        feature: FeatureState,
    ): String = "$botId,$namespace,${feature.category},${feature.name}${feature.applicationId?.let { "+$it" } ?: ""}"

    private const val PARTITION = "PUB"
    private const val REF = "ref"

    /** The published keys of [kind], with the reference needed to delete each of them. */
    fun published(kind: String): Map<String, Map<String, String>> {
        val items = mutableListOf<Map<String, AttributeValue>>()
        var startKey: Map<String, AttributeValue>? = null
        do {
            val response =
                DynamoStore.client.query(
                    QueryRequest
                        .builder()
                        .tableName(DynamoStore.configTable)
                        .consistentRead(true)
                        .keyConditionExpression("#pk = :pk AND begins_with(#sk, :sk)")
                        .expressionAttributeNames(mapOf("#pk" to PK, "#sk" to SK))
                        .expressionAttributeValues(mapOf(":pk" to AttributeValue.fromS(PARTITION), ":sk" to AttributeValue.fromS("$kind#")))
                        .apply { if (startKey != null) exclusiveStartKey(startKey) }
                        .build(),
                )
            items += response.items()
            startKey = response.lastEvaluatedKey().takeIf { response.hasLastEvaluatedKey() && it.isNotEmpty() }
        } while (startKey != null)
        return items.associate { item ->
            item.getValue(SK).s().removePrefix("$kind#") to (item[REF]?.m()?.mapValues { it.value.s() } ?: emptyMap())
        }
    }

    /** True if the admin has published the item [key] of [kind], and has not deleted it since. */
    fun isPublished(
        kind: String,
        key: String,
    ): Boolean = DynamoStore.getItem(DynamoStore.configTable, PARTITION, "$kind#$key") != null

    fun add(
        kind: String,
        key: String,
        ref: Map<String, String>,
    ) {
        DynamoStore.client.putItem {
            it.tableName(DynamoStore.configTable).item(
                mapOf(
                    PK to AttributeValue.fromS(PARTITION),
                    SK to AttributeValue.fromS("$kind#$key"),
                    REF to AttributeValue.fromM(ref.mapValues { (_, value) -> AttributeValue.fromS(value) }),
                ),
            )
        }
    }

    fun remove(
        kind: String,
        key: String,
    ) {
        DynamoStore.client.deleteItem {
            it.tableName(DynamoStore.configTable).key(mapOf(PK to AttributeValue.fromS(PARTITION), SK to AttributeValue.fromS("$kind#$key")))
        }
    }
}
