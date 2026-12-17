import { Component, inject, Input, OnChanges, SimpleChanges } from '@angular/core';
import {
  ContextDiffResult,
  DatasetQuestion,
  DatasetQuestionJudgement,
  DatasetRunAction,
  DatasetRunActionState,
  DatasetRunActionDisplayState,
  SourceContextNote,
  SourcesDiffResult,
  SourceInfos
} from '../../models';
import {
  CONTEXT_COVERAGE_STATUS,
  JUDGE_VERDICT_STATUS,
  answerGroundingStatus,
  contextCoverage,
  judgeVerdictLabelKey,
  ragAnswerStatusLevel,
  subQuestionCoverage
} from '../../judge-utils';
import { DialogReport } from '../../../../shared/model/dialog-data';
import { markedParser } from '../../../../shared/utils/markup.utils';
import { DomSanitizer, SafeHtml } from '@angular/platform-browser';
import { EventType } from '../../../../core/model/configuration';
import { TranslocoService } from '@jsverse/transloco';

interface RetrievedContext {
  documents: { content?: string; metadata?: SourceInfos['metadata'] }[];
  usageByChunk: Map<string, { reason?: string | null }>;
}

@Component({
    selector: 'tock-dataset-detail-entry',
    templateUrl: './dataset-detail-entry.component.html',
    styleUrl: './dataset-detail-entry.component.scss',
    standalone: false
})
export class DatasetDetailEntryComponent implements OnChanges {
  readonly DatasetRunActionDisplayState = DatasetRunActionDisplayState;

  loading: boolean = true;
  /** Cards start folded: the header carries what is needed to pick the ones to open. */
  folded: boolean = true;
  truncateTitle: boolean = true;
  formatting: boolean = true;

  @Input() currentRunActions: DatasetRunAction[];
  @Input() comparisonRunActions: DatasetRunAction[];
  @Input() question: DatasetQuestion;
  @Input() currentJudgement: DatasetQuestionJudgement | null = null;
  @Input() comparisonJudgement: DatasetQuestionJudgement | null = null;
  @Input() currentJudgePromptVersion: number | null = null;
  @Input() comparisonJudgePromptVersion: number | null = null;

  /** "Fold all / unfold all" of the detail page; overrides the state set on this card. */
  @Input() set foldAll(foldAll: boolean) {
    this.folded = foldAll;
  }

  readonly verdictStatus = JUDGE_VERDICT_STATUS;
  readonly verdictLabelKey = judgeVerdictLabelKey;
  readonly groundingStatus = answerGroundingStatus;
  readonly coverage = contextCoverage;
  readonly coverageStatus = CONTEXT_COVERAGE_STATUS;
  readonly subQuestions = subQuestionCoverage;
  readonly answerStatusLevel = ragAnswerStatusLevel;

  /** Status of the RAG answer of each run (found_in_context, not_found_in_context...), null for a non RAG answer. */
  currentAnswerStatus: string | null = null;
  comparisonAnswerStatus: string | null = null;

  get hasJudgement(): boolean {
    return !!this.currentJudgement || !!this.comparisonJudgement;
  }

  currentAction: DatasetRunAction | null = null;
  comparisonAction: DatasetRunAction | null = null;

  currentActionAnswer: SafeHtml | null = null;
  comparisonActionAnswer: SafeHtml | null = null;

  // Minimal DialogReport built once per side so the annotation modal context is a
  // stable reference across change detection cycles. Null when the side has no
  // annotatable answer (no dialogId or no action report).
  currentAnnotationDialog: DialogReport | null = null;
  comparisonAnnotationDialog: DialogReport | null = null;

  // Computed once per ngOnChanges — null when no comparison or sources are not RAG
  sourceDiff: SourcesDiffResult | null = null;

  /** Chunks retrieved by one run only (null without comparison or retrieval debug data). */
  contextDiff: ContextDiffResult | null = null;
  private _sourceNotes = new Map<SourceInfos, SourceContextNote>();

  /** True when the header shows the indicators of a run. */
  get hasRunPills(): boolean {
    return (
      !!this.currentAnswerStatus ||
      !!this.currentJudgement?.verdict ||
      (!!this.comparisonAction && (!!this.comparisonAnswerStatus || !!this.comparisonJudgement?.verdict))
    );
  }

  actionTypeTransition: string | null = null;

  // Display state derived from action state + action nullability
  currentActionDisplayState: DatasetRunActionDisplayState | null = null;
  comparisonActionDisplayState: DatasetRunActionDisplayState | null = null;

