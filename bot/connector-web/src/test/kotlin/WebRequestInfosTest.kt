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

import ai.tock.shared.http.HttpMethod
import ai.tock.shared.http.HttpRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WebRequestInfosTest {
    @Test
    fun `GIVEN cookies with the same name and a quoted value WHEN the infos are read THEN the cookies are the ones the security reads`() {
        val request =
            HttpRequest(
                HttpMethod.POST,
                "/web",
                headers = mapOf("Cookie" to listOf("tock_user_id=A; other=\"quoted\"; tock_user_id=B")),
            )

        val infos = WebRequestInfos.of(request)

        assertEquals("A", infos.firstCookie("tock_user_id"))
        assertEquals("quoted", infos.firstCookie("other"))
    }
}
