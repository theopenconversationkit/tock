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
"""Module for the LangChain Large Language Model Factory"""

import logging
from abc import ABC, abstractmethod
from typing import Optional

from langchain_core.callbacks import BaseCallbackHandler
from langchain_core.language_models import BaseLanguageModel
from langchain_core.rate_limiters import InMemoryRateLimiter
from langchain_core.runnables import Runnable, RunnableConfig
from langchain_core.runnables.utils import Input, Output
from pydantic import BaseModel

from gen_ai_orchestrator.models.llm.llm_setting import BaseLLMSetting

logger = logging.getLogger(__name__)


class LangChainLLMFactory(ABC, BaseModel):
    """A base class for LangChain Large Language Model Factory"""

    setting: BaseLLMSetting

    @abstractmethod
    def get_language_model(self) -> BaseLanguageModel:
        """
        Fabric the language model to call.
        :return: BaseLanguageModel the interface for Language models.
        """
        pass

    def get_structured_language_model(
        self, schema_name: str, json_schema: dict
    ) -> Runnable:
        """
        Fabric the language model, constrained by the provider to answer with the
        given JSON schema when the provider supports it.
        Default: no provider-side constraint (unchanged behaviour).
        :param schema_name: a short name for the schema.
        :param json_schema: the JSON schema of the expected output.
        """
        return self.get_language_model()

    async def check_llm_setting(
        self,
        observability_callback_handler: Optional[BaseCallbackHandler] = None,
    ) -> bool:
        """
        check the LLM setting validity, by pinging the AI Provider API
        Args:
            observability_callback_handler : The Observability Callback Handler

        Returns:
            True if the setting is valid.

        Raises:
            BusinessException: For incorrect setting
        """
        logger.info('Invoke LLM provider to check setting')
        text = 'Hi, are you there?'
        response = await self.invoke(
            text,
            config=RunnableConfig(
                callbacks=[observability_callback_handler]
                if observability_callback_handler
                else None
            ),
        )
        logger.info('Invocation successful')
        logger.debug('[text: %s], [response: %s]', text, response)
        return True

    async def invoke(
        self, _input: Input, config: Optional[RunnableConfig] = None
    ) -> Output:
        """
        This is a delegate method that performs the llm invoke.

        Args:
            _input: The input to the runnable.
            config: A config to use when invoking the runnable.

        Returns:
            The output of the runnable.
        """
        return await self.get_language_model().ainvoke(_input, config)


rate_limiter = InMemoryRateLimiter(
    # We can only make a request once every 10 seconds!!
    requests_per_second=0.1,
    # Wake up every 100 ms to check whether allowed to make a request,
    check_every_n_seconds=0.1,
    # Controls the maximum burst size.
    max_bucket_size=10,
)
