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
"""Shared base for the strict output models that constrain an LLM output.

The provider strict mode (JSON schema enforced by OpenAI / Azure OpenAI) requires
every field to be present and no extra property: every field of a strict model is
required (a nullable field is ``X | None`` without default) and ``extra='forbid'``
is set on every object.
"""

from pydantic import BaseModel, ConfigDict


class StrictModel(BaseModel):
    """Base of the models describing what an LLM must produce."""

    model_config = ConfigDict(extra='forbid')


def strict_json_schema(model: type[BaseModel]) -> dict:
    """JSON schema of ``model``, as expected by the provider strict mode."""
    return model.model_json_schema()