  currentFootnotesOrdered: SourceInfos[] = [];
  comparisonFootnotesOrdered: SourceInfos[] = [];

  /**
   * True when both runs are RAG answers and the question text that was actually
   * sent to the engine differs between the two runs (i.e. the dataset question
   * was edited between run A and run B).
   * Null when the comparison is impossible (missing ragDebug data, non-RAG, …).
   */
  questionDiverges: boolean | null = null;

  private readonly sanitizer = inject(DomSanitizer);
  private readonly transloco = inject(TranslocoService);

  ngOnChanges(_changes: SimpleChanges): void {
    this.loading = true;
    this.currentActionAnswer = null;
    this.comparisonActionAnswer = null;

    this.currentAction = this.currentRunActions?.find((a) => a.questionId === this.question.id) ?? null;
    this.comparisonAction = this.comparisonRunActions?.find((a) => a.questionId === this.question.id) ?? null;

    this.currentActionDisplayState = this._computeDisplayState(this.currentAction);
    this.comparisonActionDisplayState = this._computeDisplayState(this.comparisonAction);

    this.currentAnswerStatus = this._answerStatus(this.currentAction);
    this.comparisonAnswerStatus = this._answerStatus(this.comparisonAction);

    this.currentAnnotationDialog = this._buildAnnotationDialog(this.currentAction);
    this.comparisonAnnotationDialog = this._buildAnnotationDialog(this.comparisonAction);

    // Compute source diff synchronously — exposed as a property so the template
    // never triggers recalculation on its own during change detection cycles.
    this.sourceDiff = this._computeSourceDiff();

    this.contextDiff = this._computeContextDiff();

    const [currentOrdered, comparisonOrdered] = this._computeSourceOrder();
    this.currentFootnotesOrdered = currentOrdered;
    this.comparisonFootnotesOrdered = comparisonOrdered;

    this.actionTypeTransition = this._computeActionTypeTransition();
    this.questionDiverges = this._computeQuestionDiverges();

    this._renderAnswers();
  }

  switchTruncateTitle(): void {
    this.truncateTitle = !this.truncateTitle;
  }

  switchFormatting(): void {
    this.formatting = !this.formatting;
  }

  toggleFolded(): void {
    this.folded = !this.folded;
  }

  // ── Source diff helpers (template-facing, read-only) ──────────────────────

  isSourceAdded(source: SourceInfos): boolean {
    return this.sourceDiff?.added.some((s) => this._getSourceKey(s) === this._getSourceKey(source)) ?? false;
  }

  isSourceChanged(source: SourceInfos): boolean {
    return this.sourceDiff?.modified.some((s) => this._getSourceKey(s) === this._getSourceKey(source)) ?? false;
  }

  isSourceRemoved(source: SourceInfos): boolean {
    return this.sourceDiff?.removed.some((s) => this._getSourceKey(s) === this._getSourceKey(source)) ?? false;
  }

  getSourceDiffTooltip(source: SourceInfos): string {
    const key = this._getSourceKey(source);
    if (this.sourceDiff?.added.some((s) => this._getSourceKey(s) === key)) {
      return this.transloco.translate('quality.dataset-detail-entry.source_added_tooltip');
    }
    if (this.sourceDiff?.modified.some((s) => this._getSourceKey(s) === key)) {
      return this.transloco.translate('quality.dataset-detail-entry.source_modified_tooltip');
    }
    if (this.sourceDiff?.removed.some((s) => this._getSourceKey(s) === key)) {
      return this.transloco.translate('quality.dataset-detail-entry.source_removed_tooltip');
    }
    return this.transloco.translate('quality.dataset-detail-entry.source_unchanged_tooltip');
  }

  showSourceDetail(source: SourceInfos): void {
    source._detail = !source._detail;
  }

  sourceNote(source: SourceInfos): SourceContextNote | null {
    return this._sourceNotes.get(source) ?? null;
  }

  /** The parts of the question the answer of a run leaves unaddressed. */
  subQuestionsTooltip(judgement: DatasetQuestionJudgement): string {
    const coverage = subQuestionCoverage(judgement);
    const tooltip = this.transloco.translate('quality.dataset-detail-entry.sub_questions_tooltip', {
      addressed: coverage?.addressed,
      total: coverage?.total
    });
    const unaddressed = (judgement.output?.subQuestions ?? []).filter((subQuestion) => !subQuestion.addressedByAnswer);
    if (!unaddressed.length) return tooltip;
    const list = unaddressed.map((subQuestion) => `« ${subQuestion.subQuestion} »`).join(' ; ');
    return `${tooltip} ${this.transloco.translate('quality.dataset-detail-entry.sub_questions_unaddressed', { list })}`;
  }

