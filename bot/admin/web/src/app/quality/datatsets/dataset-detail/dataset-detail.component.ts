import { AfterViewInit, ChangeDetectorRef, Component, ElementRef, OnDestroy, OnInit, QueryList, ViewChildren } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { forkJoin, of, Subject, takeUntil } from 'rxjs';
import { catchError, filter, finalize, skip, switchMap, take } from 'rxjs/operators';
import { BotConfigurationService } from '../../../core/bot-configuration.service';
import {
  Dataset,
  DatasetQuestion,
  DatasetQuestionJudgement,
  DatasetRun,
  DatasetRunAction,
  DatasetRunJudgement,
  DatasetRunJudgementState,
  DatasetRunState,
  JudgeVerdict,
  JudgementProbableCause
} from '../models';
import {
  CONTEXT_COVERAGE_STATUS,
  ContextCoverage,
  contextCoverage,
  contextCoverageCounts,
  isAnswerUngrounded,
  judgeFlagCount,
  questionNeedsReview
} from '../judge-utils';
import { SettingsService } from '../../../core-nlp/settings.service';
import { DialogService } from '../../../core-nlp/dialog.service';
import { DatasetDetailSettingsDiffComponent, SettingsDiffCurrentTabs } from './settings-diff/settings-diff.component';
import { hasDiffExcluding } from '../../../shared/utils';
import { DatasetsService } from '../services/datasets.service';
import { DatePipe } from '@angular/common';
import { TranslocoService } from '@jsverse/transloco';
import { DatasetRunExportComponent } from './run-export/run-export.component';

interface RunDiffFlags {
  statusDiff: boolean;
  sourceDiff: boolean;
  typeDiff: boolean;
  questionDiff: boolean;
}
interface ActiveFilters {
  statusDiff: boolean;
  sourceDiff: boolean;
  typeDiff: boolean;
  questionDiff: boolean;
  verdictDiff: boolean;
}
/** Filters on the judgement of run A, available without a comparison. */
interface JudgeFilters {
  notFaithful: boolean;
  partial: boolean;
  condensation: boolean;
  toReview: boolean;
  ungrounded: boolean;
  incomplete: boolean;
  noGroundTruth: boolean;
  /** The essential facts of the ground truth were not all retrieved. */
  notRetrieved: boolean;
}

@Component({
  selector: 'tock-dataset-detail',
  templateUrl: './dataset-detail.component.html',
  styleUrl: './dataset-detail.component.scss',
  standalone: false
})
export class DatasetDetailComponent implements OnInit, AfterViewInit, OnDestroy {
  private readonly destroy$: Subject<boolean> = new Subject();

  loading: boolean = true;
  /** The answers and judgements of the selected runs are loading (initial load or run switch). */
  loadingEntries: boolean = false;

  dataset: Dataset;

  currentRun: DatasetRun;
  comparisonRun: DatasetRun;

  showComparison: boolean = true;

  toggleShowComparison(): void {
    this.showComparison = !this.showComparison;
  }

  currentRunActions: DatasetRunAction[];
  comparisonRunActions: DatasetRunAction[];

  // Pre-computed once per dataset load, used by the template's *ngFor — avoids
  // recomputing on every change detection cycle
  comparableRuns: DatasetRun[] = [];

  settingsDiffCurrentTabs = SettingsDiffCurrentTabs;

  filters: ActiveFilters = {
    statusDiff: false,
    sourceDiff: false,
    typeDiff: false,
    questionDiff: false,
    verdictDiff: false
  };

  judgeFilters: JudgeFilters = {
    notFaithful: false,
    partial: false,
    condensation: false,
    toReview: false,
    ungrounded: false,
    incomplete: false,
    noGroundTruth: false,
    notRetrieved: false
  };

  /** Fold state applied to every question card by the "fold all / unfold all" button; cards start folded. */
  allFolded: boolean = true;

  currentJudgement: DatasetRunJudgement | null = null;
  comparisonJudgement: DatasetRunJudgement | null = null;
  private _currentJudgementByQuestionId = new Map<string, DatasetQuestionJudgement>();
  private _comparisonJudgementByQuestionId = new Map<string, DatasetQuestionJudgement>();

