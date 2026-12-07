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

import { DatasetQuestionJudgement, DatasetRunJudgementState, DatasetRunJudgementStats, JudgeVerdict } from './models';
import {
  answerGroundingStatus,
  contextCoverage,
  contextCoverageCounts,
  subQuestionCoverage,
  isAnswerUngrounded,
  isJudgementActive,
  judgeFlagCount,
  judgeNotJudgedCount,
  judgeProcessedCount,
  judgeVerdictLabelKey,
  judgeVerdictSegments,
  ragAnswerStatusLevel
} from './judge-utils';

describe('judge utils', () => {
  const stats = {
    totalQuestions: 10,
    judgedQuestions: 8,
    pendingQuestions: 0,
    skippedQuestions: 1,
    failedQuestions: 1,
    verdictCounts: {
      [JudgeVerdict.FAITHFUL]: 4,
      [JudgeVerdict.PARTIALLY_FAITHFUL]: 2,
      [JudgeVerdict.NOT_FAITHFUL]: 2,
      [JudgeVerdict.NOT_EVALUABLE]: 0
    },
    groundTruthReviewNeeded: 1,
    unsupportedExtraFacts: 2,
    statusInconsistent: 1
  } as DatasetRunJudgementStats;

  it('builds the verdict bar from the judged questions, without empty segments', () => {
    const segments = judgeVerdictSegments(stats);
    expect(segments.map((s) => s.verdict)).toEqual([JudgeVerdict.FAITHFUL, JudgeVerdict.PARTIALLY_FAITHFUL, JudgeVerdict.NOT_FAITHFUL]);
    expect(segments.map((s) => s.percent)).toEqual([50, 25, 25]);
    expect(judgeVerdictSegments({ ...stats, judgedQuestions: 0 })).toEqual([]);
  });

  it('counts the points to check and the questions not judged', () => {
    expect(judgeFlagCount(stats)).toBe(4);
    expect(judgeNotJudgedCount(stats)).toBe(2);
    expect(judgeProcessedCount({ ...stats, pendingQuestions: 3 })).toBe(7);
  });

  it('tells whether an evaluation is still running', () => {
    expect(isJudgementActive({ state: DatasetRunJudgementState.QUEUED } as any)).toBeTrue();
    expect(isJudgementActive({ state: DatasetRunJudgementState.RUNNING } as any)).toBeTrue();
    expect(isJudgementActive({ state: DatasetRunJudgementState.COMPLETED } as any)).toBeFalse();
    expect(isJudgementActive(null)).toBeFalse();
  });

  it('labels a judgement without ground truth as "no reference"', () => {
    const notEvaluable = { verdict: JudgeVerdict.NOT_EVALUABLE } as DatasetQuestionJudgement;
    expect(judgeVerdictLabelKey(notEvaluable)).toBe('quality.dataset-judge.verdicts.NOT_EVALUABLE');
    expect(judgeVerdictLabelKey({ ...notEvaluable, groundTruthMissing: true })).toBe('quality.dataset-judge.verdicts.NO_GROUND_TRUTH');
  });

  it('rates the answer grounding', () => {
    const grounding = (groundedFacts: number, answerFacts: number) => ({ groundedFacts, answerFacts } as DatasetQuestionJudgement);
    expect(answerGroundingStatus(grounding(3, 3))).toBe('success');
    expect(answerGroundingStatus(grounding(2, 3))).toBe('warning');
    expect(answerGroundingStatus(grounding(1, 3))).toBe('danger');
    expect(answerGroundingStatus(grounding(0, 0))).toBeNull();
    expect(answerGroundingStatus(null)).toBeNull();
    expect(isAnswerUngrounded(grounding(2, 3))).toBeTrue();
    expect(isAnswerUngrounded(grounding(3, 3))).toBeFalse();
    expect(isAnswerUngrounded({} as DatasetQuestionJudgement)).toBeFalse();
  });

  it('tells whether the expected information was retrieved', () => {
    const coverage = (essentialFactsInContext: number, essentialFacts: number) =>
      ({ essentialFactsInContext, essentialFacts } as DatasetQuestionJudgement);
    expect(contextCoverage(coverage(2, 2))).toBe('complete');
    expect(contextCoverage(coverage(1, 2))).toBe('partial');
    expect(contextCoverage(coverage(0, 2))).toBe('missing');
    expect(contextCoverage(coverage(0, 0))).toBeNull();
    expect(contextCoverage({} as DatasetQuestionJudgement)).toBeNull();
    expect(contextCoverageCounts([coverage(2, 2), coverage(0, 1), coverage(0, 3), {} as DatasetQuestionJudgement])).toEqual({
      complete: 1,
      partial: 0,
      missing: 2
    });
  });

  it('counts the parts of a question asking several things that the answer addresses', () => {
    const parts = (...addressed: boolean[]) =>
      ({
        output: {
          subQuestions: addressed.map((addressedByAnswer) => ({ subQuestion: 'q', addressedByGroundTruth: true, addressedByAnswer }))
        }
      } as DatasetQuestionJudgement);
    expect(subQuestionCoverage(parts(true, true))).toEqual({ addressed: 2, total: 2, status: 'success' });
    expect(subQuestionCoverage(parts(true, false, false))).toEqual({ addressed: 1, total: 3, status: 'warning' });
    expect(subQuestionCoverage(parts(false, false))).toEqual({ addressed: 0, total: 2, status: 'danger' });
    expect(subQuestionCoverage(parts(false))).toBeNull();
    expect(subQuestionCoverage(null)).toBeNull();
  });

  it('colors the RAG answer statuses', () => {
    expect(ragAnswerStatusLevel('found_in_context')).toBe('success');
    expect(ragAnswerStatusLevel('not_found_in_context')).toBe('warning');
    expect(ragAnswerStatusLevel('technical_error')).toBe('danger');
    expect(ragAnswerStatusLevel('small_talk')).toBe('basic');
  });
});
