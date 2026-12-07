import { Component, ElementRef, Input, OnDestroy, ViewChild } from '@angular/core';
import { EMPTY, Observable, Subject, interval } from 'rxjs';
import { catchError, exhaustMap, finalize, startWith, takeUntil, takeWhile } from 'rxjs/operators';
import {
  Dataset,
  DatasetRun,
  DatasetRunJudgementEstimate,
  DatasetRunJudgementState,
  DatasetRunJudgementSummary,
  DatasetRunState
} from '../../models';
import { isJudgementActive, judgeFlagCount, judgeNotJudgedCount, judgeProcessedCount } from '../../judge-utils';
import { DatasetsService } from '../../services/datasets.service';
import { DialogService } from '../../../../core-nlp/dialog.service';
import { ChoiceDialogComponent } from '../../../../shared/components';
import { DatasetCreateComponent } from '../../dataset-create/dataset-create.component';
import { StateService } from '../../../../core-nlp/state.service';
import { SampleCreateFromRunComponent } from '../../sample-create-from-run/sample-create-from-run.component';
import { TestDialogService } from '../../../../shared/components/test-dialog/test-dialog.service';
import { copyToClipboard } from '../../../../shared/utils';
import { NbToastrService } from '@nebular/theme';
import { TranslocoService } from '@jsverse/transloco';

@Component({
  selector: 'tock-datasets-board-entry',
  templateUrl: './datasets-board-entry.component.html',
  styleUrl: './datasets-board-entry.component.scss',
  standalone: false
})
export class DatasetsBoardEntryComponent implements OnDestroy {
  destroy$: Subject<void> = new Subject<void>();

  displayQuestionsDetail: boolean = false;
  displayRunsDetail: boolean = false;

  datasetRunState = DatasetRunState;
  readonly runStateIcons: Record<DatasetRunState, string> = {
    [DatasetRunState.QUEUED]: 'hourglass-split',
    [DatasetRunState.RUNNING]: 'arrow-repeat',
    [DatasetRunState.COMPLETED]: 'check-circle',
    [DatasetRunState.CANCELLED]: 'stop-circle'
  };

  runDurations$: Record<string, Observable<string>> = {};
  latestCompletedRun: DatasetRun | null = null;

  editingNoteRunId: string | null = null;
  noteDraft = '';
  savingNote = false;
  readonly noteMaxLength = 200;

  @ViewChild('noteInput') set noteInput(input: ElementRef<HTMLInputElement> | undefined) {
    input?.nativeElement.focus();
  }

  private _pollingRunIds = new Set<string>();
  private _pollingJudgementRunIds = new Set<string>();

  readonly judgementState = DatasetRunJudgementState;
  readonly flagCount = judgeFlagCount;
  readonly notJudgedCount = judgeNotJudgedCount;
  readonly processedCount = judgeProcessedCount;
  readonly isJudgementActive = isJudgementActive;
  startingJudgementRunId: string | null = null;

  @Input() set dataset(dataset: Dataset) {
    this._dataset = dataset;
    this.latestCompletedRun = dataset.runs
      .filter((run) => run.state === DatasetRunState.COMPLETED)
      .reduce<DatasetRun | null>((latest, run) => (!latest || new Date(run.startTime) > new Date(latest.startTime) ? run : latest), null);

    dataset.runs.forEach((run) => {
      const isActive = run.state === DatasetRunState.QUEUED || run.state === DatasetRunState.RUNNING;
      const existing$ = this.runDurations$[run.id];

      if (!existing$ || (!isActive && run.endTime)) {
        this.runDurations$ = {
          ...this.runDurations$,
          [run.id]: this.datasetsService.getRunDuration(run).pipe(takeUntil(this.destroy$))
        };
      }

      if (isActive && !this._pollingRunIds.has(run.id)) {
        this._startPolling(run);
      }

      if (isJudgementActive(run.latestJudgement) && !this._pollingJudgementRunIds.has(run.id)) {
        this._startJudgementPolling(run);
      }
    });
  }

  get dataset(): Dataset {
    return this._dataset;
  }
  private _dataset: Dataset;

  constructor(
    private datasetsService: DatasetsService,
    private dialogService: DialogService,
    private stateService: StateService,
    private toastrService: NbToastrService,
    private testDialogService: TestDialogService,
    private transloco: TranslocoService
  ) {}

