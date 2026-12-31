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

package ai.tock.serverless.queue

import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers the requests being processed or processed, so that a request delivered twice is processed once.
 *
 * A request being processed only holds a lease: if its process dies (timeout, out of memory...), the lease expires
 * and the next delivery processes the request.
 */
interface DeduplicationStore {
    enum class Status {
        /** The caller holds the lease: it processes the request. */
        ACQUIRED,

        /** Another delivery is being processed, or its process died and its lease has not expired yet. */
        IN_PROGRESS,

        /** The request is processed. */
        PROCESSED,
    }

    /**
     * Takes the lease of [key] for [lease], unless it is held by another delivery or [key] is already processed.
     * The [owner] identifies this delivery: it releases its own lease only, and may take it again.
     */
    fun acquire(
        key: String,
        owner: String,
        lease: Duration,
    ): Status

    /** Marks [key] as processed for [ttl], even if the lease has expired since: the request must not be processed again. */
    fun markProcessed(
        key: String,
        ttl: Duration,
    )

    /**
     * Releases the lease of [key] held by [owner]: its processing failed, the queue may deliver it again.
     * Nothing is released if the lease has expired and another delivery has taken it, or has processed the request.
     */
    fun release(
        key: String,
        owner: String,
    )
}

/**
 * A [DeduplicationStore] of one process: it does not see the requests processed by the other instances.
 */
class InMemoryDeduplicationStore : DeduplicationStore {
    /** The [owner] of a lease, null once the request is processed. */
    private class Mark(
        val owner: String?,
        val expiration: Instant,
    )

    private val marks = ConcurrentHashMap<String, Mark>()

    override fun acquire(
        key: String,
        owner: String,
        lease: Duration,
    ): DeduplicationStore.Status {
        val now = Instant.now()
        marks.entries.removeIf { it.value.expiration <= now }
        val existing = marks.putIfAbsent(key, Mark(owner, now + lease))
        return when {
            existing == null -> DeduplicationStore.Status.ACQUIRED
            existing.owner == null -> DeduplicationStore.Status.PROCESSED
            existing.owner == owner -> DeduplicationStore.Status.ACQUIRED
            else -> DeduplicationStore.Status.IN_PROGRESS
        }
    }

    override fun markProcessed(
        key: String,
        ttl: Duration,
    ) {
        marks[key] = Mark(null, Instant.now() + ttl)
    }

    override fun release(
        key: String,
        owner: String,
    ) {
        marks.computeIfPresent(key) { _, mark -> mark.takeUnless { it.owner == owner } }
    }
}
