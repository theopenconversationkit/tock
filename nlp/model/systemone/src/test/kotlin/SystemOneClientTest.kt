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

import ai.tock.nlp.systemone.SystemOneClient
import ai.tock.nlp.systemone.SystemOneConfiguration
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SystemOneClientTest {
    private val server = MockWebServer()

    @AfterEach
    fun shutdown() {
        server.shutdown()
    }

    private fun client(): SystemOneClient {
        server.start()
        return SystemOneClient(
            SystemOneConfiguration(
                apiToken = "token",
                endpointUrl = server.url("/custom/decision").toString(),
            ),
        )
    }

    @Test
    fun `run deserializes a successful choice answer`() {
        val c = client()
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "result": {
                        "model": "clef",
                        "answers": {
                          "intent": {
                            "type": "choice",
                            "choice": "greetings",
                            "probabilities": {"greetings": 0.9, "goodbye": 0.1},
                            "confidence": 0.9
                          }
                        }
                      },
                      "success": true,
                      "errors": []
                    }
                    """.trimIndent(),
                ).setResponseCode(200),
        )

        val result =
            c.run(
                SystemOneClient.RunRequest(
                    model = "clef",
                    state = "hello",
                    questions =
                        mapOf(
                            "intent" to
                                SystemOneClient.ChoiceQuestion(
                                    instructions = "pick an intent",
                                    criteria = mapOf("greetings" to "greetings", "goodbye" to "goodbye"),
                                ),
                        ),
                ),
            )

        assertEquals("greetings", result.answers["intent"]?.choice)
        assertEquals(0.9, result.answers["intent"]?.probabilities?.get("greetings"))
        assertTrue(result is SystemOneClient.RunResult.Cloudflare)

        val recorded = server.takeRequest()
        assertEquals("Bearer token", recorded.getHeader("Authorization"))
        assertEquals("/custom/decision", recorded.path)
        val requestBody = recorded.body.readUtf8()
        assertTrue(requestBody.contains("\"model\":\"clef\""))
        assertTrue(requestBody.contains("\"type\":\"choice\""))
    }

    @Test
    fun `run throws when the api reports an error`() {
        val c = client()
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"result": null, "success": false, "errors": [{"code": 1000, "message": "boom"}]}""",
                ).setResponseCode(200),
        )

        assertFailsWith<IllegalStateException> {
            c.run(
                SystemOneClient.RunRequest(
                    model = "clef",
                    state = "hello",
                    questions = emptyMap(),
                ),
            )
        }
    }

    @Test
    fun `run deserializes a direct Jev response`() {
        val c = client()
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "model": "jev-1.13.0",
                      "answers": {
                        "intent": {
                          "type": "choice",
                          "choice": "greetings",
                          "probabilities": {"greetings": 0.9, "goodbye": 0.1},
                          "confidence": 0.9
                        }
                      },
                      "usage": {"input_tokens": 42, "output_tokens": 3}
                    }
                    """.trimIndent(),
                ).setResponseCode(200),
        )

        val result =
            c.run(
                SystemOneClient.RunRequest(
                    model = "jev-latest",
                    state = "hello",
                    questions = emptyMap(),
                ),
            )

        assertTrue(result is SystemOneClient.RunResult.SystemOneApi)
        assertEquals("jev-1.13.0", result.model)
        assertEquals("greetings", result.answers["intent"]?.choice)
        assertTrue(result.usage != null)
    }

    @Test
    fun `run deserializes a direct Strands Decider response`() {
        val c = client()
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "model": "strands-decider",
                      "answers": {
                        "intent": {
                          "type": "choice",
                          "choice": "greetings",
                          "probabilities": {"greetings": 0.9, "goodbye": 0.1}
                        }
                      },
                      "usage": {"input_tokens": 42},
                      "latency_ms": 12.5
                    }
                    """.trimIndent(),
                ).setResponseCode(200),
        )

        val result =
            c.run(
                SystemOneClient.RunRequest(
                    model = "strands-decider",
                    state = "hello",
                    questions = emptyMap(),
                ),
            )

        assertTrue(result is SystemOneClient.RunResult.SystemOneApi)
        assertEquals(12.5, result.latencyMs)
        assertEquals("greetings", result.answers["intent"]?.choice)
    }

    @Test
    fun `healthcheck returns false on error`() {
        val c = client()
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(false, c.healthcheck())
    }

    @Test
    fun `healthcheck returns true on success`() {
        val c = client()
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"result": {"model": "clef", "answers": {}}, "success": true, "errors": []}""",
                ).setResponseCode(200),
        )
        assertEquals(true, c.healthcheck())
    }

    @Test
    fun `cachedHealthcheck calls the api again only when the cache has expired`() {
        val c = client()
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""{"model": "clef", "answers": {}}"""),
        )
        val duration = SystemOneClient.HEALTHCHECK_CACHE_DURATION.toNanos()

        assertEquals(false, c.cachedHealthcheck { 0 })
        assertEquals(false, c.cachedHealthcheck { duration - 1 })
        assertEquals(1, server.requestCount)
        assertEquals(true, c.cachedHealthcheck { duration })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `run reports the http status WHEN the error body is empty`() {
        val c = client()
        server.enqueue(MockResponse().setResponseCode(401))

        val error =
            assertFailsWith<IllegalStateException> {
                c.run(SystemOneClient.RunRequest(model = "clef", state = "hello", questions = emptyMap()))
            }
        assertEquals("System One API error (HTTP 401): no readable error detail", error.message)
    }

    private fun runError(response: MockResponse): String {
        val c = client()
        server.enqueue(response.addHeader("Content-Type", "application/json"))
        return assertFailsWith<IllegalStateException> {
            c.run(SystemOneClient.RunRequest(model = "clef", state = "my secret", questions = emptyMap()))
        }.message!!
    }

    @Test
    fun `run does not report the raw body of the errors`() {
        val message =
            runError(
                MockResponse().setResponseCode(422).setBody("""{"detail": [{"msg": "invalid", "input": "my secret"}]}"""),
            )
        assertEquals("System One API error (HTTP 422): no readable error detail", message)
    }

    @Test
    fun `run does not report the body of the errors WHEN it is not json`() {
        assertEquals(
            "System One API error (HTTP 502): no readable error detail",
            runError(MockResponse().setResponseCode(502).setBody("<html>my secret</html>")),
        )
    }

    @Test
    fun `run reports the Cloudflare errors of a http error`() {
        assertEquals(
            "System One API error (HTTP 429): quota exceeded (code 1000)",
            runError(
                MockResponse()
                    .setResponseCode(429)
                    .setBody("""{"success": false, "errors": [{"code": 1000, "message": "quota exceeded"}]}"""),
            ),
        )
    }

    @Test
    fun `run reports the Cloudflare errors WHEN there is no result key`() {
        assertEquals(
            "quota exceeded (code 1000)",
            runError(MockResponse().setBody("""{"success": false, "errors": [{"code": 1000, "message": "quota exceeded"}]}""")),
        )
    }

    @Test
    fun `the timeout is applied to the whole request`() {
        server.start()
        val c = SystemOneClient(SystemOneConfiguration(apiToken = "token", endpointUrl = server.url("/").toString(), timeoutInMs = 500))
        // each read is far shorter than the timeout, but not the whole response
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""{"model": "clef", "answers": {}}""")
                .throttleBody(1, 100, TimeUnit.MILLISECONDS),
        )

        assertFailsWith<IOException> {
            c.run(SystemOneClient.RunRequest(model = "clef", state = "hello", questions = emptyMap()))
        }
    }

    @Test
    fun `healthcheck returns false without any call WHEN endpoint is not configured`() {
        assertEquals(false, SystemOneClient(SystemOneConfiguration(apiToken = "", endpointUrl = "")).healthcheck())
    }
}
