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

package ai.tock.bot.admin.service

/** Duration of one RAG call, reported in seconds by the orchestrator. */
internal fun extractRagDurationSeconds(debug: Any?): Double? =
    ((debug as? Map<*, *>)?.get("duration") as? Number)
        ?.toDouble()
        ?.takeIf { it.isFinite() && it >= 0 }

/** The rendered question answering prompt: instructions, retrieved chunks and question. */
internal fun extractAnsweringPrompt(debug: Any?): String? = (debug as? Map<*, *>)?.get("question_answering_prompt") as? String

/** Status of the RAG answer (found_in_context, not_found_in_context...), lowercase. */
internal fun extractAnswerStatus(debug: Any?): String? = (((debug as? Map<*, *>)?.get("answer") as? Map<*, *>)?.get("status") as? String)?.lowercase()

/** Outcome of the question condensation step of one RAG call. */
internal data class RagCondensation(
    val condensedQuestion: String?,
    val keywords: List<String>,
    /** "ok", "normalized" or "fallback"; null for answers produced before the status existed. */
    val status: String?,
    val rawOutput: String?,
) {
    val isFallback: Boolean get() = status == "fallback"
}

internal fun extractCondensation(debug: Any?): RagCondensation {
    val map = debug as? Map<*, *>
    val answer = map?.get("condensing_llm_answer") as? Map<*, *>
    return RagCondensation(
        condensedQuestion = answer?.get("condensed_question") as? String,
        keywords = (answer?.get("key_words") as? List<*>)?.filterIsInstance<String>().orEmpty(),
        status = map?.get("condensation_status") as? String,
        rawOutput = map?.get("condensing_raw_output") as? String,
    )
}
