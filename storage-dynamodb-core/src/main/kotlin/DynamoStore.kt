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

import ai.tock.shared.InternalTockApi
import ai.tock.shared.booleanProperty
import ai.tock.shared.longProperty
import ai.tock.shared.property
import ai.tock.shared.propertyOrNull
import mu.KotlinLogging
import org.litote.jackson.registerModulesFromServiceLoader
import org.litote.kmongo.id.jackson.IdJacksonModule
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest
import software.amazon.awssdk.services.dynamodb.model.BillingMode
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.ConsumedCapacity
import software.amazon.awssdk.services.dynamodb.model.Delete
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement
import software.amazon.awssdk.services.dynamodb.model.KeyType
import software.amazon.awssdk.services.dynamodb.model.Projection
import software.amazon.awssdk.services.dynamodb.model.ProjectionType
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput
import software.amazon.awssdk.services.dynamodb.model.Put
import software.amazon.awssdk.services.dynamodb.model.PutRequest
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException
import software.amazon.awssdk.services.dynamodb.model.ReturnConsumedCapacity
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType
import software.amazon.awssdk.services.dynamodb.model.StreamSpecification
import software.amazon.awssdk.services.dynamodb.model.StreamViewType
import software.amazon.awssdk.services.dynamodb.model.TableDescription
import software.amazon.awssdk.services.dynamodb.model.TableStatus
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveSpecification
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveStatus
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException
import software.amazon.awssdk.services.dynamodb.model.WriteRequest
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.PropertyName
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotationIntrospectorPair
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.io.ByteArrayOutputStream
import java.net.URI
import java.time.Duration
import java.util.concurrent.atomic.DoubleAdder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

private val logger = KotlinLogging.logger {}

/** Generic attribute names: every table has a `pk`/`sk` primary key. */
const val PK = "pk"
const val SK = "sk"

/** The attribute of the documents (JSON, gzip). */
const val DOC = "doc"

/** The expiration of an item, in epoch seconds: the attribute of the DynamoDB TTL of every table. */
const val TTL = "ttl"

/**
 * DynamoDB access shared by the DAOs of the bots and of the NLP: client, tables, document codec and capacity metrics.
 *
 * Properties:
 * - `tock_dynamodb_endpoint`: endpoint override (DynamoDB Local), unset on AWS
 * - `tock_dynamodb_region`: region (default: the one of the AWS environment, as for S3 and SQS, else eu-west-3)
 * - `tock_dynamodb_table_prefix`: table name prefix (default `tock_`)
 * - `tock_dynamodb_create_tables`: create the tables at startup (default true)
 * - `tock_dynamodb_streams_enabled`: enable the DynamoDB Streams of the tables (default true), read by the
 *   replication of the runtime writes to the MongoDB of the admin
 * - `tock_dynamodb_billing_mode`: the capacity of the created tables, `on_demand` (default) or `provisioned`
 *   (see [TableCapacity])
 */
object DynamoStore {
    val tablePrefix: String = property("tock_dynamodb_table_prefix", "tock_")

    val configTable = "${tablePrefix}config"
    val runtimeTable = "${tablePrefix}runtime"
    val sentenceTable = "${tablePrefix}nlp_sentence"

    const val GSI1 = "gsi1"
    const val GSI2 = "gsi2"
    const val GSI1_PK = "gsi1pk"
    const val GSI1_SK = "gsi1sk"
    const val GSI2_PK = "gsi2pk"
    const val GSI2_SK = "gsi2sk"

    private val region: Region by lazy {
        region(propertyOrNull("tock_dynamodb_region"), propertyOrNull("tock_dynamodb_endpoint")) { DefaultAwsRegionProviderChain().region }
    }

