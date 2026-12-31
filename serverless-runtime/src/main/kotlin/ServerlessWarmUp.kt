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
package ai.tock.serverless

import ai.tock.shared.Executor
import ai.tock.shared.WarmUp
import ai.tock.shared.booleanProperty
import ai.tock.shared.http.HttpRequest
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.injector
import ai.tock.shared.provide
import mu.KotlinLogging

/**
 * Handles requests before the first real one, so that it does not wait for the loading of the classes: before the
 * snapshot of SnapStart, a restored function has already handled them.
 *
 * The storage does not write the conversations nor the statistics of these requests (see [WarmUp]). A failure is logged:
 * the process starts without being warmed up.
 */
internal object ServerlessWarmUp {
    private val logger = KotlinLogging.logger {}

    /** The initializations that end before the first request, with their time not seen by the users. */
    private val initializationTypes = setOf("snap-start", "provisioned-concurrency")

    /**
     * `tock_serverless_warm_up`: by default, only if the function is initialized before its first request. An on-demand
     * function would only do the same work earlier.
     */
    fun isEnabled(initializationType: String? = System.getenv("AWS_LAMBDA_INITIALIZATION_TYPE")): Boolean = booleanProperty("tock_serverless_warm_up", initializationType in initializationTypes)

    fun run(
        requests: List<HttpRequest>,
        write: (HttpResponse) -> Unit = {},
    ) {
        if (requests.isEmpty()) return
        val start = System.nanoTime()
        try {
            WarmUp.run {
                requests.forEach { request ->
                    try {
                        // not acknowledged by the queue of the webhooks: it is processed here
                        val response = ServerlessRequestHandler.process(request)
                        write(response)
                        if (response.status >= 400) logger.warn { "the warm-up request ${request.method} ${request.path} answered ${response.status}" }
                    } catch (e: Exception) {
                        logger.error(e) { "the warm-up request ${request.method} ${request.path} failed" }
                    }
                }
                // the statistics of the labels kept in memory: each restored function would write them
                (injector.provide<Executor>() as? TrackingExecutor)?.periodicTasks?.get(LABEL_STATISTICS_TASK)?.invoke()
            }
            logger.info { "warmed up with ${requests.size} requests in ${(System.nanoTime() - start) / 1_000_000} ms" }
        } catch (e: Exception) {
            logger.error(e) { "the warm-up failed: the first requests will be slower" }
        }
    }

    internal const val LABEL_STATISTICS_TASK = "translator_statscache"
}
