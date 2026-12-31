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

import ai.tock.shared.WarmUp
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The writes of a process that warms up, on DynamoDB Local (see [DynamoLocal]). */
class WarmUpWritesTest {
    companion object {
        @JvmStatic
        @BeforeAll
        fun start() = DynamoLocal.start()
    }

    private val pk = "WARMUP#${UUID.randomUUID()}"

    private fun item(sk: String) = DynamoStore.key(pk, sk) + mapOf("value" to s("written"))

    private fun stored(
        table: String,
        sk: String,
    ) = DynamoStore.getItem(table, pk, sk)?.get("value")?.s()

    @Test
    fun `GIVEN a process that warms up WHEN it writes the data of the users THEN nothing is written, and it is after`() {
        val table = DynamoStore.runtimeTable
        DynamoStore.putItem(table, item("existing"))

        WarmUp.run {
            DynamoStore.putItem(table, item("put"))
            assertTrue(DynamoStore.putIfAbsent(table, item("absent")))
            DynamoStore.batchWrite(table, puts = listOf(item("batch")), deleteKeys = listOf(DynamoStore.key(pk, "existing")))
            assertTrue(DynamoStore.transactWrite(listOf(DynamoStore.transactPut(table, item("transaction")))))
            DynamoStore.deleteItem(table, pk, "existing")
            DynamoStore.client.updateItem {
                it
                    .tableName(table)
                    .key(DynamoStore.key(pk, "existing"))
                    .updateExpression("SET #value = :value")
                    .expressionAttributeNames(mapOf("#value" to "value"))
                    .expressionAttributeValues(mapOf(":value" to s("updated")))
            }
            // the reads are real
            assertEquals("written", stored(table, "existing"))
        }

        listOf("put", "absent", "batch", "transaction").forEach { assertNull(stored(table, it), it) }
        assertEquals("written", stored(table, "existing"))
        DynamoStore.putItem(table, item("put"))
        assertEquals("written", stored(table, "put"))
    }

    @Test
    fun `GIVEN a process that warms up WHEN it creates configuration that its caches keep THEN it is written`() {
        WarmUp.run { DynamoStore.putItem(DynamoStore.configTable, item("label")) }
        assertNotNull(stored(DynamoStore.configTable, "label"))
    }

    @Test
    fun `GIVEN a warm-up that fails WHEN it ends THEN the process writes again`() {
        assertFailsWith<IllegalStateException> { WarmUp.run { error("failure") } }
        DynamoStore.putItem(DynamoStore.runtimeTable, item("after"))
        assertNotNull(stored(DynamoStore.runtimeTable, "after"))
    }
}
