/*
 * Copyright (C) 2017/2025 SNCF Connect & Tech
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.tock.storage.dynamodb.replication

import com.mongodb.ErrorCategory
import com.mongodb.MongoCommandException
import com.mongodb.MongoWriteException
import com.mongodb.client.model.Filters
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import com.mongodb.kotlin.client.MongoCollection
import org.bson.conversions.Bson
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/**
 * A lease of the admin instances, stored in the document [id] of [collection]: its holder is the only one to replicate
 * until it releases the lease, or until the lease expires if its process dies.
 *
 * It is not thread safe: each reader has its own one.
 */
internal class ReplicationLease(
    private val collection: MongoCollection<*>,
    private val id: String,
    private val duration: Duration = Duration.ofMinutes(2),
) {
    private val owner = UUID.randomUUID().toString()
    private var expiration = Instant.EPOCH

    /** Takes the lease, or extends it if it is already held by this instance: false if another instance holds it. */
    fun acquire(): Boolean {
        val now = Instant.now()
        return hold(now) { update ->
            try {
                collection
                    .updateOne(
                        Filters.and(
                            Filters.eq("_id", id),
                            Filters.or(Filters.eq(OWNER, owner), Filters.lte(EXPIRATION, Date.from(now))),
                        ),
                        update,
                        UpdateOptions().upsert(true),
                    ).let { it.matchedCount > 0 || it.upsertedId != null }
            } catch (e: MongoWriteException) {
                // the document exists, and is held by another instance: the upsert cannot insert it again
                if (e.error.category != ErrorCategory.DUPLICATE_KEY) throw e
                false
            } catch (e: MongoCommandException) {
                if (ErrorCategory.fromErrorCode(e.errorCode) != ErrorCategory.DUPLICATE_KEY) throw e
                false
            }
        }
    }

    /**
     * Extends the lease held by this instance once half of it has elapsed: false if another instance has taken it since,
     * even if it has already released it. It is never taken again: what this instance was replicating is outdated.
     */
    fun renew(): Boolean {
        val now = Instant.now()
        if (now < expiration - duration.dividedBy(2)) return true
        return hold(now) { update ->
            collection.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq(OWNER, owner)), update).matchedCount > 0
        }
    }

    private fun hold(
        now: Instant,
        write: (Bson) -> Boolean,
    ): Boolean {
        val next = now + duration
        val held = write(Updates.combine(Updates.set(OWNER, owner), Updates.set(EXPIRATION, Date.from(next))))
        expiration = if (held) next else Instant.EPOCH
        return held
    }

    fun release() {
        expiration = Instant.EPOCH
        collection.deleteOne(Filters.and(Filters.eq("_id", id), Filters.eq(OWNER, owner)))
    }

    private companion object {
        const val OWNER = "owner"
        const val EXPIRATION = "expiration"
    }
}
