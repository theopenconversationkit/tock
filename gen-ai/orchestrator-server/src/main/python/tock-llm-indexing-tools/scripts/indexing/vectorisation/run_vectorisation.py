#   Copyright (C) 2025-2026 Credit Mutuel Arkea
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
Index a CSV file (line format: 'title'|'source'|'text') into a vector database.

Usage:
    run_vectorisation.py [-v] --json-config-file=<jcf>

Description:
    This script indexes the contents of a CSV file into a vector database.
    The CSV must contain 'title', 'source', and 'text' columns. The 'text' will be chunked
    according to the specified chunk size and embedded using settings described json configuration file.
    Document chunks will then be indexed into a vector store specified on the configuration file .
    The index name is automatically generated based on the namespace, bot ID, and a unique identifier
    (UUID). For example, in OpenSearch: ns-{namespace}-bot-{bot_id}-session-{uuid4}.
    When an index name is imposed, it must follow that same format: the session UUID is read from it
    (and stored, hyphenated, in each chunk as 'index_session_id'); any other name is refused.
    Indexing details will be displayed on the console at the end of the operation,
    and saved in a specific log file in ./logs

Arguments:
    --json-config-file=<jcf>   Path to the input config file. This is a required argument.

Options:
    -v                         Enable verbose output for debugging purposes. If not set, the script runs silently except for errors.
    -h, --help                 Display this help message and exit.
    --version                  Display the version of the script.

Examples:
    python run_vectorisation.py --json-config-file=path/to/config-file.json
"""
import copy
import csv
import re
import sys
from datetime import datetime, timezone
from typing import List, Optional
from uuid import uuid4

import pandas as pd
from docopt import docopt
from langchain_core.documents import Document
from langchain_text_splitters import RecursiveCharacterTextSplitter
from scripts.common.logging_config import configure_logging
from scripts.common.models import ActivityStatus, StatusWithReason
from scripts.indexing.vectorisation.models import (
    RunVectorisationInput,
    RunVectorisationOutput,
)

from gen_ai_orchestrator.models.vector_stores.vector_store_provider import (
    VectorStoreProvider,
)
from gen_ai_orchestrator.services.langchain.factories.langchain_factory import (
    get_em_factory,
    get_vector_store_factory,
)

# Define the size of the csv field -> Set to maximum to process large csvs
csv.field_size_limit(sys.maxsize)


def generate_ids_for_each_chunks(
    splitted_docs: List[Document],
) -> List[Document]:
    """Add chunk id ('n/N') to the documents' metadata using Pandas."""
    metadata = [doc.metadata for doc in splitted_docs]
    df_metadata = pd.DataFrame(metadata)
    df_metadata['total_chunks'] = df_metadata.groupby('id')['id'].transform('count')
    df_metadata['chunk_id'] = df_metadata.groupby('id').cumcount() + 1
    df_metadata['chunk'] = (
        df_metadata['chunk_id'].astype(str)
        + '/'
        + df_metadata['total_chunks'].astype(str)
    )
    for i, doc in enumerate(splitted_docs):
        doc.metadata['chunk'] = df_metadata.loc[i, 'chunk']
    return splitted_docs


def normalize_index_name(
    provider: VectorStoreProvider, namespace: str, bot_id: str, index_session_id: str
) -> str:
    if VectorStoreProvider.OPEN_SEARCH == provider:
        return normalize_opensearch_index_name(namespace, bot_id, index_session_id)

    if VectorStoreProvider.PGVECTOR == provider:
        return normalize_pgvector_index_name(namespace, bot_id, index_session_id)

    raise ValueError(f"Unknown Provider {provider}.")


def normalize_pgvector_index_name(
    namespace: str, bot_id: str, index_session_id: str
) -> str:
    """
    Normalize the document index name, base on PGVector rules.
    Same treatment as tock/gen-ai/orchestrator-core/src/main/kotlin/ai/tock/genai/orchestratorcore/utils/PGVectorUtils.kt#normalizeDocumentIndexName()
    """

    # Convert to lowercase
    normalized = f"ns-{namespace}-bot-{bot_id}-session-{index_session_id}".lower()

    # Replace invalid characters with underscores
    normalized = re.sub(r'[^a-z0-9_]', '_', normalized)

    # Ensure the name starts with a letter or underscore
    if not re.match(r'^[a-z_]', normalized):
        normalized = f"_{normalized}"

    return normalized


def normalize_opensearch_index_name(
    namespace: str, bot_id: str, index_session_id: str
) -> str:
    """
    Normalize the document index name, base on OpenSearch rules.
    Same treatment as tock/gen-ai/orchestrator-core/src/main/kotlin/ai/tock/genai/orchestratorcore/utils/OpenSearchUtils.kt#normalizeDocumentIndexName()
    """

    # Convert to lowercase
    normalized = f"ns-{namespace}-bot-{bot_id}-session-{index_session_id}".lower()

    # Replace underscores and spaces with hyphens
    normalized = normalized.replace('_', '-').replace(' ', '-')

    # Remove invalid characters
    invalid_characters = {
        ' ',
        ',',
        ':',
        '"',
        '*',
        '+',
        '/',
        '\\',
        '|',
        '?',
        '#',
        '>',
        '<',
    }
    normalized = ''.join(c for c in normalized if c not in invalid_characters)

    return normalized


