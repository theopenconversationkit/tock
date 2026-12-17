#   Copyright (C) 2024-2026 Credit Mutuel Arkea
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

from unittest.mock import patch

import pytest
from langchain_core.messages import AIMessage

from gen_ai_orchestrator.configurations.environment.settings import (
    application_settings,
)
from gen_ai_orchestrator.errors.exceptions.exceptions import (
    GenAIAuthenticationException,
    GenAIGuardCheckException,
    GenAIUnknownProviderSettingException,
)
from gen_ai_orchestrator.errors.exceptions.observability.observability_exceptions import (
    GenAIUnknownObservabilityProviderSettingException,
)
from gen_ai_orchestrator.errors.exceptions.vector_store.vector_store_exceptions import (
    GenAIUnknownVectorStoreProviderSettingException,
)
from gen_ai_orchestrator.models.document_compressor.awsbedrock.aws_bedrock_compressor_setting import (
    AwsBedrockCompressorSetting,
)
from gen_ai_orchestrator.models.document_compressor.bloomz.bloomz_compressor_setting import (
    BloomzCompressorSetting,
)
from gen_ai_orchestrator.models.document_compressor.document_compressor_provider import (
    DocumentCompressorProvider,
)
from gen_ai_orchestrator.models.em.awsbedrock.aws_bedrock_em_setting import (
    AwsBedrockEMSetting,
)
from gen_ai_orchestrator.models.em.azureopenai.azure_openai_em_setting import (
    AzureOpenAIEMSetting,
)
from gen_ai_orchestrator.models.em.bloomz.bloomz_em_setting import (
    BloomzEMSetting,
)
from gen_ai_orchestrator.models.em.em_provider import EMProvider
from gen_ai_orchestrator.models.em.openai.openai_em_setting import (
    OpenAIEMSetting,
)
from gen_ai_orchestrator.models.guardrail.guardrail_provider import (
    GuardrailProvider,
)
from gen_ai_orchestrator.models.llm.awsbedrock.aws_bedrock_llm_setting import (
    AwsBedrockLLMSetting,
)
from gen_ai_orchestrator.models.llm.azureopenai.azure_openai_llm_setting import (
    AzureOpenAILLMSetting,
)
from gen_ai_orchestrator.models.llm.fake_llm.fake_llm_setting import (
    FakeLLMSetting,
)
from gen_ai_orchestrator.models.llm.llm_provider import LLMProvider
from gen_ai_orchestrator.models.llm.openai.openai_llm_setting import (
    OpenAILLMSetting,
)
from gen_ai_orchestrator.models.observability.observability_provider import (
    ObservabilityProvider,
)
from gen_ai_orchestrator.models.observability.observability_type import (
    ObservabilitySetting,
)
from gen_ai_orchestrator.models.vector_stores.open_search.open_search_setting import (
    OpenSearchVectorStoreSetting,
)
from gen_ai_orchestrator.models.vector_stores.pgvector.pgvector_setting import (
    PGVectorStoreSetting,
)
from gen_ai_orchestrator.services.langchain.factories.callback_handlers.langfuse_callback_handler_factory import (
    LangfuseCallbackHandlerFactory,
)
from gen_ai_orchestrator.services.langchain.factories.document_compressor.aws_bedrock_compressor_factory import (
    AwsBedrockCompressorFactory,
)
from gen_ai_orchestrator.services.langchain.factories.document_compressor.bloomz_compressor_factory import (
    BloomzCompressorFactory,
)
from gen_ai_orchestrator.services.langchain.factories.em.aws_bedrock_em_factory import (
    AwsBedrockEMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.em.azure_openai_em_factory import (
    AzureOpenAIEMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.em.bloomz_em_factory import (
    BloomzEMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.em.openai_em_factory import (
    OpenAIEMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.guardrail.bloomz_guardrail_factory import (
    BloomzGuardrailFactory,
    BloomzGuardrailSetting,
)
from gen_ai_orchestrator.services.langchain.factories.langchain_factory import (
    get_callback_handler_factory,
    get_compressor_factory,
    get_em_factory,
    get_guardrail_factory,
    get_llm_factory,
    get_vector_store_factory,
)
from gen_ai_orchestrator.services.langchain.factories.llm.aws_bedrock_llm_factory import (
    AwsBedrockLLMFactory,
    _check_guardrail_intervention,
)
from gen_ai_orchestrator.services.langchain.factories.llm.azure_openai_llm_factory import (
    AzureOpenAILLMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.llm.fake_llm_factory import (
    FakeLLMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.llm.openai_llm_factory import (
    OpenAILLMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.vector_stores.open_search_factory import (
    OpenSearchFactory,
)
from gen_ai_orchestrator.services.langchain.factories.vector_stores.pgvector_factory import (
    PGVectorFactory,
)


def test_get_unknown_llm_factory():
    with pytest.raises(GenAIUnknownProviderSettingException):
        get_llm_factory(setting='settings with incorrect type')


def test_get_open_ai_llm_factory():
    open_ai = get_llm_factory(
        setting=OpenAILLMSetting(
            **{
                'provider': 'OpenAI',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'model': 'model',
                'temperature': '0',
            }
        )
    )
    assert open_ai.setting.provider == LLMProvider.OPEN_AI
    assert open_ai.setting.reasoning_effort is None
    assert isinstance(open_ai, OpenAILLMFactory)


def test_get_open_ai_llm_factory_with_reasoning_effort():
    open_ai = get_llm_factory(
        setting=OpenAILLMSetting(
            **{
                'provider': 'OpenAI',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'model': 'model',
                'temperature': '0',
                'reasoning_effort': 'high',
            }
        )
    )
    assert open_ai.setting.provider == LLMProvider.OPEN_AI
    assert open_ai.setting.reasoning_effort == 'high'
    assert isinstance(open_ai, OpenAILLMFactory)


def test_get_azure_open_ai_llm_factory():
    azure_open_ai = get_llm_factory(
        setting=AzureOpenAILLMSetting(
            **{
                'provider': 'AzureOpenAIService',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'deployment_name': 'deployment_name',
                'model': 'gpt-4o',
                'api_base': 'https://doc.tock.ai/tock',
                'api_version': 'version',
                'temperature': '0',
            }
        )
    )
    assert azure_open_ai.setting.provider == LLMProvider.AZURE_OPEN_AI_SERVICE
    assert azure_open_ai.setting.reasoning_effort is None
    assert isinstance(azure_open_ai, AzureOpenAILLMFactory)


def test_get_azure_open_ai_llm_factory_with_reasoning_effort():
    azure_open_ai = get_llm_factory(
        setting=AzureOpenAILLMSetting(
            **{
                'provider': 'AzureOpenAIService',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'deployment_name': 'deployment_name',
                'model': 'gpt-4o',
                'api_base': 'https://doc.tock.ai/tock',
                'api_version': 'version',
                'temperature': '0',
                'reasoning_effort': 'medium',
            }
        )
    )
    assert azure_open_ai.setting.provider == LLMProvider.AZURE_OPEN_AI_SERVICE
    assert azure_open_ai.setting.reasoning_effort == 'medium'
    assert isinstance(azure_open_ai, AzureOpenAILLMFactory)


def test_get_fake_llm_factory():
    fake_llm = get_llm_factory(
        setting=FakeLLMSetting(
            **{
                'provider': 'FakeLLM',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'temperature': '0',
                'responses': ['1. vanilla\n2. chocolate\n3. strawberry'],
            }
        )
    )
    assert fake_llm.setting.provider == LLMProvider.FAKE_LLM
    assert isinstance(fake_llm, FakeLLMFactory)


def test_get_aws_bedrock_llm_factory():
    aws_bedrock = get_llm_factory(
        setting=AwsBedrockLLMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'anthropic.claude-3-5-sonnet-20240620-v1:0',
                'temperature': '0',
            }
        )
    )
    assert aws_bedrock.setting.provider == LLMProvider.AWS_BEDROCK
    assert isinstance(aws_bedrock, AwsBedrockLLMFactory)


def test_get_aws_bedrock_language_model_fails_when_credentials_profile_name_is_missing(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', None
    )
    aws_bedrock = get_llm_factory(
        setting=AwsBedrockLLMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'anthropic.claude-3-5-sonnet-20240620-v1:0',
                'temperature': '0',
            }
        )
    )
    with pytest.raises(GenAIAuthenticationException):
        aws_bedrock.get_language_model()


def test_get_aws_bedrock_language_model_succeeds_when_credentials_profile_name_is_set(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', 'my-aws-profile'
    )
    aws_bedrock = get_llm_factory(
        setting=AwsBedrockLLMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'anthropic.claude-3-5-sonnet-20240620-v1:0',
                'temperature': '0',
            }
        )
    )
    with patch(
        'gen_ai_orchestrator.services.langchain.factories.llm.aws_bedrock_llm_factory.ChatBedrockConverse'
    ) as mock_chat_bedrock_converse:
        aws_bedrock.get_language_model()
        mock_chat_bedrock_converse.assert_called_once_with(
            model='anthropic.claude-3-5-sonnet-20240620-v1:0',
            credentials_profile_name='my-aws-profile',
            temperature=0.0,
            guardrails=None,
        )


def test_get_aws_bedrock_language_model_succeeds_when_default_profile_is_allowed(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', None
    )
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_allow_default_profile', True
    )
    aws_bedrock = get_llm_factory(
        setting=AwsBedrockLLMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'anthropic.claude-3-5-sonnet-20240620-v1:0',
                'temperature': '0',
            }
        )
    )
    with patch(
        'gen_ai_orchestrator.services.langchain.factories.llm.aws_bedrock_llm_factory.ChatBedrockConverse'
    ) as mock_chat_bedrock_converse:
        aws_bedrock.get_language_model()
        mock_chat_bedrock_converse.assert_called_once_with(
            model='anthropic.claude-3-5-sonnet-20240620-v1:0',
            credentials_profile_name=None,
            temperature=0.0,
            guardrails=None,
        )


