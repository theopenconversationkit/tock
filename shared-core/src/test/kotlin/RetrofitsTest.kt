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

package ai.tock.shared

import io.mockk.every
import io.mockk.mockk
import mu.KLogger
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import retrofit2.Call
import retrofit2.http.GET
import retrofit2.http.Header
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RetrofitsTest {
    interface Api {
        @GET("/")
        fun get(
            @Header("Authorization") authorization: String,
            @Header("X-Other") other: String,
        ): Call<Void>
    }

    private val server = MockWebServer()

    @AfterEach
    fun shutdown() {
        server.shutdown()
    }

    @Test
    fun `credentials are not logged WHEN headers are logged`() {
        val logs = mutableListOf<String>()
        val logger: KLogger = mockk(relaxed = true)
        every { logger.info(any<String>()) } answers { logs.add(firstArg()) }
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=secret"))
        server.start()

        retrofitBuilderWithTimeoutAndLogger(1000, logger, Level.BODY)
            .baseUrl(server.url("/"))
            .build()
            .create<Api>()
            .get("Bearer secret", "visible")
            .execute()

        assertFalse(logs.any { it.contains("secret") }, "$logs")
        assertTrue(logs.contains("Authorization: ***"), "$logs")
        assertTrue(logs.contains("Set-Cookie: ***"), "$logs")
        assertTrue(logs.contains("X-Other: visible"), "$logs")
        // the request itself is not altered
        assertEquals("Bearer secret", server.takeRequest().getHeader("Authorization"))
    }
}
