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

import ai.tock.genai.orchestratorclient.requests.JudgeRequest
import ai.tock.genai.orchestratorclient.requests.PromptTemplate
import ai.tock.genai.orchestratorclient.responses.JudgeCondensationIssue
import ai.tock.genai.orchestratorclient.responses.JudgeFactImportance
import ai.tock.genai.orchestratorclient.responses.JudgeResponse
import ai.tock.genai.orchestratorclient.responses.JudgeStatus
import ai.tock.genai.orchestratorclient.responses.JudgeStatusCheckResult
import ai.tock.genai.orchestratorclient.responses.JudgeVerdict
import ai.tock.genai.orchestratorclient.retrofit.GenAIOrchestratorClient
import ai.tock.genai.orchestratorcore.models.llm.OpenAILLMSetting
import ai.tock.shared.security.key.RawSecretKey
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The orchestrator /judge contract, as read and written by the client mapper (snake_case). */
class JudgeResponseMappingTest {
    private val mapper = GenAIOrchestratorClient.objectMapper

    @Test
    fun `an OK response is read with its lowercase enum values`() {
        val response: JudgeResponse =
            mapper.readValue(
                """
                {
                  "status": "OK",
                  "raw_output": "{...}",
                  "output": {
                    "sub_questions": [{"sub_question": "Q", "addressed_by_ground_truth": true, "addressed_by_answer": false}],
                    "condensation_check": {"result": "issue", "issues": ["wrong_language", "poor_keywords"], "explanation": "e"},
                    "conclusions": {"ground_truth": "yes", "answer": "no", "polarity_issue": true},
                    "ground_truth_facts": [{"fact": "f", "importance": "essential", "status": "contradicted", "in_context": true}],
                    "extra_facts_in_answer": [{"fact": "x", "contradicts_ground_truth": false, "in_context": false}],
                    "status_check": {"result": "not_evaluable", "explanation": "e"},
                    "justification": "j",
                    "verdict": "NOT_FAITHFUL",
                    "ground_truth_review_needed": true,
                    "unsupported_extra_facts": true
                  }
                }
                """.trimIndent(),
            )

        assertEquals(JudgeStatus.OK, response.status)
        val output = response.output!!
        assertEquals(JudgeVerdict.NOT_FAITHFUL, output.verdict)
        assertEquals(listOf(JudgeCondensationIssue.WRONG_LANGUAGE, JudgeCondensationIssue.POOR_KEYWORDS), output.condensationCheck.issues)
        assertEquals(JudgeFactImportance.ESSENTIAL, output.groundTruthFacts.single().importance)
        assertEquals(JudgeStatusCheckResult.NOT_EVALUABLE, output.statusCheck.result)
        assertTrue(output.conclusions.polarityIssue && output.unsupportedExtraFacts)
    }

    @Test
    fun `a parse error response has no output`() {
        val response: JudgeResponse =
            mapper.readValue("""{"status": "PARSE_ERROR", "output": null, "raw_output": "oops", "error": "No JSON"}""")

        assertEquals(JudgeStatus.PARSE_ERROR, response.status)
        assertNull(response.output)
        assertEquals("oops", response.rawOutput)
    }

    @Test
    fun `the request is written in snake case with keywords as a list`() {
        val json =
            mapper.writeValueAsString(
                JudgeRequest(
                    llmSetting = OpenAILLMSetting(apiKey = RawSecretKey("k"), model = "m", temperature = "0", baseUrl = "https://api.openai.com/v1"),
                    prompt = PromptTemplate(template = "t", inputs = mapOf("user_question" to "Q", "keywords" to listOf("a", "b"))),
                    observabilitySetting = null,
                ),
            )

        val tree = mapper.readTree(json)
        assertEquals("t", tree["prompt"]["template"].asText())
        assertEquals(2, tree["prompt"]["inputs"]["keywords"].size())
        assertTrue(tree.has("llm_setting"))
        assertTrue(!tree.has("observability_setting"))
    }
}
