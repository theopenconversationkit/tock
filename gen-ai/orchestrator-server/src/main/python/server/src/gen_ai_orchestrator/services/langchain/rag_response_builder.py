#   Copyright (C) 2026 Credit Mutuel Arkea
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
"""
RAG Response Builder
--------------------
Responsible for assembling RAGResponse objects from raw chain outputs,
including footnotes, debug data, and observability metadata.
"""

import logging
from typing import List

from langchain_core.documents import Document
from langchain_core.utils.json import parse_json_markdown

from gen_ai_orchestrator.models.observability.observability_trace import (
    ObservabilityTrace,
)
from gen_ai_orchestrator.models.rag.rag_models import (
    Footnote,
    LLMAnswer,
    LLMCondensedQuestion,
    RAGDebugData,
    RAGDocument,
    RAGDocumentMetadata,
)
from gen_ai_orchestrator.routers.requests.requests import RAGRequest
from gen_ai_orchestrator.routers.responses.responses import RAGResponse
from gen_ai_orchestrator.services.langchain.callbacks.rag_callback_handler import (
    RAGCallbackHandler,
)
from gen_ai_orchestrator.services.langchain.factories.vector_stores.pgvector_factory import (
    VECTOR_SCORE_METADATA_KEY,
)
from gen_ai_orchestrator.services.langchain.factories.vector_stores.postgresql_text_retriever import (
    FTS_SCORE_METADATA_KEY,
)
from gen_ai_orchestrator.services.langchain.rag_chain_builder import (
    get_chunk_identifier,
)
from gen_ai_orchestrator.services.observability.observabilty_service import (
    get_observability_info,
)

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# Footnote / source helpers
# ---------------------------------------------------------------------------


def get_source_content(doc: Document) -> str:
    """Strip the title prefix that may have been prepended to the chunk text."""
    title_prefix = f"{doc.metadata['title']}\n\n"
    if doc.page_content.startswith(title_prefix):
        return doc.page_content[len(title_prefix) :]
    return doc.page_content


def extract_rank(value: str | None) -> int:
    """
    Convert "3/15" -> 3
    Missing value -> very large number
    """
    if not value:
        return 999999

    return int(value.split('/')[0])


# Retrieval channel scores kept on the documents for the vector store inspection.
# They are not part of what the bot receives: footnotes stay as they were.
_INSPECTION_ONLY_METADATA_KEYS = frozenset(
    {VECTOR_SCORE_METADATA_KEY, FTS_SCORE_METADATA_KEY}
)


def _footnote_metadata(doc: Document) -> dict:
    return {
        key: value
        for key, value in doc.metadata.items()
        if key not in _INSPECTION_ONLY_METADATA_KEYS
    }


def footnote_sort_key(doc: Document) -> tuple[int, int]:
    rank_metadata = doc.metadata.get('rank', {})

    if 'rrf' in rank_metadata:
        return 0, extract_rank(rank_metadata['rrf'])

    if 'similarity' in rank_metadata:
        return 1, extract_rank(rank_metadata['similarity'])

    if 'fts' in rank_metadata:
        return 2, extract_rank(rank_metadata['fts'])

    return 3, 999999


def build_footnotes(
    documents: list[Document],
    llm_answer: LLMAnswer,
) -> list[Footnote]:
    """
    Return one Footnote per document whose chunk was actually used in the
    LLM answer (according to context_usage).
    """
    used_chunk_ids = {
        ctx.chunk for ctx in (llm_answer.context_usage or []) if ctx.used_in_response
    }

    used_docs = [
        doc for doc in documents if get_chunk_identifier(doc) in used_chunk_ids
    ]

    sorted_docs = sorted(
        used_docs,
        key=footnote_sort_key,
    )

    return [
        Footnote(
            identifier=doc.metadata['id'],
            title=doc.metadata['title'],
            url=doc.metadata['source'] or None,
            content=get_source_content(doc),
            metadata=_footnote_metadata(doc),
        )
        for doc in sorted_docs
    ]


# ---------------------------------------------------------------------------
# Debug data helpers
# ---------------------------------------------------------------------------


def get_rag_documents(handler: RAGCallbackHandler) -> List[RAGDocument]:
    """Convert raw LangChain documents captured by the callback into RAGDocument objects."""
    if handler.records.get('documents') is None:
        return []

    return [
        RAGDocument(
            content=doc.page_content[: len(doc.metadata['title']) + 100] + '...',
            metadata=RAGDocumentMetadata(**doc.metadata),
        )
        for doc in handler.records['documents']
    ]


