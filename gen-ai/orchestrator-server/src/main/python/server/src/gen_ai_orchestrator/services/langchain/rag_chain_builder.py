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
RAG Chain Builder
-----------------
Responsible for assembling the LangChain pipeline:
  - question condensation
  - hybrid retrieval (vector + full-text search)
  - RRF ranking
  - answer generation
"""

import asyncio
import json
import logging
from dataclasses import dataclass, field
from operator import itemgetter
from typing import Any, List, Optional
from urllib.parse import urlparse

from langchain_core.documents import Document
from langchain_core.exceptions import OutputParserException
from langchain_core.messages import AIMessage, HumanMessage
from langchain_core.output_parsers import JsonOutputParser
from langchain_core.prompts import ChatPromptTemplate, MessagesPlaceholder
from langchain_core.prompts import PromptTemplate as LangChainPromptTemplate
from langchain_core.runnables import (
    RunnableLambda,
    RunnableParallel,
    RunnablePassthrough,
    RunnableSerializable,
)
from openai import ContentFilterFinishReasonError, LengthFinishReasonError

from gen_ai_orchestrator.configurations.environment.settings import (
    application_settings,
)
from gen_ai_orchestrator.models.llm_output import strict_json_schema
from gen_ai_orchestrator.models.prompt.prompt_formatter import PromptFormatter
from gen_ai_orchestrator.models.prompt.prompt_template import PromptTemplate
from gen_ai_orchestrator.models.rag.rag_llm_output_models import (
    AnswerOutput,
    CondensedQuestionOutput,
    ExplainableAnswerOutput,
)
from gen_ai_orchestrator.models.rag.rag_models import (
    LLMAnswer,
    LLMCondensedQuestion,
)
from gen_ai_orchestrator.models.vector_stores.vector_store_provider import (
    VectorStoreProvider,
)
from gen_ai_orchestrator.models.vector_stores.vector_store_search_type import (
    DocumentSearchType,
)
from gen_ai_orchestrator.routers.requests.requests import RAGRequest
from gen_ai_orchestrator.services.langchain.callbacks.rag_callback_handler import (
    CONDENSATION_PROMPT_RUN_NAME,
)
from gen_ai_orchestrator.services.langchain.factories.langchain_factory import (
    get_compressor_factory,
    get_em_factory,
    get_llm_factory,
    get_vector_store_factory,
)
from gen_ai_orchestrator.services.utils.prompt_utility import (
    validate_prompt_template,
)

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# Shared retrieval / compression pipeline
# ---------------------------------------------------------------------------


@dataclass
class RetrievalTrace:
    """Optional sink for the intermediate retrieval state.

    Passed down the shared pipeline by callers that need to observe it (the
    vector store inspection). When left unset the runtime pays no cost and
    behaves identically — nothing is recorded.
    """

    vector_results: list[Document] = field(default_factory=list)
    fts_results: list[Document] = field(default_factory=list)
    rrf_results: list[Document] = field(default_factory=list)
    rrf_scores: dict[tuple, float] = field(default_factory=dict)
    # Hybrid search ran without keywords: FTS and RRF were skipped, vector only.
    hybrid_vector_only_fallback: bool = False


def compress_documents_with_fallback(
    compressor,
    documents: list[Document],
    query: str,
) -> tuple[list[Document], Optional[dict]]:
    """Run the compressor, surfacing the fault-tolerant fallback it recorded.

    Single implementation shared by the runtime chain and the inspection, so
    both observe exactly the same documents, order and fallback behaviour.
    """
    docs = list(compressor.compress_documents(documents=documents, query=query))
    fallback_info = getattr(compressor, 'last_fallback_info', None)
    if fallback_info:
        logger.warning('[Compressor] Fallback occurred: %s', fallback_info)
    return docs, fallback_info


TRUNCATION_MARKER = (
    '\n\n[... content truncated: original length {original_length} characters ...]'
)


def _truncate_at_word_end(text: str, max_chars: int, max_completion_chars: int) -> str:
    """Cut `text` at `max_chars`, extending to the end of the word cut in the middle."""
    end = max_chars
    if not text[end - 1].isspace():
        limit = min(len(text), max_chars + max_completion_chars)
        while end < limit and not text[end].isspace():
            end += 1
    return text[:end]


def truncate_oversized_documents(
    documents: list[Document], max_chars: int, max_completion_chars: int = 0
) -> list[Document]:
    """Truncate aberrant documents so that they cannot overflow the LLM prompt.

    Content is cut at `max_chars`, keeping the last word whole (at most
    `max_completion_chars` characters are added to complete it), then followed by an
    explicit marker. Documents whose content is kept entirely are returned untouched.
    Truncated documents are copies flagged with `truncated`, `original_length` and
    `truncated_length` (marker included) metadata. A non-positive `max_chars`
    disables it.
    """
    if max_chars <= 0:
        return documents

    result = []
    for doc in documents:
        original_length = len(doc.page_content)
        if original_length <= max_chars:
            result.append(doc)
            continue
        kept = _truncate_at_word_end(
            doc.page_content, max_chars, max_completion_chars
        ).rstrip()
        if len(kept) >= original_length:
            result.append(doc)
            continue
        logger.warning(
            '[Truncation] Document %s truncated from %d to %d characters',
            get_chunk_identifier(doc),
            original_length,
            len(kept),
        )
        content = kept + TRUNCATION_MARKER.format(original_length=original_length)
        result.append(
            Document(
                page_content=content,
                metadata={
                    **doc.metadata,
                    'truncated': True,
                    'original_length': original_length,
                    'truncated_length': len(content),
                },
            )
        )
    return result


# ---------------------------------------------------------------------------
# Formatting helpers
# ---------------------------------------------------------------------------


def format_chat_history(x: dict) -> str:
    """Serialize the chat history to a JSON string for prompt injection."""
    messages = []
    for msg in x['chat_history']:
        if isinstance(msg, HumanMessage):
            messages.append({'user': msg.content})
        elif isinstance(msg, AIMessage):
            messages.append({'assistant': msg.content})
    return json.dumps(messages, ensure_ascii=False, indent=2)


def get_chunk_identifier(doc: Document) -> str:
    """Build the chunk identifier exposed to the LLM."""
    document_id = doc.metadata.get('id')
    chunk = doc.metadata.get('chunk')
    if document_id and chunk:
        return f"{document_id}:{chunk}"
    if document_id:
        return str(document_id)
    return str(chunk or '')


def get_web_source_url(doc: Document) -> Optional[str]:
    """Return the document source only when it is an HTTP(S) URL."""
    source = doc.metadata.get('source') or doc.metadata.get('reference')
    if not source:
        return None

    source_url = str(source).strip()
    parsed_url = urlparse(source_url)
    if parsed_url.scheme in {'http', 'https'} and parsed_url.netloc:
        return source_url
    return None


def format_rag_context_documents(
    documents: List[Document],
) -> List[dict[str, Optional[str]]]:
    """Format retrieved documents as the JSON context injected in the RAG prompt."""
    return [
        {
            'chunk_id': get_chunk_identifier(doc),
            'title': doc.metadata.get('title'),
            'source_url': get_web_source_url(doc),
            'chunk_text': doc.page_content,
        }
        for doc in documents
    ]

def format_documents_as_context(documents: list[Document]) -> str:
    """Serialize retrieved documents to a JSON string for prompt injection."""
    return json.dumps(
        format_rag_context_documents(documents),
        ensure_ascii=False,
        indent=2,
    )


# ---------------------------------------------------------------------------
# RRF ranking
# ---------------------------------------------------------------------------


def get_document_key(doc: Document) -> tuple:
    """Return the stable document/chunk key used by every retrieval channel."""
    return doc.metadata.get('id'), doc.metadata.get('chunk')


def calculate_rrf_scores(
    ranked_results: list[list[Document]], k: int
) -> dict[tuple, float]:
    """Calculate Reciprocal Rank Fusion scores without truncating the result."""
    scores: dict[tuple, float] = {}
    for results in ranked_results:
        for rank, doc in enumerate(results, start=1):
            key = get_document_key(doc)
            scores[key] = scores.get(key, 0.0) + 1.0 / (k + rank)
    return scores


def apply_rrf_ranking(
    ranked_results: list[list[Document]],
    k: int,
    top_n: int,
) -> list[Document]:
    """
    Reciprocal Rank Fusion over multiple ranked document lists.

    Each document is identified by (id, chunk).  Its RRF score is the sum of
    1 / (k + rank) across all lists in which it appears, then the top_n
    highest-scoring documents are returned.
    """

    scores = calculate_rrf_scores(ranked_results, k)

    # Deduplicate while preserving any Document instance
    unique_docs: dict[tuple, Document] = {}

    for results in ranked_results:
        for doc in results:
            key = get_document_key(doc)

            if key not in unique_docs:
                unique_docs[key] = doc
            else:
                # Merge metadata from duplicate doc
                existing = unique_docs[key]

                for meta_key, meta_value in doc.metadata.items():
                    if meta_key not in existing.metadata:
                        existing.metadata[meta_key] = meta_value

    # Attach the computed score and sort
    ranked_docs = sorted(
        unique_docs.values(),
        key=lambda doc: scores[get_document_key(doc)],
        reverse=True,
    )
    for rank, doc in enumerate(ranked_docs, start=1):
        doc.metadata['rank']['rrf'] = f"{rank}/{len(ranked_docs)}"

    return ranked_docs[:top_n]


# ---------------------------------------------------------------------------
# Hybrid retriever
# ---------------------------------------------------------------------------


class HybridRetriever:
    """
    Combines a vector-store retriever and a full-text-search retriever,
    then fuses their results with RRF.
    """

    def __init__(
        self,
        vector_retriever,
        fts_retriever,
        rrf_k: int = 60,
        rrf_top_n: int = 10,
        trace: Optional[RetrievalTrace] = None,
    ):
        self.vector_retriever = vector_retriever
        self.fts_retriever = fts_retriever
        self.rrf_k = rrf_k
        self.rrf_top_n = rrf_top_n
        self.trace = trace

    async def retrieve(self, inputs: dict) -> list[Document]:
        condensed_question = inputs['chat_chain_result']['condensed_question']
        key_words = inputs['chat_chain_result']['key_words']

        # If no keywords are provided, do not run the FTS search
        # and do not perform RRF merging.
        if not key_words:
            logger.debug(
                'No keywords provided, skipping FTS retrieval and RRF ranking.'
            )

            docs_vector = await self.vector_retriever.ainvoke(
                input=condensed_question
            )

            # Preserve similarity rank metadata even when FTS and RRF are skipped.
            add_rank_metadata(docs=docs_vector, metadata_key='similarity')

            if self.trace is not None:
                self.trace.vector_results = docs_vector
                self.trace.hybrid_vector_only_fallback = True

            return docs_vector

        docs_vector, docs_fts = await asyncio.gather(
            self.vector_retriever.ainvoke(input=condensed_question),
            self.fts_retriever.ainvoke(
                input=self.fts_retriever.prepare_query(key_words)
            ),
        )

        add_rank_metadata(docs=docs_vector, metadata_key='similarity')
        add_rank_metadata(docs=docs_fts, metadata_key='fts')

        if self.trace is not None:
            self.trace.vector_results = docs_vector
            self.trace.fts_results = docs_fts
            self.trace.rrf_scores = calculate_rrf_scores(
                [docs_vector, docs_fts], self.rrf_k
            )

        result = apply_rrf_ranking(
            [docs_vector, docs_fts],
            k=self.rrf_k,
            top_n=self.rrf_top_n,
        )

        if self.trace is not None:
            self.trace.rrf_results = result

        return result


# ---------------------------------------------------------------------------
# Similarity retriever
# ---------------------------------------------------------------------------


class SimilarityRetriever:
    def __init__(self, vector_retriever, trace: Optional[RetrievalTrace] = None):
        self.vector_retriever = vector_retriever
        self.trace = trace

    async def retrieve(self, inputs: dict) -> list[Document]:
        condensed_question = inputs['chat_chain_result']['condensed_question']
        ranked_docs = await self.vector_retriever.ainvoke(input=condensed_question)

        add_rank_metadata(docs=ranked_docs, metadata_key='similarity')

        if self.trace is not None:
            self.trace.vector_results = ranked_docs

        return ranked_docs


# ---------------------------------------------------------------------------
# FTS retriever
# ---------------------------------------------------------------------------


class FTSRetriever:
    def __init__(
        self,
        fts_retriever,
        trace: Optional[RetrievalTrace] = None,
    ):
        self.fts_retriever = fts_retriever
        self.trace = trace

    async def retrieve(self, inputs: dict) -> list[Document]:
        key_words = inputs['chat_chain_result']['key_words']

        ranked_docs = await self.fts_retriever.ainvoke(
            input=self.fts_retriever.prepare_query(key_words)
        )

        add_rank_metadata(docs=ranked_docs, metadata_key='fts')

        if self.trace is not None:
            self.trace.fts_results = ranked_docs

        return ranked_docs


def add_rank_metadata(
    docs: list[Document],
    metadata_key: str,
) -> list[Document]:
    total = len(docs)

    for rank, doc in enumerate(docs, start=1):
        if 'rank' not in doc.metadata:
            doc.metadata['rank'] = {}
        doc.metadata['rank'][metadata_key] = f"{rank}/{total}"

    return docs


# ---------------------------------------------------------------------------
# Question-condensation chain
# ---------------------------------------------------------------------------


# Truncated or filtered answers raised by the OpenAI SDK when a JSON schema is enforced.
CONDENSATION_FALLBACK_EXCEPTIONS = (
    OutputParserException,
    LengthFinishReasonError,
    ContentFilterFinishReasonError,
)


def get_condensing_llm(setting):
    """The condensing LLM, constrained to a JSON schema (OpenAI / Azure OpenAI only)."""
    factory = get_llm_factory(setting=setting)
    return factory.get_structured_language_model(
        'CondensedQuestion', strict_json_schema(CondensedQuestionOutput)
    )


def get_answering_llm(setting, prompt: PromptTemplate):
    """The answering LLM, constrained to a JSON schema (OpenAI / Azure OpenAI only)."""
    factory = get_llm_factory(setting=setting)
    if prompt.inputs.get('explainability'):
        return factory.get_structured_language_model(
            'ExplainableAnswer', strict_json_schema(ExplainableAnswerOutput)
        )
    return factory.get_structured_language_model(
        'Answer', strict_json_schema(AnswerOutput)
    )


def _check_condensation_output(output: Any) -> dict:
    """Reject valid JSON with an unexpected shape, so that the fallback applies."""
    question = output.get('condensed_question') if isinstance(output, dict) else None
    if not isinstance(question, str) or not question.strip():
        raise OutputParserException('Unexpected question condensation output.')
    key_words = output.get('key_words')
    return {
        'condensed_question': question,
        'key_words': [k.strip() for k in key_words if isinstance(k, str) and k.strip()]
        if isinstance(key_words, list)
        else [],
    }


def _condensation_fallback(inputs: dict) -> dict:
    """Use the raw question when the condensing LLM did not return the expected output."""
    logger.warning(
        'Question condensation failed (invalid or unexpected output): '
        'falling back to the original question.'
    )
    return {'condensed_question': inputs['question'], 'key_words': []}


def build_question_condensation_chain(llm, prompt: PromptTemplate):
    """
    Return a chain that rewrites the user question into a stand-alone query
    taking the conversation history into account.

    Two modes:
      - inline: the template references both ``question`` and ``chat_history``;
        the model receives ONE message with both rendered in the template.
      - legacy: system prompt + history as chat turns + raw question.

    The output is checked and, on failure, falls back to the raw question.
    """
    parser = JsonOutputParser(
        pydantic_object=LLMCondensedQuestion,
        name='rag_question_condensation_chain_output',
    )
    inline_prompt = LangChainPromptTemplate.from_template(
        template=prompt.template,
        template_format=prompt.formatter.value,  # type: ignore[arg-type]
        partial_variables=prompt.inputs,
    )
    if {'question', 'chat_history'} <= set(inline_prompt.input_variables):
        chain = (
            # Keep every chain input (e.g. ``locale``) and only serialize the history.
            RunnablePassthrough.assign(chat_history=format_chat_history)
            | inline_prompt.with_config(run_name=CONDENSATION_PROMPT_RUN_NAME)
            | llm
            | parser
        )
    else:
        human_placeholder = (
            '{{ question }}'
            if prompt.formatter == PromptFormatter.JINJA2
            else '{question}'
        )
        chain = (
            ChatPromptTemplate.from_messages(
                [
                    ('system', prompt.template),
                    MessagesPlaceholder(variable_name='chat_history'),
                    ('human', human_placeholder),
                ],
                template_format=prompt.formatter.value,  # type: ignore[arg-type]
            ).partial(**prompt.inputs)
            | llm
            | parser
        )
    return (
        chain
        | RunnableLambda(
            _check_condensation_output, name='condensation_output_check'
        )
    ).with_fallbacks(
        [RunnableLambda(_condensation_fallback, name='question_condensation_fallback')],
        exceptions_to_handle=CONDENSATION_FALLBACK_EXCEPTIONS,
    )


# ---------------------------------------------------------------------------
# Main chain factory
# ---------------------------------------------------------------------------


def create_rag_chain_parts(
    request: RAGRequest,
    vector_db_async_mode: Optional[bool] = True,
) -> tuple[RunnableSerializable[Any, dict[str, Any]], RunnableSerializable[Any, dict]]:
    """
    Build the two separable halves of the RAG pipeline:

      - ``rag_inputs``: condensation + retrieval (+ optional compression),
        producing the dict ``{question, key_words, chat_history, documents}``.
      - ``answer_chain``: prompt + answering LLM + JSON parser, producing the
        ``LLMAnswer`` dict.

    Keeping them separate lets the streaming path run ``rag_inputs`` eagerly
    (it cannot be streamed token by token) and stream only ``answer_chain``.
    """
    # -- Validate prompts --------------------------------------------------
    validate_prompt_template(
        request.question_condensing_prompt, 'Question condensing prompt'
    )
    validate_prompt_template(
        request.question_answering_prompt, 'Question answering prompt'
    )

    # -- Build components --------------------------------------------------
    question_condensing_llm = get_condensing_llm(request.question_condensing_llm_setting)

    question_answering_llm = get_answering_llm(
        request.question_answering_llm_setting, request.question_answering_prompt
    )

    embedding_model = get_em_factory(
        setting=request.embedding_question_em_setting
    ).get_embedding_model()

    vector_store_factory = get_vector_store_factory(
        setting=request.vector_store_setting,
        index_name=request.document_index_name,
        embedding_function=embedding_model,
    )

    search_kwargs = request.document_search_params.to_dict()

    if (
        VectorStoreProvider.OPEN_SEARCH == request.document_search_params.provider
        or DocumentSearchType.SIMILARITY_SEARCH
        == request.document_search_params.search_type
    ):
        similarity_retriever = SimilarityRetriever(
            vector_retriever=vector_store_factory.get_vector_store_retriever(
                search_kwargs=search_kwargs,
                async_mode=vector_db_async_mode,
            )
        )

        retriever = RunnableLambda(
            name='similarity_retriever_retrieve', func=similarity_retriever.retrieve
        )

    elif DocumentSearchType.HYBRID_SEARCH == request.document_search_params.search_type:
        vector_retriever = vector_store_factory.get_vector_store_retriever(
            search_kwargs=search_kwargs,
            async_mode=vector_db_async_mode,
        )
        fts_retriever = vector_store_factory.get_text_store_retriever(
            search_kwargs=search_kwargs,
            async_mode=vector_db_async_mode,
        )

        hybrid_retriever = HybridRetriever(
            vector_retriever=vector_retriever,
            fts_retriever=fts_retriever,
            rrf_top_n=request.document_search_params.k,
        )

        retriever = RunnableLambda(
            name='hybrid_retrieve', func=hybrid_retriever.retrieve
        )

    else:
        # DocumentSearchType.FULL_TEXT_SEARCH == request.document_search_params.search_type
        fts_as_retriever = FTSRetriever(
            fts_retriever=vector_store_factory.get_text_store_retriever(
                search_kwargs=search_kwargs,
                async_mode=vector_db_async_mode,
            )
        )

        retriever = RunnableLambda(name='fts_retrieve', func=fts_as_retriever.retrieve)

    condensation_chain = build_question_condensation_chain(
        question_condensing_llm, request.question_condensing_prompt
    )

    rag_prompt = LangChainPromptTemplate.from_template(
        template=request.question_answering_prompt.template,
        template_format=request.question_answering_prompt.formatter.value,  # type: ignore[arg-type]
        partial_variables=request.question_answering_prompt.inputs,
    )

    # -- Assemble pipeline -------------------------------------------------
    with_condensed_question = RunnableParallel(
        {
            'chat_chain_result': condensation_chain,
            'question': itemgetter('question'),
            'chat_history': itemgetter('chat_history'),
        }
    )

    rag_inputs = with_condensed_question | RunnableParallel(
        {
            'question': lambda x: x['chat_chain_result']['condensed_question'],
            'key_words': lambda x: x['chat_chain_result']['key_words'],
            'chat_history': itemgetter('chat_history'),
            'documents': retriever,
        }
    )

    if request.compressor_setting is not None:
        compressor = get_compressor_factory(setting=request.compressor_setting).get_compressor()

        def compress_and_capture_fallback(x):
            docs, fallback_info = compress_documents_with_fallback(
                compressor, x['documents'], x['question']
            )
            x['documents'] = docs
            x['compressor_fallback_info'] = fallback_info
            return x

        rag_inputs = rag_inputs | RunnableLambda(
            compress_and_capture_fallback,
            name='document_compressor',
        )

    def truncate_documents(x):
        x['documents'] = truncate_oversized_documents(
            x['documents'],
            application_settings.rag_document_max_chars,
            application_settings.rag_document_truncation_word_completion_chars,
        )
        return x

    rag_inputs = rag_inputs | RunnableLambda(
        truncate_documents, name='document_truncation'
    )

    answer_chain = (
        {
            'context': lambda x: format_documents_as_context(x['documents']),
            'chat_history': format_chat_history,
        }
        | rag_prompt
        | question_answering_llm
        | JsonOutputParser(pydantic_object=LLMAnswer, name='rag_chain_output')
    )

    return rag_inputs, answer_chain


def create_rag_chain(
    request: RAGRequest,
    vector_db_async_mode: Optional[bool] = True,
) -> RunnableSerializable[Any, dict[str, Any]]:
    """Assemble the full RAG chain (retrieval + answer generation)."""
    rag_inputs, answer_chain = create_rag_chain_parts(
        request=request, vector_db_async_mode=vector_db_async_mode
    )
    return rag_inputs | RunnablePassthrough.assign(answer=answer_chain)