  readonly flagCount = judgeFlagCount;

  currentQuestionJudgement(questionId: string): DatasetQuestionJudgement | null {
    return this._currentJudgementByQuestionId.get(questionId) ?? null;
  }

  comparisonQuestionJudgement(questionId: string): DatasetQuestionJudgement | null {
    return this.showComparison ? (this._comparisonJudgementByQuestionId.get(questionId) ?? null) : null;
  }

  /** The completed evaluation of a run card, if any. */
  completedJudgement(judgement: DatasetRunJudgement | null): DatasetRunJudgement | null {
    return judgement?.judgement.state === DatasetRunJudgementState.COMPLETED ? judgement : null;
  }

  probableCauseCounts(judgement: DatasetRunJudgement): { cause: JudgementProbableCause; count: number }[] {
    const counts = judgement.judgement.stats.probableCauseCounts ?? ({} as Record<JudgementProbableCause, number>);
    return Object.values(JudgementProbableCause)
      .map((cause) => ({ cause, count: counts[cause] ?? 0 }))
      .filter((entry) => entry.count > 0);
  }

  readonly coverageStatus = CONTEXT_COVERAGE_STATUS;

  /** Questions of a judgement whose expected information was fully, partly or not retrieved, without the empty counts. */
  contextCoverageSummary(judgement: DatasetRunJudgement): { coverage: ContextCoverage; count: number }[] {
    const counts = contextCoverageCounts(judgement.questions ?? []);
    return (['complete', 'partial', 'missing'] as ContextCoverage[])
      .map((coverage) => ({ coverage, count: counts[coverage] }))
      .filter((entry) => entry.count > 0);
  }

  judgeFlagsTooltip(judgement: DatasetRunJudgement): string {
    const { groundTruthReviewNeeded, unsupportedExtraFacts, statusInconsistent } = judgement.judgement.stats;
    return this.transloco.translate('quality.dataset-board-entry.judge_flags_tooltip', {
      groundTruth: groundTruthReviewNeeded,
      unsupported: unsupportedExtraFacts,
      status: statusInconsistent
    });
  }

  get anyJudgeFilterActive(): boolean {
    return Object.values(this.judgeFilters).some(Boolean);
  }

  toggleAllFolded(): void {
    this.allFolded = !this.allFolded;
  }

  @ViewChildren('runsScrollA, runsScrollB') runsScrollContainers: QueryList<ElementRef<HTMLDivElement>>;

  // Scroll state per side — updated on scroll events and after view init
  private _scrollState: Record<'current' | 'compared', { left: boolean; right: boolean }> = {
    current: { left: false, right: false },
    compared: { left: false, right: false }
  };

  constructor(
    private botConfiguration: BotConfigurationService,
    private route: ActivatedRoute,
    private router: Router,
    public settings: SettingsService,
    private dialogService: DialogService,
    private datasetsService: DatasetsService,
    private datePipe: DatePipe,
    private cdr: ChangeDetectorRef,
    private transloco: TranslocoService
  ) {}

  ngAfterViewInit(): void {
    // Initialize scroll state once containers are in the DOM
    this.runsScrollContainers.changes.subscribe(() => this._refreshScrollState());
    this._refreshScrollState();
  }

  /** Pre-computed diff flags per question id — rebuilt after each fetchRunEntries(). */
  private _diffFlagsByQuestionId = new Map<string, RunDiffFlags>();

  get anyFilterActive(): boolean {
    return Object.values(this.filters).some(Boolean);
  }

  get allFiltersActive(): boolean {
    return Object.values(this.filters).every(Boolean);
  }

  toggleAllFilters(): void {
    const next = !this.allFiltersActive;
    this.filters = { statusDiff: next, sourceDiff: next, typeDiff: next, questionDiff: next, verdictDiff: next };
  }

  /** True when a filter that changes the displayed questions is active. */
  get anyQuestionFilterActive(): boolean {
    return this.anyJudgeFilterActive || (this.anyFilterActive && this.showComparison && !!this.comparisonRun);
  }

