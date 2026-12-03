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
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Timer
import kotlin.concurrent.fixedRateTimer

/**
 * Handle the generation and the refresh of the token header
 * This token is mandatory in request from bot to teams via microsoft-api
 */
class TokenHandler
    @JvmOverloads
    constructor(
        private val appId: String,
        private val password: String,
        private val tenantId: String = DEFAULT_TENANT_ID,
    ) {
        companion object {
            /**
             * The tenant used by multi-tenant bots (the default for Azure Bot registrations).
             */
            const val DEFAULT_TENANT_ID = "botframework.com"

            private val tenantIdPattern = Regex("[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?")

            /**
             * Multi-tenant endpoints of Microsoft Entra ID: they are not tenants, and cannot issue client credentials tokens.
             */
            private val reservedTenantIds = setOf("common", "organizations", "consumers")

            /**
             * Returns the trimmed and lowercased [tenantId] (Microsoft Entra ID writes tenant GUIDs in lower case in token issuers),
             * or [DEFAULT_TENANT_ID] if it is null or blank.
             *
             * @throws IllegalArgumentException if the tenant id is neither a GUID nor a domain name, or is a multi-tenant endpoint
             */
            fun normalizeTenantId(tenantId: String?): String {
                val normalized = tenantId?.trim()?.lowercase()
                if (normalized.isNullOrEmpty()) return DEFAULT_TENANT_ID
                require(tenantIdPattern.matches(normalized)) {
                    "Invalid Teams tenant id '$normalized': expected the Azure AD tenant GUID or domain name"
                }
                require(normalized !in reservedTenantIds) {
                    "Invalid Teams tenant id '$normalized': expected the bot's own tenant, not a multi-tenant endpoint"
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
         * Requests a new token if there is none or if it is expired.
         *
         * Synchronized, so that concurrent messages and the refresh timer request a single token.
         */
        @Synchronized
        fun checkToken() {
            if (this.token == null || isTokenExpired()) {
                fetchToken()
            }
        }

        /**
         * Returns true if the token expires in less than 10 seconds, or if its expiration is unknown.
         */
        fun isTokenExpired(): Boolean {
            logger.debug { "IS TOKEN EXPIRED" }
            val expiration = tokenExpiration ?: return true
            return Instant.now().isAfter(expiration.minus(10, ChronoUnit.SECONDS))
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
            msInterval: Long = 60 * 60 * 1000L,
        ) {
            checkTokenAndLogError()
            // the timer is started even if the first token request failed, so that the token is requested again later
            tokenTimerTask =
                fixedRateTimer(
                    name = "microsoft-api-token-handling-$connectorId",
                    initialDelay = msInterval,
                    period = msInterval,
                ) {
                    // an exception thrown here would stop the timer for good
                    checkTokenAndLogError()
                }
        }

        private fun checkTokenAndLogError() {
            try {
                checkToken()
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