  contextDiffTooltip(context: ContextDiffResult): string {
    const tooltip = this.transloco.translate('quality.dataset-detail-entry.context_diff_tooltip', {
      added: context.added,
      removed: context.removed
    });
    return context.approximate
      ? `${tooltip} ${this.transloco.translate('quality.dataset-detail-entry.context_diff_approximate_tooltip')}`
      : tooltip;
  }

  // ── Action type label ─────────────────────────────────────────────────────

  getActionTypeLabel(side: 'A' | 'B'): string {
    const action = side === 'A' ? this.currentAction : this.comparisonAction;
    if (!action?.action) return this.transloco.translate('quality.dataset-detail-entry.dash_label');
    if (action.action.metadata?.isGenAiRagAnswer) return this.transloco.translate('quality.dataset-detail-entry.rag_label');
    return this._eventTypeLabel(EventType[action.action.message.eventType as string]);
  }

  // ── Private ───────────────────────────────────────────────────────────────

  /**
   * Returns true when both runs are RAG answers and the question texts stored in
   * ragDebug.user_question differ — meaning the dataset question was modified
   * between the two runs, which may explain response divergences.
   * Returns null when the comparison cannot be performed (non-RAG, missing data).
   */
  private _computeQuestionDiverges(): boolean | null {
    const qA = this.currentAction?.action?.ragDebug?.user_question;
    const qB = this.comparisonAction?.action?.ragDebug?.user_question;

    if (
      !this.currentAction?.action?.metadata?.isGenAiRagAnswer ||
      !this.comparisonAction?.action?.metadata?.isGenAiRagAnswer ||
      qA == null ||
      qB == null
    ) {
      return null;
    }

    return qA.trim() !== qB.trim();
  }

  private _renderAnswers(): void {
    try {
      this.currentActionAnswer = this._renderMarkdown(this.currentAction?.action?.message?.text);
      this.comparisonActionAnswer = this._renderMarkdown(this.comparisonAction?.action?.message?.text);
    } catch (err) {
      console.error('Failed to render answers', err);
    } finally {
      this.loading = false;
    }
  }

  private _renderMarkdown(text: string | null | undefined): SafeHtml | null {
    return text ? this.sanitizer.bypassSecurityTrustHtml(markedParser.parse(text) as string) : null;
  }

  private _computeSourceDiff(): SourcesDiffResult | null {
    const currentFootnotes = this.currentAction?.action?.message?.footnotes;
    const comparisonFootnotes = this.comparisonAction?.action?.message?.footnotes;

    if (
      !this.comparisonAction ||
      !this.currentAction?.action?.metadata?.isGenAiRagAnswer ||
      !this.comparisonAction?.action?.metadata?.isGenAiRagAnswer ||
      !currentFootnotes ||
      !comparisonFootnotes
    ) {
      return null;
    }

    // Content hash is the only stable identity for a chunk across ingestions.
    // If content is absent we cannot reliably compare — bail out.
    const allHaveContent = [...currentFootnotes, ...comparisonFootnotes].every((s) => !!s.content);
    if (!allHaveContent) return null;

    // key = document identity (url or title) + djb2 hash of content.
    // Stable across ingestions, discriminant across chunks of the same document.
    const chunkKey = (s: SourceInfos) => `${s.url ?? s.title}::${this._hashContent(s.content!)}`;

    // Document-level key — groups all chunks belonging to the same source document.
    const docKey = (s: SourceInfos) => s.url || s.title;

    const keysA = new Map<string, SourceInfos>(currentFootnotes.map((s) => [chunkKey(s), s]));
    const keysB = new Map<string, SourceInfos>(comparisonFootnotes.map((s) => [chunkKey(s), s]));

    // Chunks present in A (current/recent run) but absent from B (older run) → added in the recent run.
    const added: SourceInfos[] = [];
    for (const [key, src] of keysA) {
      if (!keysB.has(key)) added.push(src);
    }

    // Chunks present in B (older run) but absent from A (recent run) → removed in the recent run.
    const removed: SourceInfos[] = [];
    for (const [key, src] of keysB) {
      if (!keysA.has(key)) removed.push(src);
    }

    // Modified: documents that appear on both sides but whose set of content hashes
    // differs (at least one chunk changed, added, or removed within the document).
    // We report one representative SourceInfos per modified document (the first chunk
    // from the current run) so the template can display a single badge per document.
    const modified: SourceInfos[] = [];

    const groupByDoc = (footnotes: SourceInfos[]): Map<string, SourceInfos[]> =>
      footnotes.reduce((map, s) => {
        const k = docKey(s);
        map.set(k, [...(map.get(k) ?? []), s]);
        return map;
      }, new Map<string, SourceInfos[]>());

    const docGroupsA = groupByDoc(currentFootnotes);
    const docGroupsB = groupByDoc(comparisonFootnotes);

    for (const [dk, chunksA] of docGroupsA) {
      const chunksB = docGroupsB.get(dk);

      // Document entirely absent from B — already captured in `removed`, skip.
      if (!chunksB) continue;

      const hashSetA = new Set(chunksA.map(chunkKey));
      const hashSetB = new Set(chunksB.map(chunkKey));

      const hasChange = [...hashSetA].some((h) => !hashSetB.has(h)) || [...hashSetB].some((h) => !hashSetA.has(h));

      if (hasChange) {
        // Use the first chunk of the current run as the display representative.
        modified.push(chunksA[0]);
      }
    }

    return { added, modified, removed };
  }

