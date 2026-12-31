/*
 * Copyright (C) 2017/2025 SNCF Connect & Tech
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.tock.bot.mongo

import ai.tock.bot.connector.ConnectorMessage
import ai.tock.bot.engine.action.Action
import ai.tock.bot.engine.dialog.Dialog
import ai.tock.bot.engine.nlp.NlpCallStats
import org.litote.kmongo.Id
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class DialogDataLoaderTest {
    private class Loader(
        override val priority: Int,
    ) : DialogDataLoader {
        override suspend fun loadConnectorMessage(
            actionId: Id<Action>,
            dialogId: Id<Dialog>,
        ): List<ConnectorMessage> = emptyList()

        override suspend fun loadConnectorMessages(ids: List<ConnectorMessageColId>): Map<ConnectorMessageColId, List<ConnectorMessage>> = emptyMap()

        override suspend fun loadNlpStats(
            actionId: Id<Action>,
            dialogId: Id<Dialog>,
        ): NlpCallStats? = null
    }

    private val dynamo = Loader(0)
    private val mongo = Loader(100)

    @Test
    fun `GIVEN two storages on the classpath WHEN the loader is selected THEN it does not depend on their order`() {
        assertSame(mongo, DialogDataLoader.select(listOf(dynamo, mongo)))
        assertSame(mongo, DialogDataLoader.select(listOf(mongo, dynamo)))
        assertSame(dynamo, DialogDataLoader.select(listOf(dynamo)))
    }

    @Test
    fun `GIVEN no storage WHEN the loader is selected THEN it fails`() {
        assertFailsWith<IllegalStateException> { DialogDataLoader.select(emptyList()) }
    }
}
