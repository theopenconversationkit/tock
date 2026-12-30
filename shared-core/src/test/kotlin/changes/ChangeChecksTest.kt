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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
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

        assertFalse(ChangeChecks.runOrRetry("load", Duration.ZERO) { check(++calls > 2) { "unavailable" } })
        repeat(5) { ChangeChecks.runAll() }

        assertEquals(3, calls)
    }

    @Test
    fun `GIVEN a load that keeps failing WHEN the checks run THEN it is run again after the interval only, longer each time`() {
        var calls = 0
        ChangeChecks.runOrRetry("load", Duration.ofMillis(200)) {
            calls++
            error("unavailable")
        }

        repeat(10) { ChangeChecks.runAll() }
        assertEquals(1, calls)

        Thread.sleep(250)
        repeat(10) { ChangeChecks.runAll() }
        assertEquals(2, calls)

        // 400 ms from now on
        Thread.sleep(250)
        ChangeChecks.runAll()
        assertEquals(2, calls)
        Thread.sleep(250)
        ChangeChecks.runAll()
        assertEquals(3, calls)
    }

    @Test
    fun `GIVEN a check that loads again WHEN another check runs THEN it does not wait for the first one`() {
        val loading = CountDownLatch(1)
        val end = CountDownLatch(1)
        var calls = 0
        ChangeChecks.runOrRetry("load", Duration.ZERO) {
            if (++calls == 1) error("unavailable")
            loading.countDown()
            end.await()
        }
        val first = thread { ChangeChecks.runAll() }
        loading.await()

        val second = thread { ChangeChecks.runAll() }
        second.join(5_000)
        val waited = second.isAlive
        end.countDown()
        first.join()
        second.join()

        assertFalse(waited, "a check must not wait for the load of another one")
        assertEquals(2, calls)
    }

    @Test
    fun `GIVEN a process that does not run the checks WHEN a load fails THEN no retry is announced`() {
        val logger = LoggerFactory.getLogger(ChangeChecks::class.java) as Logger
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(logs)
        try {
            ChangeChecks.active = false
            ChangeChecks.runOrRetry("load") { error("unavailable") }
            ChangeChecks.prepareAll()
            ChangeChecks.runOrRetry("load") { error("unavailable") }
        } finally {
            logger.detachAppender(logs)
        }

        assertEquals(listOf(false, true), logs.list.map { "retried by the checks" in it.formattedMessage })
    }

    @Test
    fun `GIVEN a load that succeeds WHEN the checks run THEN it is not run again`() {
        var calls = 0

        assertTrue(ChangeChecks.runOrRetry("load") { calls++ })
        ChangeChecks.runAll()

        assertEquals(1, calls)
    }
}
