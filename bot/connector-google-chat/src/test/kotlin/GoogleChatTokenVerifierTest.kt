/*
 * Copyright (C) 2017/2026 SNCF Connect & Tech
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

package ai.tock.bot.connector.googlechat

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class GoogleChatTokenVerifierTest {
    private val verifier = GoogleChatTokenVerifier("https://bot.example.com")

    @Test
    fun `GIVEN a bearer token that is not a JWT WHEN it is verified THEN it cannot be parsed`() {
        assertEquals(VerificationFailure.CANNOT_BE_PARSED, verifier.verify("Bearer garbage"))
    }

    @Test
    fun `GIVEN a JWT whose parts are not JSON WHEN it is verified THEN it cannot be parsed`() {
        assertEquals(VerificationFailure.CANNOT_BE_PARSED, verifier.verify("Bearer YQ.Yg.Yw"))
    }

    @Test
    fun `GIVEN no bearer token WHEN it is verified THEN the authorisation is missing`() {
        assertEquals(VerificationFailure.NO_BEARER_AUTHORISATION, verifier.verify("Basic abc"))
    }
}
