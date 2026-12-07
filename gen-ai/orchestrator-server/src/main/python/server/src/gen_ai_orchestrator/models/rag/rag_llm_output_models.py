#   Copyright (C) 2023-2026 Credit Mutuel Arkea
#
#   Licensed under the Apache License, Version 2.0 (the "License");
#   you may not use this file except in compliance with the License.
#   You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
#   Unless required by applicable law or agreed to in writing, software
#   distributed under the License is distributed on an "AS IS" BASIS,
#   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#   See the License for the specific language governing permissions and
#   limitations under the License.
#
"""Strict output models used to constrain the LLM output (provider-side JSON schema).

They are NOT the API contract (see ``LLMAnswer`` / ``LLMCondensedQuestion``): they only
describe what the LLM must produce. See ``StrictModel`` for the strict mode rules.
"""

from gen_ai_orchestrator.models.llm_output import StrictModel


class CondensedQuestionOutput(StrictModel):
    condensed_question: str
    key_words: list[str]


class ChunkUsageOutput(StrictModel):
    chunk: str
    used_in_response: bool


class AnswerOutput(StrictModel):
    status: str
    answer: str
    topic: str | None
    suggested_topics: list[str]
    redirection_intent: str | None
    context_usage: list[ChunkUsageOutput]


class ExplainableChunkUsageOutput(ChunkUsageOutput):
    sentences: list[str]
    reason: str | None


class ExplainableAnswerOutput(AnswerOutput):
    confidence_score: float
    understanding: str
    context_usage: list[ExplainableChunkUsageOutput]
