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
"""Module for Response Models"""

from enum import Enum
from typing import Any, Optional

from pydantic import BaseModel, Field

from gen_ai_orchestrator.models.document_compressor.document_compressor_provider import (
    DocumentCompressorProvider,
)
from gen_ai_orchestrator.models.em.em_provider import EMProvider
from gen_ai_orchestrator.models.errors.errors_models import (
    ErrorCode,
    ErrorInfo,
)
from gen_ai_orchestrator.models.judge.judge_models import JudgeOutput
from gen_ai_orchestrator.models.llm.llm_provider import LLMProvider
from gen_ai_orchestrator.models.observability.observability_provider import (
    ObservabilityProvider,
)
from gen_ai_orchestrator.models.rag.rag_models import (
    Footnote,
    LLMAnswer,
    Source,
)
from gen_ai_orchestrator.models.vector_stores.vector_store_provider import (
    VectorStoreProvider,
)


class ErrorResponse(BaseModel):
    """The error response model"""

    code: ErrorCode = Field(
        description='The AI orchestrator error code.',
        examples=[ErrorCode.GEN_AI_AUTHENTICATION_ERROR],
    )
    message: str = Field(
        description='The AI orchestrator error message.',
        examples=['Authentication error to the AI Provider API.'],
    )
    detail: Optional[str] = Field(
        description='The AI orchestrator error detail. It provides help or a solution.',
        examples=[
            'Check your API key or token and make sure it is correct and active.'
        ],
        default=None,
    )
    info: ErrorInfo = Field(
        description='The AI orchestrator error info. It exposes the raised error cause.'
    )


class ProviderSettingStatusResponse(BaseModel):
    """The response model of the provider setting status"""

    valid: bool = Field(
        description='It indicates the setting validity.',
        examples=[True],
        default=False,
    )
    errors: list[ErrorResponse] = Field(description='The list of errors.', default=[])


class LLMProviderResponse(BaseModel):
    """The response model of the LLM provider"""

    provider: LLMProvider = Field(
        description='The LLM Provider ID', default=[LLMProvider.OPEN_AI]
    )


class VectorStoreProviderResponse(BaseModel):
    """The response model of the Vector Store provider"""

    provider: VectorStoreProvider = Field(
        description='The Vector Store Provider ID',
        default=[VectorStoreProvider.OPEN_SEARCH],
    )


class ObservabilityProviderResponse(BaseModel):
    """The response model of the Observability provider"""

    provider: ObservabilityProvider = Field(
        description='The Observability Provider ID',
        default=[ObservabilityProvider.LANGFUSE],
    )


class DocumentCompressorProviderResponse(BaseModel):
    """The response model of the Document Compressor provider"""

    provider: DocumentCompressorProvider = Field(
        description='The Document Compressor Provider ID',
        default=[DocumentCompressorProvider.BLOOMZ],
    )


class EMProviderResponse(BaseModel):
    """The response model of the EM provider"""

    provider: EMProvider = Field(
        description='The Embedding Model Provider ID',
        default=[EMProvider.AZURE_OPEN_AI_SERVICE],
    )


class ObservabilityInfo(BaseModel):
    """The Observability Info model"""

    trace_id: str = Field(description='The observability trace id.')
    trace_name: str = Field(description='The observability trace name.')
    trace_url: str = Field(description='The observability trace url.')


class RAGResponse(BaseModel):
    """The RAG response model"""

    answer: Optional[LLMAnswer] = Field(description='The RAG answer')
    footnotes: list[Footnote] = Field(description='List of footnotes')
    debug: Optional[Any] = Field(
        description='Debug data',
        examples=[{'action': 'retrieve', 'result': 'OK', 'errors': []}],
        default=None,
    )
    observability_info: Optional[ObservabilityInfo] = Field(
        description='The observability info.', default=None
    )


class QAResponse(BaseModel):
    """The QA response model"""

    documents: set[Source] = Field(
        description='The sources corresponding to the QA request.'
    )


class SentenceGenerationResponse(BaseModel):
    """The sentence generation response model"""

    sentences: list[str] = Field(
        description='The list of generated sentences.', default=[]
    )


class PlaygroundResponse(BaseModel):
    """The playground response model"""

    answer: str = Field(description='The playground answer.')
    observability_info: Optional[ObservabilityInfo] = Field(
        description='The observability info.', default=None
    )
    ttft: Optional[float] = Field(
        description='Time-to-first-token of the answer generation, in seconds '
        '(streaming mode only).',
        default=None,
    )


class JudgeStatus(str, Enum):
    """Outcome of a judgement"""

    OK = 'OK'
    PARSE_ERROR = 'PARSE_ERROR'


class JudgeResponse(BaseModel):
    """The judge response model"""

    status: JudgeStatus = Field(
        description='OK when the output was read and validated, PARSE_ERROR '
        'when the LLM output does not match the expected JSON.'
    )
    output: Optional[JudgeOutput] = Field(
        description='The validated judge output, null on PARSE_ERROR.',
        default=None,
    )
    raw_output: str = Field(description='The LLM output, as returned.')
    error: Optional[str] = Field(
        description='Why the output could not be read, on PARSE_ERROR.',
        default=None,
    )
    observability_info: Optional[ObservabilityInfo] = Field(
        description='The observability info.', default=None
    )
