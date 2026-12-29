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

package ai.tock.shared.changes

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChangeChecksTest {
    @AfterTest
    fun cleanup() {
        ChangeChecks.unregister("load")
    }

    @Test
    fun `GIVEN a load that fails WHEN the checks run THEN it is run again until it succeeds`() {
        var calls = 0

        assertFalse(ChangeChecks.runOrRetry("load") { check(++calls > 2) { "unavailable" } })
        repeat(5) { ChangeChecks.runAll() }

        assertEquals(3, calls)
    }

    @Test
    fun `GIVEN a load that succeeds WHEN the checks run THEN it is not run again`() {
        var calls = 0

        assertTrue(ChangeChecks.runOrRetry("load") { calls++ })
        ChangeChecks.runAll()

        assertEquals(1, calls)
    }
}
