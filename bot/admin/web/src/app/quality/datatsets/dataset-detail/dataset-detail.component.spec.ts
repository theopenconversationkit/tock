import { of } from 'rxjs';
import {
  Dataset,
  DatasetQuestion,
  DatasetQuestionJudgement,
  DatasetQuestionJudgementState,
  DatasetRun,
  DatasetRunJudgement,
  DatasetRunJudgementState,
  DatasetRunState,
  JudgeVerdict
} from '../models';
import { DatasetDetailComponent } from './dataset-detail.component';

describe('DatasetDetailComponent comparison selection', () => {
  let component: DatasetDetailComponent;
  let service: jasmine.SpyObj<any>;
  const latest = { id: 'latest', state: DatasetRunState.COMPLETED, startTime: '2026-10-14T12:00:00Z' } as DatasetRun;
  const older = { id: 'older', state: DatasetRunState.COMPLETED, startTime: '2026-10-14T11:00:00Z' } as DatasetRun;
  const active = { id: 'active', state: DatasetRunState.RUNNING, startTime: '2026-10-14T13:00:00Z' } as DatasetRun;

  function open(runs: DatasetRun[], compareRunId: string, questions: DatasetQuestion[] = [], judgements: Record<string, any> = {}): void {
    service = jasmine.createSpyObj('DatasetsService', ['getDataset', 'getRunActions', 'getLatestRunJudgement']);
    service.getDataset.and.returnValue(of({ id: 'dataset', questions, runs } as Dataset));
    service.getRunActions.and.returnValue(of([]));
    service.getLatestRunJudgement.and.callFake((_datasetId: string, runId: string) => of(judgements[runId] ?? null));
    const route = { snapshot: { queryParams: { compareRunId } } };
    component = new DatasetDetailComponent(null, route as any, null, null, null, service, null, null, null);
    component.fetchDataset('dataset');
  }

  afterEach(() => component.ngOnDestroy());

  it('falls back to a different completed run when a direct link selects Run A again', () => {
    open([older, active, latest], latest.id);
    expect(component.currentRun.id).toBe(latest.id);
    expect(component.comparisonRun.id).toBe(older.id);
    expect(service.getRunActions.calls.allArgs()).toEqual([
      ['dataset', latest.id],
      ['dataset', older.id]
    ]);
  });

  it('loads a single run when no other completed run exists', () => {
    open([active, latest], latest.id);
    expect(component.currentRun.id).toBe(latest.id);
    expect(component.comparisonRun).toBeNull();
    expect(service.getRunActions).toHaveBeenCalledOnceWith('dataset', latest.id);
  });

  it('preserves a valid requested comparison', () => {
    const oldest = { ...older, id: 'oldest', startTime: '2026-10-14T10:00:00Z' };
    open([latest, older, oldest, active], oldest.id);
    expect(component.currentRun.id).toBe(latest.id);
    expect(component.comparisonRun.id).toBe(oldest.id);
  });

  it('detects changes to recorded compression settings', () => {
    open(
      [
        { ...latest, settingsSnapshot: { documentCompressor: { enabled: true, setting: { provider: 'VllmRerank', model: 'reranker' } } } },
        { ...older, settingsSnapshot: { documentCompressor: { enabled: false } } }
      ],
      older.id
    );
    expect(component.hasSettingsDiff()).toBeTrue();
  });

  it('does not interpret missing historical compression settings as a change', () => {
    open([{ ...latest, settingsSnapshot: { documentCompressor: { enabled: false } } }, older], older.id);
    expect(component.hasSettingsDiff()).toBeFalse();
  });

  describe('judge filters', () => {
    const questions = ['q1', 'q2', 'q3'].map((id) => ({ id, question: id, groundTruth: '' } as DatasetQuestion));
    const judged = (questionId: string, verdict: JudgeVerdict, flags: Partial<DatasetQuestionJudgement> = {}) =>
      ({
        questionId,
        state: DatasetQuestionJudgementState.COMPLETED,
        verdict,
        groundTruthReviewNeeded: false,
        unsupportedExtraFacts: false,
        statusInconsistent: false,
        condensationIssue: false,
        condensationFallback: false,
        polarityIssue: false,
        ...flags
      } as DatasetQuestionJudgement);
    const judgement = (questionJudgements: DatasetQuestionJudgement[]) =>
      ({ judgement: { state: DatasetRunJudgementState.COMPLETED }, questions: questionJudgements } as DatasetRunJudgement);

    beforeEach(() =>
      open([latest, older], older.id, questions, {
        latest: judgement([
          judged('q1', JudgeVerdict.NOT_EVALUABLE, { groundTruthMissing: true, answerFacts: 2, groundedFacts: 2 }),
          judged('q2', JudgeVerdict.NOT_FAITHFUL, {
            condensationFallback: true,
            incompleteAnswer: true,
            essentialFacts: 2,
            essentialFactsInContext: 0
          }),
          judged('q3', JudgeVerdict.PARTIALLY_FAITHFUL, {
            unsupportedExtraFacts: true,
            answerFacts: 3,
            groundedFacts: 2,
            essentialFacts: 2,
            essentialFactsInContext: 2
          })
        ]),
        older: judgement([judged('q1', JudgeVerdict.NOT_EVALUABLE, { groundTruthMissing: true }), judged('q2', JudgeVerdict.FAITHFUL)])
      })
    );

    it('loads the latest judgement of runs A and B', () => {
      expect(service.getLatestRunJudgement.calls.allArgs()).toEqual([
        ['dataset', latest.id],
        ['dataset', older.id]
      ]);
      expect(component.currentQuestionJudgement('q2').verdict).toBe(JudgeVerdict.NOT_FAITHFUL);
    });

    it('filters run A on its judgement without a comparison', () => {
      component.showComparison = false;
      component.judgeFilters.notFaithful = true;
      expect(component.filteredQuestions.map((q) => q.id)).toEqual(['q2']);

      component.judgeFilters = { ...component.judgeFilters, notFaithful: false, condensation: true, toReview: true };
      expect(component.filteredQuestions.map((q) => q.id)).toEqual(['q2', 'q3']);
    });

    it('filters run A on the indicators that do not need a ground truth', () => {
      component.showComparison = false;
      component.judgeFilters.ungrounded = true;
      expect(component.filteredQuestions.map((q) => q.id)).toEqual(['q3']);

      component.judgeFilters = { ...component.judgeFilters, ungrounded: false, noGroundTruth: true };
      expect(component.filteredQuestions.map((q) => q.id)).toEqual(['q1']);

      component.judgeFilters = { ...component.judgeFilters, noGroundTruth: false, incomplete: true };
      expect(component.filteredQuestions.map((q) => q.id)).toEqual(['q2']);
    });

    it('filters run A on the expected information missing from the retrieved chunks', () => {
      component.showComparison = false;
      component.judgeFilters.notRetrieved = true;
      expect(component.filteredQuestions.map((q) => q.id)).toEqual(['q2']);
      expect(component.contextCoverageSummary(component.currentJudgement)).toEqual([
        { coverage: 'complete', count: 1 },
        { coverage: 'missing', count: 1 }
      ]);
    });

    it('keeps only the questions whose verdict changes between A and B', () => {
      component.filters.verdictDiff = true;
      expect(component.filteredQuestions.map((q) => q.id)).toEqual(['q2']);
    });

    it('starts with every card folded and toggles them all', () => {
      expect(component.allFolded).toBeTrue();
      component.toggleAllFolded();
      expect(component.allFolded).toBeFalse();
    });
  });
});