    /**
     * The [configured] region, or the one of the [environment], which is not read for an emulator: an [endpoint] outside
     * of AWS (unlike a VPC or a FIPS endpoint, whose requests are signed for their region).
     */
    internal fun region(
        configured: String?,
        endpoint: String?,
        environment: () -> Region?,
    ): Region =
        configured?.takeUnless { it.isBlank() }?.let { Region.of(it) }
            ?: (if (endpoint == null || isAws(endpoint)) runCatching(environment).getOrNull() else null)
            ?: Region.EU_WEST_3

    private fun isAws(endpoint: String): Boolean =
        runCatching { URI(endpoint).host }.getOrNull().orEmpty().let { host ->
            listOf(".amazonaws.com", ".amazonaws.com.cn", ".api.aws").any { host.endsWith(it) }
        }

    val client: DynamoDbClient by lazy {
        DynamoDbClient
            .builder()
            .httpClient(WarmUpHttpClient(UrlConnectionHttpClient.create()))
            .overrideConfiguration { it.addExecutionInterceptor(WarmUpInterceptor(configTable)) }
            .region(region)
            .apply { propertyOrNull("tock_dynamodb_endpoint")?.let { endpointOverride(URI(it)) } }
            .build()
            .also { if (booleanProperty("tock_dynamodb_create_tables", true)) createTables(it) }
    }

    private val streamsEnabled = booleanProperty("tock_dynamodb_streams_enabled", true)

    private val capacity: TableCapacity by lazy { TableCapacity.fromProperties() }

    /** The client of the DynamoDB Streams of the tables. */
    val streamsClient: DynamoDbStreamsClient by lazy {
        // the tables, and their streams, exist once the client has created them
        client
        DynamoDbStreamsClient
            .builder()
            .httpClient(UrlConnectionHttpClient.create())
            .region(region)
            .apply { propertyOrNull("tock_dynamodb_endpoint")?.let { endpointOverride(URI(it)) } }
            .build()
    }

    private val streamSpecification: StreamSpecification =
        StreamSpecification
            .builder()
            .streamEnabled(true)
            .streamViewType(StreamViewType.NEW_AND_OLD_IMAGES)
            .build()

    /** Capacity units consumed since the last [resetMetrics] (read, write), to measure the cost. */
    private val readUnits = DoubleAdder()
    private val writeUnits = DoubleAdder()

    fun resetMetrics() {
        readUnits.reset()
        writeUnits.reset()
    }

    fun consumedReadUnits(): Double = readUnits.sum()

    fun consumedWriteUnits(): Double = writeUnits.sum()

    fun recordRead(capacity: ConsumedCapacity?) {
        capacity?.capacityUnits()?.let { readUnits.add(it) }
    }

    fun recordRead(capacities: List<ConsumedCapacity>?) {
        capacities?.forEach { recordRead(it) }
    }

    fun recordWrite(capacity: ConsumedCapacity?) {
        capacity?.capacityUnits()?.let { writeUnits.add(it) }
    }

    fun recordWrite(capacities: List<ConsumedCapacity>?) {
        capacities?.forEach { recordWrite(it) }
    }

    private fun createTables(client: DynamoDbClient) {
        createTables(client, tablePrefix, capacity)
    }

    /** Creates the tables of [prefix] that do not exist yet. */
    internal fun createTables(
        client: DynamoDbClient,
        prefix: String,
        capacity: TableCapacity,
    ) {
        createTable(client, "${prefix}config", capacity)
        // the runtime index only gives dialog ids: an ALL projection would copy each dialog header at each turn
        createTable(client, "${prefix}runtime", capacity, gsi1 = true, projection = ProjectionType.KEYS_ONLY)
        createTable(client, "${prefix}nlp_sentence", capacity, gsi1 = true, gsi2 = true)
    }

