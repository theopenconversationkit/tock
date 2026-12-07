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
import json

from fastapi.testclient import TestClient

from gen_ai_orchestrator.main import app
from gen_ai_orchestrator.models.errors.errors_models import ErrorCode

client = TestClient(app)

OUTPUT = {
    'sub_questions': [],
    'condensation_check': {
        'result': 'issue',
        'issues': ['wrong_language'],
        'explanation': 'The rewriting is not in the language of the documents.',
    },
    'conclusions': {'ground_truth': 'yes', 'answer': 'yes', 'polarity_issue': False},
    'ground_truth_facts': [],
    'extra_facts_in_answer': [],
    'status_check': {'result': 'consistent', 'explanation': 'Answered.'},
    'justification': 'Same conclusion.',
    'verdict': 'FAITHFUL',
    'ground_truth_review_needed': False,
    'unsupported_extra_facts': False,
}


def _body(template, responses):
    return {
        'llm_setting': {
            'provider': 'FakeLLM',
            'api_key': {'type': 'Raw', 'secret': 'ab7***************************A1IV4B'},
            'model': 'dddddd',
            'temperature': '0.0',
            'responses': responses,
        },
        'prompt': {
            'formatter': 'jinja2',
            'template': template,
            'inputs': {'user_question': 'Q?', 'keywords': ['a', 'b']},
        },
    }


def test_judge():
    response = client.post(
        '/judge',
        json=_body('{{ user_question }} {{ keywords | join(", ") }}', [json.dumps(OUTPUT)]),
    )

    assert response.status_code == 200
    body = response.json()
    assert body['status'] == 'OK'
    assert body['output'] == OUTPUT
    assert body['raw_output'] == json.dumps(OUTPUT)


def test_judge_parse_error():
    response = client.post('/judge', json=_body('{{ user_question }}', ['No JSON here.']))

    assert response.status_code == 200
    body = response.json()
    assert body['status'] == 'PARSE_ERROR'
    assert body['output'] is None
    assert body['raw_output'] == 'No JSON here.'
    assert body['error']


def test_judge_template_error():
    response = client.post('/judge', json=_body('{% if user_question %}', ['x']))

    assert response.status_code == 400
    assert response.json()['code'] == ErrorCode.GEN_AI_PROMPT_TEMPLATE_ERROR.value