def test_get_aws_bedrock_language_model_applies_guardrail_config_when_configured(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', 'my-aws-profile'
    )
    aws_bedrock = get_llm_factory(
        setting=AwsBedrockLLMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'anthropic.claude-3-5-sonnet-20240620-v1:0',
                'temperature': '0',
                'guardrail_id': 'gr-12345',
                'guardrail_version': 'DRAFT',
                'guardrail_trace': True,
            }
        )
    )
    with patch(
        'gen_ai_orchestrator.services.langchain.factories.llm.aws_bedrock_llm_factory.ChatBedrockConverse'
    ) as mock_chat_bedrock_converse:
        aws_bedrock.get_language_model()
        mock_chat_bedrock_converse.assert_called_once_with(
            model='anthropic.claude-3-5-sonnet-20240620-v1:0',
            credentials_profile_name='my-aws-profile',
            temperature=0.0,
            guardrails={
                'guardrailIdentifier': 'gr-12345',
                'guardrailVersion': 'DRAFT',
                'trace': 'enabled',
            },
        )


def test_get_aws_bedrock_language_model_omits_guardrail_config_when_not_configured(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', 'my-aws-profile'
    )
    aws_bedrock = get_llm_factory(
        setting=AwsBedrockLLMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'anthropic.claude-3-5-sonnet-20240620-v1:0',
                'temperature': '0',
            }
        )
    )
    with patch(
        'gen_ai_orchestrator.services.langchain.factories.llm.aws_bedrock_llm_factory.ChatBedrockConverse'
    ) as mock_chat_bedrock_converse:
        aws_bedrock.get_language_model()
        mock_chat_bedrock_converse.assert_called_once_with(
            model='anthropic.claude-3-5-sonnet-20240620-v1:0',
            credentials_profile_name='my-aws-profile',
            temperature=0.0,
            guardrails=None,
        )