    private fun createTable(
        client: DynamoDbClient,
        name: String,
        capacity: TableCapacity,
        gsi1: Boolean = false,
        gsi2: Boolean = false,
        projection: ProjectionType = ProjectionType.ALL,
    ) {
        fun key(
            attribute: String,
            type: KeyType,
        ) = KeySchemaElement
            .builder()
            .attributeName(attribute)
            .keyType(type)
            .build()

        fun index(
            indexName: String,
            pk: String,
            sk: String,
        ) = GlobalSecondaryIndex
            .builder()
            .indexName(indexName)
            .keySchema(key(pk, KeyType.HASH), key(sk, KeyType.RANGE))
            .projection(Projection.builder().projectionType(projection).build())
            .apply { capacity.throughput()?.let { provisionedThroughput(it) } }
            .build()

        val attributes =
            listOfNotNull(PK, SK, GSI1_PK.takeIf { gsi1 }, GSI1_SK.takeIf { gsi1 }, GSI2_PK.takeIf { gsi2 }, GSI2_SK.takeIf { gsi2 })
                .map {
                    AttributeDefinition
                        .builder()
                        .attributeName(it)
                        .attributeType(ScalarAttributeType.S)
                        .build()
                }
        val indexes = listOfNotNull(index(GSI1, GSI1_PK, GSI1_SK).takeIf { gsi1 }, index(GSI2, GSI2_PK, GSI2_SK).takeIf { gsi2 })
        try {
            client.createTable {
                it
                    .tableName(name)
                    .billingMode(capacity.billingMode)
                    .apply { capacity.throughput()?.let { provisionedThroughput(it) } }
                    .attributeDefinitions(attributes)
                    .keySchema(key(PK, KeyType.HASH), key(SK, KeyType.RANGE))
                    .apply { if (indexes.isNotEmpty()) globalSecondaryIndexes(indexes) }
                    .apply { if (streamsEnabled) streamSpecification(streamSpecification) }
            }
            client.waiter().waitUntilTableExists { it.tableName(name) }
            enableTimeToLive(client, name)
            logger.info { "DynamoDB table $name created (${capacity.billingMode})" }
        } catch (_: ResourceInUseException) {
            logger.debug { "DynamoDB table $name already exists" }
            ifAllowed({ "check the DynamoDB table $name: its stream and the expiration of its items must be enabled" }) {
                checkTable(client, name, awaitCreated(client, name))
            }
        } catch (e: DynamoDbException) {
            if (!e.isAccessDenied()) throw e
            // the table may exist: the permission is checked first
            ifAllowed({ "create nor check the DynamoDB table $name: it must exist, with its stream and the expiration of its items" }) {
                try {
                    // a single description: this process does not wait for a table that nobody may be creating
                    checkTable(client, name, client.describeTable { it.tableName(name) }.table())
                } catch (_: ResourceNotFoundException) {
                    logger.error { "the DynamoDB table $name does not exist, and this process is not allowed to create it: ${e.message}" }
                }
            }
        }
    }

    /** Enables the stream and the expiration of the items of an existing [table], if they are not. */
    private fun checkTable(
        client: DynamoDbClient,
        name: String,
        table: TableDescription,
    ) {
        if (streamsEnabled && table.streamSpecification()?.streamEnabled() != true) {
            ifAllowed({ "enable the stream of the DynamoDB table $name: its writes are not copied to the MongoDB of the admin" }) {
                enableStream(client, name)
            }
        }
        // the process that created the table may have died before
        enableTimeToLive(client, name)
    }

    private fun DynamoDbException.isAccessDenied(): Boolean = awsErrorDetails()?.errorCode() == "AccessDeniedException"

    /** A runtime may only have the permissions on the items of the tables: the admin has created them. */
    private fun ifAllowed(
        action: () -> String,
        run: () -> Unit,
    ) {
        try {
            run()
        } catch (e: DynamoDbException) {
            if (!e.isAccessDenied()) throw e
            logger.warn { "not allowed to ${action()} (${e.message})" }
        }
    }

