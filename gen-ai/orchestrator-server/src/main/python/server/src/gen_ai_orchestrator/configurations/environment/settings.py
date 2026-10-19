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
"""
This module manages the initialization of application settings, based on environment variables.
The default Vector Store credentials are configured directly on environment,
or retrieved from the Secret Manager Provider if the vector_store_credentials_secret_name is set.
"""

import logging
from enum import Enum, unique
from typing import Optional

from path import Path
from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

from gen_ai_orchestrator.models.vector_stores.vector_store_provider import (
    VectorStoreProvider,
)
from gen_ai_orchestrator.utils.secret_manager.secret_manager_provider import (
    SecretManagerProvider,
)

logger = logging.getLogger(__name__)


@unique
class _Environment(str, Enum):
    """Enumeration to list environment type"""

    DEV = 'DEV'
    PROD = 'PROD'


class _Settings(BaseSettings):
    """Application class for settings, allowing values to be overridden by environment variables."""

    model_config = SettingsConfigDict(
        env_prefix='tock_gen_ai_orchestrator_', case_sensitive=True
    )

    application_environment: _Environment = _Environment.DEV
    application_logging_config_ini: str = (
        Path(__file__).dirname() + '/../logging/config.ini'
    )
    """Request timeout: set the maximum time (in seconds) for the request to be completed."""
    llm_provider_timeout: int = 30
    llm_provider_max_retries: int = 0
    """Max retries when the LLM provider answers 429 (Too Many Requests),
    after waiting the delay given by its Retry-After header."""
    llm_rate_limit_max_retries: int = 3
    """Max wait (in seconds) accepted for a 429 retry; above it, the error is raised."""
    llm_rate_limit_max_wait: float = 60.0
    """ Enable or not the rate limit for the LLM call"""
    llm_rate_limits: bool = False
    em_provider_timeout: int = 4
    compressor_provider_timeout: int = 7
    compressor_vllm_max_input_tokens: int = 8192
    """Maximum input length (query + document) in tokens accepted by the vLLM
    reranking model. Must match the --max-model-len actually used by the vLLM
    server (8192 is the limit of Alibaba-NLP/gte-multilingual-reranker-base).
    Oversized documents are split into windows scored separately."""
    rag_document_max_chars: int = 20000
    """Maximum length (in characters) of a retrieved document's content sent to the
    answering LLM. Longer documents are truncated, flagged in their metadata and
    logged. Set to 0 to disable truncation.
    This is a threshold, not a strict bound on the final content: the last word is
    completed (up to `rag_document_truncation_word_completion_chars` more characters)
    and a short marker is appended, so a truncated document ends up slightly longer.
    The 20000 default is roughly 5000 to 7000 tokens for ordinary text: well under LLM
    context limits, while letting legitimately long tables through. Dense content
    (tables, base64, non-Latin text) yields more tokens per character."""
    rag_document_truncation_word_completion_chars: int = 100
    """Maximum number of characters added past `rag_document_max_chars` to complete the
    last word of a truncated document. Bounds the cut for content without whitespace."""

    vector_store_provider: Optional[VectorStoreProvider] = (
        VectorStoreProvider.PGVECTOR
    )
    vector_store_host: Optional[str] = 'localhost'
    vector_store_port: Optional[str] = '5432'
    vector_store_user: Optional[str] = 'postgres'
    vector_store_pwd: Optional[str] = 'ChangeMe'
    vector_store_database: Optional[str] = 'postgres'  # Only if necessary. Example: PGVector
    vector_store_secret_manager_provider: Optional[SecretManagerProvider] = None
    vector_store_credentials_secret_name: Optional[str] = None
    """Request timeout: set the maximum time (in seconds) for the request to be completed."""
    vector_store_timeout: int = 4
    """Maximum number of documents to be retrieved from the Vector Store"""
    vector_store_test_max_docs_retrieved: int = 4
    vector_store_test_query: str = 'Any definition'

    db_pool_size: int = 10
    db_max_overflow: int = 5
    db_pool_timeout: int = 30
    db_pool_recycle: int = 3600
    """Any connection lasting longer than 3600 seconds will be closed and reestablished."""

    """Observability Setting"""
    observability_provider_max_retries: int = 0
    """Request timeout (in seconds)."""
    observability_provider_timeout: int = 3

    """GCP"""
    # GCP project ID used for GCP Secrets
    gcp_project_id: Optional[str] = Field(alias='tock_gcp_project_id', default=None)

    """AWS Bedrock"""
    # The name of the AWS profile to use to resolve credentials from the default AWS
    # credential chain (environment variables, shared credentials/config file, or an
    # IAM role). If not set, the default profile/credential resolution order is used.
    aws_bedrock_credentials_profile_name: Optional[str] = None
    # Whether to allow falling back to the default AWS credential chain (e.g. IRSA,
    # instance profile, environment variables) when aws_bedrock_credentials_profile_name
    # is not set. Defaults to False, so requests fail fast when no profile is configured.
    aws_bedrock_credentials_allow_default_profile: bool = False


application_settings = _Settings()
is_prod_environment = _Environment.PROD == application_settings.application_environment
