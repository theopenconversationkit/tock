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

package ai.tock.bot.connector.teams.auth

import ai.tock.bot.connector.teams.auth.AuthenticateBotConnectorService.Companion.ISSUER_BOT_FWK_EMULATOR
import com.nimbusds.jwt.JWTClaimsSet
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmulatorTokenTest {
    private val tenantId = "72f988bf-86f1-41af-91ab-2d7cd011db47"
    private val service = AuthenticateBotConnectorService("appId", tenantId)

    private fun claims(vararg claims: Pair<String, Any>): JWTClaimsSet = JWTClaimsSet.Builder().apply { claims.forEach { claim(it.first, it.second) } }.build()

    @Test
    fun `v1 tokens carry the app id in the appid claim`() {
        assertEquals("appId", service.emulatorTokenAppId(claims("ver" to "1.0", "appid" to "appId")))
        assertNull(service.emulatorTokenAppId(claims("ver" to "1.0", "azp" to "appId")))
    }

    @Test
    fun `v2 tokens carry the app id in the azp claim`() {
        assertEquals("appId", service.emulatorTokenAppId(claims("ver" to "2.0", "azp" to "appId")))
        assertNull(service.emulatorTokenAppId(claims("ver" to "2.0", "appid" to "appId")))
    }

    @Test
    fun `tokens without version are v1 tokens`() {
        assertEquals("appId", service.emulatorTokenAppId(claims("appid" to "appId")))
        assertNull(service.emulatorTokenAppId(claims("azp" to "appId")))
        assertEquals("other", service.emulatorTokenAppId(claims("azp" to "appId", "appid" to "other")))
    }

    @Test
    fun `tokens of an unknown version have no app id`() {
        assertNull(service.emulatorTokenAppId(claims("ver" to "3.0", "azp" to "appId", "appid" to "appId")))
    }

    @Test
    fun `issuers of the bot tenant are accepted for a Single Tenant bot`() {
        assertTrue(service.emulatorIssuers.containsAll(ISSUER_BOT_FWK_EMULATOR))
        assertTrue(service.emulatorIssuers.contains("https://sts.windows.net/$tenantId/"))
        assertTrue(service.emulatorIssuers.contains("https://login.microsoftonline.com/$tenantId/v2.0"))
    }

    @Test
    fun `tenant id is normalized`() {
        val issuers = AuthenticateBotConnectorService("appId", " 72F988BF-86F1-41AF-91AB-2D7CD011DB47 ").emulatorIssuers
        assertTrue(issuers.contains("https://sts.windows.net/$tenantId/"))
        assertEquals(ISSUER_BOT_FWK_EMULATOR, AuthenticateBotConnectorService("appId", "").emulatorIssuers)
    }

    @Test
    fun `only the Bot Framework issuers are accepted for a Multi Tenant bot`() {
        assertEquals(ISSUER_BOT_FWK_EMULATOR, AuthenticateBotConnectorService("appId").emulatorIssuers)
    }
}
