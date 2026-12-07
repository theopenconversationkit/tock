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

import { Component, Input } from '@angular/core';
import { DatasetRunJudgementStats, JudgeVerdict } from '../models';
import { JUDGE_VERDICT_STATUS, JudgeVerdictSegment, judgeVerdictSegments } from '../judge-utils';

/** Stacked bar of the verdicts of an evaluation, with their counts. */
@Component({
  selector: 'tock-judge-verdict-bar',
  templateUrl: './judge-verdict-bar.component.html',
  styleUrl: './judge-verdict-bar.component.scss',
  standalone: false
})
export class JudgeVerdictBarComponent {
  readonly JudgeVerdict = JudgeVerdict;
  readonly verdictStatus = JUDGE_VERDICT_STATUS;

  segments: JudgeVerdictSegment[] = [];
  counts: Record<JudgeVerdict, number> | null = null;

  @Input() set stats(stats: DatasetRunJudgementStats | null) {
    this.segments = stats ? judgeVerdictSegments(stats) : [];
    this.counts = stats?.verdictCounts ?? null;
  }
}