  get filteredQuestions(): DatasetQuestion[] {
    if (!this.dataset?.questions) return [];
    return this.dataset.questions.filter((q) => this._passesJudgeFilters(q) && this._passesDiffFilters(q));
  }

  private _passesJudgeFilters(question: DatasetQuestion): boolean {
    if (!this.anyJudgeFilterActive) return true;
    const judgement = this._currentJudgementByQuestionId.get(question.id);
    if (!judgement) return false;
    return (
      (this.judgeFilters.notFaithful && judgement.verdict === JudgeVerdict.NOT_FAITHFUL) ||
      (this.judgeFilters.partial && judgement.verdict === JudgeVerdict.PARTIALLY_FAITHFUL) ||
      (this.judgeFilters.condensation && (judgement.condensationIssue || judgement.condensationFallback)) ||
      (this.judgeFilters.toReview && questionNeedsReview(judgement)) ||
      (this.judgeFilters.ungrounded && isAnswerUngrounded(judgement)) ||
      (this.judgeFilters.incomplete && !!judgement.incompleteAnswer) ||
      (this.judgeFilters.noGroundTruth && !!judgement.groundTruthMissing) ||
      (this.judgeFilters.notRetrieved && ['partial', 'missing'].includes(contextCoverage(judgement)))
    );
  }

  private _passesDiffFilters(question: DatasetQuestion): boolean {
    if (!this.anyFilterActive || !this.showComparison || !this.comparisonRun) return true;
    const flags = this._diffFlagsByQuestionId.get(question.id);
    return (
      (this.filters.statusDiff && !!flags?.statusDiff) ||
      (this.filters.sourceDiff && !!flags?.sourceDiff) ||
      (this.filters.typeDiff && !!flags?.typeDiff) ||
      (this.filters.questionDiff && !!flags?.questionDiff) ||
      (this.filters.verdictDiff && this._hasVerdictDiff(question.id))
    );
  }

  private _hasVerdictDiff(questionId: string): boolean {
    const verdictA = this._currentJudgementByQuestionId.get(questionId)?.verdict;
    const verdictB = this._comparisonJudgementByQuestionId.get(questionId)?.verdict;
    return !!verdictA && !!verdictB && verdictA !== verdictB;
  }

  // ── Scroll arrow helpers ──────────────────────────────────────────────────

  private _getScrollEl(side: 'current' | 'compared'): HTMLDivElement | null {
    const els = this.runsScrollContainers?.toArray();
    if (!els?.length) return null;
    // runsScrollA is index 0, runsScrollB is index 1 (QueryList order matches template order)
    return side === 'current' ? els[0]?.nativeElement : els[1]?.nativeElement;
  }

  private _refreshScrollState(): void {
    (['current', 'compared'] as const).forEach((side) => {
      const el = this._getScrollEl(side);
      if (!el) return;
      this._scrollState[side] = {
        left: el.scrollLeft > 0,
        right: el.scrollLeft + el.clientWidth < el.scrollWidth - this._scrollRightMargin
      };
    });
    this.cdr.detectChanges();
  }

  onRunsScroll(side: 'current' | 'compared'): void {
    const el = this._getScrollEl(side);
    if (!el) return;
    this._scrollState[side] = {
      left: el.scrollLeft > 0,
      right: el.scrollLeft + el.clientWidth < el.scrollWidth - this._scrollRightMargin
    };
  }

  canScrollLeft(side: 'current' | 'compared'): boolean {
    return this._scrollState[side].left;
  }

  canScrollRight(side: 'current' | 'compared'): boolean {
    return this._scrollState[side].right;
  }

  private _scrollInterval: ReturnType<typeof setInterval> | null = null;
  private readonly _scrollRightMargin = 60; // px — stop before the real right edge

  startScroll(side: 'current' | 'compared', direction: 'left' | 'right'): void {
    this.stopScroll();
    const el = this._getScrollEl(side);
    if (!el) return;
    const step = direction === 'right' ? 4 : -4;
    this._scrollInterval = setInterval(() => {
      const maxScroll = el.scrollWidth - el.clientWidth - this._scrollRightMargin;
      if (direction === 'right' && el.scrollLeft >= maxScroll) {
        this.stopScroll();
        return;
      }
      el.scrollLeft += step;
    }, 16); // ~60fps
  }

