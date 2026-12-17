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
#   Copyright (C) 2023-2026 Credit Mutuel Arkea
#
#   Licensed under the Apache License, Version 2.0 (the "License");
#   you may not use this file except in compliance with the License.
#   You may obtain a copy of the License at
#
#       http://www.apache.org/licenses/LICENSE-2.0
#
#   Unless required by applicable law or agreed to in writing, software
#   distributed under the License is distributed on an "AS IS" BASIS,
#   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#   See the License for the specific language governing permissions and
#   limitations under the License.
#
import json
from unittest.mock import patch

import pytest
from langchain_core.callbacks import BaseCallbackHandler
from langchain_core.language_models.fake_chat_models import FakeListChatModel
from langchain_core.messages import AIMessage, HumanMessage
from langchain_core.prompt_values import ChatPromptValue, StringPromptValue

from gen_ai_orchestrator.models.prompt.prompt_formatter import PromptFormatter
from gen_ai_orchestrator.models.prompt.prompt_template import PromptTemplate
from gen_ai_orchestrator.services.langchain.callbacks.rag_callback_handler import (
    RAGCallbackHandler,
)
from gen_ai_orchestrator.services.langchain.rag_chain_builder import (
    build_question_condensation_chain,
)
from gen_ai_orchestrator.services.langchain.rag_response_builder import (
    _condensation_outcome,
)
from gen_ai_orchestrator.services.vector_store_inspection.vector_store_inspection_service import (
    PromptCaptureHandler,
)

GOOD = json.dumps({'condensed_question': 'Q condensee', 'key_words': ['a', 'b']})
HISTORY = [HumanMessage('bonjour'), AIMessage('salut')]
INPUT = {'question': 'Et sur 15 ans ?', 'chat_history': HISTORY}

JINJA_INLINE = 'H: {{ chat_history }}\nQ: {{ question }}'
FSTRING_INLINE = 'H: {chat_history}\nQ: {question}'


class _MessageSpy(BaseCallbackHandler):
    def __init__(self):
        self.messages = None

    def on_chat_model_start(self, serialized, messages, **kwargs):
        self.messages = messages[0]


def _prompt(template, formatter=PromptFormatter.JINJA2):
    return PromptTemplate(formatter=formatter, template=template, inputs={})


async def _run(template, formatter, response=GOOD, chat_input=None):
    spy = _MessageSpy()
    chain = build_question_condensation_chain(
        FakeListChatModel(responses=[response]), _prompt(template, formatter)
    )
    result = await chain.ainvoke(chat_input or INPUT, config={'callbacks': [spy]})
    return result, spy.messages


@pytest.mark.asyncio
async def test_legacy_mode_sends_system_history_and_question():
    result, messages = await _run('Condense.', PromptFormatter.JINJA2)
    assert [m.type for m in messages] == ['system', 'human', 'ai', 'human']
    assert messages[-1].content == 'Et sur 15 ans ?'
    assert result == {'condensed_question': 'Q condensee', 'key_words': ['a', 'b']}


@pytest.mark.asyncio
@pytest.mark.parametrize(
    'template,formatter',
    [
        (JINJA_INLINE, PromptFormatter.JINJA2),
        (FSTRING_INLINE, PromptFormatter.F_STRING),
    ],
)
async def test_inline_mode_sends_one_human_message(template, formatter):
    _, messages = await _run(template, formatter)
    assert len(messages) == 1 and messages[0].type == 'human'
    assert 'Q: Et sur 15 ans ?' in messages[0].content
    assert '"user": "bonjour"' in messages[0].content
    assert '"assistant": "salut"' in messages[0].content


@pytest.mark.asyncio
async def test_inline_mode_keeps_runtime_inputs():
    """Extra chain inputs (e.g. ``locale``) must reach an inline template."""
    _, messages = await _run(
        'L: {{ locale }} H: {{ chat_history }} Q: {{ question }}',
        PromptFormatter.JINJA2,
        chat_input={**INPUT, 'locale': 'French'},
    )
    assert len(messages) == 1
    assert messages[0].content.startswith('L: French H: ')
    assert 'Q: Et sur 15 ans ?' in messages[0].content


