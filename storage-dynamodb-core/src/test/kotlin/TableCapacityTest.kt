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

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.BillingMode
import software.amazon.awssdk.services.dynamodb.model.DescribeTableResponse
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException
import software.amazon.awssdk.services.dynamodb.model.StreamViewType
import software.amazon.awssdk.services.dynamodb.model.TableStatus
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveStatus
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TableCapacityTest {
    private val dynamo =
        GenericContainer("amazon/dynamodb-local:2.6.1")
            .withExposedPorts(8000)
            .waitingFor(Wait.forListeningPort())
            .also { it.start() }

    private val client =
        DynamoDbClient
            .builder()
            .httpClient(UrlConnectionHttpClient.create())
            .region(Region.EU_WEST_3)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("x", "x")))
            .endpointOverride(URI("http://${dynamo.host}:${dynamo.getMappedPort(8000)}"))
            .build()

    @AfterAll
    fun stop() {
        client.close()
        dynamo.stop()
    }

    @Test
    fun `GIVEN a provisioned capacity WHEN the tables are created THEN each table and each index has its units`() {
        DynamoStore.createTables(client, "provisioned_", TableCapacity(BillingMode.PROVISIONED, readUnits = 3, writeUnits = 2))

        val tables = listOf("provisioned_config", "provisioned_runtime", "provisioned_nlp_sentence").map { name -> client.describeTable { it.tableName(name) }.table() }
        val throughputs = tables.map { it.provisionedThroughput() } + tables.flatMap { table -> table.globalSecondaryIndexes().map { it.provisionedThroughput() } }
        // 3 tables and 3 indexes: the free tier covers 25 units
        assertEquals(6, throughputs.size)
        throughputs.forEach {
            assertEquals(3, it.readCapacityUnits())
            assertEquals(2, it.writeCapacityUnits())
        }
    }

    @Test
    fun `GIVEN the default capacity WHEN the tables are created THEN they are on demand`() {
        DynamoStore.createTables(client, "on_demand_", TableCapacity.fromProperties())

        val table = client.describeTable { it.tableName("on_demand_runtime") }.table()
        assertEquals(BillingMode.PAY_PER_REQUEST, table.billingModeSummary().billingMode())
    }

    @Test
    fun `GIVEN tables being created by another process WHEN they are created THEN they are awaited`() {
        DynamoStore.createTables(client, "shared_", TableCapacity.fromProperties())
        val described = mutableListOf<TableStatus>()
        // the first descriptions of each table are the ones of a table being created
        val creating = mutableMapOf<String, Int>()
        val concurrent =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DynamoDbClient::class.java)) { _, method, args ->
                val response =
                    try {
                        method.invoke(client, *args.orEmpty())
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                if (response is DescribeTableResponse) {
                    val table = response.table()
                    val status = if (creating.merge(table.tableName(), 1, Int::plus)!! <= 2) TableStatus.CREATING else table.tableStatus()
                    described += status
                    response.toBuilder().table(table.toBuilder().tableStatus(status).build()).build()
                } else {
                    response
                }
            } as DynamoDbClient

        DynamoStore.createTables(concurrent, "shared_", TableCapacity.fromProperties())

        assertEquals(List(3) { listOf(TableStatus.CREATING, TableStatus.CREATING, TableStatus.ACTIVE) }.flatten(), described)
    }

    /** The client, with [before] called before each operation. */
    private fun intercepted(before: (String) -> Unit): DynamoDbClient =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DynamoDbClient::class.java)) { _, method, args ->
            before(method.name)
            try {
                method.invoke(client, *args.orEmpty())
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as DynamoDbClient

    @Test
    fun `GIVEN a table that has just been created by another process WHEN its description is not available yet THEN it is awaited`() {
        DynamoStore.createTables(client, "recent_", TableCapacity.fromProperties())
        var descriptions = 0
        val eventuallyConsistent =
            intercepted {
                if (it == "describeTable" && ++descriptions == 1) throw ResourceNotFoundException.builder().message("not found").build()
            }

        DynamoStore.createTables(eventuallyConsistent, "recent_", TableCapacity.fromProperties())

        // the first table is described twice
        assertEquals(4, descriptions)
    }

    @Test
    fun `GIVEN a process that dies while it creates the tables WHEN another one starts THEN the items of all the tables expire`() {
        val dying = intercepted { if (it.endsWith("TimeToLive")) throw OutOfMemoryError("the process dies") }
        assertFailsWith<OutOfMemoryError> { DynamoStore.createTables(dying, "dying_", TableCapacity.fromProperties()) }

        DynamoStore.createTables(client, "dying_", TableCapacity.fromProperties())

        listOf("dying_config", "dying_runtime", "dying_nlp_sentence").forEach { table ->
            val description = client.describeTimeToLive { it.tableName(table) }.timeToLiveDescription()
            assertEquals(TimeToLiveStatus.ENABLED, description.timeToLiveStatus())
            assertEquals(TTL, description.attributeName())
        }
    }

    private fun failure(code: String): Throwable =
        DynamoDbException
            .builder()
            .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build())
            .message(code)
            .build()

    @Test
    fun `GIVEN a runtime without the permissions on the tables WHEN it starts THEN it uses the existing ones`() {
        DynamoStore.createTables(intercepted { if (it == "createTable") throw failure("AccessDeniedException") }, "denied_", TableCapacity.fromProperties())
        DynamoStore.createTables(client, "denied_", TableCapacity.fromProperties())
        DynamoStore.createTables(intercepted { if (it == "describeTable") throw failure("AccessDeniedException") }, "denied_", TableCapacity.fromProperties())

        // the other errors are not hidden
        assertFailsWith<DynamoDbException> { DynamoStore.createTables(intercepted { throw failure("InternalServerError") }, "denied_", TableCapacity.fromProperties()) }
    }

    @Test
    fun `GIVEN tables created without stream nor expiration WHEN a process that may not create tables starts THEN it enables them`() {
        DynamoStore.createTables(client, "external_", TableCapacity.fromProperties())
        val tables = listOf("external_config", "external_runtime", "external_nlp_sentence")
        tables.forEach { table ->
            client.updateTable { it.tableName(table).streamSpecification { stream -> stream.streamEnabled(false) } }
            client.updateTimeToLive { it.tableName(table).timeToLiveSpecification { ttl -> ttl.attributeName(TTL).enabled(false) } }
        }

        DynamoStore.createTables(intercepted { if (it == "createTable") throw failure("AccessDeniedException") }, "external_", TableCapacity.fromProperties())

        tables.forEach { table ->
            val description = client.describeTable { it.tableName(table) }.table()
            assertEquals(true, description.streamSpecification()?.streamEnabled())
            val expiration = client.describeTimeToLive { it.tableName(table) }.timeToLiveDescription()
            assertEquals(TimeToLiveStatus.ENABLED, expiration.timeToLiveStatus())
        }
    }

    @Test
    fun `GIVEN tables without stream WHEN several processes enable it THEN all of them start`() {
        DynamoStore.createTables(client, "stream_", TableCapacity.fromProperties())
        val tables = listOf("stream_config", "stream_runtime", "stream_nlp_sentence")
        tables.forEach { table -> client.updateTable { it.tableName(table).streamSpecification { stream -> stream.streamEnabled(false) } } }
        var updates = 0
        val concurrent =
            intercepted {
                if (it == "updateTable") {
                    // the table is being updated, then another process has enabled its stream
                    if (++updates % 2 == 0) {
                        client.updateTable { update ->
                            update.tableName(tables[updates / 2 - 1]).streamSpecification { stream -> stream.streamEnabled(true).streamViewType(StreamViewType.NEW_AND_OLD_IMAGES) }
                        }
                    }
                    throw ResourceInUseException.builder().message("being updated").build()
                }
            }

        DynamoStore.createTables(concurrent, "stream_", TableCapacity.fromProperties())

        assertEquals(6, updates)
        val descriptions = tables.map { table -> client.describeTable { it.tableName(table) }.table() }
        assertTrue(descriptions.all { it.streamSpecification().streamEnabled() })
    }

    @Test
    fun `GIVEN no configured region THEN the one of the AWS environment is used, except for an emulator`() {
        assertEquals(Region.US_EAST_1, DynamoStore.region(null, null) { Region.US_EAST_1 })
        assertEquals(Region.EU_WEST_1, DynamoStore.region("eu-west-1", null) { Region.US_EAST_1 })
        assertEquals(Region.EU_WEST_3, DynamoStore.region(null, "http://localhost:8000") { Region.US_EAST_1 })
        assertEquals(Region.EU_WEST_3, DynamoStore.region(null, null) { error("no region") })
        // a VPC or a FIPS endpoint is not an emulator
        assertEquals(Region.US_EAST_1, DynamoStore.region(null, "https://vpce-1.dynamodb.us-east-1.vpce.amazonaws.com") { Region.US_EAST_1 })
        assertEquals(Region.US_EAST_1, DynamoStore.region(null, "https://dynamodb-fips.us-east-1.amazonaws.com") { Region.US_EAST_1 })
    }

    @Test
    fun `GIVEN no provisioned unit THEN the capacity is refused`() {
        assertFailsWith<IllegalArgumentException> { TableCapacity(BillingMode.PROVISIONED, readUnits = 0) }
        assertNull(TableCapacity(BillingMode.PAY_PER_REQUEST, 0, 0).throughput())
    }
}
