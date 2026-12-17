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

import { Component, Input, inject } from '@angular/core';
import { TranslocoService } from '@jsverse/transloco';
import { DatasetQuestionJudgement, DatasetQuestionJudgementState, JudgeGroundTruthFact } from '../../models';
import { JUDGE_VERDICT_STATUS, judgeVerdictLabelKey } from '../../judge-utils';

/** The LLM judgement of one answer: folded on one line, unfolded with its details. */
@Component({
  selector: 'tock-question-judgement',
  templateUrl: './question-judgement.component.html',
  styleUrl: './question-judgement.component.scss',
  standalone: false
})
export class QuestionJudgementComponent {
  private readonly transloco = inject(TranslocoService);

  readonly JudgementState = DatasetQuestionJudgementState;
  readonly verdictStatus = JUDGE_VERDICT_STATUS;
  readonly verdictLabelKey = judgeVerdictLabelKey;

  @Input() judgement: DatasetQuestionJudgement | null = null;
  @Input() promptVersion: number | null = null;

  unfolded: boolean = false;
  showRawOutput: boolean = false;

  /** One line: the probable cause when there is one, otherwise the first sentence of the justification. */
  get summary(): string {
    const judgement = this.judgement;
    if (!judgement) return '';
    if (judgement.state === DatasetQuestionJudgementState.SKIPPED) {
      return this.transloco.translate('quality.dataset-judge.skip_reasons.' + judgement.skipReason);
    }
    if (judgement.state === DatasetQuestionJudgementState.FAILED) {
      return judgement.error ?? '';
    }
    if (judgement.state === DatasetQuestionJudgementState.PENDING) {
      return this.transloco.translate('quality.dataset-judge.pending');
    }
    if (judgement.probableCause) {
      return this.transloco.translate('quality.dataset-judge.probable_cause', {
        cause: this.transloco.translate('quality.dataset-judge.causes.' + judgement.probableCause)
      });
    }
    const justification = judgement.output?.justification ?? '';
    const firstSentence = justification.match(/^.*?[.!?](\s|$)/);
    return (firstSentence ? firstSentence[0] : justification).trim();
  }

  get unsupportedExtraFacts() {
    return this.judgement?.output?.extraFactsInAnswer?.filter((fact) => !fact.inContext) ?? [];
  }

  get unaddressedSubQuestions() {
    return this.judgement?.output?.subQuestions?.filter((subQuestion) => !subQuestion.addressedByAnswer) ?? [];
  }

  factIcon(fact: JudgeGroundTruthFact): string {
    switch (fact.status) {
      case 'stated':
        return 'check-circle';
      case 'omitted':
        return 'dash-circle';
      default:
        return 'x-circle';
    }
  }

  factStatusClass(fact: JudgeGroundTruthFact): string {
    switch (fact.status) {
      case 'stated':
        return 'text-success';
      case 'omitted':
        return fact.importance === 'essential' ? 'text-warning' : 'text-muted';
      default:
        return 'text-danger';
    }
  }

  get rawOutputText(): string {
    const raw = this.judgement?.rawOutput ?? '';
    try {
      return JSON.stringify(JSON.parse(raw), null, 2);
    } catch {
      return raw;
    }
  }

  toggle(): void {
    this.unfolded = !this.unfolded;
  }
}