    /** Enables the stream of an existing table, unless another process that starts at the same time does it first. */
    private fun enableStream(
        client: DynamoDbClient,
        name: String,
    ) {
        val deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos()
        while (true) {
            try {
                client.updateTable { it.tableName(name).streamSpecification(streamSpecification) }
                logger.info { "DynamoDB stream of the table $name enabled" }
                return
            } catch (e: DynamoDbException) {
                val table = client.describeTable { it.tableName(name) }.table()
                if (table.streamSpecification()?.streamEnabled() == true) return
                // the table is being updated: another try once it is done
                if (e !is ResourceInUseException || System.nanoTime() > deadline) throw e
                Thread.sleep(500)
            }
        }
    }

    /**
     * Enables the expiration of the items if it is disabled. A failure is only logged (another process may enable it at the
     * same time, or this one may not have the permission): the next start of a process tries again.
     */
    private fun enableTimeToLive(
        client: DynamoDbClient,
        name: String,
    ) {
        try {
            val status = client.describeTimeToLive { it.tableName(name) }.timeToLiveDescription()?.timeToLiveStatus()
            if (status != null && status != TimeToLiveStatus.DISABLED) return
            client.updateTimeToLive {
                it.tableName(name).timeToLiveSpecification(
                    TimeToLiveSpecification
                        .builder()
                        .attributeName(TTL)
                        .enabled(true)
                        .build(),
                )
            }
            logger.info { "expiration of the items of the DynamoDB table $name enabled" }
        } catch (e: DynamoDbException) {
            logger.warn(e) { "the expiration of the items of the DynamoDB table $name could not be checked or enabled" }
        }
    }

    /**
     * Waits for a table that another process may still be creating. The waiter of the SDK is not used: it also waits, by
     * steps of 20 seconds, for an existing table being updated, which can already be read.
     */
    private fun awaitCreated(
        client: DynamoDbClient,
        name: String,
    ): TableDescription {
        val deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos()
        while (true) {
            val table =
                try {
                    client.describeTable { it.tableName(name) }.table()
                } catch (_: ResourceNotFoundException) {
                    // the description of a table is eventually consistent: it has just been created
                    null
                }
            if (table != null && table.tableStatus() != TableStatus.CREATING) return table
            check(System.nanoTime() < deadline) { "the DynamoDB table $name is still being created" }
            Thread.sleep(500)
        }
    }

    /** Runs a query and follows the pagination until the end. */
    fun queryAll(request: QueryRequest): List<Map<String, AttributeValue>> {
        val items = mutableListOf<Map<String, AttributeValue>>()
        var startKey: Map<String, AttributeValue>? = null
        do {
            val response =
                client.query(
                    request
                        .toBuilder()
                        .returnConsumedCapacity(ReturnConsumedCapacity.TOTAL)
                        .apply { if (startKey != null) exclusiveStartKey(startKey) }
                        .build(),
                )
            recordRead(response.consumedCapacity())
            items.addAll(response.items())
            startKey = response.lastEvaluatedKey().takeIf { response.hasLastEvaluatedKey() && it.isNotEmpty() }
        } while (startKey != null)
        return items
    }

    fun queryPartition(
        table: String,
        pk: String,
        skPrefix: String? = null,
        consistentRead: Boolean = false,
    ): List<Map<String, AttributeValue>> =
        queryAll(
            QueryRequest
                .builder()
                .tableName(table)
                .consistentRead(consistentRead)
                .apply {
                    if (skPrefix == null) {
                        keyConditionExpression("#pk = :pk")
                            .expressionAttributeNames(mapOf("#pk" to PK))
                            .expressionAttributeValues(mapOf(":pk" to s(pk)))
                    } else {
                        keyConditionExpression("#pk = :pk AND begins_with(#sk, :sk)")
                            .expressionAttributeNames(mapOf("#pk" to PK, "#sk" to SK))
                            .expressionAttributeValues(mapOf(":pk" to s(pk), ":sk" to s(skPrefix)))
                    }
                }.build(),
        )