  getLatestRun(): DatasetRun | null {
    return this.datasetsService.getLatestRun(this.dataset);
  }

  // ── Action availability helpers ───────────────────────────────────────────
  get latestRunState(): DatasetRunState | null {
    return this.getLatestRun()?.state ?? null;
  }

  get hasActiveRun(): boolean {
    return this.latestRunState === DatasetRunState.QUEUED || this.latestRunState === DatasetRunState.RUNNING;
  }

  get canPlay(): boolean {
    return !this.hasActiveRun;
  }

  get canCancel(): boolean {
    return this.hasActiveRun;
  }

  get canViewHistory(): boolean {
    return !!this.dataset.runs.length;
  }

  get canEdit(): boolean {
    return !this.hasActiveRun;
  }

  get canDelete(): boolean {
    return !this.hasActiveRun;
  }

  runDataset(): void {
    this.datasetsService
      .createRun(this.dataset.id, { language: this.stateService.currentLocale })
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        error: (err) => console.error('Failed to create run', err)
      });
  }

  editRunNote(run: DatasetRun): void {
    if (this.savingNote) return;
    this.editingNoteRunId = run.id;
    this.noteDraft = run.note ?? '';
  }

  cancelNoteEdit(): void {
    if (!this.savingNote) this.editingNoteRunId = null;
  }

  saveRunNote(run: DatasetRun, event?: Event): void {
    if ((event instanceof KeyboardEvent && event.isComposing) || this.savingNote || this.noteDraft.length > this.noteMaxLength) return;
    const note = this.noteDraft.trim();
    if (note === (run.note ?? '')) {
      this.cancelNoteEdit();
      return;
    }
    this.savingNote = true;
    this.datasetsService
      .updateRunNote(this.dataset.id, run.id, note)
      .pipe(
        takeUntil(this.destroy$),
        finalize(() => (this.savingNote = false))
      )
      .subscribe({
        next: () => (this.editingNoteRunId = null),
        error: () => this.toastrService.danger(this.transloco.translate('quality.dataset-board-entry.save_note_error'))
      });
  }

  private _startPolling(run: DatasetRun): void {
    this._pollingRunIds.add(run.id);

    interval(5_000)
      .pipe(
        startWith(0),
        exhaustMap(() => this.datasetsService.getRun(this.dataset.id, run.id).pipe(catchError(() => EMPTY))),
        takeWhile((r) => r.state === DatasetRunState.QUEUED || r.state === DatasetRunState.RUNNING, true), // stops on COMPLETED or CANCELLED
        takeUntil(this.destroy$),
        finalize(() => this._pollingRunIds.delete(run.id))
      )
      .subscribe({
        next: (updated) => {
          this.datasetsService.updateRunState(this.dataset.id, run.id, {
            state: updated.state,
            stats: updated.stats,
            ...(updated.endTime ? { endTime: updated.endTime } : {})
          });
        }
      });
  }

  confirmCancelRun(run: DatasetRun | null): void {
    if (!run) return;

    const action = this.transloco.translate('quality.dataset-board-entry.cancel_dataset_run_dialog_confirm');
    const dialogRef = this.dialogService.openDialog(ChoiceDialogComponent, {
      context: {
        title: this.transloco.translate('quality.dataset-board-entry.cancel_dataset_run_dialog_title'),
        subtitle: this.transloco.translate('quality.dataset-board-entry.cancel_dataset_run_dialog_message'),
        modalStatus: 'warning',
        actions: [
          {
            actionName: this.transloco.translate('common.actions.cancel'),
            buttonStatus: 'basic',
            ghost: true
          },
          { actionName: action, buttonStatus: 'warning' }
        ]
      }
    });
    dialogRef.onClose.subscribe((result) => {
      if (result.toLowerCase() === action.toLowerCase()) this.cancelRun(run);
    });
  }

  cancelRun(run: DatasetRun): void {
    this.datasetsService
      .cancelRun(this.dataset.id, run.id)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        error: (err) => console.error('Failed to cancel run', err)
      });
  }

  confirmDeleteDataset(): void {
    const action = this.transloco.translate('common.actions.permanently-delete');
    const dialogRef = this.dialogService.openDialog(ChoiceDialogComponent, {
      context: {
        title: this.transloco.translate('quality.dataset-board-entry.delete_dataset_dialog_title'),
        subtitle: this.transloco.translate('quality.dataset-board-entry.delete_dataset_dialog_message', { datasetName: this.dataset.name }),
        modalStatus: 'danger',
        actions: [
          { actionName: this.transloco.translate('common.actions.cancel'), buttonStatus: 'basic', ghost: true },
          { actionName: action, buttonStatus: 'danger' }
        ]
      }
    });
    dialogRef.onClose.subscribe((result) => {
      if (result.toLowerCase() === action.toLowerCase()) this.deleteDataset();
    });
  }

  deleteDataset(): void {
    this.datasetsService
      .deleteDataset(this.dataset.id)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        error: (err) => console.error('Failed to delete dataset', err)
      });
  }

  editDataset(): void {
    this.dialogService.openDialog(DatasetCreateComponent, {
      context: { dataset: this.dataset }
    });
  }

  confirmDeleteRun(run: DatasetRun): void {
    const action = this.transloco.translate('common.actions.permanently-delete');
    const dialogRef = this.dialogService.openDialog(ChoiceDialogComponent, {
      context: {
        title: this.transloco.translate('quality.dataset-board-entry.delete_dataset_run_dialog_title'),
        subtitle: this.transloco.translate('quality.dataset-board-entry.delete_dataset_run_dialog_message', {
          datasetName: this.dataset.name
        }),
        modalStatus: 'danger',
        actions: [
          { actionName: this.transloco.translate('common.actions.cancel'), buttonStatus: 'basic', ghost: true },
          { actionName: action, buttonStatus: 'danger' }
        ]
      }
    });
    dialogRef.onClose.subscribe((result) => {
      if (result.toLowerCase() === action.toLowerCase()) {
        this.deleteRun(run);
      }
    });
  }

  deleteRun(run: DatasetRun): void {
    this.datasetsService
      .deleteRun(this.dataset.id, run.id)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        error: (err) => console.error('Failed to delete run', err)
      });
  }

  createSample(run: DatasetRun) {
    this.dialogService.openDialog(SampleCreateFromRunComponent, {
      context: { dataset: this.dataset, run }
    });
  }

  getStateColor(state: DatasetRunState): string {
    switch (state) {
      case DatasetRunState.QUEUED:
        return 'text-warning';
      case DatasetRunState.RUNNING:
        return 'text-info';
      case DatasetRunState.COMPLETED:
        return 'text-success';
      case DatasetRunState.CANCELLED:
        return 'text-danger';
      default:
        return 'text-basic';
    }
  }

  switchQuestionsDetail(): void {
    this.displayQuestionsDetail = !this.displayQuestionsDetail;
    if (this.displayQuestionsDetail) this.displayRunsDetail = false;
  }

  switchRunsDetail(): void {
    this.displayRunsDetail = !this.displayRunsDetail;
    if (this.displayRunsDetail) this.displayQuestionsDetail = false;
  }

  testSentence(question: string) {
    this.testDialogService.testSentenceDialog({
      sentenceText: question
    });
  }

  copyString(str: string) {
    copyToClipboard(str);
    this.toastrService.success(
      this.transloco.translate('common.messages.stringCopiedToClipboard'),
      this.transloco.translate('common.messages.clipboard')
    );
  }

  getPercentageNotFound(run: DatasetRun): number {
    const { totalQuestions, ragAnswerStatusCounts } = run.stats;
    return totalQuestions > 0 ? (ragAnswerStatusCounts.not_found_in_context / totalQuestions) * 100 : 0;
  }

  /** Execution failures and RAG technical errors. */
  getFailuresCount(run: DatasetRun): number {
    return run.stats.failedQuestions + (run.stats.ragAnswerStatusCounts?.technical_error ?? 0);
  }

  // ── LLM judge ─────────────────────────────────────────────────────────────

  get isJudgeConfigured(): boolean {
    return this.dataset.judgePromptVersion != null;
  }

  isOutdatedJudgePrompt(judgement: DatasetRunJudgementSummary): boolean {
    return this.isJudgeConfigured && judgement.promptVersion !== this.dataset.judgePromptVersion;
  }

  judgeFlagsTooltip(judgement: DatasetRunJudgementSummary): string {
    const { groundTruthReviewNeeded, unsupportedExtraFacts, statusInconsistent } = judgement.stats;
    return this.transloco.translate('quality.dataset-board-entry.judge_flags_tooltip', {
      groundTruth: groundTruthReviewNeeded,
      unsupported: unsupportedExtraFacts,
      status: statusInconsistent
    });
  }

  confirmJudgeRun(run: DatasetRun): void {
    this.startingJudgementRunId = run.id;
    this.datasetsService
      .estimateRunJudgement(this.dataset.id, run.id)
      .pipe(
        takeUntil(this.destroy$),
        finalize(() => (this.startingJudgementRunId = null))
      )
      .subscribe((estimate) => this._openJudgeConfirmation(run, estimate));
  }

  private _openJudgeConfirmation(run: DatasetRun, estimate: DatasetRunJudgementEstimate): void {
    const action = this.transloco.translate('quality.dataset-board-entry.judge_dialog_confirm');
    const skipped = Object.entries(estimate.skipReasonCounts)
      .filter(([, count]) => count > 0)
      .map(([reason, count]) =>
        this.transloco.translate('quality.dataset-board-entry.judge_dialog_skipped', {
          count,
          reason: this.transloco.translate('quality.dataset-judge.skip_reasons.' + reason)
        })
      );

    const dialogRef = this.dialogService.openDialog(ChoiceDialogComponent, {
      context: {
        title: this.transloco.translate('quality.dataset-board-entry.judge_dialog_title'),
        subtitle: this.transloco.translate('quality.dataset-board-entry.judge_dialog_message', {
          count: estimate.judgeableQuestions,
          tokens: estimate.estimatedInputTokens.toLocaleString(),
          model: estimate.llmModel,
          version: estimate.promptVersion
        }),
        list: skipped,
        modalStatus: 'primary',
        actions: [
          { actionName: this.transloco.translate('common.actions.cancel'), buttonStatus: 'basic', ghost: true },
          { actionName: action, buttonStatus: 'primary' }
        ]
      }
    });
    dialogRef.onClose.subscribe((result) => {
      if (result?.toLowerCase() === action.toLowerCase()) this.startJudgement(run);
    });
  }

  startJudgement(run: DatasetRun): void {
    this.datasetsService
      .startRunJudgement(this.dataset.id, run.id)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: () => {
          if (!this._pollingJudgementRunIds.has(run.id)) this._startJudgementPolling(run);
        },
        error: (err) => console.error('Failed to start the run judgement', err)
      });
  }

  confirmCancelJudgement(run: DatasetRun): void {
    const judgement = run.latestJudgement;
    if (!judgement) return;

    const action = this.transloco.translate('quality.dataset-board-entry.judge_cancel_dialog_confirm');
    const dialogRef = this.dialogService.openDialog(ChoiceDialogComponent, {
      context: {
        title: this.transloco.translate('quality.dataset-board-entry.judge_cancel_dialog_title'),
        subtitle: this.transloco.translate('quality.dataset-board-entry.judge_cancel_dialog_message'),
        modalStatus: 'warning',
        actions: [
          { actionName: this.transloco.translate('common.actions.cancel'), buttonStatus: 'basic', ghost: true },
          { actionName: action, buttonStatus: 'warning' }
        ]
      }
    });
    dialogRef.onClose.subscribe((result) => {
      if (result?.toLowerCase() === action.toLowerCase()) {
        this.datasetsService
          .cancelRunJudgement(this.dataset.id, run.id, judgement.id)
          .pipe(takeUntil(this.destroy$))
          .subscribe({ error: (err) => console.error('Failed to cancel the run judgement', err) });
      }
    });
  }

  private _startJudgementPolling(run: DatasetRun): void {
    this._pollingJudgementRunIds.add(run.id);

    interval(5_000)
      .pipe(
        startWith(0),
        exhaustMap(() => this.datasetsService.getRun(this.dataset.id, run.id).pipe(catchError(() => EMPTY))),
        takeWhile((updated) => isJudgementActive(updated.latestJudgement), true),
        takeUntil(this.destroy$),
        finalize(() => this._pollingJudgementRunIds.delete(run.id))
      )
      .subscribe({
        next: (updated) => this.datasetsService.updateRunJudgement(this.dataset.id, run.id, updated.latestJudgement ?? null)
      });
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }
}
