import { Component, inject, OnDestroy, OnInit } from '@angular/core';
import { NbDialogRef } from '@nebular/theme';
import { saveAs } from 'file-saver-es';
import { of, Subject } from 'rxjs';
import { catchError, takeUntil } from 'rxjs/operators';
import { RestService } from '../../../../core-nlp/rest/rest.service';
import { StateService } from '../../../../core-nlp/state.service';
import {
  Dataset,
  DatasetQuestion,
  DatasetQuestionJudgement,
  DatasetRun,
  DatasetRunAction,
  DatasetRunBusinessRules,
  DatasetRunJudgement
} from '../../models';
import { judgeVerdictLabelKey, JUDGE_VERDICT_STATUS, ragAnswerStatusLevel } from '../../judge-utils';
import { buildRunExport } from './run-export';

interface ExportedQuestion {
  question: DatasetQuestion;
  answerStatus: string | null;
  judgement: DatasetQuestionJudgement | null;
}

/** Business rules as returned by the bot configuration. */
interface BotBusinessRules {
  coveredTopics: string[];
  excludedTopics: string[];
  lexiconGroups: { terms: string[] }[];
}

@Component({
  selector: 'tock-dataset-run-export',
  templateUrl: './run-export.component.html',
  styleUrl: './run-export.component.scss',
  standalone: false
})
export class DatasetRunExportComponent implements OnInit, OnDestroy {
  private readonly destroy$ = new Subject<boolean>();

  readonly dialogRef = inject<NbDialogRef<DatasetRunExportComponent>>(NbDialogRef);
  private readonly rest = inject(RestService);
  private readonly state = inject(StateService);

  // Injected by the dialog caller
  dataset: Dataset;
  run: DatasetRun;
  runActions: DatasetRunAction[] = [];
  judgement: DatasetRunJudgement | null = null;
  /** Questions selected when the modal opens (the ones displayed by the detail filters). */
  preselectedQuestionIds: string[] = [];

  readonly verdictStatus = JUDGE_VERDICT_STATUS;
  readonly verdictLabelKey = judgeVerdictLabelKey;
  readonly answerStatusLevel = ragAnswerStatusLevel;

  questions: ExportedQuestion[] = [];
  selectedIds = new Set<string>();
  includeDocuments = false;

  /** Rules recorded with the run, or read from the current configuration for older runs. */
  businessRulesFromRun = true;
  loadingBusinessRules = false;
  private currentBusinessRules: DatasetRunBusinessRules | null = null;

  estimatedSize = 0;

  ngOnInit(): void {
    const actionsByQuestionId = new Map(this.runActions.map((action) => [action.questionId, action]));
    const judgementsByQuestionId = new Map((this.judgement?.questions ?? []).map((question) => [question.questionId, question]));
    this.questions = this.dataset.questions.map((question) => {
      const action = actionsByQuestionId.get(question.id)?.action;
      return {
        question,
        answerStatus: action?.metadata?.isGenAiRagAnswer ? action.ragDebug?.answer?.status ?? null : null,
        judgement: judgementsByQuestionId.get(question.id) ?? null
      };
    });
    this.selectedIds = new Set(this.preselectedQuestionIds.length ? this.preselectedQuestionIds : this.dataset.questions.map((q) => q.id));

    this.businessRulesFromRun = !!this.run.settingsSnapshot?.businessRules;
    if (this.businessRulesFromRun) {
      this.refreshEstimate();
    } else {
      this.loadCurrentBusinessRules();
    }
  }

  private loadCurrentBusinessRules(): void {
    this.loadingBusinessRules = true;
    this.rest
      .get<BotBusinessRules>(`/gen-ai/bots/${this.state.currentApplication.name}/configuration/business-rules`, (rules) => rules)
      .pipe(
        catchError(() => of(null)),
        takeUntil(this.destroy$)
      )
      .subscribe((rules) => {
        this.currentBusinessRules = rules
          ? {
              coveredTopics: rules.coveredTopics ?? [],
              excludedTopics: rules.excludedTopics ?? [],
              lexiconGroups: (rules.lexiconGroups ?? []).map((group) => group.terms)
            }
          : null;
        this.loadingBusinessRules = false;
        this.refreshEstimate();
      });
  }

  isSelected(questionId: string): boolean {
    return this.selectedIds.has(questionId);
  }

  toggle(questionId: string, selected: boolean): void {
    if (selected) this.selectedIds.add(questionId);
    else this.selectedIds.delete(questionId);
    this.refreshEstimate();
  }

  selectAll(selected: boolean): void {
    this.selectedIds = new Set(selected ? this.questions.map((q) => q.question.id) : []);
    this.refreshEstimate();
  }

  get allSelected(): boolean {
    return this.selectedIds.size === this.questions.length;
  }

  toggleIncludeDocuments(include: boolean): void {
    this.includeDocuments = include;
    this.refreshEstimate();
  }

  /** Size of the file to download, shown to keep exports small enough to be shared with an LLM. */
  refreshEstimate(): void {
    this.estimatedSize = new Blob([this.serialize()]).size;
  }

  export(): void {
    const blob = new Blob([this.serialize()], { type: 'application/json;charset=utf-8' });
    saveAs(blob, this.fileName());
    this.dialogRef.close();
  }

  private serialize(): string {
    const exported = buildRunExport(this.dataset, this.run, this.runActions, this.judgement, {
      questionIds: this.selectedIds,
      includeDocuments: this.includeDocuments,
      currentBusinessRules: this.currentBusinessRules
    });
    return JSON.stringify(exported, null, 2);
  }

  private fileName(): string {
    const name = (this.dataset.name ?? 'dataset')
      .normalize('NFD')
      .replace(/[̀-ͯ]/g, '')
      .replace(/[^a-zA-Z0-9]+/g, '_')
      .replace(/^_|_$/g, '');
    const date = (this.run.startTime ?? '').slice(0, 16).replace(/[-:]/g, '').replace('T', '_');
    return `${name}_run_${date}.json`;
  }

  ngOnDestroy(): void {
    this.destroy$.next(true);
    this.destroy$.complete();
  }
}