  stopScroll(): void {
    if (this._scrollInterval !== null) {
      clearInterval(this._scrollInterval);
      this._scrollInterval = null;
    }
  }

  // Emits once when the dataset has been successfully loaded — used to gate
  // the bot-switch detection so it only activates after the initial load is done.
  private readonly datasetLoaded$ = new Subject<void>();

  ngOnInit(): void {
    // Step 1 — initial load: read the route param once, wait for first valid configuration.
    this.route.params
      .pipe(
        take(1),
        switchMap((params) =>
          this.botConfiguration.configurations.pipe(
            filter((confs) => !!confs.length),
            take(1),
            switchMap(() => [params])
          )
        )
      )
      .subscribe((params) => this.fetchDataset(params['id']));

    // Step 2 — bot switch detection: only starts listening after the dataset is loaded.
    // This prevents the initial burst of configurations emissions from triggering
    // a premature navigation back to the board.
    this.datasetLoaded$
      .pipe(
        take(1),
        switchMap(() =>
          this.botConfiguration.configurations.pipe(
            filter((confs) => !!confs.length),
            skip(1)
          )
        ),
        takeUntil(this.destroy$)
      )
      .subscribe(() => this.router.navigate(['/quality/datasets']));
  }

  fetchDataset(datasetId: string): void {
    this.loading = true;

    // Always fetch the full dataset individually — GET /datasets returns DatasetLight
    // entries without settingsSnapshot, which are required in this view.
    this.datasetsService
      .getDataset(datasetId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (dataset) => this._initFromDataset(dataset),
        error: () => this.router.navigate(['/quality/datasets'])
      });
  }

  private _initFromDataset(dataset: Dataset): void {
    this.dataset = dataset;
    this.datasetLoaded$.next();
    this.comparableRuns = this._buildComparableRuns(dataset);
    this.currentRun = this.comparableRuns[0] ?? null;

    // Run B must be a different completed run, including when opening a direct link.
    const compareRunId = this.route.snapshot.queryParams['compareRunId'];
    const comparisonCandidates = this.comparableRuns.filter((run) => run.id !== this.currentRun?.id);
    this.comparisonRun = comparisonCandidates.find((run) => run.id === compareRunId) ?? comparisonCandidates[0] ?? null;

    if (this.currentRun) this.fetchRunEntries();
    this.loading = false;
  }

  fetchRunEntries(): void {
    if (!this.currentRun) return;

    const latestJudgement = (run: DatasetRun | null) =>
      run ? this.datasetsService.getLatestRunJudgement(this.dataset.id, run.id).pipe(catchError(() => of(null))) : of(null);

    this.loadingEntries = true;
    forkJoin({
      current: this.datasetsService.getRunActions(this.dataset.id, this.currentRun.id),
      comparison: this.comparisonRun ? this.datasetsService.getRunActions(this.dataset.id, this.comparisonRun.id) : of([]),
      currentJudgement: latestJudgement(this.currentRun),
      comparisonJudgement: latestJudgement(this.comparisonRun)
    })
      .pipe(
        finalize(() => (this.loadingEntries = false)),
        takeUntil(this.destroy$)
      )
      .subscribe(({ current, comparison, currentJudgement, comparisonJudgement }) => {
        this.currentRunActions = current as DatasetRunAction[];
        this.comparisonRunActions = comparison as DatasetRunAction[];
        this._diffFlagsByQuestionId = this._buildDiffFlags(this.currentRunActions, this.comparisonRunActions);
        this.currentJudgement = currentJudgement;
        this.comparisonJudgement = comparisonJudgement;
        this._currentJudgementByQuestionId = this._indexJudgement(currentJudgement);
        this._comparisonJudgementByQuestionId = this._indexJudgement(comparisonJudgement);
      });
  }

  private _indexJudgement(judgement: DatasetRunJudgement | null): Map<string, DatasetQuestionJudgement> {
    return new Map((judgement?.questions ?? []).map((question) => [question.questionId, question]));
  }

  selectCurrentRun(run: DatasetRun): void {
    this.currentRun = run;
    this.fetchRunEntries();
  }

  selectComparableRun(run: DatasetRun): void {
    this.comparisonRun = run;
    this.fetchRunEntries();
  }

  isRunSelectable(which: 'current' | 'compared', entry: DatasetRun): boolean {
    if (entry.id === this.currentRun?.id || entry.id === this.comparisonRun?.id) return false;

    if (which === 'current' && this.comparisonRun && entry.startTime < this.comparisonRun.startTime) {
      return false;
    }

    if (which === 'compared' && this.currentRun && entry.startTime > this.currentRun.startTime) {
      return false;
    }

    return true;
  }

  getPrevEntryTooltip(run: DatasetRun) {
    const date = this.datePipe.transform(run.startTime, 'y/MM/dd - HH:mm');
    const description = this.transloco.translate('quality.dataset-detail.run_started_by_tooltip', {
      startedBy: run.startedBy,
      date: date
    });
    return run.note ? `${run.note} — ${description}` : description;
  }

  /** Answer type and RAG status counters of a run, without the empty ones. */
  runStatusCounters(run: DatasetRun): { key: string; count: number }[] {
    const stats = run.stats;
    const statuses = stats.ragAnswerStatusCounts;
    const counters: [string, number][] = [
      ['intent_label', stats.nonRagAnswers],
      ['small_talk_label', statuses.small_talk],
      ['found_in_context_label', statuses.found_in_context],
      ['not_found_in_context_label', statuses.not_found_in_context],
      ['human_escalation_label', statuses.human_escalation],
      ['out_of_scope_label', statuses.out_of_scope],
      ['injection_attempt_label', statuses.injection_attempt],
      ['technical_error_label', statuses.technical_error]
    ];
    return counters.filter(([, count]) => count > 0).map(([key, count]) => ({ key: 'quality.dataset-detail.' + key, count }));
  }

  getRunDuration(run: DatasetRun): string {
    if (!run.endTime) return '-';
    const durationMs = new Date(run.endTime).getTime() - new Date(run.startTime).getTime();
    return this.datasetsService.formatDuration(durationMs);
  }

  // ── Diff flag computation ─────────────────────────────────────────────────

  /**
   * Pre-computes diff flags for every question that appears in either run.
   * Called once after fetchRunEntries() resolves — never recomputed during
   * change detection cycles.
   */
  private _buildDiffFlags(currentActions: DatasetRunAction[], comparisonActions: DatasetRunAction[]): Map<string, RunDiffFlags> {
    const map = new Map<string, RunDiffFlags>();
    if (!currentActions?.length || !comparisonActions?.length) return map;

    const byId = (actions: DatasetRunAction[]) => new Map(actions.map((a) => [a.questionId, a]));
    const currentById = byId(currentActions);
    const comparisonById = byId(comparisonActions);

    const allIds = new Set([...currentById.keys(), ...comparisonById.keys()]);

    for (const qId of allIds) {
      const a = currentById.get(qId) ?? null;
      const b = comparisonById.get(qId) ?? null;

      map.set(qId, {
        statusDiff: this._hasStatusDiff(a, b),
        sourceDiff: this._hasSourceDiff(a, b),
        typeDiff: this._hasTypeDiff(a, b),
        questionDiff: this._hasQuestionDiff(a, b)
      });
    }

    return map;
  }

  /** Compares the RAG answer status (found_in_context, out_of_scope, …) between runs. */
  private _hasStatusDiff(a: DatasetRunAction | null, b: DatasetRunAction | null): boolean {
    if (!a?.action?.ragDebug?.answer?.status || !b?.action?.ragDebug?.answer?.status) return false;

    const statusA = a.action.ragDebug.answer.status ?? null;
    const statusB = b.action.ragDebug.answer.status ?? null;
    if (statusA == null && statusB == null) return false;
    return statusA !== statusB;
  }

  /** True when the source sets differ between two RAG runs (by url+title identity). */
  private _hasSourceDiff(a: DatasetRunAction | null, b: DatasetRunAction | null): boolean {
    if (!a?.action?.metadata?.isGenAiRagAnswer || !b?.action?.metadata?.isGenAiRagAnswer) return false;

    const footnotesA = a.action.message?.footnotes ?? [];
    const footnotesB = b.action.message?.footnotes ?? [];

    if (!footnotesA.length && !footnotesB.length) return false;
    if (footnotesA.length !== footnotesB.length) return true;

    const keyOf = (s: { url?: string; title?: string }) => `${s.url ?? ''}::${s.title ?? ''}`;
    const setA = new Set(footnotesA.map(keyOf));

    for (const s of footnotesB) {
      if (!setA.has(keyOf(s))) return true;
    }
    return false;
  }

  /** True when the answer type (RAG vs non-RAG) changed between the two runs. */
  private _hasTypeDiff(a: DatasetRunAction | null, b: DatasetRunAction | null): boolean {
    if (!a?.action || !b?.action) return false;
    return !!a.action.metadata?.isGenAiRagAnswer !== !!b.action.metadata?.isGenAiRagAnswer;
  }

  /** True when ragDebug.user_question differs between two RAG runs. */
  private _hasQuestionDiff(a: DatasetRunAction | null, b: DatasetRunAction | null): boolean {
    if (!a?.action?.metadata?.isGenAiRagAnswer || !b?.action?.metadata?.isGenAiRagAnswer) return false;
    const qA = a.action.ragDebug?.user_question;
    const qB = b.action.ragDebug?.user_question;
    if (qA == null || qB == null) return false;
    return qA.trim() !== qB.trim();
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  private _buildComparableRuns(dataset: Dataset): DatasetRun[] {
    return (dataset.runs ?? [])
      .filter((r) => r.state === DatasetRunState.COMPLETED)
      .sort((a, b) => new Date(b.startTime).getTime() - new Date(a.startTime).getTime());
  }

  // ── Settings diff helpers ─────────────────────────────────────────────────

  compareSettings(tab: SettingsDiffCurrentTabs): void {
    this.dialogService.openDialog(DatasetDetailSettingsDiffComponent, {
      context: {
        currentRun: this.currentRun,
        comparisonRun: this.comparisonRun,
        currentTab: tab
      }
    });
  }

  /** Export run A (never the comparison run), preselecting the questions displayed by the filters. */
  exportRun(): void {
    this.dialogService.openDialog(DatasetRunExportComponent, {
      context: {
        dataset: this.dataset,
        run: this.currentRun,
        runActions: this.currentRunActions ?? [],
        judgement: this.currentJudgement,
        preselectedQuestionIds: this.anyQuestionFilterActive ? this.filteredQuestions.map((question) => question.id) : []
      }
    });
  }

  hasPromptsDiff(): boolean {
    if (!this.comparisonRun) return false;
    return (
      this.currentRun.settingsSnapshot.questionAnsweringPrompt.template !==
        this.comparisonRun.settingsSnapshot.questionAnsweringPrompt.template ||
      this.currentRun.settingsSnapshot.questionCondensingPrompt.template !==
        this.comparisonRun.settingsSnapshot.questionCondensingPrompt.template
    );
  }

  hasSettingsDiff(): boolean {
    if (!this.comparisonRun) return false;
    const current = this.currentRun.settingsSnapshot ?? {};
    const comparison = this.comparisonRun.settingsSnapshot ?? {};
    const excludedKeys = ['questionAnsweringPrompt', 'questionCondensingPrompt', 'indexSessionId'];
    // Recorded only by recent runs: absent on one side, they cannot be compared.
    (['documentCompressor', 'businessRules'] as const)
      .filter((key) => !current[key] || !comparison[key])
      .forEach((key) => excludedKeys.push(key));
    return hasDiffExcluding(current, comparison, excludedKeys);
  }

  hasIndexingSessionDiff(): boolean {
    if (!this.comparisonRun) return false;
    return this.currentRun.settingsSnapshot.indexSessionId !== this.comparisonRun.settingsSnapshot.indexSessionId;
  }

  ngOnDestroy(): void {
    this.stopScroll();
    this.datasetLoaded$.complete();
    this.destroy$.next(true);
    this.destroy$.complete();
  }
}
