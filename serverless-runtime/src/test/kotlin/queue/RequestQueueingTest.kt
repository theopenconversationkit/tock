/*
 * Copyright (C) 2017/2025 SNCF Connect & Tech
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

package ai.tock.serverless.queue

import ai.tock.serverless.ServerlessRequestHandler
import ai.tock.shared.http.HttpMethod
import ai.tock.shared.http.HttpRequest
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.jackson.mapper
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RequestQueueingTest {
    private val sent = CopyOnWriteArrayList<QueuedRequest>()
    private val processed = CopyOnWriteArrayList<HttpRequest>()
    private var status = 200
    private val queueing =
        RequestQueueing(
            queue = { sent += it },
            queuedPaths = setOf("/whatsapp"),
            secret = "a secret of the queue",
            process = {
                processed += it
                HttpResponse.status(status)
            },
        )

    private fun webhook(body: String = """{"entry":[]}""") =
        HttpRequest(
            HttpMethod.POST,
            "/whatsapp",
            headers = mapOf("X-Hub-Signature-256" to listOf("sha256=abc")),
            body = body.toByteArray(),
            remoteAddress = "10.0.0.1",
        )

    @Test
    fun `GIVEN a webhook of a queued path WHEN it is received THEN it is queued and acknowledged`() {
        assertTrue(queueing.isQueued(webhook()))
        assertFalse(queueing.isQueued(HttpRequest(HttpMethod.GET, "/whatsapp")))
        assertFalse(queueing.isQueued(HttpRequest(HttpMethod.POST, "/messenger")))

        assertEquals(200, queueing.acknowledge(webhook()).status)
        assertEquals(1, sent.size)
        assertEquals(0, processed.size)
    }

    @Test
    fun `GIVEN a queue that fails WHEN a webhook is received THEN the answer is a 500, so that the sender retries`() {
        val failing = RequestQueueing({ error("unavailable") }, setOf("/whatsapp"), "a secret of the queue")

        assertEquals(500, failing.acknowledge(webhook()).status)
    }

    @Test
    fun `GIVEN a queued message WHEN it is delivered twice THEN the request is replayed once, as it was received`() {
        val message = queueing.message(QueuedRequest.of(webhook()))

        assertTrue(queueing.processMessage(message))
        assertTrue(queueing.processMessage(message))

        val replayed = processed.single()
        assertEquals("""{"entry":[]}""", replayed.bodyAsString)
        assertEquals("sha256=abc", replayed.header("x-hub-signature-256"))
        assertEquals("10.0.0.1", replayed.remoteAddress)
        // nobody reads the response: its stream must end
        assertTrue(replayed.bufferedResponse)
    }

    @Test
    fun `GIVEN the same webhook sent twice by its sender WHEN both are delivered THEN it is replayed once`() {
        assertTrue(queueing.processMessage(queueing.message(QueuedRequest.of(webhook()))))
        assertTrue(queueing.processMessage(queueing.message(QueuedRequest.of(webhook()))))

        assertEquals(1, processed.size)
    }

    @Test
    fun `GIVEN a forged or tampered message WHEN it is delivered THEN it is ignored`() {
        val forged = RequestQueueing({}, setOf("/whatsapp"), "another secret of the queue").message(QueuedRequest.of(webhook()))
        val genuine = SignedQueuedRequest.fromJson(queueing.message(QueuedRequest.of(webhook())))
        val tampered = genuine.copy(request = genuine.request.replace("10.0.0.1", "10.0.0.2")).toJson()

        assertTrue(queueing.processMessage(forged))
        assertTrue(queueing.processMessage(tampered))
        assertTrue(queueing.processMessage("not json"))
        assertEquals(0, processed.size)
    }

    @Test
    fun `GIVEN a replay that fails WHEN the message is delivered again THEN it is replayed again`() {
        val message = queueing.message(QueuedRequest.of(webhook()))
        status = 503

        assertFalse(queueing.processMessage(message))

        status = 200
        assertTrue(queueing.processMessage(message))
        assertEquals(2, processed.size)
    }

    @Test
    fun `GIVEN a bot not installed yet WHEN its webhook is delivered THEN it is delivered again, and replayed once the bot is installed`() {
        val message = queueing.message(QueuedRequest.of(webhook()))
        status = 404

        assertFalse(queueing.processMessage(message))

        status = 200
        assertTrue(queueing.processMessage(message))
        assertTrue(queueing.processMessage(message))
        assertEquals(2, processed.size)
    }

    /** A process that dies never answers: the lease stays, as after a timeout of the function. */
    private fun dyingQueueing(store: DeduplicationStore) =
        RequestQueueing(
            {},
            setOf("/whatsapp"),
            "a secret of the queue",
            deduplication = store,
            processingLease = Duration.ofMillis(300),
            process = { throw OutOfMemoryError("the process dies") },
        )

    @Test
    fun `GIVEN a process that dies during a replay WHEN the message is delivered again THEN it is replayed once the lease has expired`() {
        val store = InMemoryDeduplicationStore()
        val message = queueing.message(QueuedRequest.of(webhook()))
        assertFailsWith<OutOfMemoryError> { dyingQueueing(store).processMessage(message) }
        val next =
            RequestQueueing({}, setOf("/whatsapp"), "a secret of the queue", deduplication = store, process = {
                processed += it
                HttpResponse.status(200)
            })

        assertFalse(next.processMessage(message), "it may still be processed: the queue keeps the message")
        assertEquals(0, processed.size)

        Thread.sleep(400)
        assertTrue(next.processMessage(message))
        assertTrue(next.processMessage(message))
        assertEquals(1, processed.size)
    }

    @Test
    fun `GIVEN a delivery that outlasts its lease WHEN it fails THEN the lease of the next delivery is kept`() {
        val store = InMemoryDeduplicationStore()
        val message = queueing.message(QueuedRequest.of(webhook()))

        fun delivery(
            lease: Duration,
            process: () -> Int,
        ) = RequestQueueing({}, setOf("/whatsapp"), "a secret of the queue", deduplication = store, processingLease = lease, process = {
            HttpResponse.status(process())
        })
        val second =
            delivery(Duration.ofMinutes(1)) {
                processed += webhook()
                200
            }
        // the second delivery starts once the lease of the first one has expired, and is still running when it fails
        val key = QueuedRequest.of(webhook()).deduplicationKey
        val first =
            delivery(Duration.ofMillis(100)) {
                Thread.sleep(200)
                assertEquals(DeduplicationStore.Status.ACQUIRED, store.acquire(key, "second", Duration.ofMinutes(1)))
                500
            }

        assertFalse(first.processMessage(message))

        assertFalse(second.processMessage(message), "the second delivery is still being processed")
        assertEquals(0, processed.size)
    }

    @Test
    fun `GIVEN the default settings WHEN a request is processed THEN its lease is longer than the maximum wait for its work`() {
        val leases = mutableListOf<Duration>()
        val delegate = InMemoryDeduplicationStore()
        val store =
            object : DeduplicationStore by delegate {
                override fun acquire(
                    key: String,
                    owner: String,
                    lease: Duration,
                ): DeduplicationStore.Status = delegate.acquire(key, owner, lease).also { leases += lease }
            }
        val queueing = RequestQueueing({}, setOf("/whatsapp"), "a secret of the queue", deduplication = store, process = { HttpResponse.status(200) })

        assertTrue(queueing.processMessage(queueing.message(QueuedRequest.of(webhook()))))

        assertTrue(leases.single() >= Duration.ofMillis(ServerlessRequestHandler.workTimeoutMs).plusSeconds(30))
    }

    @Test
    fun `GIVEN a processed message WHEN its mark cannot be written THEN it is acknowledged`() {
        val failing =
            object : DeduplicationStore by InMemoryDeduplicationStore() {
                override fun markProcessed(
                    key: String,
                    ttl: Duration,
                ): Unit = error("unavailable")
            }
        val queueing = RequestQueueing({}, setOf("/whatsapp"), "a secret of the queue", deduplication = failing, process = { HttpResponse.status(200) })

        assertTrue(queueing.processMessage(queueing.message(QueuedRequest.of(webhook()))))
    }

    private fun batch(queue: String) =
        listOf("a1" to "user1", "a2" to "user1", "b1" to "user2").map { (id, group) ->
            mapOf(
                "messageId" to id,
                "body" to queueing.message(QueuedRequest.of(webhook(id), group)),
                "eventSource" to "aws:sqs",
                "eventSourceARN" to "arn:aws:sqs:eu-west-3:1:$queue",
                "attributes" to mapOf("MessageGroupId" to group),
            )
        }

    private fun failuresOf(queue: String): String {
        val failing =
            RequestQueueing({}, setOf("/whatsapp"), "a secret of the queue", process = {
                processed += it
                HttpResponse.status(if (it.bodyAsString == "a1") 500 else 200)
            })
        val event = mapper.writeValueAsBytes(mapOf("Records" to batch(queue)))
        return String(failing.processSqsEvent(HttpRequest(HttpMethod.POST, "/_queue/sqs", body = event)).body)
    }

    @Test
    fun `GIVEN a batch of a FIFO queue WHEN a message fails THEN the next ones of its group are not processed, and are delivered again`() {
        assertEquals("""{"batchItemFailures":[{"itemIdentifier":"a1"},{"itemIdentifier":"a2"}]}""", failuresOf("webhooks.fifo"))
        assertEquals(listOf("a1", "b1"), processed.map { it.bodyAsString })
    }

    @Test
    fun `GIVEN a batch of a standard queue WHEN a message fails THEN the other ones are processed`() {
        assertEquals("""{"batchItemFailures":[{"itemIdentifier":"a1"}]}""", failuresOf("webhooks"))
        assertEquals(listOf("a1", "a2", "b1"), processed.map { it.bodyAsString })
    }

    @Test
    fun `GIVEN an SQS event WHEN it is processed THEN the failed messages are reported`() {
        val ok = queueing.message(QueuedRequest.of(webhook("""{"entry":[1]}""")))
        val event =
            mapper.writeValueAsString(
                mapOf("Records" to listOf(mapOf("messageId" to "m1", "body" to ok, "eventSource" to "aws:sqs"))),
            )
        assertEquals("""{"batchItemFailures":[]}""", String(queueing.processSqsEvent(HttpRequest(HttpMethod.POST, "/_queue/sqs", body = event.toByteArray())).body))

        status = 500
        val failing = queueing.message(QueuedRequest.of(webhook("""{"entry":[2]}""")))
        val failingEvent = mapper.writeValueAsString(mapOf("Records" to listOf(mapOf("messageId" to "m2", "body" to failing))))
        assertEquals(
            """{"batchItemFailures":[{"itemIdentifier":"m2"}]}""",
            String(queueing.processSqsEvent(HttpRequest(HttpMethod.POST, "/_queue/sqs", body = failingEvent.toByteArray())).body),
        )
    }

    @Test
    fun `GIVEN a Pub_Sub push WHEN it is processed THEN 2xx acknowledges it and 5xx lets Pub_Sub retry`() {
        fun push(body: String) =
            HttpRequest(
                HttpMethod.POST,
                "/_queue/pubsub",
                body =
                    mapper.writeValueAsBytes(
                        mapOf(
                            "message" to mapOf("data" to Base64.getEncoder().encodeToString(queueing.message(QueuedRequest.of(webhook(body))).toByteArray()), "messageId" to "1"),
                            "subscription" to "projects/p/subscriptions/s",
                        ),
                    ),
            )

        assertEquals(204, queueing.processPubSubPush(push("""{"entry":[3]}""")).status)
        status = 500
        assertEquals(503, queueing.processPubSubPush(push("""{"entry":[4]}""")).status)
    }

    @Test
    fun `GIVEN a group per sender WHEN webhooks are queued THEN their group is the sender`() {
        val grouped =
            RequestQueueing({ sent += it }, setOf("/whatsapp"), "a secret of the queue", groupId = { it.header("X-Sender") ?: it.path })

        grouped.acknowledge(webhook().let { HttpRequest(it.method, it.path, mapOf("X-Sender" to listOf("user1")), body = it.body) })
        grouped.acknowledge(webhook())

        assertEquals(listOf("user1", "/whatsapp"), sent.map { it.groupId })
    }
}