_SESSION_UUID_IN_INDEX_NAME = re.compile(
    r'(?:^|[_-])session[_-]'
    r'([0-9a-f]{8})[_-]([0-9a-f]{4})[_-]([0-9a-f]{4})[_-]([0-9a-f]{4})[_-]([0-9a-f]{12})$'
)


def session_uuid_from_index_name(
    provider: VectorStoreProvider, namespace: str, bot_id: str, index_name: str
) -> str:
    """
    Derive the indexing session id (a canonical, hyphenated UUID) from an imposed index name.

    The session id written in each chunk metadata (`index_session_id`) must be the one the index name is built
    from, so that Tock resolves the collection back from the id: normalize_index_name(ns, bot, session) == index_name.
    Any index name that does not follow this contract is refused.
    """
    match = _SESSION_UUID_IN_INDEX_NAME.search(index_name.lower())
    if match is None:
        raise ValueError(
            f"Index name '{index_name}' does not end with a session UUID "
            f"(expected: ns-{namespace}-bot-{bot_id}-session-<uuid>)."
        )
    session_uuid = '-'.join(match.groups())
    if normalize_index_name(provider, namespace, bot_id, session_uuid) != index_name:
        raise ValueError(
            f"Index name '{index_name}' does not match namespace '{namespace}', bot '{bot_id}' "
            f"and session UUID '{session_uuid}'; expected "
            f"'{normalize_index_name(provider, namespace, bot_id, session_uuid)}'."
        )
    return session_uuid


def assert_embedding_model_matches_existing_index(
    index_name: str, existing_metadata: dict, requested_model: Optional[str], logger
) -> None:
    """
    Append mode on an existing index: the chunks we are about to add must be embedded with the same model the
    index was created with. A different model embeds into an incompatible vector space, so the new vectors are
    incomparable with the existing ones and semantic search is silently corrupted. Compare the requested model
    against the index's stamped identity and refuse the run on mismatch.

    Unknown identity is non-blocking: if the index carries no embedding_model stamp
    or no model is requested, there is nothing to compare, so the run proceeds.
    """
    existing_model = existing_metadata.get('embedding_model')
    if existing_model and requested_model and existing_model != requested_model:
        raise ValueError(
            f"Embedding model mismatch on existing index: "
            f"the index was created with '{existing_model}', but the configuration requests "
            f"'{requested_model}'. Use the same embedding model, or "
            f"index into a new index."
        )

    logger.debug(
        f"Embedding model check passed for existing index '{index_name}' "
        f"(index model: {existing_model or 'unknown'}, requested: {requested_model or 'unknown'})."
    )