    fun queryIndex(
        table: String,
        index: String,
        pkName: String,
        pk: String,
        skName: String? = null,
        skPrefix: String? = null,
    ): List<Map<String, AttributeValue>> =
        queryAll(
            QueryRequest
                .builder()
                .tableName(table)
                .indexName(index)
                .apply {
                    if (skPrefix == null || skName == null) {
                        keyConditionExpression("#pk = :pk")
                            .expressionAttributeNames(mapOf("#pk" to pkName))
                            .expressionAttributeValues(mapOf(":pk" to s(pk)))
                    } else {
                        keyConditionExpression("#pk = :pk AND begins_with(#sk, :sk)")
                            .expressionAttributeNames(mapOf("#pk" to pkName, "#sk" to skName))
                            .expressionAttributeValues(mapOf(":pk" to s(pk), ":sk" to s(skPrefix)))
                    }
                }.build(),
        )

    fun getItem(
        table: String,
        pk: String,
        sk: String,
    ): Map<String, AttributeValue>? =
        client
            .getItem {
                it
                    .tableName(table)
                    .key(key(pk, sk))
                    .consistentRead(true)
                    .returnConsumedCapacity(ReturnConsumedCapacity.TOTAL)
            }.let { response ->
                recordRead(response.consumedCapacity())
                response.item().takeIf { response.hasItem() && it.isNotEmpty() }
            }

    fun putItem(
        table: String,
        item: Map<String, AttributeValue>,
    ) {
        client
            .putItem { it.tableName(table).item(item).returnConsumedCapacity(ReturnConsumedCapacity.TOTAL) }
            .also { recordWrite(it.consumedCapacity()) }
    }

    fun deleteItem(
        table: String,
        pk: String,
        sk: String,
    ) {
        client
            .deleteItem { it.tableName(table).key(key(pk, sk)).returnConsumedCapacity(ReturnConsumedCapacity.TOTAL) }
            .also { recordWrite(it.consumedCapacity()) }
    }

    /** Puts [item] only if no item has its key: false if one exists. */
    fun putIfAbsent(
        table: String,
        item: Map<String, AttributeValue>,
    ): Boolean =
        try {
            client
                .putItem {
                    it
                        .tableName(table)
                        .item(item)
                        .conditionExpression("attribute_not_exists(#pk)")
                        .expressionAttributeNames(mapOf("#pk" to PK))
                        .returnConsumedCapacity(ReturnConsumedCapacity.TOTAL)
                }.also { recordWrite(it.consumedCapacity()) }
            true
        } catch (_: ConditionalCheckFailedException) {
            false
        }

    /**
     * Writes [items] in one transaction (100 items at most): false if a condition failed. A transaction cancelled by a
     * concurrent one or by a throttled table is not sent again by the SDK: it is retried here, for less than a second.
     */
    fun transactWrite(items: List<TransactWriteItem>): Boolean {
        var retryDelay = 50L
        while (true) {
            try {
                client
                    .transactWriteItems { it.transactItems(items).returnConsumedCapacity(ReturnConsumedCapacity.TOTAL) }
                    .also { recordWrite(it.consumedCapacity()) }
                return true
            } catch (e: TransactionCanceledException) {
                val reasons = e.cancellationReasons().mapNotNull { it.code() }.filter { it != "None" }
                if ("ConditionalCheckFailed" in reasons) return false
                if (retryDelay > 400 || reasons.isEmpty() || !TRANSIENT_CANCELLATIONS.containsAll(reasons)) throw e
                // two processes that conflict must not retry at the same time
                Thread.sleep(retryDelay / 2 + Random.nextLong(retryDelay / 2))
                retryDelay *= 2
            }
        }
    }

    private val TRANSIENT_CANCELLATIONS = setOf("TransactionConflict", "ThrottlingError", "ProvisionedThroughputExceeded")

