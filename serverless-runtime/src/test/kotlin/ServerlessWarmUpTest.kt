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
import ai.tock.shared.http.HttpMethod
import ai.tock.shared.http.HttpRequest
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.http.HttpRoutes
import ai.tock.shared.injector
import ai.tock.shared.provide
import ai.tock.shared.tockInternalInjector
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.KodeinInjector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerlessWarmUpTest {
    @BeforeEach
    fun before() {
        tockInternalInjector = KodeinInjector()
        injector.inject(Kodein { import(ServerlessBotLauncher.serverlessModule) })
    }

    @AfterEach
    fun after() {
        tockInternalInjector = KodeinInjector()
        System.clearProperty("tock_serverless_warm_up")
    }

    @Test
    fun `GIVEN requests that fail WHEN the process warms up THEN the next ones are handled, with their background work and the statistics of the labels`() {
        val executor = injector.provide<Executor>() as TrackingExecutor
        val warmingUp = CopyOnWriteArrayList<Pair<String, Boolean>>()
        ServerlessBotServer.registerRoutes(
            "warm_up_test",
            HttpRoutes {
                post("/warm/fails") { error("failure") }
                post("/warm/works") {
                    executor.executeBlocking {
                        Thread.sleep(200)
                        warmingUp += "background" to WarmUp.running
                    }
                    HttpResponse.text("ok")
                }
            },
        )
        executor.periodicTasks[ServerlessWarmUp.LABEL_STATISTICS_TASK] = { warmingUp += "statistics" to WarmUp.running }
        val written = mutableListOf<Int>()

        ServerlessWarmUp.run(listOf("/warm/unknown", "/warm/fails", "/warm/works").map { HttpRequest(HttpMethod.POST, it) }) {
            written += it.status
            if (written.size == 1) error("the response cannot be written")
        }

        assertEquals(listOf(404, 200), written)
        assertEquals(listOf("background" to true, "statistics" to true), warmingUp)
        assertFalse(WarmUp.running)
    }

    @Test
    fun `GIVEN the initialization types of Lambda WHEN the function starts THEN it warms up only before the first request, unless configured`() {
        assertTrue(ServerlessWarmUp.isEnabled("snap-start"))
        assertTrue(ServerlessWarmUp.isEnabled("provisioned-concurrency"))
        assertFalse(ServerlessWarmUp.isEnabled("on-demand"))
        assertFalse(ServerlessWarmUp.isEnabled(null))
        System.setProperty("tock_serverless_warm_up", "false")
        assertFalse(ServerlessWarmUp.isEnabled("snap-start"))
        System.setProperty("tock_serverless_warm_up", "true")
        assertTrue(ServerlessWarmUp.isEnabled("on-demand"))
    }
}