def main():
    start_time = datetime.now()
    formatted_datetime = start_time.strftime('%Y-%m-%d_%Hh%Mm%S')
    cli_args = docopt(__doc__, version='Run Vectorisation 1.0.0')
    logger = configure_logging(cli_args)

    index_name: str = ''
    session_uuid: str = ''
    documents_count: int = 0
    chunks_count: int = 0
    try:
        logger.info('Loading input data...')
        input_config = RunVectorisationInput.from_json_file(
            cli_args['--json-config-file']
        )
        logger.debug(f"\n{input_config.format()}")

        location = f"{input_config.bot.file_location}/{input_config.bot.namespace}-{input_config.bot.bot_id}"
        data_csv_file = f"{location}/input/{input_config.data_csv_file}"

        # The session id is the one the index name is built from. An imposed index name must carry a
        # valid (hyphenated) session UUID, otherwise it is refused.
        if input_config.document_index_name is None:
            session_uuid = str(uuid4())
        else:
            session_uuid = session_uuid_from_index_name(
                input_config.vector_store_setting.provider,
                input_config.bot.namespace,
                input_config.bot.bot_id,
                input_config.document_index_name,
            )

        logger.debug(
            f"Beginning indexation session {session_uuid} at '{formatted_datetime}'"
        )

        logger.debug(f"Read input CSV file {data_csv_file}")
        df = pd.read_csv(
            data_csv_file, delimiter='|', quotechar='"', header=0, dtype=str
        )
        # Replace NaN values with empty strings in all columns to avoid type issues
        df = df.fillna('')
        # Filter rows where 'text' is not empty or just whitespace
        df_filtered = df[df['text'].str.strip().astype(bool)]
        df_filtered_clone = copy.deepcopy(df_filtered)
        # Set 'source' column to None based on the `ignore_source` option
        if input_config.ignore_source:
            df_filtered['source'] = None
        else:
            # Replace any empty strings in 'source' with None
            df_filtered['source'] = df_filtered['source'].replace('', None)

        docs = [
            Document(
                page_content=str(row['text']),
                metadata={k: v for k, v in row.items() if k != 'text'},
            )
            for _, row in df_filtered.iterrows()
        ]
        documents_count = len(docs)

        # Add metadata to each document
        for doc, (_, row) in zip(docs, df_filtered_clone.iterrows()):
            doc.metadata['index_session_id'] = session_uuid
            doc.metadata['index_datetime'] = formatted_datetime
            doc.metadata['id'] = str(
                uuid4()
            )  # An uuid for the doc (will be used by TOCK)
            # Add source metadata regardless of ignore_source
            doc.metadata['reference'] = row['source']

        logger.debug(
            f"Split texts in {input_config.chunk_size} characters-sized chunks"
        )
        text_splitter = RecursiveCharacterTextSplitter(
            chunk_size=input_config.chunk_size
        )
        splitted_docs = text_splitter.split_documents(docs)
        for doc in splitted_docs:
            doc.page_content = f"```markdown\n{doc.page_content}\n```"

        # Add chunk id ('n/N') metadata to each chunk
        splitted_docs = generate_ids_for_each_chunks(splitted_docs)

        if input_config.append_doc_title_and_chunk:
            # Add title to text (for better semantic search)
            for doc in splitted_docs:
                # Add title to page_content
                if 'title' in doc.metadata:
                    title = doc.metadata['title']
                    doc.page_content = f"{title}\n\n{doc.page_content}"

        em_factory = get_em_factory(input_config.em_setting)

        index_name: Optional[str] = input_config.document_index_name
        if index_name is None:
            # generating index name
            index_name = normalize_index_name(
                input_config.vector_store_setting.provider,
                input_config.bot.namespace,
                input_config.bot.bot_id,
                session_uuid,
            )

        vector_store_factory = get_vector_store_factory(
            setting=input_config.vector_store_setting,
            index_name=index_name,
            embedding_function=em_factory.get_embedding_model(),
        )

        # Read the target index's contract metadata once, BEFORE get_vector_store (which would create the index).
        # None means the index does not exist yet, i.e. this run creates it.
        existing_metadata = vector_store_factory.read_index_metadata()

        if existing_metadata is not None:
            # Append mode: the index already exists with chunks embedded by a given model. Before adding anything,
            # make sure the requested embedding model is the one the index was stamped with — a mismatch would land
            # the new vectors in an incompatible space and silently corrupt the index. The index keeps its original
            # metadata, so nothing is stamped here.
            assert_embedding_model_matches_existing_index(
                vector_store_factory.index_name,
                existing_metadata,
                input_config.em_setting.model,
                logger,
            )
            vector_store = vector_store_factory.get_vector_store(async_mode=False)
        else:
            # Brand-new index: build the Tock contract metadata and hand it to get_vector_store so PGVector stamps it
            # atomically at creation (via get_or_create). schema_version marks the index as Tock-managed, and
            # embedding_model is the identity the append-mode check above relies on.
            provider = input_config.em_setting.provider
            contract_metadata = {
                'schema_version': 1,
                'created_at': datetime.now(timezone.utc).isoformat(),
                'origin': 'ingestion_script',
                'embedding_provider': getattr(provider, 'value', provider),
            }
            # Omit when unknown (e.g. Azure without an explicit model): an unknown identity is
            # non-blocking at usage, whereas a wrong one would be.
            if input_config.em_setting.model:
                contract_metadata['embedding_model'] = input_config.em_setting.model

            vector_store = vector_store_factory.get_vector_store(
                async_mode=False,
                collection_metadata=contract_metadata,
            )

        # Index all chunks in vector DB
        if input_config.embedding_max_chunks is not None:
            logger.debug(
                f"Limiting indexation to the first {input_config.embedding_max_chunks} chunks "
                f"(out of {len(splitted_docs)})"
            )
            splitted_docs = splitted_docs[: input_config.embedding_max_chunks]

        chunks_count = len(splitted_docs)
        for i in range(0, len(splitted_docs), input_config.embedding_bulk_size):
            vector_store.add_documents(
                documents=splitted_docs[i : i + input_config.embedding_bulk_size],
                bulk_size=input_config.embedding_bulk_size,
            )
            logger.debug(
                f"Vectorized chunks : {i + input_config.embedding_bulk_size} / {chunks_count}"
            )

        activity_status = StatusWithReason(status=ActivityStatus.COMPLETED)
    except Exception as e:
        full_exception_name = f"{type(e).__module__}.{type(e).__name__}"
        activity_status = StatusWithReason(
            status=ActivityStatus.FAILED, status_reason=f"{full_exception_name} : {e}"
        )
        logger.error(e, exc_info=True)

    output = RunVectorisationOutput(
        status=activity_status,
        index_name=index_name,
        session_uuid=session_uuid,
        chunks_count=chunks_count,
        items_count=documents_count,
        duration=datetime.now() - start_time,
        success_rate=100,
    )
    logger.debug(f"\n{output.format()}")

    if activity_status.status == ActivityStatus.FAILED:
        sys.exit(1)


if __name__ == '__main__':
    main()
