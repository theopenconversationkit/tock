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

package ai.tock.shared.http

import java.nio.charset.StandardCharsets
import java.util.TreeMap

/**
 * The HTTP methods supported by [HttpRoutes].
 */
enum class HttpMethod {
    GET,
    POST,
    PUT,
    DELETE,
    PATCH,
    HEAD,
    OPTIONS,
}

/**
 * An HTTP request, independent of the server that received it (Vert.x, a serverless function...).
 *
 * @property method the method
 * @property path the path, without the query string
 * @property headers the headers: [header] reads them case-insensitively
 * @property queryParameters the query parameters
 * @property pathParameters the parameters extracted from the route path (`/webhook/:id`)
 * @property body the raw body, empty when there is none
 * @property remoteAddress the address of the client, when known
 * @property rawQuery the query string as received (undecoded), when known: the signatures of some webhooks are
 * computed on it
 * @property bufferedResponse true when the server sends the response at once, at the end of its [HttpResponse.stream]
 * (a buffered AWS Lambda response): a route must then end its streams, even those that a streaming server keeps open
 */
class HttpRequest(
    val method: HttpMethod,
    val path: String,
    headers: Map<String, List<String>> = emptyMap(),
    val queryParameters: Map<String, List<String>> = emptyMap(),
    val pathParameters: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    val remoteAddress: String? = null,
    val rawQuery: String? = null,
    val bufferedResponse: Boolean = false,
) {
    val headers: Map<String, List<String>> = TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER).apply { putAll(headers) }

    /**
     * The path normalized as Vert.x `RoutingContext.normalizedPath` does (RFC 3986): the percent-encoded
     * unreserved characters are decoded, the repeated slashes merged and the dot segments removed.
     * The signatures of some webhooks are computed on it.
     */
    val normalizedPath: String get() = HttpPaths.normalize(path)

    /** The body decoded as UTF-8. */
    val bodyAsString: String get() = String(body, StandardCharsets.UTF_8)

    /** The first value of the header, read case-insensitively. */
    fun header(name: String): String? = headers[name]?.firstOrNull()

    /** The first value of the query parameter. */
    fun queryParameter(name: String): String? = queryParameters[name]?.firstOrNull()

    /** The value of the path parameter. */
    fun pathParameter(name: String): String? = pathParameters[name]

    /** A copy of this request with the given path parameters. */
    fun withPathParameters(parameters: Map<String, String>): HttpRequest = HttpRequest(method, path, headers, queryParameters, parameters, body, remoteAddress, rawQuery, bufferedResponse)
}

internal object HttpPaths {
    private fun isUnreserved(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '.' || c == '_' || c == '~'

    fun normalize(path: String): String {
        val decoded = StringBuilder(path.length)
        var i = 0
        while (i < path.length) {
            val c = path[i]
            val escaped = if (c == '%' && i + 2 <= path.lastIndex) path.substring(i + 1, i + 3).toIntOrNull(16)?.toChar() else null
            if (escaped != null && isUnreserved(escaped)) {
                decoded.append(escaped)
                i += 3
            } else {
                decoded.append(c)
                i++
            }
        }
        val output = ArrayDeque<String>()
        val segments = decoded.split("/").filter { it.isNotEmpty() }
        segments.forEach { segment ->
            when (segment) {
                "." -> Unit
                ".." -> output.removeLastOrNull()
                else -> output.addLast(segment)
            }
        }
        val trailingSlash = decoded.endsWith("/") || segments.lastOrNull().let { it == "." || it == ".." }
        val normalized = "/" + output.joinToString("/")
        return if (trailingSlash && output.isNotEmpty()) "$normalized/" else normalized
    }
}

/**
 * Writes the chunks of a streamed [HttpResponse] (server-sent events...).
 */
fun interface HttpBodyWriter {
    /** Writes and flushes [chunk]: fails when the client is gone. */
    suspend fun write(chunk: ByteArray)
}

/**
 * An HTTP response, independent of the server that sends it.
 *
 * @property stream when set, the body is streamed (chunked) by this function instead of [body]: the servers that
 * cannot stream (a buffered AWS Lambda response) send all the chunks at its end
 */
class HttpResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
    val stream: (suspend (HttpBodyWriter) -> Unit)?,
) {
    /** A response with a body (the constructor of the responses that are not streamed). */
    constructor(
        status: Int = 200,
        headers: Map<String, List<String>> = emptyMap(),
        body: ByteArray = ByteArray(0),
    ) : this(status, headers, body, null)

    /** A streamed response. */
    constructor(
        status: Int,
        headers: Map<String, List<String>>,
        stream: suspend (HttpBodyWriter) -> Unit,
    ) : this(status, headers, ByteArray(0), stream)

    /** A copy of this response with one more header value. */
    fun withHeader(
        name: String,
        value: String,
    ): HttpResponse = HttpResponse(status, headers + (name to (headers[name].orEmpty() + value)), body, stream)

    /** A copy of this response whose [stream] runs [after] once it has ended (or failed). */
    fun afterStream(after: suspend () -> Unit): HttpResponse =
        stream?.let { original ->
            HttpResponse(status, headers) { writer: HttpBodyWriter ->
                try {
                    original(writer)
                } finally {
                    after()
                }
            }
        } ?: this

    /** The body, or all the chunks of the [stream]. */
    suspend fun bufferedBody(): ByteArray {
        val original = stream ?: return body
        val buffer = java.io.ByteArrayOutputStream()
        original { chunk -> buffer.write(chunk) }
        return buffer.toByteArray()
    }

    companion object {
        /** An empty response with the given status, 200 by default. */
        fun status(status: Int = 200): HttpResponse = HttpResponse(status)

        /** A text response. */
        fun text(
            text: String,
            status: Int = 200,
            contentType: String = "text/plain; charset=utf-8",
        ): HttpResponse = HttpResponse(status, mapOf("Content-Type" to listOf(contentType)), text.toByteArray(StandardCharsets.UTF_8))

        /** A JSON response, from an already serialized body. */
        fun json(
            json: String,
            status: Int = 200,
        ): HttpResponse = text(json, status, "application/json; charset=utf-8")
    }
}

/**
 * Handles an [HttpRequest]. It may suspend: the server decides on which thread it runs.
 */
typealias HttpHandler = suspend (HttpRequest) -> HttpResponse
