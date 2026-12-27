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

package ai.tock.bot.connector.web

import ai.tock.bot.connector.ConnectorData
import ai.tock.bot.engine.BotRepository
import ai.tock.bot.engine.ConnectorController
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.ActionMetadata
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.monitoring.RequestTimer
import ai.tock.bot.engine.monitoring.RequestTimerData
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.shared.http.DeferredHttpResponse
import ai.tock.shared.http.HttpMethod
import ai.tock.shared.http.HttpRequest
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.jackson.mapper
import ai.tock.shared.security.web.HttpWebSecurityCookies
import ai.tock.shared.security.web.HttpWebSecurityPassthrough
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebConnectorRoutesTest {
    private val controller: ConnectorController = mockk(relaxed = true)
    private val event = slot<Event>()
    private val data = slot<ConnectorData>()

    private fun connector(cookies: Boolean): WebConnector {
        every { controller.handle(capture(event), capture(data)) } answers {
            val callback = data.captured.callback as WebConnectorCallback
            val user = (event.captured as Action).playerId
            callback.addAction(SendSentence(PlayerId("bot", PlayerType.bot), "web", user, "hello ${user.id}"))
            callback.sendResponse()
        }
        val security = if (cookies) HttpWebSecurityCookies() else HttpWebSecurityPassthrough
        return WebConnector("web", "/web", WebConnectorSecurity.Http(security), "/public/web")
    }

    private fun post(
        cookies: Boolean,
        headers: Map<String, String> = emptyMap(),
    ) = runBlocking {
        connector(cookies)
            .routes(controller, if (cookies) HttpWebSecurityCookies() else HttpWebSecurityPassthrough)
            .handle(
                HttpRequest(
                    HttpMethod.POST,
                    "/web",
                    headers = headers.mapValues { listOf(it.value) },
                    body = """{"query":"hi","userId":"from_body","locale":"fr"}""".toByteArray(),
                ),
            )
    }

    @Test
    fun `GIVEN the passthrough security WHEN a message is posted THEN the bot answers the user of the body in JSON`() {
        val response = post(cookies = false)

        assertEquals(200, response.status, String(response.body))
        assertEquals(listOf("application/json"), response.headers["Content-Type"])
        assertEquals("hello from_body", mapper.readTree(response.body)["responses"][0]["text"].asText())
    }

    @Test
    fun `GIVEN the cookies security WHEN a message is posted without cookie THEN the user of the new cookie replaces the one of the body`() {
        val response = post(cookies = true)

        val cookie = response.headers["Set-Cookie"].orEmpty().single()
        val userId = cookie.substringAfter("tock_user_id=").substringBefore(';')
        assertTrue(cookie.contains("Path=/public/web"), cookie)
        assertEquals("hello $userId", mapper.readTree(response.body)["responses"][0]["text"].asText())
    }

    @Test
    fun `GIVEN the CORS rules WHEN a message comes from an origin THEN it gets the CORS headers, with the credentials of the cookies`() {
        val response = post(cookies = true, headers = mapOf("Origin" to "https://www.tock.ai"))

        assertEquals(listOf("https://www.tock.ai"), response.headers["Access-Control-Allow-Origin"])
        assertEquals(listOf("true"), response.headers["Access-Control-Allow-Credentials"])
    }

    @Test
    fun `GIVEN a streamed answer WHEN the bot sends events then the final answer THEN they are server-sent events, and the JSON is the last chunk`() {
        runBlocking {
            val deferred = DeferredHttpResponse()
            val responder = HttpWebResponder(deferred)
            val body = async { String(deferred.await().bufferedBody()) }

            responder.sse("""{"a":1}""")
            responder.json("""{"end":true}""")

            assertEquals("event: message\ndata: {\"a\":1}\n\n{\"end\":true}", body.await())
            assertEquals(listOf("text/event-stream;charset=UTF-8"), deferred.await().headers["Content-Type"])
        }
    }

    /**
     * Posts [body] in the background of this test: the bot processes its event later, through the returned callback.
     * The test runs in virtual time, so that it can wait as long as the timeout of the route without delay.
     */
    private suspend fun TestScope.postDetached(
        body: String = """{"query":"hi","userId":"u","locale":"fr"}""",
        bufferedResponse: Boolean = false,
    ): Pair<Deferred<HttpResponse>, WebConnectorCallback> {
        val handled = CompletableDeferred<WebConnectorCallback>()
        every { controller.handle(capture(event), capture(data)) } answers { handled.complete(data.captured.callback as WebConnectorCallback) }
        val routes = WebConnector("web", "/web", WebConnectorSecurity.Http(HttpWebSecurityPassthrough), "/public/web").routes(controller, HttpWebSecurityPassthrough)
        val response = backgroundScope.async { routes.handle(HttpRequest(HttpMethod.POST, "/web", body = body.toByteArray(), bufferedResponse = bufferedResponse)) }
        return response to handled.await()
    }

    @Test
    fun `GIVEN a message WHEN it is posted THEN the bot processes it in the execution scope and the route returns once it is answered`() =
        runTest {
            val (response, callback) = postDetached()
            advanceTimeBy(WebConnector.responseTimeout.minusMillis(1).toMillis())
            assertFalse(response.isCompleted)

            callback.sendResponse()

            assertEquals(200, response.await().status)
        }

    @Test
    fun `GIVEN a message WHEN the bot does not answer before the timeout THEN the route answers 504 and ignores the later answer`() =
        runTest {
            val (response, callback) = postDetached()
            advanceTimeBy(WebConnector.responseTimeout.plusMillis(1).toMillis())

            assertEquals(504, response.await().status)
            // a late answer does not fail
            callback.sendResponse()
        }

    @Test
    fun `GIVEN a message WHEN its processing fails THEN the route answers an error`() =
        runTest {
            val (response, callback) = postDetached()

            callback.exceptionThrown(event.captured, IllegalStateException("boom"))
            // the error answered, a later answer is ignored
            callback.sendResponse()

            assertEquals(500, response.await().status)
        }

    @Test
    fun `GIVEN a streamed answer WHEN the processing fails after the error message of the bot THEN the stream is not aborted`() =
        runTest {
            val (response, callback) = postDetached("""{"query":"hi","userId":"u","locale":"fr","streamedResponse":true}""")
            val error = SendSentence(PlayerId("bot", PlayerType.bot), "web", PlayerId("u"), "error")

            callback.sendStreamedResponse(error)
            callback.exceptionThrown(event.captured, IllegalStateException("boom"))
            val stream = response.await()
            // the stream stays open after the last answer: read it for a while, as the client would
            val chunks = mutableListOf<String>()
            val ended = withTimeoutOrNull(1_000) { stream.stream!!.invoke { chunks += String(it) } }

            assertEquals(200, stream.status)
            assertNull(ended, "the stream is ended or aborted")
            assertTrue(chunks.single().contains("error"), chunks.toString())
        }

    @Test
    fun `GIVEN a server that buffers its responses WHEN the bot streams its last answer THEN the stream ends, so that it can be sent`() =
        runTest {
            val (response, callback) = postDetached("""{"query":"hi","userId":"u","locale":"fr","streamedResponse":true}""", bufferedResponse = true)

            callback.sendStreamedResponse(SendSentence(PlayerId("bot", PlayerType.bot), "web", PlayerId("u"), "first"))
            callback.sendStreamedResponse(
                SendSentence(PlayerId("bot", PlayerType.bot), "web", PlayerId("u"), "last", metadata = ActionMetadata(lastAnswer = true)),
            )

            val body = String(response.await().bufferedBody())
            assertTrue(body.contains("first") && body.contains("last"), body)
        }

    @Test
    fun `GIVEN a streaming server WHEN the bot streams its last answer THEN the stream stays open, as with Vert_x`() =
        runTest {
            val (response, callback) = postDetached("""{"query":"hi","userId":"u","locale":"fr","streamedResponse":true}""")

            callback.sendStreamedResponse(
                SendSentence(PlayerId("bot", PlayerType.bot), "web", PlayerId("u"), "last", metadata = ActionMetadata(lastAnswer = true)),
            )
            callback.eventAnswered(event.captured)

            assertNull(withTimeoutOrNull(1_000) { response.await().bufferedBody() }, "the stream is ended")
        }

    @Test
    fun `GIVEN an event answered by a listener that passes it on WHEN the story answers later THEN the route answers the story`() =
        runTest {
            val (response, callback) = postDetached()

            // the listener returns true: the controller tells the event is answered before the story runs
            callback.eventAnswered(event.captured)
            runCurrent()
            assertFalse(response.isCompleted, "the route answered before the story")

            callback.addAction(
                SendSentence(PlayerId("bot", PlayerType.bot), "web", PlayerId("u"), "welcome", metadata = ActionMetadata(lastAnswer = true)),
            )
            callback.sendResponse()

            assertEquals("welcome", mapper.readTree(response.await().body)["responses"][0]["text"].asText())
        }

    @Test
    fun `GIVEN a message WHEN the bot processes it THEN web_webhook measures the whole processing, as on master`() =
        runTest {
            val ended = mutableListOf<RequestTimerData>()
            val timer = BotRepository.requestTimer
            BotRepository.requestTimer =
                object : RequestTimer {
                    override fun end(data: RequestTimerData) {
                        ended += data
                    }
                }
            try {
                val (response, callback) = postDetached()
                callback.addAction(
                    SendSentence(PlayerId("bot", PlayerType.bot), "web", PlayerId("u"), "hello", metadata = ActionMetadata(lastAnswer = true)),
                )
                callback.sendResponse()
                assertEquals(200, response.await().status)
                assertTrue(ended.none { it.type == "web_webhook" }, "measured until the answer only")

                callback.eventAnswered(event.captured)

                assertEquals(1, ended.count { it.type == "web_webhook" && !it.error })
            } finally {
                BotRepository.requestTimer = timer
            }
        }

    @Test
    fun `GIVEN two cookies of the same name WHEN the infos of the request are read THEN the first one is returned`() {
        val infos = WebRequestInfos.of(HttpRequest(HttpMethod.POST, "/web", headers = mapOf("Cookie" to listOf("sid=specific; sid=generic"))))

        assertEquals("specific", infos.firstCookie("sid"))
    }
}
