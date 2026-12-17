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
"""Router Module for the LLM judge of dataset runs"""

import logging

from fastapi import APIRouter

from gen_ai_orchestrator.routers.requests.requests import JudgeRequest
from gen_ai_orchestrator.routers.responses.responses import JudgeResponse
from gen_ai_orchestrator.services.judge.judge_service import judge

logger = logging.getLogger(__name__)

judge_router = APIRouter(prefix='/judge', tags=['LLM judge'])


@judge_router.post('')
async def judge_answer(request: JudgeRequest) -> JudgeResponse:
    """
    LLM judge API: review one RAG answer against its ground truth and the
    retrieved documents.

    Args:
        request: The judge request

    Returns:
        The parsed judge output (status OK), or the raw output only (status
        PARSE_ERROR) when it cannot be read.

    Raises:
        GenAIPromptTemplateException: if the prompt template is incorrect
    """

    logger.info('Dataset judgement')
    return await judge(request)
