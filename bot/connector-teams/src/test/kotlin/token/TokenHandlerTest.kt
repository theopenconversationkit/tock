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

package ai.tock.bot.connector.teams.token

import ai.tock.bot.connector.teams.token.TokenHandler.Companion.DEFAULT_TENANT_ID
import ai.tock.bot.connector.teams.token.TokenHandler.Companion.normalizeTenantId
import ai.tock.shared.addJacksonConverter
import ai.tock.shared.create
import ai.tock.shared.retrofitBuilderWithTimeoutAndLogger
import mu.KotlinLogging
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TokenHandlerTest {
    private val logger = KotlinLogging.logger {}
    private lateinit var server: MockWebServer

    @BeforeEach
    fun startServer() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.shutdown()
    }

    private fun tokenResponse(
        token: String,
        expiresIn: Long = 3600,
    ): MockResponse =
        MockResponse()
            .addHeader("Content-Type", "application/json")
            .setBody("""{"token_type":"Bearer","expires_in":$expiresIn,"ext_expires_in":$expiresIn,"access_token":"$token"}""")

    private fun tokenHandler(
        tenantId: String,
        failureRetryDelay: Duration = Duration.ZERO,
    ): TokenHandler =
        TokenHandler("fakeId", "fakePassword", tenantId).apply {
            this.failureRetryDelay = failureRetryDelay
            loginApi =
                retrofitBuilderWithTimeoutAndLogger(30000, logger)
                    .baseUrl(server.url("/"))
                    .addJacksonConverter(teamsMapper)
                    .build()
                    .create()
        }

    @Test
    fun `blank or missing tenant id falls back to the Bot Framework tenant`() {
        assertEquals(DEFAULT_TENANT_ID, normalizeTenantId(null))
        assertEquals(DEFAULT_TENANT_ID, normalizeTenantId(""))
        assertEquals(DEFAULT_TENANT_ID, normalizeTenantId("  \n"))
    }

    @Test
    fun `tenant id is trimmed`() {
        assertEquals(
            "72f988bf-86f1-41af-91ab-2d7cd011db47",
            normalizeTenantId(" 72f988bf-86f1-41af-91ab-2d7cd011db47\n"),
        )
        assertEquals("contoso.onmicrosoft.com", normalizeTenantId("contoso.onmicrosoft.com "))
    }

    @Test
    fun `tenant id is lowercased`() {
        assertEquals(
            "72f988bf-86f1-41af-91ab-2d7cd011db47",
            normalizeTenantId("72F988BF-86F1-41AF-91AB-2D7CD011DB47"),
        )
    }

    @Test
    fun `multi-tenant endpoints are rejected`() {
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("common") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("Organizations") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("consumers") }
    }

    @Test
    fun `tenant id that is neither a GUID nor a domain is rejected`() {
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("contoso/../common") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("my tenant") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("..") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId(".contoso.com") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("contoso..com") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("contoso-.com") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("contoso.-com") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("contoso") }
        assertFailsWith<IllegalArgumentException> { normalizeTenantId("72f988bf-86f1-41af-91ab") }
    }

    @Test
    fun `token is requested from the configured tenant`() {
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""{"token_type":"Bearer","expires_in":3600,"ext_expires_in":3600,"access_token":"aToken"}"""),
        )

        val handler = tokenHandler("72f988bf-86f1-41af-91ab-2d7cd011db47")
        handler.checkToken()

        assertEquals("aToken", handler.token)
        assertEquals("/72f988bf-86f1-41af-91ab-2d7cd011db47/oauth2/v2.0/token", server.takeRequest().path)
    }

    @Test
    fun `token collector retries after a failed first request`() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""{"token_type":"Bearer","expires_in":3600,"ext_expires_in":3600,"access_token":"aToken"}"""),
        )

        val handler = tokenHandler(DEFAULT_TENANT_ID)
        handler.launchTokenCollector("connectorId", msInterval = 100)
        try {
            val deadline = System.currentTimeMillis() + 5000
            while (handler.token == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertEquals("aToken", handler.token)
        } finally {
            handler.stopTokenCollector()
        }
    }

    @Test
    fun `a recent failure is reused instead of sending a new token request`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("AADSTS90002: Tenant not found."))
        val handler = tokenHandler(DEFAULT_TENANT_ID, failureRetryDelay = Duration.ofMinutes(1))

        assertFailsWith<IllegalStateException> { handler.checkToken() }
        val e = assertFailsWith<IllegalStateException> { handler.checkToken() }

        assertTrue(e.message.orEmpty().contains("AADSTS90002"), e.message)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a token request is sent again once the failure retry delay is over`() {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(tokenResponse("aToken"))
        val handler = tokenHandler(DEFAULT_TENANT_ID, failureRetryDelay = Duration.ofMillis(100))

        assertFailsWith<IllegalStateException> { handler.checkToken() }
        Thread.sleep(200)
        handler.checkToken()

        assertEquals("aToken", handler.token)
    }

    @Test
    fun `the refresh timer renews the token before it expires`() {
        server.enqueue(tokenResponse("firstToken", expiresIn = 300))
        server.enqueue(tokenResponse("secondToken"))
        val handler = tokenHandler(DEFAULT_TENANT_ID)

        handler.checkToken()
        // expires in 5 minutes: still valid to send a message
        handler.checkToken()
        assertEquals(1, server.requestCount)

        handler.launchTokenCollector("connectorId", msInterval = 100)
        try {
            val deadline = System.currentTimeMillis() + 5000
            while (handler.token != "secondToken" && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertEquals("secondToken", handler.token)
        } finally {
            handler.stopTokenCollector()
        }
    }

    @Test
    fun `a failed early renewal of the timer does not make a message fail`() {
        server.enqueue(tokenResponse("firstToken", expiresIn = 300))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(tokenResponse("secondToken"))
        val handler = tokenHandler(DEFAULT_TENANT_ID, failureRetryDelay = Duration.ofMinutes(1))
        handler.checkToken()

        handler.launchTokenCollector("connectorId", msInterval = 100)
        try {
            // the first early renewal fails with 503, the next one gets the second token
            val deadline = System.currentTimeMillis() + 5000
            while (handler.token != "secondToken" && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertEquals("secondToken", handler.token)
            assertEquals(3, server.requestCount)
        } finally {
            handler.stopTokenCollector()
        }
    }

    @Test
    fun `a reused failure keeps the original exception as cause`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("AADSTS90002: Tenant not found."))
        val handler = tokenHandler(DEFAULT_TENANT_ID, failureRetryDelay = Duration.ofMinutes(1))

        val first = assertFailsWith<IllegalStateException> { handler.checkToken() }
        val second = assertFailsWith<IllegalStateException> { handler.checkToken() }

        assertSame(first, second.cause)
    }

    @Test
    fun `a message does not wait for a refresh of the timer while the token is valid`() {
        server.enqueue(tokenResponse("firstToken", expiresIn = 300))
        server.enqueue(tokenResponse("secondToken").setBodyDelay(3, TimeUnit.SECONDS))
        val handler = tokenHandler(DEFAULT_TENANT_ID)
        handler.checkToken()

        handler.launchTokenCollector("connectorId", msInterval = 100)
        try {
            // the timer is now renewing the token, and holds the lock during the slow token request
            Thread.sleep(500)
            val start = System.currentTimeMillis()
            handler.checkToken()
            val elapsed = System.currentTimeMillis() - start

            assertEquals("firstToken", handler.token)
            assertTrue(elapsed < 1000, "checkToken waited $elapsed ms")
        } finally {
            handler.stopTokenCollector()
        }
    }

    @Test
    fun `launching the token collector again cancels the previous timer`() {
        server.enqueue(tokenResponse("aToken"))
        val handler = tokenHandler(DEFAULT_TENANT_ID)
        val threadName = "microsoft-api-token-handling-relaunched"

        handler.launchTokenCollector("relaunched")
        handler.launchTokenCollector("relaunched")
        handler.stopTokenCollector()

        val deadline = System.currentTimeMillis() + 5000
        while (Thread.getAllStackTraces().keys.any { it.name == threadName } && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        assertTrue(Thread.getAllStackTraces().keys.none { it.name == threadName })
    }

    @Test
    fun `tenant id given to the constructor is normalized`() {
        server.enqueue(tokenResponse("aToken"))
        val handler = tokenHandler(" 72F988BF-86F1-41AF-91AB-2D7CD011DB47 ")

        handler.checkToken()

        assertEquals("/72f988bf-86f1-41af-91ab-2d7cd011db47/oauth2/v2.0/token", server.takeRequest().path)
        assertFailsWith<IllegalArgumentException> { TokenHandler("fakeId", "fakePassword", "contoso/../common") }
    }

    @Test
    fun `token without expiration is expired`() {
        val handler = tokenHandler(DEFAULT_TENANT_ID)
        handler.token = "aToken"
        assertTrue(handler.isTokenExpired())
    }

    @Test
    fun `concurrent token checks request a single token`() {
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""{"token_type":"Bearer","expires_in":3600,"ext_expires_in":3600,"access_token":"aToken"}""")
                .setBodyDelay(200, TimeUnit.MILLISECONDS),
        )
        val handler = tokenHandler(DEFAULT_TENANT_ID)

        val executor = Executors.newFixedThreadPool(10)
        try {
            (1..10).map { executor.submit { handler.checkToken() } }.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            executor.shutdown()
        }

        assertEquals("aToken", handler.token)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `token request failure reports the HTTP status and the Azure AD error`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"invalid_request","error_description":"AADSTS90002: Tenant not found."}"""),
        )

        val handler = tokenHandler("unknown.onmicrosoft.com")
        val e = assertFailsWith<IllegalStateException> { handler.checkToken() }

        val message = e.message.orEmpty()
        assertTrue(message.contains("unknown.onmicrosoft.com"), message)
        assertTrue(message.contains("HTTP 400"), message)
        assertTrue(message.contains("AADSTS90002"), message)
    }
}
