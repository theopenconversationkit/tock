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

package ai.tock.serverless.dynamodb

import ai.tock.serverless.queue.DeduplicationStore
import ai.tock.storage.dynamodb.DynamoStore
import ai.tock.storage.dynamodb.PK
import ai.tock.storage.dynamodb.SK
import ai.tock.storage.dynamodb.TTL
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure
import java.time.Duration
import java.time.Instant

/**
 * The [DeduplicationStore] shared by the instances: one item per request in the runtime table of
 * [DynamoStore] (`DEDUP#<key>` / `D`), written only if it is absent or expired.
 *
 * The DynamoDB TTL removes the expired items, but late (up to a few days): the condition reads the expiration itself.
 */
class DynamoDeduplicationStore(
    private val table: String = DynamoStore.runtimeTable,
) : DeduplicationStore {
    private fun key(key: String) = mapOf(PK to AttributeValue.fromS("DEDUP#$key"), SK to AttributeValue.fromS("D"))

    private fun mark(
        key: String,
        expiration: Instant,
        state: Pair<String, AttributeValue>,
    ) = key(key) + mapOf(TTL to AttributeValue.fromN(expiration.epochSecond.toString()), state)

    override fun acquire(
        key: String,
        owner: String,
        lease: Duration,
    ): DeduplicationStore.Status {
        val now = Instant.now()
        return try {
            DynamoStore.client.putItem {
                it
                    .tableName(table)
                    .item(mark(key, now + lease, OWNER to AttributeValue.fromS(owner)))
                    .conditionExpression("attribute_not_exists(#pk) OR #ttl <= :now")
                    .expressionAttributeNames(mapOf("#pk" to PK, "#ttl" to TTL))
                    .expressionAttributeValues(mapOf(":now" to AttributeValue.fromN(now.epochSecond.toString())))
                    .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
            }
            DeduplicationStore.Status.ACQUIRED
        } catch (e: ConditionalCheckFailedException) {
            when {
                e.item()?.get(PROCESSED)?.bool() == true -> DeduplicationStore.Status.PROCESSED

                // the response of the first write was lost, and the SDK has sent it again
                e.item()?.get(OWNER)?.s() == owner -> DeduplicationStore.Status.ACQUIRED

                else -> DeduplicationStore.Status.IN_PROGRESS
            }
        }
    }

    override fun markProcessed(
        key: String,
        ttl: Duration,
    ) {
        DynamoStore.client.putItem { it.tableName(table).item(mark(key, Instant.now() + ttl, PROCESSED to AttributeValue.fromBool(true))) }
    }

    override fun release(
        key: String,
        owner: String,
    ) {
        try {
            DynamoStore.client.deleteItem {
                it
                    .tableName(table)
                    .key(key(key))
                    .conditionExpression("#owner = :owner")
                    .expressionAttributeNames(mapOf("#owner" to OWNER))
                    .expressionAttributeValues(mapOf(":owner" to AttributeValue.fromS(owner)))
            }
        } catch (_: ConditionalCheckFailedException) {
            // the lease has expired, and another delivery has taken it or has processed the request
        }
    }

    private companion object {
        const val PROCESSED = "processed"
        const val OWNER = "owner"
    }
}
