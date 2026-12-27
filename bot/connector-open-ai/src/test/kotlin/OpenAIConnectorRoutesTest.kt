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

package ai.tock.bot.connector.openai

import ai.tock.bot.connector.ConnectorData
import ai.tock.bot.engine.ConnectorController
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.action.SendSentence
import ai.tock.bot.engine.event.Event
import ai.tock.bot.engine.user.PlayerId
import ai.tock.bot.engine.user.PlayerType
import ai.tock.shared.http.HttpMethod
import ai.tock.shared.http.HttpRequest
import ai.tock.shared.security.web.HttpWebSecurityCookies
import ai.tock.shared.security.web.HttpWebSecurityPassthrough
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenAIConnectorRoutesTest {
    private val controller: ConnectorController = mockk(relaxed = true)
    private val event = slot<Event>()
    private val data = slot<ConnectorData>()

    private fun handle(
        request: HttpRequest,
        cookies: Boolean = false,
        bot: (OpenAIConnectorCallback, Event) -> Unit = ::answer,
    ) = runBlocking {
        every { controller.handle(capture(event), capture(data)) } answers {
            bot(data.captured.callback as OpenAIConnectorCallback, event.captured)
        }
        val security = if (cookies) HttpWebSecurityCookies() else HttpWebSecurityPassthrough
        val response = OpenAIConnector("openai", "/openai", OpenAIConnectorSecurity.Http(security)).routes(controller, security).handle(request)
        response to String(response.bufferedBody())
    }

    private fun answer(
        callback: OpenAIConnectorCallback,
        event: Event,
    ) {
        val user = (event as Action).playerId
        listOf("Hello", " world").forEachIndexed { index, text ->
            val action = SendSentence(PlayerId("bot", PlayerType.bot), "openai", user, text).apply { metadata.lastAnswer = index == 1 }
            if (callback.streamedResponse) callback.sendStreamedResponse(action) else callback.addAction(action)
        }
        if (!callback.streamedResponse) callback.sendResponse()
        // as the controller does after the last answer: no second answer
        callback.eventAnswered(event)
    }

    private fun completion(stream: Boolean) =
        HttpRequest(
            HttpMethod.POST,
            "/openai/chat/completions",
            headers = mapOf("X-OpenWebUI-Chat-Id" to listOf("chat")),
            body = """{"model":"tock","stream":$stream,"messages":[{"role":"user","content":"hi"}]}""".toByteArray(),
        )

    @Test
    fun `GIVEN a streamed chat completion WHEN the bot answers THEN the answers are server-sent chunks, ended by DONE`() {
        val (response, body) = handle(completion(stream = true))

        assertEquals(listOf("text/event-stream;charset=UTF-8"), response.headers["Content-Type"])
        assertTrue(body.startsWith("event: ping\ndata: 1\n\n"), body)
        assertTrue(body.contains("Hello") && body.contains(" world"), body)
        assertTrue(body.endsWith("data: [DONE]\n\n"), body)
    }

    @Test
    fun `GIVEN a streamed chat completion WHEN the bot skips the event THEN the stream is ended by DONE`() {
        val (_, body) = handle(completion(stream = true)) { callback, event -> callback.eventSkipped(event) }

        assertTrue(body.endsWith("data: [DONE]\n\n"), body)
    }

    @Test
    fun `GIVEN a streamed chat completion answered by a listener that passes it on WHEN the story answers later THEN the stream carries the answer`() {
        val (_, body) =
            handle(completion(stream = true)) { callback, event ->
                // the listener returns true: the controller tells the event is answered before the story runs
                callback.eventAnswered(event)
                answer(callback, event)
            }

        assertTrue(body.contains("Hello") && body.contains(" world"), body)
        assertTrue(body.endsWith("data: [DONE]\n\n"), body)
    }

    @Test
    fun `GIVEN an unstreamed chat completion WHEN it is not supported THEN the answer is an empty 200`() {
        val (response, body) = handle(completion(stream = false))

        assertEquals(200, response.status)
        assertEquals("", body)
    }

    @Test
    fun `GIVEN the models route and the cookies security WHEN it is read THEN the model is answered with the cookie, without path as with Vert_x`() {
        val (response, body) = handle(HttpRequest(HttpMethod.GET, "/openai/models"), cookies = true)

        assertTrue(body.contains("tock"), body)
        val cookie = response.headers["Set-Cookie"].orEmpty().single()
        assertTrue(cookie.startsWith("tock_user_id="), cookie)
        assertFalse(cookie.contains("Path="), cookie)
    }

    @Test
    fun `GIVEN a request from an origin WHEN a route is read THEN the answer has the CORS headers`() {
        val (response, _) = handle(HttpRequest(HttpMethod.GET, "/openai/health", headers = mapOf("Origin" to listOf("https://www.tock.ai"))))

        assertEquals(listOf("https://www.tock.ai"), response.headers["Access-Control-Allow-Origin"])
    }
}