  /**
   * Compares the chunks retrieved for both runs (the context given to the answering LLM, after the compressor),
   * independently of the sources the answers cite, and explains each source cited by one run only:
   * absent from the context of the other run, or retrieved there but dismissed by its answering LLM.
   * Chunks are matched by id within one indexing session, by document title and chunk index across sessions.
   */
  private _computeContextDiff(): ContextDiffResult | null {
    this._sourceNotes = new Map();
    const contextA = this._retrievedContext(this.currentAction);
    const contextB = this._retrievedContext(this.comparisonAction);
    if (!this.comparisonAction || !contextA || !contextB) return null;

    const sessions = new Set(
      [...contextA.documents, ...contextB.documents].map((document) => document.metadata?.index_session_id).filter(Boolean)
    );
    const approximate = sessions.size > 1;
    const keyOf = (metadata: SourceInfos['metadata']): string | null => {
      if (!metadata?.chunk) return null;
      return approximate ? `${metadata.title}#${metadata.chunk}` : `${metadata.id}:${metadata.chunk}`;
    };
    const index = (context: RetrievedContext) =>
      new Map(context.documents.map((document) => [keyOf(document.metadata), document] as const).filter(([key]) => key !== null));
    const documentsA = index(contextA);
    const documentsB = index(contextB);

    const note = (source: SourceInfos, otherDocuments: Map<string, any>, otherContext: RetrievedContext, side: 'A' | 'B') => {
      const key = keyOf(source.metadata);
      if (!key) return;
      const document = otherDocuments.get(key);
      if (!document) {
        this._sourceNotes.set(source, { key: 'source_not_in_other_context', side, reason: null });
        return;
      }
      const usage = otherContext.usageByChunk.get(`${document.metadata?.id}:${document.metadata?.chunk}`);
      this._sourceNotes.set(source, { key: 'source_dismissed_in_other', side, reason: usage?.reason ?? null });
    };
    this.sourceDiff?.added.forEach((source) => note(source, documentsB, contextB, 'B'));
    this.sourceDiff?.removed.forEach((source) => note(source, documentsA, contextA, 'A'));

    const added = [...documentsA.keys()].filter((key) => !documentsB.has(key)).length;
    const removed = [...documentsB.keys()].filter((key) => !documentsA.has(key)).length;
    return added || removed ? { added, removed, approximate } : null;
  }

  /** The chunks given to the answering LLM of a RAG answer, and what it reported about their use. */
  private _retrievedContext(runAction: DatasetRunAction | null): RetrievedContext | null {
    const debug = runAction?.action?.metadata?.isGenAiRagAnswer ? runAction.action.ragDebug : null;
    if (!debug?.documents) return null;
    return {
      documents: debug.documents,
      usageByChunk: new Map((debug.answer?.context_usage ?? []).map((usage: any) => [usage.chunk, usage]))
    };
  }

  private _computeActionTypeTransition(): string | null {
    if (!this.comparisonAction || !this.currentAction) return null;

    const labelA = this.getActionTypeLabel('A');
    const labelB = this.getActionTypeLabel('B');

    if (labelA === labelB || labelA === '-' || labelB === '-') return null;

    return `${labelA} < ${labelB}`;
  }