def test_check_guardrail_intervention_raises_when_guardrail_intervened():
    message = AIMessage(
        content='',
        response_metadata={
            'stopReason': 'guardrail_intervened',
            'trace': {
                'guardrail': {'actionReason': 'Blocked topic detected'},
            },
        },
    )
    with pytest.raises(GenAIGuardCheckException):
        _check_guardrail_intervention(message)


def test_check_guardrail_intervention_raises_with_generic_cause_when_no_trace():
    message = AIMessage(
        content='',
        response_metadata={'stopReason': 'guardrail_intervened'},
    )
    with pytest.raises(GenAIGuardCheckException):
        _check_guardrail_intervention(message)


def test_check_guardrail_intervention_passes_through_when_no_intervention():
    message = AIMessage(
        content='Hello!',
        response_metadata={'stopReason': 'end_turn'},
    )
    result = _check_guardrail_intervention(message)
    assert result is message


def test_get_unknown_em_factory():
    with pytest.raises(GenAIUnknownProviderSettingException):
        get_em_factory(setting='settings with incorrect type')


def test_get_open_ai_em_factory():
    open_ai = get_em_factory(
        setting=OpenAIEMSetting(
            **{
                'provider': 'OpenAI',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'model': 'model',
            }
        )
    )
    assert open_ai.setting.provider == EMProvider.OPEN_AI
    assert isinstance(open_ai, OpenAIEMFactory)


