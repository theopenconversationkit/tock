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

package ai.tock.bot.connector.teams

import ai.tock.bot.connector.ConnectorConfiguration
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TeamsConnectorProviderTest {
    private fun configuration(tenantId: String?): ConnectorConfiguration =
        ConnectorConfiguration(
            connectorId = "teams",
            path = "/teams",
            type = teamsConnectorType,
            parameters =
                mapOf("appId" to "anAppId", "password" to "aPassword") +
                    listOfNotNull(tenantId?.let { "tenantId" to it }),
        )

    @Test
    fun `configuration without tenant id is valid`() {
        assertEquals(emptyList(), TeamsConnectorProvider.check(configuration(null)))
        assertEquals(emptyList(), TeamsConnectorProvider.check(configuration(" ")))
    }

    @Test
    fun `configuration with a tenant GUID is valid`() {
        assertEquals(emptyList(), TeamsConnectorProvider.check(configuration("72f988bf-86f1-41af-91ab-2d7cd011db47")))
    }

    @Test
    fun `configuration with an invalid tenant id is rejected`() {
        val errors = TeamsConnectorProvider.check(configuration("contoso.com/"))
        assertEquals(1, errors.size)
        assertTrue(errors.first().contains("contoso.com/"), errors.first())
        assertEquals(1, TeamsConnectorProvider.check(configuration("common")).size)
    }
}
