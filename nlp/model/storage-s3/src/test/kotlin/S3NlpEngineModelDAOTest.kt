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

package ai.tock.nlp.model.service.storage.s3

import ai.tock.aws.s3.S3Bucket
import ai.tock.nlp.core.EntityType
import ai.tock.nlp.core.NlpEngineType
import ai.tock.nlp.core.configuration.NlpApplicationConfiguration
import ai.tock.nlp.core.configuration.NlpModelConfiguration
import ai.tock.nlp.model.EntityContextKey
import ai.tock.nlp.model.IntentContext.IntentContextKey
import ai.tock.nlp.model.service.storage.NlpApplicationConfigurationDAO
import ai.tock.shared.changes.ChangeChecks
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.http.Abortable
import software.amazon.awssdk.http.AbortableInputStream
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.Properties
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Consumer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class S3NlpEngineModelDAOTest {
    private val configuration = NlpApplicationConfiguration()
    private val configurationDAO: NlpApplicationConfigurationDAO = mockk()
    private val bucket = S3Bucket(S3TestServer.BUCKET, "test/models", S3TestServer.client)
    private var scheduled: Duration? = null
    private val dao = S3NlpEngineModelDAO(bucket, Duration.ofSeconds(42), { configurationDAO }, { interval, _ -> scheduled = interval })

    private val intentKey = IntentContextKey("app:test", Locale.FRENCH, NlpEngineType.opennlp)
    private val otherIntentKey = IntentContextKey("app:other", Locale.ENGLISH, NlpEngineType.opennlp)
    private val entityKey = EntityContextKey("app:test", null, Locale.FRENCH, NlpEngineType.opennlp, EntityType("app:city é/ü"), true)

    private fun InputStream.text(): String = use { String(it.readBytes()) }

    @BeforeEach
    fun cleanup() {
        dao.deleteIntentModelsNotIn(emptyList())
        dao.deleteEntityModelsNotIn(emptyList())
        every { configurationDAO.loadLastConfiguration(any(), any(), any()) } returns configuration
    }

    @Test
    fun `a saved model is read with its update date and the configuration of this date`() {
        val before = Instant.now()
        dao.saveIntentModel(intentKey, "model".byteInputStream())

        val model = assertNotNull(dao.getIntentModelInputStream(intentKey))

        assertEquals("model", model.inputStream.text())
        // the millisecond precision of the date is kept, unlike the last modified date of S3
        assertTrue(!model.updatedDate.isBefore(before.truncatedTo(java.time.temporal.ChronoUnit.MILLIS)) && !model.updatedDate.isAfter(Instant.now()))
        assertEquals(model.updatedDate, dao.getIntentModelLastUpdate(intentKey))
        assertEquals(configuration, model.configuration)
        io.mockk.verify { configurationDAO.loadLastConfiguration("app:test", NlpEngineType.opennlp, model.updatedDate) }
    }

    @Test
    fun `the last saved version of a model is returned`() {
        dao.saveIntentModel(intentKey, "previous".byteInputStream())
        dao.saveIntentModel(intentKey, "last".byteInputStream())

        assertEquals("last", dao.getIntentModelInputStream(intentKey)?.inputStream?.text())
    }

    @Test
    fun `a missing model has no stream and no update date`() {
        assertNull(dao.getIntentModelInputStream(intentKey))
        assertNull(dao.getIntentModelLastUpdate(intentKey))
        assertNull(dao.getEntityModelInputStream(entityKey))
        assertNull(dao.getEntityModelLastUpdate(entityKey))
    }

    @Test
    fun `a large model of unknown size is stored`() {
        val bytes = ByteArray(12 * 1024 * 1024).also { Random(1).nextBytes(it) }
        // a stream of unknown size, like the piped stream of the model builders
        dao.saveEntityModel(
            entityKey,
            object : InputStream() {
                private val delegate = bytes.inputStream()

                override fun read(): Int = delegate.read()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int = delegate.read(b, off, len)
            },
        )

        assertContentEquals(bytes, dao.getEntityModelInputStream(entityKey)?.inputStream?.use { it.readBytes() })
    }

    @Test
    fun `the intent and entity models of the same application are separated`() {
        val sameIdEntityKey = EntityContextKey("app:test", null, Locale.FRENCH, NlpEngineType.opennlp)
        dao.saveIntentModel(intentKey, "intent".byteInputStream())
        dao.saveEntityModel(sameIdEntityKey, "entity".byteInputStream())

        dao.deleteIntentModel(intentKey)

        assertNull(dao.getIntentModelInputStream(intentKey))
        assertEquals("entity", dao.getEntityModelInputStream(sameIdEntityKey)?.inputStream?.text())
    }

    @Test
    fun `deleteIntentModelsNotIn keeps only the given models`() {
        dao.saveIntentModel(intentKey, "kept".byteInputStream())
        dao.saveIntentModel(otherIntentKey, "removed".byteInputStream())
        dao.saveEntityModel(entityKey, "entity".byteInputStream())

        dao.deleteIntentModelsNotIn(listOf(intentKey))

        assertEquals("kept", dao.getIntentModelInputStream(intentKey)?.inputStream?.text())
        assertNull(dao.getIntentModelInputStream(otherIntentKey))
        assertEquals("entity", dao.getEntityModelInputStream(entityKey)?.inputStream?.text())
    }

    @Test
    fun `the listeners are notified of the models added or updated after their registration`() {
        dao.saveIntentModel(intentKey, "v1".byteInputStream())
        dao.saveEntityModel(entityKey, "v1".byteInputStream())
        val intentChanges = mutableListOf<String>()
        val entityChanges = mutableListOf<String>()

        dao.listenIntentModelChanges { intentChanges += it }
        dao.listenEntityModelChanges { entityChanges += it }
        assertEquals(Duration.ofSeconds(42), scheduled)
        dao.pollChanges()
        assertEquals(emptyList(), intentChanges)
        assertEquals(emptyList(), entityChanges)

        dao.saveIntentModel(intentKey, "v2".byteInputStream())
        dao.saveIntentModel(otherIntentKey, "v1".byteInputStream())
        dao.pollChanges()
        assertEquals(setOf(intentKey.id(), otherIntentKey.id()), intentChanges.toSet())
        assertEquals(emptyList(), entityChanges)

        intentChanges.clear()
        dao.pollChanges()
        assertEquals(emptyList(), intentChanges)

        dao.saveEntityModel(entityKey, "v2".byteInputStream())
        dao.pollChanges()
        assertEquals(listOf(entityKey.id()), entityChanges)
        assertEquals(emptyList(), intentChanges)
    }

    @Test
    fun `GIVEN a listener that fails for a model WHEN the models are polled THEN the others are notified, and the failed one is again`() {
        dao.saveIntentModel(intentKey, "v1".byteInputStream())
        var available = false
        val loaded = mutableListOf<String>()
        dao.listenIntentModelChanges {
            check(available || it == otherIntentKey.id()) { "unavailable" }
            loaded += it
        }

        dao.saveIntentModel(intentKey, "v2".byteInputStream())
        dao.saveIntentModel(otherIntentKey, "v1".byteInputStream())
        dao.pollChanges()
        dao.pollChanges()
        assertEquals(listOf(otherIntentKey.id()), loaded)

        available = true
        dao.pollChanges()
        dao.pollChanges()
        assertEquals(listOf(otherIntentKey.id(), intentKey.id()), loaded)
    }

    @Test
    fun `GIVEN a new configuration WHEN a runtime loads a model as soon as it is stored THEN it has the configuration of this model`() {
        fun configuration(cutoff: String) = NlpApplicationConfiguration(intentConfiguration = NlpModelConfiguration(Properties().apply { setProperty("cutoff", cutoff) }))
        every { configurationDAO.loadLastConfiguration(any(), any(), any()) } returns configuration("1")
        dao.saveIntentModel(intentKey, "v1".byteInputStream())

        val runtime = S3NlpEngineModelDAO(bucket, Duration.ofSeconds(42), { error("no configuration DAO in the runtime") }, { _, _ -> })
        val loaded = mutableListOf<Pair<String, NlpApplicationConfiguration?>>()
        // the runtime loads the model after each upload of the build worker
        val client =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(S3Client::class.java)) { _, method, args ->
                method.invoke(S3TestServer.client, *args.orEmpty()).also {
                    if (method.name == "putObject") {
                        loaded += assertNotNull(runtime.getIntentModelInputStream(intentKey)).let { it.inputStream.text() to it.configuration }
                    }
                }
            } as S3Client
        val worker = S3NlpEngineModelDAO(S3Bucket(S3TestServer.BUCKET, "test/models", client), Duration.ofSeconds(42), { configurationDAO }, { _, _ -> })
        every { configurationDAO.loadLastConfiguration(any(), any(), any()) } returns configuration("2")

        worker.saveIntentModel(intentKey, "v2".byteInputStream())

        assertEquals(2, loaded.size)
        assertEquals(listOf<NlpApplicationConfiguration?>(configuration("2")), loaded.filter { it.first == "v2" }.map { it.second })
    }

    @Test
    fun `GIVEN a model whose upload fails WHEN a runtime loads the previous one THEN it has its own configuration, and the old configurations are deleted`() {
        fun configuration(cutoff: String) = NlpApplicationConfiguration(intentConfiguration = NlpModelConfiguration(Properties().apply { setProperty("cutoff", cutoff) }))
        every { configurationDAO.loadLastConfiguration(any(), any(), any()) } returns configuration("1")
        dao.saveIntentModel(intentKey, "v1".byteInputStream())
        val failing =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(S3Client::class.java)) { _, method, args ->
                check(method.name != "putObject" || !uploadsModel(args[0])) { "network error" }
                try {
                    method.invoke(S3TestServer.client, *args.orEmpty())
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as S3Client
        val worker = S3NlpEngineModelDAO(S3Bucket(S3TestServer.BUCKET, "test/models", failing), Duration.ofSeconds(42), { configurationDAO }, { _, _ -> })
        every { configurationDAO.loadLastConfiguration(any(), any(), any()) } returns configuration("2")

        assertFailsWith<IllegalStateException> { worker.saveIntentModel(intentKey, "v2".byteInputStream()) }

        val runtime = S3NlpEngineModelDAO(bucket, Duration.ofSeconds(42), { error("no configuration DAO in the runtime") }, { _, _ -> })
        val loaded = assertNotNull(runtime.getIntentModelInputStream(intentKey))
        assertEquals("v1", loaded.inputStream.text())
        assertEquals(configuration("1"), loaded.configuration)

        // the configurations of the current and of the previous models are kept
        repeat(3) { dao.saveIntentModel(intentKey, "v3".byteInputStream()) }
        assertEquals(2, bucket.list("configuration/").count())
        assertEquals(configuration("2"), runtime.getIntentModelInputStream(intentKey)?.also { it.inputStream.close() }?.configuration)
        dao.deleteIntentModelsNotIn(emptyList())
        assertEquals(0, bucket.list().count())
    }

    @Suppress("UNCHECKED_CAST")
    private fun uploadsModel(request: Any): Boolean =
        PutObjectRequest
            .builder()
            .also { (request as Consumer<PutObjectRequest.Builder>).accept(it) }
            .build()
            .key()
            .startsWith("test/models/intent/")

    /** A HEAD has no error [code]. */
    private fun forbidden(code: String?): Throwable =
        S3Exception
            .builder()
            .statusCode(403)
            .message("Forbidden")
            .awsErrorDetails(code?.let { AwsErrorDetails.builder().errorCode(it).build() })
            .build()

    /** The client of the test server, with [answer] applied to each call: the name of the operation, and the call itself. */
    private fun client(answer: (String, () -> Any?) -> Any?): S3Client =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(S3Client::class.java)) { _, method, args ->
            answer(method.name) {
                try {
                    method.invoke(S3TestServer.client, *args.orEmpty())
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as S3Client

    private fun dao(client: S3Client) = S3NlpEngineModelDAO(S3Bucket(S3TestServer.BUCKET, "test/models", client), Duration.ofSeconds(42), { configurationDAO }, { _, _ -> })

    @Test
    fun `GIVEN a role that may only list a prefix WHEN S3 answers 403 for a missing object THEN it is missing, and a first model is saved`() {
        val dao =
            dao(
                client { _, call ->
                    try {
                        call()
                    } catch (e: S3Exception) {
                        throw if (e.statusCode() == 404) forbidden(null) else e
                    }
                },
            )

        assertNull(dao.getIntentModelInputStream(intentKey))
        dao.saveIntentModel(intentKey, "first".byteInputStream())
        assertEquals("first", dao.getIntentModelInputStream(intentKey)?.inputStream?.text())
    }

    @Test
    fun `GIVEN a role that may not read the models WHEN a model is loaded THEN the refusal is not taken for a missing model`() {
        dao.saveEntityModel(entityKey, "model".byteInputStream())
        val withoutGetObject = dao(client { operation, call -> if (operation == "getObject") throw forbidden("AccessDenied") else call() })
        assertFailsWith<S3Exception> { withoutGetObject.getEntityModelInputStream(entityKey) }

        // it is not known if the model exists
        val withoutPermission = dao(client { _, _ -> throw forbidden("AccessDenied") })
        assertFailsWith<S3Exception> { withoutPermission.getIntentModelInputStream(intentKey) }
    }

    @Test
    fun `GIVEN an unreadable configuration WHEN its model is loaded THEN the connection of the model is released`() {
        dao.saveIntentModel(intentKey, "model".byteInputStream())
        val configurationPath = bucket.path(bucket.list("configuration/").single())
        bucket.put(configurationPath, "{".toByteArray())
        var aborted = 0
        val dao =
            dao(
                client { _, call ->
                    val result = call()
                    if (result is ResponseInputStream<*>) {
                        val abortable =
                            Abortable {
                                aborted++
                                result.abort()
                            }
                        ResponseInputStream(result.response(), AbortableInputStream.create(result, abortable))
                    } else {
                        result
                    }
                },
            )

        assertFails { dao.getIntentModelInputStream(intentKey) }

        assertEquals(1, aborted)
    }

    @Test
    fun `GIVEN a process frozen between its requests WHEN a model changes THEN the next request start notifies the listeners`() {
        // the periodic task never runs: only the checks at the start of the requests
        val frozen = S3NlpEngineModelDAO(bucket, Duration.ZERO, { configurationDAO }, { _, _ -> })
        frozen.saveIntentModel(intentKey, "v1".byteInputStream())
        val intentChanges = CopyOnWriteArrayList<String>()
        frozen.listenIntentModelChanges { intentChanges += it }

        frozen.saveIntentModel(intentKey, "v2".byteInputStream())
        try {
            ChangeChecks.runAll()
            assertEquals(listOf(intentKey.id()), intentChanges)
        } finally {
            ChangeChecks.unregister("S3 NLP models")
        }
    }

    @Test
    fun `GIVEN a model saved by the admin WHEN a runtime without the configuration DAO loads it THEN it has the configuration of the model`() {
        val properties = Properties().apply { setProperty("cutoff", "3") }
        val custom = NlpApplicationConfiguration(intentConfiguration = NlpModelConfiguration(properties))
        every { configurationDAO.loadLastConfiguration(any(), any(), any()) } returns custom
        dao.saveIntentModel(intentKey, "model".byteInputStream())

        val runtime = S3NlpEngineModelDAO(bucket, Duration.ofSeconds(42), { error("no configuration DAO in the runtime") }, { _, _ -> })
        val stream = assertNotNull(runtime.getIntentModelInputStream(intentKey))

        assertEquals(custom, stream.configuration)
        assertEquals("model", stream.inputStream.text())

        dao.deleteIntentModel(intentKey)
        assertEquals(emptyList(), bucket.list().map { it.key() }.toList(), "the configuration is deleted with its model")
    }

    @Test
    fun `the keys are stored under the prefix`() {
        dao.saveIntentModel(intentKey, "model".byteInputStream())

        assertEquals(
            listOf("test/models/configuration/intent/${intentKey.id()}@${dao.getIntentModelLastUpdate(intentKey)!!.toEpochMilli()}", "test/models/intent/${intentKey.id()}"),
            bucket.list().map { it.key() }.toList(),
        )
    }

    @Test
    fun `GIVEN a first listing that fails WHEN a model has changed before the next one THEN the listeners are notified`() {
        dao.saveIntentModel(intentKey, "v1".byteInputStream())
        var available = false
        val dao = dao(client { operation, call -> if (!available && operation.startsWith("listObjects")) throw forbidden("SlowDown") else call() })
        val changes = mutableListOf<String>()
        dao.listenIntentModelChanges { changes += it }

        this.dao.saveIntentModel(intentKey, "v2".byteInputStream())
        available = true
        dao.pollChanges()
        assertEquals(listOf(intentKey.id()), changes)

        dao.pollChanges()
        assertEquals(1, changes.size, "notified once")
    }
}