def test_get_azure_open_ai_em_factory():
    azure_open_ai = get_em_factory(
        setting=AzureOpenAIEMSetting(
            **{
                'provider': 'AzureOpenAIService',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'deployment_name': 'deployment_name',
                'model': 'text-embedding-ada-002',
                'api_base': 'https://doc.tock.ai/tock',
                'api_version': 'version',
            }
        )
    )
    assert azure_open_ai.setting.provider == EMProvider.AZURE_OPEN_AI_SERVICE
    assert isinstance(azure_open_ai, AzureOpenAIEMFactory)


_OPEN_AI_EM_SETTING = {
    'provider': 'OpenAI',
    'api_key': {'type': 'Raw', 'secret': 'ab7***************************A1IV4B'},
    'model': 'bge-m3',
    'base_url': 'http://litellm:4000/v1',
}
_AZURE_OPEN_AI_EM_SETTING = {
    'provider': 'AzureOpenAIService',
    'api_key': {'type': 'Raw', 'secret': 'ab7***************************A1IV4B'},
    'deployment_name': 'deployment_name',
    'api_base': 'https://doc.tock.ai/tock',
    'api_version': 'version',
}


@pytest.mark.parametrize(
    'setting_class,setting',
    [
        (OpenAIEMSetting, _OPEN_AI_EM_SETTING),
        (AzureOpenAIEMSetting, _AZURE_OPEN_AI_EM_SETTING),
    ],
)
def test_open_ai_embedding_model_checks_ctx_length_by_default(setting_class, setting):
    """Without the setting, the OpenAI tiktoken tokenization is kept, as before."""
    em_setting = setting_class(**setting)
    assert em_setting.check_embedding_ctx_length is True
    embedding_model = get_em_factory(setting=em_setting).get_embedding_model()
    assert embedding_model.check_embedding_ctx_length is True


@pytest.mark.parametrize(
    'setting_class,setting',
    [
        (OpenAIEMSetting, _OPEN_AI_EM_SETTING),
        (AzureOpenAIEMSetting, _AZURE_OPEN_AI_EM_SETTING),
    ],
)
def test_open_ai_embedding_model_without_ctx_length_check(setting_class, setting):
    """A non-OpenAI model behind an OpenAI compatible API must receive the texts, not tiktoken token ids."""
    em_setting = setting_class(**{**setting, 'check_embedding_ctx_length': False})
    embedding_model = get_em_factory(setting=em_setting).get_embedding_model()
    assert embedding_model.check_embedding_ctx_length is False


def test_get_bloomz_em_factory():
    bloomz = get_em_factory(
        setting=BloomzEMSetting(
            **{
                'provider': 'Bloomz',
                'api_base': 'https://exemple.apibase',
                'pooling': 'last',
            }
        )
    )
    assert bloomz.setting.provider == EMProvider.BLOOMZ
    assert isinstance(bloomz, BloomzEMFactory)


def test_get_aws_bedrock_em_factory():
    aws_bedrock = get_em_factory(
        setting=AwsBedrockEMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'amazon.titan-embed-text-v2:0',
            }
        )
    )
    assert aws_bedrock.setting.provider == EMProvider.AWS_BEDROCK
    assert isinstance(aws_bedrock, AwsBedrockEMFactory)


def test_get_aws_bedrock_embedding_model_fails_when_credentials_profile_name_is_missing(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', None
    )
    aws_bedrock = get_em_factory(
        setting=AwsBedrockEMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'amazon.titan-embed-text-v2:0',
            }
        )
    )
    with pytest.raises(GenAIAuthenticationException):
        aws_bedrock.get_embedding_model()


def test_get_aws_bedrock_embedding_model_succeeds_when_credentials_profile_name_is_set(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', 'my-aws-profile'
    )
    aws_bedrock = get_em_factory(
        setting=AwsBedrockEMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'amazon.titan-embed-text-v2:0',
            }
        )
    )
    with patch(
        'gen_ai_orchestrator.services.langchain.factories.em.aws_bedrock_em_factory.BedrockEmbeddings'
    ) as mock_bedrock_embeddings:
        aws_bedrock.get_embedding_model()
        mock_bedrock_embeddings.assert_called_once_with(
            model_id='amazon.titan-embed-text-v2:0',
            credentials_profile_name='my-aws-profile',
        )


