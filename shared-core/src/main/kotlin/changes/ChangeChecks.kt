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

import ai.tock.shared.longProperty
import mu.KotlinLogging
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * The checks of the changes that a storage cannot push to the process (no change stream).
 *
 * A storage registers its check; a process frozen between its requests (the serverless runtime) runs them at
 * the start of each request, as a timer would never fire. A check must be cheap when nothing changed: it is
 * up to it to limit how often it reads its storage.
 *
 * The process runs [prepareAll] before it loads its data, so that a check knows the state that was loaded.
 */
object ChangeChecks {
    private val logger = KotlinLogging.logger {}

    private val MAX_RETRY_INTERVAL: Duration = Duration.ofMinutes(5)

    private class Check(
        val prepare: () -> Unit,
        val check: () -> Unit,
    )

    private val checks = ConcurrentHashMap<String, Check>()

    /** True if this process runs the checks: a long-running server (Vert.x) does not. */
    @Volatile
    internal var active = false

    /**
     * Registers [check] under [name], and what to do before the data is loaded ([prepare]): a second
     * registration of the same name replaces the first one.
     */
    fun register(
        name: String,
        prepare: () -> Unit = {},
        check: () -> Unit,
    ) {
        checks[name] = Check(prepare, check)
    }

    fun unregister(name: String) {
        checks.remove(name)
    }

    /**
     * Runs [load], and if it fails, runs it again at the next checks until it succeeds: the change that it applies,
     * or the data that it loads at startup, would never be loaded otherwise. A process that does not run the checks
     * loads it again at its next change only.
     *
     * The first retry waits for [retryInterval], and the next ones twice as long each time, up to [MAX_RETRY_INTERVAL]:
     * the requests must not all load the data again while its storage is unavailable or throttled. A single check
     * retries at a time: the others go on without waiting for it.
     *
     * @param retryInterval `tock_change_retry_interval_ms` by default (5 seconds)
     * @return true if [load] has succeeded at once
     */
    fun runOrRetry(
        name: String,
        retryInterval: Duration = Duration.ofMillis(longProperty("tock_change_retry_interval_ms", 5_000)),
        load: () -> Unit,
    ): Boolean =
        try {
            load()
            unregister(name)
            true
        } catch (e: Exception) {
            logger.error(e) {
                if (active) {
                    "$name failed: retried by the checks, in $retryInterval at the earliest"
                } else {
                    "$name failed: not retried before the next change or restart"
                }
            }
            checks[name] = Retry(name, retryInterval, load).check
            false
        }

    private class Retry(
        private val name: String,
        private var interval: Duration,
        private val load: () -> Unit,
    ) {
        private val lock = ReentrantLock()
        private var lastFailure = System.nanoTime()
        private var loaded = false

        val check: Check = Check({}, ::retry)

        private fun retry() {
            if (!lock.tryLock()) return
            try {
                if (loaded || System.nanoTime() - lastFailure < interval.toNanos()) return
                try {
                    load()
                } catch (e: Exception) {
                    lastFailure = System.nanoTime()
                    interval = minOf(interval.multipliedBy(2), maxOf(interval, MAX_RETRY_INTERVAL))
                    throw e
                }
                loaded = true
                logger.info { "$name succeeded" }
                // unless a later change has failed since
                checks.remove(name, check)
            } finally {
                lock.unlock()
            }
        }
    }

    /** Prepares the registered checks, before the data is loaded. */
    fun prepareAll() {
        active = true
        run("preparation") { it.prepare() }
    }

    /** Runs the registered checks: a failed check is logged, and does not prevent the next ones. */
    fun runAll() {
        active = true
        run("check") { it.check() }
    }

    private fun run(
        step: String,
        block: (Check) -> Unit,
    ) {
        checks.forEach { (name, check) ->
            try {
                block(check)
            } catch (e: Exception) {
                logger.error(e) { "the $step of the $name changes failed" }
            }
        }
    }
}
