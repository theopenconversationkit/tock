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
package ai.tock.shared

/**
 * The warm-up of a process: requests handled before the first real one, to load the classes and to open the caches
 * (a serverless function, before the snapshot of SnapStart).
 *
 * While it is [running], the storages that support it do not write the data of the users (conversations, statistics, logs).
 */
@InternalTockApi
object WarmUp {
    /** True while the process warms up: it handles no other request. */
    @Volatile
    var running = false
        private set

    /** Runs [block] as the warm-up of the process, and all the work it starts must be done when it returns. */
    fun <T> run(block: () -> T): T {
        check(!running) { "already warming up" }
        running = true
        try {
            return block()
        } finally {
            running = false
        }
    }
}