    fun transactPut(
        table: String,
        item: Map<String, AttributeValue>,
        condition: String? = null,
        names: Map<String, String> = emptyMap(),
        values: Map<String, AttributeValue> = emptyMap(),
    ): TransactWriteItem =
        TransactWriteItem
            .builder()
            .put(
                Put
                    .builder()
                    .tableName(table)
                    .item(item)
                    .apply {
                        if (condition != null) {
                            conditionExpression(condition)
                            if (names.isNotEmpty()) expressionAttributeNames(names)
                            if (values.isNotEmpty()) expressionAttributeValues(values)
                        }
                    }.build(),
            ).build()

    fun transactDelete(
        table: String,
        key: Map<String, AttributeValue>,
    ): TransactWriteItem =
        TransactWriteItem
            .builder()
            .delete(
                Delete
                    .builder()
                    .tableName(table)
                    .key(key)
                    .build(),
            ).build()

    /** Batch writes (25 items per request), retrying the unprocessed items. */
    fun batchWrite(
        table: String,
        puts: List<Map<String, AttributeValue>> = emptyList(),
        deleteKeys: List<Map<String, AttributeValue>> = emptyList(),
    ) {
        val requests =
            puts.map { WriteRequest.builder().putRequest(PutRequest.builder().item(it).build()).build() } +
                deleteKeys.map { WriteRequest.builder().deleteRequest(DeleteRequest.builder().key(it).build()).build() }
        requests.chunked(25).forEach { chunk ->
            var pending: Map<String, List<WriteRequest>> = mapOf(table to chunk)
            var attempt = 0
            while (pending.isNotEmpty()) {
                val response =
                    client.batchWriteItem(
                        BatchWriteItemRequest
                            .builder()
                            .requestItems(pending)
                            .returnConsumedCapacity(ReturnConsumedCapacity.TOTAL)
                            .build(),
                    )
                recordWrite(response.consumedCapacity())
                pending = response.unprocessedItems().filterValues { it.isNotEmpty() }
                if (pending.isNotEmpty()) {
                    check(++attempt < 10) { "too many unprocessed items for $table" }
                    Thread.sleep(50L shl attempt.coerceAtMost(6))
                }
            }
        }
    }

    /** Deletes every item of a partition. */
    fun deletePartition(
        table: String,
        pk: String,
    ): Int {
        val keys = queryPartition(table, pk, consistentRead = true).map { keyOf(it) }
        batchWrite(table, deleteKeys = keys)
        return keys.size
    }

    fun keyOf(item: Map<String, AttributeValue>): Map<String, AttributeValue> = mapOf(PK to item.getValue(PK), SK to item.getValue(SK))

    fun key(
        pk: String,
        sk: String,
    ): Map<String, AttributeValue> = mapOf(PK to s(pk), SK to s(sk))
}

@InternalTockApi
fun s(value: String): AttributeValue = AttributeValue.fromS(value)

@InternalTockApi
fun n(value: Number): AttributeValue = AttributeValue.fromN(value.toString())

@InternalTockApi
fun b(value: ByteArray): AttributeValue = AttributeValue.fromB(SdkBytes.fromByteArray(value))

@InternalTockApi
fun bool(value: Boolean): AttributeValue = AttributeValue.fromBool(value)

@InternalTockApi
fun Map<String, AttributeValue>.str(name: String): String? = get(name)?.s()

@InternalTockApi
fun Map<String, AttributeValue>.long(name: String): Long? = get(name)?.n()?.toLong()

@InternalTockApi
fun Map<String, AttributeValue>.bytes(name: String): ByteArray = getValue(name).b().asByteArray()

/**
 * Names `_id` the property `_id`: Jackson 3 does not keep it, KMongo has the same introspector.
 */
private object MongoIdIntrospector : NopAnnotationIntrospector() {
    private val ID = PropertyName.construct("_id")

    private fun isId(a: Annotated): Boolean =
        when (val member = a.annotated) {
            is java.lang.reflect.Field -> member.name == "_id"
            is java.lang.reflect.Method -> member.name == "get_id" || member.name == "set_id"
            else -> false
        }

