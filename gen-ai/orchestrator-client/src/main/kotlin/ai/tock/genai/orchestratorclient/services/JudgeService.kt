/*
 * Copyright (C) 2017/2026 SNCF Connect & Tech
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

package ai.tock.genai.orchestratorclient.services

import ai.tock.genai.orchestratorclient.requests.JudgeRequest
import ai.tock.genai.orchestratorclient.responses.JudgeResponse

interface JudgeService {
    /**
     * Review one RAG answer with an LLM judge.
     * An unreadable LLM output is returned with the PARSE_ERROR status; provider errors are thrown.
     */
    fun judge(query: JudgeRequest): JudgeResponse?
}
