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

package ai.tock.shared.vertx.http

import ai.tock.shared.http.HttpMethod
import ai.tock.shared.security.auth.spi.HttpWebSecurity
import ai.tock.shared.security.auth.spi.HttpWebSecurityContext
import ai.tock.shared.security.auth.spi.TOCK_USER_ID
import io.vertx.core.Handler
import io.vertx.ext.web.RoutingContext
import mu.KotlinLogging

/**
 * A Vert.x handler that authenticates the request with [security], as the server independent routes do: the user
 * id under [TOCK_USER_ID] and the attributes in the routing context, as the Vert.x security handlers put them, and
 * the cookies on the response. A failed authentication fails the request (500), and a method that
 * [HttpMethod] does not know answers 405.
 */
class HttpWebSecurityVertxHandler(
    private val security: HttpWebSecurity,
    private val securityContext: HttpWebSecurityContext,
) : Handler<RoutingContext> {
    private val logger = KotlinLogging.logger {}

    override fun handle(context: RoutingContext) {
        // a method that the server independent requests do not know (TRACE, PROPFIND...) answers no route
        if (HttpMethod.entries.none { it.name == context.request().method().name() }) {
            context.fail(405)
            return
        }
        val request = context.toHttpRequest()
        // the body is read by a handler after this one (a BodyHandler): it must not be received during the
        // authentication, as with the authentication handlers of Vert.x
        if (!context.request().isEnded) context.request().pause()
        context
            .vertx()
            .executeBlocking({ security.authenticate(request, securityContext) }, false)
            .onSuccess { authentication ->
                authentication.userId?.let { context.put(TOCK_USER_ID, it) }
                authentication.attributes.forEach { (key, value) -> context.put(key, value) }
                authentication.setCookies.forEach { context.response().headers().add("Set-Cookie", it) }
                context.request().resume()
                context.next()
            }.onFailure { t ->
                logger.error(t) { "the authentication failed" }
                context.request().resume()
                context.fail(500, t)
            }
    }
}
