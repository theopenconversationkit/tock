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

package ai.tock.bot.connector.teams.token

import ai.tock.shared.Level
import ai.tock.shared.addJacksonConverter
import ai.tock.shared.create
import ai.tock.shared.error
import ai.tock.shared.jackson.mapper
import ai.tock.shared.longProperty
import ai.tock.shared.retrofitBuilderWithTimeoutAndLogger
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy.INSTANCE
import mu.KotlinLogging
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Timer
import kotlin.concurrent.fixedRateTimer

/**
 * Handle the generation and the refresh of the token header
 * This token is mandatory in request from bot to teams via microsoft-api
 */
class TokenHandler(
    private val appId: String,
    private val password: String,
    tenantId: String,
) {
    /**
     * The tenant, normalized and checked by [normalizeTenantId].
     */
    private val tenantId: String = normalizeTenantId(tenantId)

    /**
     * Creates a token handler for a Multi Tenant bot.
     */
    constructor(appId: String, password: String) : this(appId, password, DEFAULT_TENANT_ID)

    companion object {
        /**
         * The tenant used by multi-tenant bots (the default for Azure Bot registrations).
         */
        const val DEFAULT_TENANT_ID = "botframework.com"

        /**
         * A GUID, or a domain name (lower case) with at least one dot: labels that neither start nor end with a dash.
         * A single word is not a tenant (and "common", "organizations" or "consumers" are multi-tenant endpoints).
         */
        private val tenantIdPattern =
            Regex(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" +
                    "|[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+",
            )

        /**
         * A token is renewed before sending a message when it expires within this delay.
         */
        private val EXPIRATION_MARGIN: Duration = Duration.ofSeconds(10)

        /**
         * The refresh timer renews the token when it expires within this delay, so that messages seldom wait for a token.
         */
        private val REFRESH_MARGIN: Duration = Duration.ofMinutes(10)

        /**
         * Default period of the refresh timer: shorter than [REFRESH_MARGIN].
         */
        private const val DEFAULT_REFRESH_INTERVAL_MS: Long = 5 * 60 * 1000L

        /**
         * Returns the trimmed and lowercased [tenantId] (Microsoft Entra ID writes tenant GUIDs in lower case in token issuers),
         * or [DEFAULT_TENANT_ID] if it is null or blank.
         *
         * @throws IllegalArgumentException if the tenant id is neither a GUID nor a domain name
         */
        fun normalizeTenantId(tenantId: String?): String {
            val normalized = tenantId?.trim()?.lowercase()
            if (normalized.isNullOrEmpty()) return DEFAULT_TENANT_ID
            require(tenantIdPattern.matches(normalized)) {
                "Invalid Teams tenant id '$normalized': expected the Azure AD tenant GUID or domain name"
            }
            return normalized
        }
    }

    private val logger = KotlinLogging.logger {}

    @Volatile
    var token: String? = null

    @Volatile
    private var tokenExpiration: Instant? = null

    private val logLevel =
        if (logger.isDebugEnabled) {
            Level.BODY
        } else {
            Level.BASIC
        }

    val teamsMapper: ObjectMapper = mapper.copy().setPropertyNamingStrategy(INSTANCE)

    @Volatile
    private lateinit var tokenTimerTask: Timer

    var loginApi: LoginMicrosoftOnline =
        retrofitBuilderWithTimeoutAndLogger(
            longProperty("tock_microsoft_request_timeout", 30000),
            logger,
            logLevel,
        ).baseUrl("https://login.microsoftonline.com")
            .addJacksonConverter(teamsMapper)
            .build()
            .create()

    /**
     * After a failed token request, the following requests fail with the same error during this delay,
     * instead of each sending a new token request (and waiting for its timeout).
     */
    internal var failureRetryDelay: Duration = Duration.ofSeconds(10)

    @Volatile
    private var lastFailure: Pair<Instant, Exception>? = null

    /**
     * Requests a new token if there is none or if it is expired.
     */
    fun checkToken() = checkToken(EXPIRATION_MARGIN)

    /**
     * Requests a new token if there is none or if it expires within [margin].
     *
     * Synchronized, so that concurrent messages and the refresh timer request a single token.
     */
    private fun checkToken(margin: Duration) {
        // a valid token is used without taking the lock, so that a message never waits for a refresh of the timer
        // (the expiration is set before the token, and both are volatile)
        if (token != null && !expiresWithin(margin)) return
        fetchTokenIfNeeded(margin)
    }

    @Synchronized
    private fun fetchTokenIfNeeded(margin: Duration) {
        // checked again: another thread may have fetched the token while this one was waiting for the lock
        if (token != null && !expiresWithin(margin)) return
        // the early renewal of the timer neither reuses nor records failures: the current token is still valid,
        // and its failure must not make a message fail without trying its own token request
        val earlyRenewal = margin > EXPIRATION_MARGIN
        if (earlyRenewal) {
            fetchToken()
            return
        }
        lastFailure
            ?.takeIf { (failureDate, _) -> Instant.now().isBefore(failureDate.plus(failureRetryDelay)) }
            ?.let { (_, failure) ->
                throw IllegalStateException(
                    "${failure.message} (not retried yet: the token request failed less than ${failureRetryDelay.seconds} s ago)",
                    failure,
                )
            }
        try {
            fetchToken()
            lastFailure = null
        } catch (e: Exception) {
            lastFailure = Instant.now() to e
            throw e
        }
    }

    /**
     * Returns true if the token expires in less than 10 seconds, or if its expiration is unknown.
     */
    fun isTokenExpired(): Boolean = expiresWithin(EXPIRATION_MARGIN)

    private fun expiresWithin(margin: Duration): Boolean {
        val expiration = tokenExpiration ?: return true
        return Instant.now().isAfter(expiration.minus(margin))
    }

    private fun fetchToken() {
        val response =
            loginApi
                .login(
                    tenantId = tenantId,
                    clientId = appId,
                    clientSecret = password,
                ).execute()
        if (!response.isSuccessful) {
            error(
                "Unable to get a Microsoft access token for tenant '$tenantId' " +
                    "(HTTP ${response.code()}): ${response.errorBody()?.string()}",
            )
        }
        val body = response.body() ?: error("empty access token")
        // the expiration is set first: a token is never seen without its expiration
        tokenExpiration = Instant.now().plus(body.expiresIn, ChronoUnit.SECONDS)
        token = body.accessToken
    }

    fun launchTokenCollector(
        connectorId: String,
        msInterval: Long = DEFAULT_REFRESH_INTERVAL_MS,
    ) {
        refreshTokenAndLogError(EXPIRATION_MARGIN)
        // the timer is started even if the first token request failed, so that the token is requested again later
        // a connector registered again must not leave its previous timer running
        if (::tokenTimerTask.isInitialized) {
            tokenTimerTask.cancel()
        }
        tokenTimerTask =
            fixedRateTimer(
                name = "microsoft-api-token-handling-$connectorId",
                initialDelay = msInterval,
                period = msInterval,
            ) {
                // an exception thrown here would stop the timer for good
                refreshTokenAndLogError(REFRESH_MARGIN)
            }
    }

    private fun refreshTokenAndLogError(margin: Duration) {
        try {
            checkToken(margin)
        } catch (e: Exception) {
            logger.error(e)
        }
    }

    fun stopTokenCollector() {
        if (::tokenTimerTask.isInitialized) {
            tokenTimerTask.cancel()
            tokenTimerTask.purge()
        } else {
            logger.error("Trying to stop an uninitialized tokentimertask !")
        }
    }
}