def test_get_aws_bedrock_embedding_model_succeeds_when_default_profile_is_allowed(
    monkeypatch,
):
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_profile_name', None
    )
    monkeypatch.setattr(
        application_settings, 'aws_bedrock_credentials_allow_default_profile', True
    )
    aws_bedrock = get_em_factory(
        setting=AwsBedrockEMSetting(
            **{
                'provider': 'AwsBedrock',
                'model': 'amazon.titan-embed-text-v2:0',
            }
        )
    )
    with patch(
        'gen_ai_orchestrator.services.langchain.factories.em.aws_bedrock_em_factory.BedrockEmbeddings'
    ) as mock_bedrock_embeddings:
        aws_bedrock.get_embedding_model()
        mock_bedrock_embeddings.assert_called_once_with(
            model_id='amazon.titan-embed-text-v2:0',
            credentials_profile_name=None,
        )


def test_get_open_search_vector_store_factory():
    em_factory = get_em_factory(
        setting=OpenAIEMSetting(
            **{
                'provider': 'OpenAI',
                'api_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'model': 'model',
            }
        )
    )
    open_search = get_vector_store_factory(
        setting=OpenSearchVectorStoreSetting(
            **{
                'provider': 'OpenSearch',
                'host': 'localhost',
                'port': 9200,
                'password': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'username': 'admin',
            }
        ),
        index_name='my-index-name',
        embedding_function=em_factory.get_embedding_model(),
    )
    pgvector = get_vector_store_factory(
        setting=PGVectorStoreSetting(
            **{
                'provider': 'PGVector',
                'host': 'localhost',
                'port': 5432,
                'password': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'username': 'postgres',
                'database': 'postgres',
            }
        ),
        index_name='my-index-name',
        embedding_function=em_factory.get_embedding_model(),
    )
    assert isinstance(open_search, OpenSearchFactory)
    assert isinstance(pgvector, PGVectorFactory)


def test_get_unknown_vector_store_factory():
    with pytest.raises(GenAIUnknownVectorStoreProviderSettingException):
        get_vector_store_factory(
            setting='an incorrect vector store provider',
            index_name=None,
            embedding_function=None,
        )


def test_get_unknown_observability_factory():
    with pytest.raises(GenAIUnknownObservabilityProviderSettingException):
        get_callback_handler_factory(setting='settings with incorrect type')


def test_get_langfuse_observability_factory():
    langfuse_factory = get_callback_handler_factory(
        setting=ObservabilitySetting(
            **{
                'provider': 'Langfuse',
                'secret_key': {
                    'type': 'Raw',
                    'secret': 'ab7***************************A1IV4B',
                },
                'public_key': 'df41*********f',
                'url': 'https://myServer:3000',
            }
        )
    )
    assert langfuse_factory.setting.provider == ObservabilityProvider.LANGFUSE
    assert isinstance(langfuse_factory, LangfuseCallbackHandlerFactory)


def test_get_bloomz_guardrail_factory():
    guardrail = get_guardrail_factory(
        setting=BloomzGuardrailSetting(
            provider='BloomzGuardrail', api_base='http://guardrail.com', max_score=0.6
        )
    )

    assert guardrail.setting.provider == GuardrailProvider.BLOOMZ
    assert isinstance(guardrail, BloomzGuardrailFactory)


def test_get_bloomz_compressor_factory():
    compressor = get_compressor_factory(
        setting=BloomzCompressorSetting(
            provider='BloomzRerank',
            min_score=0.5,
            endpoint='http://localhost:8082',
            max_documents=25,
            label='label',
        )
    )

    assert compressor.setting.provider == DocumentCompressorProvider.BLOOMZ
    assert isinstance(compressor, BloomzCompressorFactory)


def test_get_aws_bedrock_compressor_factory():
    compressor = get_compressor_factory(
        setting=AwsBedrockCompressorSetting(
            provider='AwsBedrockRerank',
            min_score=0.5,
            max_documents=25,
            model_arn='arn:aws:bedrock:us-west-2::foundation-model/amazon.rerank-v1:0',
        )
    )

    assert compressor.setting.provider == DocumentCompressorProvider.AWS_BEDROCK
    assert isinstance(compressor, AwsBedrockCompressorFactory)
