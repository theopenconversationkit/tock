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

package ai.tock.serverless

import ai.tock.serverless.RequestWork.Companion.runTracked
import ai.tock.serverless.queue.RequestQueueing
import ai.tock.shared.Executor
import ai.tock.shared.changes.ChangeChecks
import ai.tock.shared.http.HttpMethod
import ai.tock.shared.http.HttpRequest
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.injector
import ai.tock.shared.longProperty
import ai.tock.shared.property
import ai.tock.shared.propertyOrNull
import ai.tock.shared.provide
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import java.util.concurrent.TimeoutException

/**
 * Handles a request in a serverless process: dispatches it to the routes of the connectors, or runs a periodic
 * task, then waits for all the work it started before answering, as the process is frozen once it has answered.
 *
 * The periodic tasks are run by `POST <tock_serverless_tasks_path>/<name>` (`/_tasks` by default) with the
 * `X-Auth-Token` header set to `tock_serverless_tasks_token`: the route does not exist when the token is not set.
 */
object ServerlessRequestHandler {
    private val logger = KotlinLogging.logger {}
    internal val workTimeoutMs = longProperty("tock_serverless_request_work_timeout_ms", 120_000)
    private val tasksPath = property("tock_serverless_tasks_path", "/_tasks")
    private val tasksToken = propertyOrNull("tock_serverless_tasks_token")

    private val executor: TrackingExecutor
        get() = injector.provide<Executor>() as? TrackingExecutor ?: error("the Executor of a serverless process must be a TrackingExecutor")

    private val queuePath = property("tock_serverless_queue_path", "/_queue")

    /** The acknowledgment of the webhooks: null when they are processed by the request that receives them. */
    @Volatile
    var queueing: RequestQueueing? = null
        private set

    /**
     * Acknowledges at once the webhooks of [queueing], and processes them when the queue delivers them,
     * on `POST <tock_serverless_queue_path>/sqs` (SQS) or `/pubsub` (a Pub/Sub push subscription).
     */
    fun configure(queueing: RequestQueueing?) {
        queueing?.process = ::process
        this.queueing = queueing
    }

    fun handle(request: HttpRequest): HttpResponse {
        val queueing = queueing
        return when {
            queueing == null -> process(request)
            queueing.isQueued(request) -> queueing.acknowledge(request)
            request.method == HttpMethod.POST && request.path == "$queuePath/sqs" -> queueing.processSqsEvent(request)
            request.method == HttpMethod.POST && request.path == "$queuePath/pubsub" -> queueing.processPubSubPush(request)
            else -> process(request)
        }
    }

    /**
     * Checks the changes of the storages without change stream ([ChangeChecks]), dispatches [request] to the
     * routes of the connectors, or runs a periodic task, then waits for the work it started.
     */
    fun process(request: HttpRequest): HttpResponse =
        tracked("${request.method} ${request.path}") {
            if (request.path.startsWith("$tasksPath/") && request.method == HttpMethod.POST) {
                runTask(request)
            } else {
                ServerlessBotServer.dispatch(request)
            }
        }

    /**
     * Runs the periodic task [name], triggered by a scheduler that the platform authenticates (an EventBridge
     * Scheduler event of AWS Lambda): no token is checked. 404 if the task is unknown.
     */
    fun runScheduledTask(name: String): HttpResponse =
        tracked("task $name") {
            val task = executor.periodicTasks[name]
            if (task == null) {
                HttpResponse.status(404)
            } else {
                executor.executeBlocking(task)
                HttpResponse.status(202)
            }
        }

    /** The maximum wait for the changes loaded in the background, before the request is dispatched. */
    private const val CHANGES_TIMEOUT_MS = 10_000L

    /**
     * Checks the changes of the storages without change stream, i.e. the configuration published since the last request, and
     * waits for their loading: otherwise the request would be handled with the previous configuration, and a new connector
     * would answer 404. After the timeout, the loading goes on while the request is handled.
     */
    private fun loadChanges(work: RequestWork) {
        work.runTracked { ChangeChecks.runAll() }
        try {
            work.awaitIdle(minOf(CHANGES_TIMEOUT_MS, workTimeoutMs))
        } catch (_: TimeoutException) {
            logger.warn { "the changes are still being loaded: the request is handled with the previous configuration" }
        }
    }

    /** Checks the changes, runs [block], then waits for the work it started. */
    private fun tracked(
        description: String,
        block: suspend () -> HttpResponse,
    ): HttpResponse {
        val work = RequestWork()
        loadChanges(work)
        val response =
            work.runTracked {
                runBlocking(RequestWork.current.asContextElement(work)) {
                    block()
                }
            }
        val awaitWork = {
            try {
                work.awaitIdle(workTimeoutMs)
            } catch (e: TimeoutException) {
                logger.error(e) { "the work of $description did not end in $workTimeoutMs ms" }
            }
        }
        // a streamed response is fed by the work: it is awaited once the stream has ended
        if (response.stream != null) {
            return response.afterStream { awaitWork() }
        }
        awaitWork()
        return response
    }

    private fun runTask(request: HttpRequest): HttpResponse {
        if (tasksToken == null || tasksToken != request.header("X-Auth-Token")) {
            return HttpResponse.status(404)
        }
        val name = request.path.removePrefix("$tasksPath/")
        val task = executor.periodicTasks[name] ?: return HttpResponse.status(404)
        executor.executeBlocking(task)
        return HttpResponse.status(202)
    }
}
