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

import ai.tock.shared.http.HttpRequest
import ai.tock.shared.http.HttpResponse
import ai.tock.shared.http.HttpRoutes
import io.vertx.core.buffer.Buffer
import io.vertx.ext.web.Route
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import io.vertx.kotlin.coroutines.coAwait
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mu.KotlinLogging
import ai.tock.shared.http.HttpMethod as TockHttpMethod
import io.vertx.core.http.HttpMethod as VertxHttpMethod

private val logger = KotlinLogging.logger {}

/**
 * Mounts [routes] on this router.
 *
 * Each handler runs in a coroutine of [scope], usually the verticle that owns the router: like the handlers
 * of a coroutine router, it must not block, and switches to another dispatcher for blocking work.
 * The body is read from the [io.vertx.ext.web.handler.BodyHandler] that [ai.tock.shared.vertx.WebVerticle] installs.
 * The coroutine is cancelled when the connection closes before the response ends, so that a handler waiting for
 * an answer that never comes does not stay suspended in [scope] once the client has gone.
 *
 * @return the created Vert.x routes, so that the caller can remove them
 */
fun Router.install(
    routes: HttpRoutes,
    scope: CoroutineScope,
): List<Route> =
    routes.routes.map { route ->
        route(VertxHttpMethod.valueOf(route.method.name), route.path).handler { context ->
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        context.sendStreamed(route.handler(context.toHttpRequest()))
                    } catch (t: Throwable) {
                        // the client has gone, or the scope is cancelled: there is nobody to answer. A timeout or a
                        // cancelled future also throws a CancellationException while this coroutine is still active:
                        // it is answered as any other failure
                        if (t is CancellationException && !isActive) throw t
                        if (context.response().headWritten()) {
                            // a failed stream: sendStreamed has already aborted the response
                            logger.error(t) { "streamed response failed" }
                        } else {
                            context.fail(t)
                        }
                    }
                }
            // an end handler of the context rather than the close handler of the response: Vert.x keeps a single
            // close handler, and the end handlers are the way handlers share it (Vert.x Web handlers use them)
            context.addEndHandler { result ->
                if (result.failed()) job.cancel(CancellationException("the connection is closed", result.cause()))
            }
            job.start()
        }
    }

/**
 * Converts the Vert.x request to a server independent [HttpRequest].
 */
fun RoutingContext.toHttpRequest(): HttpRequest {
    val request = request()
    return HttpRequest(
        method = TockHttpMethod.valueOf(request.method().name()),
        path = request.path(),
        headers = request.headers().names().associateWith { request.headers().getAll(it) },
        queryParameters = queryParams().names().associateWith { queryParams().getAll(it) },
        pathParameters = pathParams().toMap(),
        body = body()?.buffer()?.bytes ?: ByteArray(0),
        remoteAddress = request.remoteAddress()?.host(),
        rawQuery = request.query(),
    )
}

/**
 * Sends a server independent [HttpResponse].
 */
fun RoutingContext.send(response: HttpResponse) {
    val vertxResponse = response().setStatusCode(response.status)
    response.headers.forEach { (name, values) -> vertxResponse.putHeader(name, values) }
    vertxResponse.end(Buffer.buffer(response.body))
}

/**
 * Sends a server independent [HttpResponse], whose [HttpResponse.stream] is written chunk by chunk.
 * A stream that fails once its head is written resets the connection, so that the client sees an interrupted
 * response; one that fails before rethrows with the head of the stream removed, so that the caller can still
 * answer an error.
 */
suspend fun RoutingContext.sendStreamed(response: HttpResponse) {
    val stream = response.stream ?: return send(response)
    val vertxResponse = response().setStatusCode(response.status)
    vertxResponse.isChunked = true
    response.headers.forEach { (name, values) -> vertxResponse.putHeader(name, values) }
    try {
        stream { chunk -> vertxResponse.write(Buffer.buffer(chunk)).coAwait() }
    } catch (t: Throwable) {
        if (vertxResponse.headWritten()) {
            if (!vertxResponse.ended() && !vertxResponse.closed()) vertxResponse.reset()
        } else {
            // nothing sent: forget the head of the stream, so that the error is answered with its own
            vertxResponse.headers().clear()
            vertxResponse.isChunked = false
        }
        throw t
    }
    if (!vertxResponse.ended() && !vertxResponse.closed()) vertxResponse.end()
}