@pytest.mark.asyncio
async def test_inline_mode_empty_history_renders_empty_list():
    _, messages = await _run(
        JINJA_INLINE,
        PromptFormatter.JINJA2,
        chat_input={'question': 'q', 'chat_history': []},
    )
    assert messages[0].content.startswith('H: []')


@pytest.mark.asyncio
@pytest.mark.parametrize(
    'template,formatter',
    [
        ('H: {{ chat_history }}', PromptFormatter.JINJA2),
        ('Q: {{ question }}', PromptFormatter.JINJA2),
        ('H: {chat_history}', PromptFormatter.F_STRING),
    ],
)
async def test_single_variable_template_stays_legacy(template, formatter):
    _, messages = await _run(template, formatter)
    assert [m.type for m in messages] == ['system', 'human', 'ai', 'human']


@pytest.mark.asyncio
@pytest.mark.parametrize(
    'template,formatter',
    [
        ('Condense.', PromptFormatter.JINJA2),
        (JINJA_INLINE, PromptFormatter.JINJA2),
    ],
)
@pytest.mark.parametrize(
    'raw',
    [
        'Une reponse en prose.',
        '"just a string"',
        '["a", "b"]',
        '{"key_words": ["a"]}',
        '{"condensed_question": "   ", "key_words": ["a"]}',
        '{"condensed_question": 3}',
    ],
)
async def test_bad_output_triggers_fallback(template, formatter, raw):
    with patch(
        'gen_ai_orchestrator.services.langchain.rag_chain_builder.logger'
    ) as logger:
        result, _ = await _run(template, formatter, response=raw)
    assert result == {'condensed_question': 'Et sur 15 ans ?', 'key_words': []}
    assert 'Question condensation failed' in logger.warning.call_args[0][0]


@pytest.mark.asyncio
@pytest.mark.parametrize(
    'raw,expected',
    [
        ('{"condensed_question": "Q"}', []),
        ('{"condensed_question": "Q", "key_words": [" ", ""]}', []),
        ('{"condensed_question": "Q", "key_words": [" a ", 1, "b"]}', ['a', 'b']),
        ('{"condensed_question": "Q", "key_words": "oops"}', []),
    ],
)
async def test_key_words_are_normalized(raw, expected):
    result, _ = await _run('Condense.', PromptFormatter.JINJA2, response=raw)
    assert result == {'condensed_question': 'Q', 'key_words': expected}


@pytest.mark.asyncio
@pytest.mark.parametrize(
    'template,formatter,prompt_type',
    [
        ('Condense.', PromptFormatter.JINJA2, ChatPromptValue),
        (JINJA_INLINE, PromptFormatter.JINJA2, StringPromptValue),
    ],
)
async def test_prompt_capture_in_both_modes(template, formatter, prompt_type):
    rag, inspect = RAGCallbackHandler(), PromptCaptureHandler()
    chain = build_question_condensation_chain(
        FakeListChatModel(responses=[GOOD]), _prompt(template, formatter)
    )
    await chain.ainvoke(INPUT, config={'callbacks': [rag, inspect]})
    assert rag.records['chat_prompt']
    assert rag.records['rag_prompt'] is None
    assert inspect.prompt
    if prompt_type is StringPromptValue:
        assert 'Q: Et sur 15 ans ?' in rag.records['chat_prompt']
        assert rag.records['chat_prompt'] == inspect.prompt


def test_condensation_outcome_status():
    used, status = _condensation_outcome(GOOD, 'Q condensee', ['a', 'b'])
    assert status == 'ok' and used.condensed_question == 'Q condensee'
    assert _condensation_outcome(GOOD, 'Q condensee', ['a'])[1] == 'normalized'
    used, status = _condensation_outcome('prose', 'raw q', [])
    assert status == 'fallback' and used.condensed_question == 'raw q'
    assert _condensation_outcome(None, 'raw q', [])[1] == 'fallback'
    assert _condensation_outcome('"str"', 'raw q', [])[1] == 'fallback'
