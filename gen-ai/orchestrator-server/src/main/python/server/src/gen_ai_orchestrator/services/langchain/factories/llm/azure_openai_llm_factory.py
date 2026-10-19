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
"""Model for creating AzureOpenAILLMFactory"""

from typing import Optional

from langchain_core.language_models import BaseLanguageModel
from langchain_core.runnables import Runnable
from langchain_core.runnables import RunnableConfig
from langchain_core.runnables.utils import Input
from langchain_openai import AzureChatOpenAI

from gen_ai_orchestrator.configurations.environment.settings import (
    application_settings,
)
from gen_ai_orchestrator.errors.handlers.openai.openai_exception_handler import (
    openai_exception_handler,
)
from gen_ai_orchestrator.models.llm.azureopenai.azure_openai_llm_setting import (
    AzureOpenAILLMSetting,
)
from gen_ai_orchestrator.services.langchain.factories.llm.llm_factory import (
    LangChainLLMFactory,
    rate_limiter,
)
from gen_ai_orchestrator.services.langchain.factories.llm.rate_limit_retry_transport import (
    build_rate_limit_http_async_client,
)
from gen_ai_orchestrator.services.security.security_service import (
    fetch_secret_key_value,
)


class AzureOpenAILLMFactory(LangChainLLMFactory):
    """A class for LangChain Azure OpenAI LLM Factory"""

    setting: AzureOpenAILLMSetting

    def get_language_model(self) -> BaseLanguageModel:
        return AzureChatOpenAI(
            api_key=fetch_secret_key_value(self.setting.api_key),
            api_version=self.setting.api_version,
            azure_endpoint=str(self.setting.api_base),
            azure_deployment=self.setting.deployment_name,
            model=self.setting.model,
            temperature=self.setting.temperature,
            timeout=application_settings.llm_provider_timeout,
            max_retries=application_settings.llm_provider_max_retries,
            rate_limiter=rate_limiter if application_settings.llm_rate_limits else None,
            http_async_client=build_rate_limit_http_async_client(),
            reasoning_effort=self.setting.reasoning_effort,
        )

    def get_structured_language_model(
        self, schema_name: str, json_schema: dict
    ) -> Runnable:
        return self.get_language_model().bind(
            response_format={
                'type': 'json_schema',
                'json_schema': {
                    'name': schema_name,
                    'strict': True,
                    'schema': json_schema,
                },
            }
        )

    @openai_exception_handler(provider='AzureOpenAIService')
    async def invoke(self, _input: Input, config: Optional[RunnableConfig] = None):
        return await super().invoke(_input, config)