def get_llm_answer_from_raw(output: str | None) -> LLMAnswer:
    """Parse a raw JSON string (possibly fenced with ```json```) into an LLMAnswer.

    Uses the same lenient parsing as the JsonOutputParser of the RAG chain, so that an answer
    accepted by the chain (e.g. with some text around the JSON block) never fails in debug mode.
    """
    if output is None:
        return LLMAnswer()

    return LLMAnswer(**parse_json_markdown(output))


def get_condensing_llm_answer_from_raw(
    output: str | None, fallback_question: str = ''
) -> LLMCondensedQuestion:
    """Parse a raw JSON string (possibly fenced with ```json```) into an LLMCondensedQuestion.

    The RAG chain falls back to the original question when the condensing LLM does not return
    valid JSON (e.g. an empty answer): the debug data does the same instead of failing the request.
    """
    if output is not None and output.strip():
        try:
            return LLMCondensedQuestion(**parse_json_markdown(output))
        except (ValueError, TypeError):
            pass

    logger.warning(
        'Question condensation output is empty or not valid JSON: '
        'the debug data uses the original question.'
    )
    return LLMCondensedQuestion(condensed_question=fallback_question)


def _condensation_outcome(
    raw: str | None, question: str, key_words: list[str] | None
) -> tuple[LLMCondensedQuestion, str]:
    """Condensed question actually used for retrieval, and how it was obtained."""
    used = LLMCondensedQuestion(condensed_question=question, key_words=key_words)
    if raw is None or not raw.strip():
        return used, 'fallback'
    try:
        parsed = parse_json_markdown(raw)
    except (ValueError, TypeError):
        return used, 'fallback'
    if not isinstance(parsed, dict) or parsed.get('condensed_question') != question:
        return used, 'fallback'
    return used, 'ok' if parsed.get('key_words') == key_words else 'normalized'


def build_rag_debug_data(
    request: RAGRequest,
    records_callback_handler: RAGCallbackHandler,
    rag_duration: float,
    chain_output: dict | None = None,
) -> RAGDebugData:
    history = request.dialog.history if request.dialog else []
    compressor_fallback = None

    if chain_output and chain_output.get('compressor_fallback_info'):
        compressor_fallback = chain_output['compressor_fallback_info']

    raw_condensation = records_callback_handler.records.get(
        'rag_question_condensation_chain_output'
    )
    if chain_output and 'question' in chain_output:
        condensing_answer, condensation_status = _condensation_outcome(
            raw_condensation, chain_output['question'], chain_output.get('key_words')
        )
    else:
        condensing_answer = get_condensing_llm_answer_from_raw(
            raw_condensation, request.question_answering_prompt.inputs['question']
        )
        condensation_status = None

    return RAGDebugData(
        user_question=request.question_answering_prompt.inputs['question'],
        question_condensing_prompt=records_callback_handler.records.get('chat_prompt'),
        question_condensing_history=history,
        condensing_llm_answer=condensing_answer,
        condensation_status=condensation_status,
        condensing_raw_output=raw_condensation,
        question_answering_prompt=records_callback_handler.records.get('rag_prompt'),
        documents=get_rag_documents(records_callback_handler),
        document_index_name=request.document_index_name,
        document_search_params=request.document_search_params,
        answer=get_llm_answer_from_raw(
            records_callback_handler.records.get('rag_chain_output')
        ),
        duration=rag_duration,
        step_durations=records_callback_handler.records.get('step_durations') or None,
        compressor_fallback_info=compressor_fallback,
    )


# ---------------------------------------------------------------------------
# Full response assembler
# ---------------------------------------------------------------------------


def build_rag_response(
    chain_output: dict,
    llm_answer: LLMAnswer,
    request: RAGRequest,
    records_callback_handler: RAGCallbackHandler,
    observability_handler,
    rag_duration: float,
    debug: bool,
) -> RAGResponse:
    """Assemble the final RAGResponse from all intermediate results."""
    return RAGResponse(
        answer=llm_answer,
        footnotes=build_footnotes(chain_output['documents'], llm_answer),
        observability_info=get_observability_info(
            observability_handler,
            ObservabilityTrace.RAG.value,
        ),
        debug=build_rag_debug_data(request, records_callback_handler, rag_duration, chain_output)
        if debug
        else None,
    )