    override fun findNameForSerialization(
        config: MapperConfig<*>,
        a: Annotated,
    ): PropertyName? = if (isId(a)) ID else null

    override fun findNameForDeserialization(
        config: MapperConfig<*>,
        a: Annotated,
    ): PropertyName? = if (isId(a)) ID else null
}

/**
 * Serializes the storage model (the *Col classes of tock-bot-storage-model) in JSON, then gzip.
 *
 * The (de)serializers are the ones the MongoDB storage uses, generated from the same classes: only the
 * container changes, JSON instead of BSON, so that the serverless runtime needs neither the MongoDB driver nor bson.
 */
object DocumentCodec {
    val mapper: JsonMapper =
        JsonMapper
            .builder()
            .registerModulesFromServiceLoader()
            .addModule(KotlinModule.Builder().build())
            .addModule(IdJacksonModule())
            // the classes without generated (de)serializers keep their _id, as with KMongo
            .annotationIntrospector(
                AnnotationIntrospectorPair(
                    MongoIdIntrospector,
                    JsonMapper
                        .builder()
                        .build()
                        .serializationConfig()
                        .annotationIntrospector,
                ),
            ).disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build()

    fun encode(value: Any): ByteArray = gzip(mapper.writeValueAsBytes(value))

    fun <T : Any> decode(
        bytes: ByteArray,
        type: Class<T>,
    ): T = mapper.readValue(gunzip(bytes), type)

    inline fun <reified T : Any> decode(bytes: ByteArray): T = decode(bytes, T::class.java)

    /** The JSON tree of a document, to update it without converting it to the domain model. */
    fun tree(bytes: ByteArray): JsonNode = mapper.readTree(gunzip(bytes))

    fun <T : Any> fromTree(
        node: JsonNode,
        type: Class<T>,
    ): T = mapper.treeToValue(node, type)

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().use { out ->
            GZIPOutputStream(out).use { it.write(bytes) }
            out.toByteArray()
        }

    private fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
}

/**
 * The capacity of the tables created by Tock: [BillingMode.PAY_PER_REQUEST] by default, or provisioned with
 * [readUnits] and [writeUnits] for each table and each index.
 *
 * The free tier of DynamoDB covers 25 provisioned read units and 25 provisioned write units, not the requests of
 * the on-demand tables. Tock creates 3 tables and 3 indexes: the provisioned default (4 units each) uses 24 of them.
 *
 * Properties: `tock_dynamodb_billing_mode` (`on_demand` or `provisioned`), `tock_dynamodb_read_capacity_units` and
 * `tock_dynamodb_write_capacity_units` (4).
 */
internal class TableCapacity(
    val billingMode: BillingMode,
    val readUnits: Long = 4,
    val writeUnits: Long = 4,
) {
    init {
        require(billingMode == BillingMode.PAY_PER_REQUEST || (readUnits > 0 && writeUnits > 0)) {
            "the provisioned capacity units must be positive: $readUnits read units, $writeUnits write units"
        }
    }

    /** The throughput of a table or of an index: none for an on-demand table. */
    fun throughput(): ProvisionedThroughput? =
        if (billingMode == BillingMode.PROVISIONED) {
            ProvisionedThroughput
                .builder()
                .readCapacityUnits(readUnits)
                .writeCapacityUnits(writeUnits)
                .build()
        } else {
            null
        }

    companion object {
        fun fromProperties(): TableCapacity =
            TableCapacity(
                when (val mode = property("tock_dynamodb_billing_mode", "on_demand").lowercase()) {
                    "on_demand" -> BillingMode.PAY_PER_REQUEST
                    "provisioned" -> BillingMode.PROVISIONED
                    else -> error("unknown tock_dynamodb_billing_mode $mode: on_demand or provisioned")
                },
                longProperty("tock_dynamodb_read_capacity_units", 4),
                longProperty("tock_dynamodb_write_capacity_units", 4),
            )
    }
}
