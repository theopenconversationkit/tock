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
"""Module for the Judge Service: LLM review of one RAG answer of a dataset run"""

import json
import logging
import time
from typing import Any

from langchain_core.output_parsers import StrOutputParser
from langchain_core.prompts import PromptTemplate as LangChainPromptTemplate
from pydantic import ValidationError

from gen_ai_orchestrator.errors.handlers.aws_bedrock.aws_bedrock_exception_handler import (
    aws_bedrock_exception_handler,
)
from gen_ai_orchestrator.errors.handlers.openai.openai_exception_handler import (
    openai_exception_handler,
)
from gen_ai_orchestrator.models.judge.judge_models import JudgeOutput
from gen_ai_orchestrator.models.llm_output import strict_json_schema
from gen_ai_orchestrator.models.observability.observability_trace import (
    ObservabilityTrace,
)
from gen_ai_orchestrator.routers.requests.requests import JudgeRequest
from gen_ai_orchestrator.routers.responses.responses import (
    JudgeResponse,
    JudgeStatus,
)
from gen_ai_orchestrator.services.langchain.factories.langchain_factory import (
    create_observability_callback_handler,
    get_llm_factory,
)
from gen_ai_orchestrator.services.observability.observabilty_service import (
    get_observability_info,
)
from gen_ai_orchestrator.services.utils.prompt_utility import (
    validate_prompt_template,
)

logger = logging.getLogger(__name__)

JUDGE_OUTPUT_SCHEMA_NAME = 'DatasetJudgement'


@aws_bedrock_exception_handler(provider='AwsBedrock')
@openai_exception_handler(provider='OpenAI or AzureOpenAIService')
async def judge(request: JudgeRequest) -> JudgeResponse:
    """
    Review one RAG answer with an LLM judge.

    The output format is enforced by the provider (JSON schema of JudgeOutput) when
    it supports it; otherwise the first JSON object of the text is read. An output
    that cannot be read is reported as PARSE_ERROR, with the raw output, without
    raising. Provider errors are translated by the exception handlers.

    :param request: A JudgeRequest object containing the llm setting and the prompt.
    :return: A JudgeResponse object containing the parsed and the raw output.
    """
    logger.info('Dataset judgement - Start of execution...')
    start_time = time.time()

    logger.info('Dataset judgement - template validation')
    validate_prompt_template(request.prompt, 'Judge prompt')

    prompt = LangChainPromptTemplate.from_template(
        template=request.prompt.template,
        template_format=request.prompt.formatter.value,
    )
    model = get_llm_factory(request.llm_setting).get_structured_language_model(
        JUDGE_OUTPUT_SCHEMA_NAME, strict_json_schema(JudgeOutput)
    )

    chain = prompt | model | StrOutputParser()

    config = None
    observability_handler = None
    if request.observability_setting is not None:
        observability_handler = create_observability_callback_handler(
            observability_setting=request.observability_setting,
            trace_name=ObservabilityTrace.DATASET_JUDGEMENT.value,
            session_id=None,
            user_id=None,
            tags=None,
        )
        config = {'callbacks': [observability_handler]}

    # Asynchronous call: the provider 429 retry is set on the async HTTP client.
    raw_output = await chain.ainvoke(request.prompt.inputs, config=config)

    response = read_judge_output(raw_output)
    response.observability_info = get_observability_info(
        observability_handler,
        ObservabilityTrace.DATASET_JUDGEMENT.value,
    )

    logger.info(
        'Dataset judgement - End of execution, status %s. (Duration : %.2f seconds)',
        response.status.value,
        time.time() - start_time,
    )
    return response


def read_judge_output(raw_output: str) -> JudgeResponse:
    """Read the judge output from the LLM text, tolerating text around the JSON."""
    try:
        output = JudgeOutput.model_validate(_first_json_object(raw_output))
    except (ValueError, ValidationError) as exc:
        logger.warning('Dataset judgement - unreadable LLM output: %s', exc)
        return JudgeResponse(
            status=JudgeStatus.PARSE_ERROR,
            raw_output=raw_output,
            error=str(exc),
        )
    return JudgeResponse(status=JudgeStatus.OK, output=output, raw_output=raw_output)


def _first_json_object(text: str) -> Any:
    """The first JSON object found in ``text`` (e.g. inside a markdown fence)."""
    decoder = json.JSONDecoder()
    start = text.find('{')
    while start != -1:
        try:
            value, _ = decoder.raw_decode(text, start)
            if isinstance(value, dict):
                return value
        except json.JSONDecodeError:
            pass
        start = text.find('{', start + 1)
    raise ValueError('No JSON object found in the LLM output.')
