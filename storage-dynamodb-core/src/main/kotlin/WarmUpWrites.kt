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
package ai.tock.storage.dynamodb

import ai.tock.shared.WarmUp
import software.amazon.awssdk.core.SdkRequest
import software.amazon.awssdk.core.interceptor.Context
import software.amazon.awssdk.core.interceptor.ExecutionAttributes
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor
import software.amazon.awssdk.http.AbortableInputStream
import software.amazon.awssdk.http.ExecutableHttpRequest
import software.amazon.awssdk.http.HttpExecuteRequest
import software.amazon.awssdk.http.HttpExecuteResponse
import software.amazon.awssdk.http.SdkHttpClient
import software.amazon.awssdk.http.SdkHttpRequest
import software.amazon.awssdk.http.SdkHttpResponse
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest

/** Marks the writes that [WarmUpHttpClient] must not send. */
private const val NOT_SENT_HEADER = "X-Tock-Warm-Up"

/**
 * Marks the writes of the [WarmUp], except the ones of the [configTable]: a label or a feature created by the warm-up is
 * then known by the caches of the process, which would never create it again.
 */
internal class WarmUpInterceptor(
    private val configTable: String,
) : ExecutionInterceptor {
    override fun modifyHttpRequest(
        context: Context.ModifyHttpRequest,
        executionAttributes: ExecutionAttributes,
    ): SdkHttpRequest =
        if (WarmUp.running && writtenTables(context.request()).any { it != configTable }) {
            context
                .httpRequest()
                .toBuilder()
                .putHeader(NOT_SENT_HEADER, "true")
                .build()
        } else {
            context.httpRequest()
        }

    private fun writtenTables(request: SdkRequest): Collection<String> =
        when (request) {
            is PutItemRequest -> listOf(request.tableName())
            is UpdateItemRequest -> listOf(request.tableName())
            is DeleteItemRequest -> listOf(request.tableName())
            is BatchWriteItemRequest -> request.requestItems().keys
            is TransactWriteItemsRequest -> request.transactItems().mapNotNull { it.put()?.tableName() ?: it.update()?.tableName() ?: it.delete()?.tableName() }
            else -> emptyList()
        }
}

/**
 * Answers the writes marked by [WarmUpInterceptor] as if they had succeeded, without sending them: all the code of the
 * request and of the SDK is run, but the connection.
 */
internal class WarmUpHttpClient(
    private val client: SdkHttpClient,
) : SdkHttpClient {
    override fun prepareRequest(request: HttpExecuteRequest): ExecutableHttpRequest =
        if (request.httpRequest().firstMatchingHeader(NOT_SENT_HEADER).isPresent) NotSent else client.prepareRequest(request)

    override fun clientName(): String = client.clientName()

    override fun close() = client.close()

    private object NotSent : ExecutableHttpRequest {
        override fun call(): HttpExecuteResponse =
            HttpExecuteResponse
                .builder()
                .response(
                    SdkHttpResponse
                        .builder()
                        .statusCode(200)
                        .putHeader("Content-Type", "application/x-amz-json-1.0")
                        .build(),
                ).responseBody(AbortableInputStream.create("{}".byteInputStream()))
                .build()

        override fun abort() = Unit
    }
}
