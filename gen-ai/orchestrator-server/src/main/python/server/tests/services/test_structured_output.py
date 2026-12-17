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
"""Module for RAG Models"""
from unittest.mock import MagicMock, patch

import pytest
from langchain_core.exceptions import OutputParserException
from langchain_core.language_models.fake_chat_models import FakeListChatModel
from openai import ContentFilterFinishReasonError, LengthFinishReasonError

from gen_ai_orchestrator.errors.exceptions.ai_provider.ai_provider_exceptions import (
    AIProviderAPIErrorException,
)
from gen_ai_orchestrator.errors.handlers.openai.openai_exception_handler import (
    _translate_openai_error,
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
    ChunkInfos,
    LLMAnswer,
    LLMCondensedQuestion,
)
from gen_ai_orchestrator.services.langchain import rag_chain
from gen_ai_orchestrator.services.langchain import rag_chain_builder as b
from gen_ai_orchestrator.services.langchain.factories.llm.azure_openai_llm_factory import (
    AzureOpenAILLMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.llm.llm_factory import (
    LangChainLLMFactory,
)
from gen_ai_orchestrator.services.langchain.factories.llm.openai_llm_factory import (
    OpenAILLMFactory,
)


def _make(exc):
    if exc is LengthFinishReasonError:
        return exc(completion=MagicMock())
    return exc()


MODELS = [CondensedQuestionOutput, AnswerOutput, ExplainableAnswerOutput]
FORBIDDEN = {'minLength', 'maxLength', 'pattern', 'format', 'minimum', 'maximum', 'default'}


def _objects(node):
    if isinstance(node, dict):
        if node.get('type') == 'object' or 'properties' in node:
            yield node
        for v in node.values():
            yield from _objects(v)
    elif isinstance(node, list):
        for v in node:
            yield from _objects(v)


def _keys(node):
    if isinstance(node, dict):
        for k, v in node.items():
            yield k
            yield from _keys(v)
    elif isinstance(node, list):
        for v in node:
            yield from _keys(v)


@pytest.mark.parametrize('model', MODELS)
def test_schema_respects_strict_mode(model):
    schema = strict_json_schema(model)
    objects = list(_objects(schema))
    assert objects
    for obj in objects:
        assert obj['additionalProperties'] is False
        assert set(obj['required']) == set(obj['properties'])
    assert not FORBIDDEN & set(_keys(schema.get('properties', {}))) - {'title'}


def test_strict_models_stay_aligned_with_the_api_contract():
    assert set(CondensedQuestionOutput.model_fields) <= set(LLMCondensedQuestion.model_fields)
    assert set(ExplainableAnswerOutput.model_fields) <= set(LLMAnswer.model_fields)
    assert set(AnswerOutput.model_fields) <= set(LLMAnswer.model_fields)
    usage = ExplainableAnswerOutput.model_fields['context_usage'].annotation.__args__[0]
    assert set(usage.model_fields) <= set(ChunkInfos.model_fields)
    assert 'display_answer' not in AnswerOutput.model_fields


@pytest.mark.parametrize('factory_cls', [AzureOpenAILLMFactory, OpenAILLMFactory])
def test_openai_factories_bind_a_strict_json_schema(factory_cls):
    factory = factory_cls.model_construct(setting=MagicMock())
    with patch.object(
        factory_cls, 'get_language_model', return_value=FakeListChatModel(responses=['x'])
    ):
        llm = factory.get_structured_language_model('Answer', {'type': 'object'})
    fmt = llm.kwargs['response_format']
    assert fmt['type'] == 'json_schema'
    assert fmt['json_schema'] == {
        'name': 'Answer',
        'strict': True,
        'schema': {'type': 'object'},
    }


def test_default_factory_leaves_the_llm_unchanged():
    fake = FakeListChatModel(responses=['x'])

    class _Factory(LangChainLLMFactory):
        def get_language_model(self):
            return fake

    assert _Factory.model_construct(setting=MagicMock()).get_structured_language_model('a', {}) is fake


def _factory(structured='STRUCTURED'):
    factory = MagicMock()
    factory.get_language_model.return_value = 'PLAIN'
    factory.get_structured_language_model.return_value = structured
    return factory


def _prompt(inputs=None):
    return PromptTemplate(formatter=PromptFormatter.JINJA2, template='t', inputs=inputs or {})


def test_condensing_llm_is_structured():
    factory = _factory()
    with patch.object(b, 'get_llm_factory', return_value=factory):
        assert b.get_condensing_llm(MagicMock()) == 'STRUCTURED'
    assert factory.get_structured_language_model.call_args[0][0] == 'CondensedQuestion'


@pytest.mark.parametrize(
    'inputs,name', [({}, 'Answer'), ({'explainability': True}, 'ExplainableAnswer')]
)
def test_answering_llm_picks_the_schema(inputs, name):
    factory = _factory()
    with patch.object(b, 'get_llm_factory', return_value=factory):
        assert b.get_answering_llm(MagicMock(), _prompt(inputs)) == 'STRUCTURED'
    assert factory.get_structured_language_model.call_args[0][0] == name


@pytest.mark.asyncio
@pytest.mark.parametrize('exc', [LengthFinishReasonError, ContentFilterFinishReasonError])
async def test_condensation_falls_back_on_truncated_or_filtered_output(exc):
    class _Raising(FakeListChatModel):
        def _generate(self, *args, **kwargs):
            raise _make(exc)

    chain = b.build_question_condensation_chain(_Raising(responses=['x']), _prompt())
    result = await chain.ainvoke({'question': 'Q ?', 'chat_history': []})
    assert result == {'condensed_question': 'Q ?', 'key_words': []}


@pytest.mark.parametrize('exc_cls', [LengthFinishReasonError, ContentFilterFinishReasonError])
def test_openai_handler_maps_sdk_finish_errors(exc_cls):
    with pytest.raises(AIProviderAPIErrorException):
        _translate_openai_error(_make(exc_cls), 'OpenAI')


def test_unusable_answering_output_raises_a_clear_error():
    with pytest.raises(AIProviderAPIErrorException):
        with rag_chain._answer_output_errors():
            raise OutputParserException('not json')
