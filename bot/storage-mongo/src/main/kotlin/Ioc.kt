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

import ai.tock.bot.admin.bot.BotApplicationConfigurationDAO
import ai.tock.bot.admin.bot.businessrules.BotBusinessRulesConfigurationDAO
import ai.tock.bot.admin.bot.compressor.BotDocumentCompressorConfigurationDAO
import ai.tock.bot.admin.bot.judge.BotJudgeConfigurationDAO
import ai.tock.bot.admin.bot.observability.BotObservabilityConfigurationDAO
import ai.tock.bot.admin.bot.rag.BotRAGConfigurationDAO
import ai.tock.bot.admin.bot.sentencegeneration.BotSentenceGenerationConfigurationDAO
import ai.tock.bot.admin.bot.vectorstore.BotVectorStoreConfigurationDAO
import ai.tock.bot.admin.dashboard.BotDashboardDAO
import ai.tock.bot.admin.dataset.DatasetDAO
import ai.tock.bot.admin.dataset.DatasetRunDAO
import ai.tock.bot.admin.dataset.DatasetRunJudgementDAO
import ai.tock.bot.admin.dialog.DialogReportDAO
import ai.tock.bot.admin.evaluation.EvaluationDAO
import ai.tock.bot.admin.evaluation.EvaluationSampleDAO
import ai.tock.bot.admin.indicators.IndicatorDAO
import ai.tock.bot.admin.indicators.metric.MetricDAO
import ai.tock.bot.admin.knowledgebase.KnowledgeBaseDAO
import ai.tock.bot.admin.story.StoryDefinitionConfigurationDAO
import ai.tock.bot.admin.test.TestPlanDAO
import ai.tock.bot.admin.user.UserReportDAO
import ai.tock.bot.engine.dialog.DialogFlowDAO
import ai.tock.bot.engine.feature.FeatureDAO
import ai.tock.bot.engine.user.UserLock
import ai.tock.bot.engine.user.UserTimelineDAO
import ai.tock.bot.mongo.MongoBotConfiguration.asyncDatabase
import ai.tock.bot.mongo.ai.tock.bot.mongo.FeatureCache
import ai.tock.shared.TOCK_BOT_DATABASE
import ai.tock.shared.getAsyncDatabase
import ai.tock.shared.getDatabase
import ai.tock.shared.service.AggregatingUserDataRedactor
import ai.tock.shared.service.UserDataRedactor
import ai.tock.translator.I18nDAO
import com.github.salomonbrys.kodein.Kodein
import com.github.salomonbrys.kodein.bind
import com.github.salomonbrys.kodein.instance
import com.github.salomonbrys.kodein.provider
import com.github.salomonbrys.kodein.singleton
import com.mongodb.kotlin.client.MongoDatabase
import indicator.IndicatorMongoDAO
import indicator.metric.MetricMongoDAO
import org.litote.kmongo.coroutine.getCollection
import com.mongodb.kotlin.client.coroutine.MongoDatabase as AsyncMongoDatabase

const val MONGO_DATABASE: String = TOCK_BOT_DATABASE

val botMongoModule =
    Kodein.Module {
        bind<MongoDatabase>(MONGO_DATABASE) with provider { getDatabase(MONGO_DATABASE) }
        bind<AsyncMongoDatabase>(MONGO_DATABASE) with
            provider {
                getAsyncDatabase(
                    MONGO_DATABASE,
                )
            }
        bind<BotApplicationConfigurationDAO>() with provider { BotApplicationConfigurationMongoDAO }
        bind<BotBusinessRulesConfigurationDAO>() with provider { BotBusinessRulesConfigurationMongoDAO }
        bind<BotDashboardDAO>() with singleton { BotDashboardMongoDAO(instance(MONGO_DATABASE)) }
        bind<BotRAGConfigurationDAO>() with provider { BotRAGConfigurationMongoDAO }
        bind<BotObservabilityConfigurationDAO>() with provider { BotObservabilityConfigurationMongoDAO }
        bind<BotDocumentCompressorConfigurationDAO>() with provider { BotDocumentCompressorConfigurationMongoDAO }
        bind<BotVectorStoreConfigurationDAO>() with provider { BotVectorStoreConfigurationMongoDAO }
        bind<BotSentenceGenerationConfigurationDAO>() with provider { BotSentenceGenerationConfigurationMongoDAO }
        bind<BotJudgeConfigurationDAO>() with provider { BotJudgeConfigurationMongoDAO }
        bind<KnowledgeBaseDAO>() with provider { KnowledgeBaseMongoDAO }
        bind<DatasetDAO>() with provider { DatasetMongoDAO }
        bind<DatasetRunDAO>() with provider { DatasetMongoDAO }
        bind<DatasetRunJudgementDAO>() with provider { DatasetMongoDAO }
        bind<StoryDefinitionConfigurationDAO>() with provider { StoryDefinitionConfigurationMongoDAO }
        bind<I18nDAO>() with provider { I18nMongoDAO }
        bind<UserTimelineDAO>() with provider { UserTimelineMongoDAO }
        bind<UserReportDAO>() with provider { UserTimelineMongoDAO }
        bind<DialogReportDAO>() with provider { UserTimelineMongoDAO }
        bind<TestPlanDAO>() with provider { TestPlanMongoDAO }
        bind<UserLock>() with provider { MongoUserLock }
        bind<FeatureCache>() with singleton { MongoFeatureCache() }
        bind<FeatureDAO>() with singleton { FeatureMongoDAO(instance(), asyncDatabase.getCollection()) }
        bind<DialogFlowDAO>() with provider { DialogFlowMongoDAO }
        bind<IndicatorDAO>() with provider { IndicatorMongoDAO }
        bind<MetricDAO>() with provider { MetricMongoDAO }
        bind<EvaluationSampleDAO>() with provider { EvaluationSampleMongoDAO }
        bind<EvaluationDAO>() with provider { EvaluationMongoDAO }
        bind<UserDataRedactor>() with
            singleton {
                LockedUserDataRedactor(
                    delegate = AggregatingUserDataRedactor(),
                    userLock = instance(),
                )
            }
    }
