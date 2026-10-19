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
"""HTTP transport retrying LLM provider 429 (Too Many Requests) responses."""

import asyncio
import logging
import random
from email.utils import parsedate_to_datetime
from datetime import datetime, timezone
from typing import Optional

import httpx

from gen_ai_orchestrator.configurations.environment.settings import (
    application_settings,
)

logger = logging.getLogger(__name__)


def parse_retry_after(headers: httpx.Headers) -> Optional[float]:
    """Seconds to wait as requested by the provider (retry-after-ms / Retry-After)."""
    value_ms = headers.get('retry-after-ms')
    if value_ms:
        try:
            return max(float(value_ms) / 1000.0, 0.0)
        except ValueError:
            pass
    value = headers.get('retry-after')
    if not value:
        return None
    try:
        return max(float(value), 0.0)
    except ValueError:
        pass
    try:
        date = parsedate_to_datetime(value)
        if date.tzinfo is None:
            date = date.replace(tzinfo=timezone.utc)
        return max((date - datetime.now(timezone.utc)).total_seconds(), 0.0)
    except (TypeError, ValueError):
        return None


class RateLimitRetryTransport(httpx.AsyncBaseTransport):
    """
    Wraps an async transport: on a 429 response, waits for the delay requested
    by the provider (Retry-After), then sends the request again.
    The retry happens before any body is consumed, so streaming is unaffected.
    """

    def __init__(
        self,
        transport: Optional[httpx.AsyncBaseTransport] = None,
        max_retries: Optional[int] = None,
        max_wait: Optional[float] = None,
    ):
        self._transport = transport or httpx.AsyncHTTPTransport()
        self._max_retries = (
            application_settings.llm_rate_limit_max_retries
            if max_retries is None
            else max_retries
        )
        self._max_wait = (
            application_settings.llm_rate_limit_max_wait
            if max_wait is None
            else max_wait
        )

    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        attempt = 0
        while True:
            response = await self._transport.handle_async_request(request)
            if response.status_code != 429 or attempt >= self._max_retries:
                return response

            wait = parse_retry_after(response.headers)
            if wait is None:
                # No indication from the provider: exponential backoff with jitter
                wait = 2**attempt + random.uniform(0, 1)
            if wait > self._max_wait:
                logger.warning(
                    'LLM provider 429: requested wait (%.1fs) exceeds max (%.1fs), '
                    'not retrying',
                    wait,
                    self._max_wait,
                )
                return response

            attempt += 1
            logger.warning(
                'LLM provider 429: retry %d/%d in %.1fs',
                attempt,
                self._max_retries,
                wait,
            )
            await response.aclose()
            await asyncio.sleep(wait)

    async def aclose(self) -> None:
        await self._transport.aclose()


def build_rate_limit_http_async_client() -> httpx.AsyncClient:
    """Async HTTP client retrying 429 responses, for the OpenAI SDK."""
    return httpx.AsyncClient(
        transport=RateLimitRetryTransport(),
        timeout=application_settings.llm_provider_timeout,
    )
