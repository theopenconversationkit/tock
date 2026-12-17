/*
 * Copyright (C) 2017/2026 SNCF Connect & Tech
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

import { PromptDefinition, llmSetting } from '../../../shared/model/ai-settings';

export interface JudgeSettings {
  id?: string;
  namespace: string;
  botId: string;
  /** Dedicated judge model; absent to use the question answering model of the RAG settings. */
  llmSetting?: llmSetting;
  prompt: PromptDefinition;
  /** Read only: version of the saved prompt. */
  promptVersion?: number;
  /** Write only: true when the saved template is the default prompt. */
  defaultPrompt?: boolean;
}

export interface JudgePromptVersion {
  version: number;
  template: string;
  createdAt: string;
  createdBy: string;
  defaultPrompt: boolean;
}

export enum JudgeModelMode {
  answering = 'answering',
  dedicated = 'dedicated'
}
