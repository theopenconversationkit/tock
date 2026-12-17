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
"""Strict output model of the LLM judge, which reviews one RAG answer of a dataset run.

The model is sent to the provider as a JSON schema (strict mode), so the output
format does not depend on the wording of the judge prompt. Field order matters: the
analysis comes first and the verdict and flags last, so that the JSON the LLM writes
is its reasoning.
"""

from typing import Literal

from gen_ai_orchestrator.models.llm_output import StrictModel


class SubQuestion(StrictModel):
    sub_question: str
    addressed_by_ground_truth: bool
    addressed_by_answer: bool


class CondensationCheck(StrictModel):
    result: Literal['ok', 'issue']
    issues: list[
        Literal[
            'answered_instead',
            'intent_changed',
            'writing_task',
            'wrong_language',
            'poor_keywords',
        ]
    ]
    explanation: str


class Conclusions(StrictModel):
    ground_truth: str
    answer: str
    polarity_issue: bool


class GroundTruthFact(StrictModel):
    fact: str
    importance: Literal['essential', 'secondary']
    status: Literal['stated', 'omitted', 'contradicted']
    in_context: bool


class ExtraFact(StrictModel):
    fact: str
    contradicts_ground_truth: bool
    in_context: bool


class StatusCheck(StrictModel):
    result: Literal['consistent', 'inconsistent', 'not_evaluable']
    explanation: str


class JudgeOutput(StrictModel):
    sub_questions: list[SubQuestion]
    condensation_check: CondensationCheck
    conclusions: Conclusions
    ground_truth_facts: list[GroundTruthFact]
    extra_facts_in_answer: list[ExtraFact]
    status_check: StatusCheck
    justification: str
    verdict: Literal[
        'FAITHFUL', 'PARTIALLY_FAITHFUL', 'NOT_FAITHFUL', 'NOT_EVALUABLE'
    ]
    ground_truth_review_needed: bool
    unsupported_extra_facts: bool
