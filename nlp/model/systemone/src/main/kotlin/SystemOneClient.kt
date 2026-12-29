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
package ai.tock.nlp.systemone

import ai.tock.shared.Level
import ai.tock.shared.retrofitBuilderWithTimeoutAndLogger
import ai.tock.shared.retrofitDefaultLogLevel
import ai.tock.shared.retrofitLogLevel
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import mu.KotlinLogging
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.Call
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.create
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Url
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * REST client for a System One API-compatible decision-model endpoint.
 * Supports Cloudflare's wrapped response and direct System One API responses.
 */
internal class SystemOneClient(
    private val conf: SystemOneConfiguration,
) {
    /**
     * A single "choice" question of the Clef `questions` schema: given [criteria]
     * (option id -> human readable description), Clef returns a probability per option.
     */
    @Serializable
    data class ChoiceQuestion(
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        val type: String = "choice",
        val instructions: String? = null,
        val criteria: Map<String, String?>,
    )

    @Serializable
    data class RunRequest(
        val model: String,
        val state: String,
        val questions: Map<String, ChoiceQuestion>,
    )

    @Serializable
    data class ChoiceAnswer(
        val type: String = "choice",
        val choice: String? = null,
        val probabilities: Map<String, Double> = emptyMap(),
        val confidence: Double = 0.0,
    )

    @Serializable
    data class CloudflareApiError(
        val code: Int? = null,
        val message: String? = null,
    )

    @Serializable
    private data class ErrorResponse(
        val errors: List<CloudflareApiError> = emptyList(),
    )

    @Serializable(with = RunResultSerializer::class)
    sealed class RunResult {
        abstract val model: String?
        abstract val answers: Map<String, ChoiceAnswer>

        @Serializable
        data class Cloudflare(
            val result: ModelResult? = null,
            val success: Boolean = false,
            val errors: List<CloudflareApiError> = emptyList(),
        ) : RunResult() {
            override val model: String? get() = result?.model
            override val answers: Map<String, ChoiceAnswer> get() = result?.answers.orEmpty()
        }

        @Serializable
        data class SystemOneApi(
            override val model: String? = null,
            override val answers: Map<String, ChoiceAnswer> = emptyMap(),
            val usage: JsonElement? = null,
            @SerialName("latency_ms")
            val latencyMs: Double? = null,
        ) : RunResult()
    }

    @Serializable
    data class ModelResult(
        val model: String? = null,
        val answers: Map<String, ChoiceAnswer> = emptyMap(),
    )

    internal object RunResultSerializer : JsonContentPolymorphicSerializer<RunResult>(RunResult::class) {
        override fun selectDeserializer(element: JsonElement): DeserializationStrategy<RunResult> =
            when {
                "result" in element.jsonObject -> RunResult.Cloudflare.serializer()

                "answers" in element.jsonObject -> RunResult.SystemOneApi.serializer()

                // Cloudflare error without result
                "success" in element.jsonObject || "errors" in element.jsonObject -> RunResult.Cloudflare.serializer()

                else -> throw SerializationException("Unsupported System One API response format")
            }
    }

    private interface SystemOneApi {
        @Headers("Content-Type: application/json")
        @POST
        fun run(
            @Url endpointUrl: HttpUrl,
            @Header("Authorization") authorization: String,
            @Body request: RunRequest,
        ): Call<RunResult>
    }

    private val endpointUrl: HttpUrl by lazy {
        conf.endpointUrl.toHttpUrlOrNull()
            ?: error("System One endpointUrl must be a valid absolute HTTP(S) URL")
    }

    private val api: SystemOneApi by lazy {
        val baseUrl =
            endpointUrl
                .newBuilder()
                .encodedPath("/")
                .query(null)
                .fragment(null)
                .build()
        // never log the headers (API token) nor the bodies (user messages) of this client
        val logLevel = minOf(retrofitLogLevel(retrofitDefaultLogLevel), Level.BASIC)
        retrofitBuilderWithTimeoutAndLogger(conf.timeoutInMs, logger, logLevel)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .baseUrl(baseUrl)
            .build()
            .create()
    }

    fun run(request: RunRequest): RunResult =
        api
            .run(
                endpointUrl,
                "Bearer ${conf.apiToken}",
                request,
            ).apply {
                // the other timeouts of the client are applied to each phase (connect, write, read)
                timeout().timeout(conf.timeoutInMs, TimeUnit.MILLISECONDS)
            }.execute()
            .run {
                if (!isSuccessful) {
                    error("System One API error (HTTP ${code()}): ${errorDetail(errorBody()?.string())}")
                }
                when (val response = body() ?: error("Empty System One API response")) {
                    is RunResult.Cloudflare -> {
                        if (response.success && response.result != null) {
                            response
                        } else {
                            error(
                                response.errors
                                    .takeIf { it.isNotEmpty() }
                                    ?.format()
                                    ?: "Cloudflare response was unsuccessful or missing its result",
                            )
                        }
                    }

                    is RunResult.SystemOneApi -> {
                        response
                    }
                }
            }

    /**
     * The errors listed in the [body], if they are in the Cloudflare format.
     * This detail is logged: never add the raw body, as the provider may echo the request (user message).
     */
    private fun errorDetail(body: String?): String =
        try {
            body
                ?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString<ErrorResponse>(it) }
                ?.errors
                ?.takeIf { it.isNotEmpty() }
                ?.format()
        } catch (e: SerializationException) {
            // do not log the exception, its message contains a part of the body
            null
        } ?: "no readable error detail"

    private fun List<CloudflareApiError>.format(): String = joinToString { "${it.message?.take(MAX_ERROR_MESSAGE_LENGTH) ?: "unknown error"} (code ${it.code})" }

    /**
     * Lightweight call used to check that the configured endpoint/token/model is reachable.
     * A Clef "choice" question requires between 2 and 255 criteria, so at least two dummy
     * options are sent here even though only the call's success/failure is relevant.
     */
    fun healthcheck(): Boolean {
        if (conf.endpointUrl.isBlank()) {
            logger.debug { "System One endpoint is not configured" }
            return false
        }
        return try {
            run(
                RunRequest(
                    model = conf.model,
                    state = "healthcheck",
                    questions =
                        mapOf(
                            "healthcheck" to
                                ChoiceQuestion(
                                    instructions = "healthcheck",
                                    criteria = mapOf("ok" to "ok", "not_ok" to "not ok"),
                                ),
                        ),
                ),
            )
            true
        } catch (e: Exception) {
            logger.warn(e) { "System One healthcheck failed" }
            false
        }
    }

    private class HealthcheckResult(
        val ok: Boolean,
        val nanoTime: Long,
    )

    private var lastHealthcheck: HealthcheckResult? = null

    /**
     * Same as [healthcheck], but the result is kept for [HEALTHCHECK_CACHE_DURATION]:
     * the check is a real inference, and the supervision may ask for it every few seconds.
     */
    @Synchronized
    fun cachedHealthcheck(nanoTime: () -> Long = System::nanoTime): Boolean =
        lastHealthcheck
            ?.takeIf { nanoTime() - it.nanoTime < HEALTHCHECK_CACHE_DURATION.toNanos() }
            ?.ok
            ?: healthcheck().also { lastHealthcheck = HealthcheckResult(it, nanoTime()) }

    companion object {
        internal val HEALTHCHECK_CACHE_DURATION: Duration = Duration.ofMinutes(1)
        private const val MAX_ERROR_MESSAGE_LENGTH = 200
        private val logger = KotlinLogging.logger {}
        private val json = Json { ignoreUnknownKeys = true }
    }
}