  /**
   * Builds a minimal DialogReport wrapping a run action's single answer so the
   * annotation modal can be opened for it. The modal only reads `.id` and `.actions`.
   * Dataset answers may be RAG or not: the question comes from `ragDebug` when present,
   * otherwise from the run action's backend-provided `question` (passed to the trigger),
   * so no sibling actions are needed. Returns null when the side carries no annotatable answer.
   */
  private _buildAnnotationDialog(runAction: DatasetRunAction | null): DialogReport | null {
    if (!runAction?.dialogId || !runAction.action) return null;
    return { id: runAction.dialogId, actions: [runAction.action] } as unknown as DialogReport;
  }

  private _answerStatus(runAction: DatasetRunAction | null): string | null {
    if (!runAction?.action?.metadata?.isGenAiRagAnswer) return null;
    return runAction.action.ragDebug?.answer?.status ?? null;
  }

  private _computeDisplayState(action: DatasetRunAction | null): DatasetRunActionDisplayState | null {
    if (!action) return null;
    if (action.state === DatasetRunActionState.FAILED) return DatasetRunActionDisplayState.FAILED;

    if (action.state === DatasetRunActionState.COMPLETED && !action.action) return DatasetRunActionDisplayState.PURGED;
    return DatasetRunActionDisplayState.SUCCESS;
  }

  private _getSourceKey(source: SourceInfos): string {
    // Prefer content hash as stable identity across ingestions.
    // Fall back to url or title if content is unavailable.
    if (source.content) return `${source.url ?? source.title}::${this._hashContent(source.content)}`;
    return source.url || source.title;
  }

  // djb2 hash — fast, no crypto overhead, sufficient for diff identity.
  private _hashContent(str: string): string {
    let h = 5381;
    for (let i = 0; i < str.length; i++) {
      h = ((h << 5) + h) ^ str.charCodeAt(i);
    }
    return (h >>> 0).toString(36);
  }

  // Builds a shared reference order for both sides:
  // 1. Sources present on both sides, in A's order of appearance
  // 2. Sources only in A (removed from B) — appended after
  // 3. Sources only in B (added in A) — appended after
  // Both returned arrays follow this same doc-level ordering,
  // with each document's chunks preserving their original relative order.
  private _computeSourceOrder(): [SourceInfos[], SourceInfos[]] {
    const currentFootnotes = this.currentAction?.action?.message?.footnotes ?? [];
    const comparisonFootnotes = this.comparisonAction?.action?.message?.footnotes ?? [];

    if (!currentFootnotes.length && !comparisonFootnotes.length) return [[], []];

    const docKey = (s: SourceInfos) => s.url || s.title;

    const docKeysA = [...new Set(currentFootnotes.map(docKey))];
    const docKeysB = new Set(comparisonFootnotes.map(docKey));

    // 1. Common docs — in A's order
    const commonKeys = docKeysA.filter((k) => docKeysB.has(k));

    // 2. Only in A (removed) — in A's order
    const onlyInA = docKeysA.filter((k) => !docKeysB.has(k));

    // 3. Only in B (added) — in B's order
    const docKeysB_ordered = [...new Set(comparisonFootnotes.map(docKey))];
    const onlyInB = docKeysB_ordered.filter((k) => !new Set(docKeysA).has(k));

    const referenceOrder = [...commonKeys, ...onlyInA, ...onlyInB];
    const rank = new Map<string, number>(referenceOrder.map((k, i) => [k, i] as [string, number]));

    const sort = (footnotes: SourceInfos[]) =>
      [...footnotes].sort((a, b) => {
        const ra = rank.get(docKey(a)) ?? Infinity;
        const rb = rank.get(docKey(b)) ?? Infinity;
        if (ra !== rb) return ra - rb;
        // Same document: preserve original chunk order
        return footnotes.indexOf(a) - footnotes.indexOf(b);
      });

    return [sort(currentFootnotes), sort(comparisonFootnotes)];
  }

  private _eventTypeLabel(eventType: EventType): string {
    switch (eventType) {
      case EventType.sentence:
      case EventType.sentenceWithFootnotes:
        return this.transloco.translate('quality.dataset-detail-entry.intent_label');
      case EventType.attachment:
        return this.transloco.translate('quality.dataset-detail-entry.attachment_label');
      case EventType.choice:
        return this.transloco.translate('quality.dataset-detail-entry.choice_label');
      case EventType.location:
        return this.transloco.translate('quality.dataset-detail-entry.location_label');
      default:
        return this.transloco.translate('quality.dataset-detail-entry.dash_label');
    }
  }
}
