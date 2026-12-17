import { RagSettings } from '../../rag/rag-settings/models';

export enum DatasetRunState {
  QUEUED = 'QUEUED',
  RUNNING = 'RUNNING',
  COMPLETED = 'COMPLETED',
  CANCELLED = 'CANCELLED'
}

export enum DatasetRunActionState {
  COMPLETED = 'COMPLETED',
  FAILED = 'FAILED'
}

export interface DatasetRunAction {
  datasetId: string;
  runId: string;
  questionId: string;
  state: DatasetRunActionState;
  action: any | null; // ActionReport | null
  retryCount: number;
  error?: string | null;
  dialogId?: string | null;
  question?: string | null;
}

export interface DatasetRunStats {
  totalQuestions: number;
  completedQuestions: number;
  failedQuestions: number;
  nonRagAnswers: number;
  averageRagDurationSeconds?: number | null;
  ragDurationCount?: number;
  ragAnswerStatusCounts: {
    found_in_context: number;
    human_escalation: number;
    injection_attempt: number;
    not_found_in_context: number;
    out_of_scope: number;
    small_talk: number;
    technical_error: number;
  };
}

/** Business rules injected into the answering and condensing prompts at runtime. */
export interface DatasetRunBusinessRules {
  coveredTopics: string[];
  excludedTopics: string[];
  /** Terms of each lexicon group. */
  lexiconGroups: string[][];
}

export interface DatasetRunSettingsSnapshot extends Partial<RagSettings> {
  // Absent on older runs; settings are kept as-is to support every compressor provider.
  documentCompressor?: { enabled: boolean; setting?: Record<string, unknown> };
  // Absent on older runs.
  businessRules?: DatasetRunBusinessRules;
}

export interface DatasetRun {
  id: string;
  state: DatasetRunState;
  startTime: string; // ISO 8601
  endTime: string | null; // ISO 8601
  settingsSnapshot?: DatasetRunSettingsSnapshot;
  startedBy: string;
  stats: DatasetRunStats;
  note?: string | null;
  latestJudgement?: DatasetRunJudgementSummary | null;
}

// ── LLM judge ──────────────────────────────────────────────────────────────

export enum DatasetRunJudgementState {
  QUEUED = 'QUEUED',
  RUNNING = 'RUNNING',
  COMPLETED = 'COMPLETED',
  FAILED = 'FAILED',
  CANCELLED = 'CANCELLED'
}

export enum DatasetQuestionJudgementState {
  PENDING = 'PENDING',
  COMPLETED = 'COMPLETED',
  SKIPPED = 'SKIPPED',
  FAILED = 'FAILED'
}

export enum JudgeVerdict {
  FAITHFUL = 'FAITHFUL',
  PARTIALLY_FAITHFUL = 'PARTIALLY_FAITHFUL',
  NOT_FAITHFUL = 'NOT_FAITHFUL',
  NOT_EVALUABLE = 'NOT_EVALUABLE'
}

export enum JudgementSkipReason {
  EXECUTION_ERROR = 'EXECUTION_ERROR',
  TECHNICAL_ERROR = 'TECHNICAL_ERROR',
  NOT_RAG = 'NOT_RAG',
  DIALOG_PURGED = 'DIALOG_PURGED',
  CANCELLED = 'CANCELLED'
}

export enum JudgementProbableCause {
  SCOPE = 'SCOPE',
  CONDENSATION = 'CONDENSATION',
  RETRIEVAL = 'RETRIEVAL',
  GENERATION = 'GENERATION'
}

export interface DatasetRunJudgementStats {
  totalQuestions: number;
  judgedQuestions: number;
  pendingQuestions: number;
  skippedQuestions: number;
  failedQuestions: number;
  verdictCounts: Record<JudgeVerdict, number>;
  skipReasonCounts: Record<JudgementSkipReason, number>;
  groundTruthMissing?: number;
  groundTruthReviewNeeded: number;
  unsupportedExtraFacts: number;
  statusInconsistent: number;
  condensationIssues: number;
  condensationFallbacks: number;
  polarityIssues: number;
  probableCauseCounts: Record<JudgementProbableCause, number>;
}

export interface DatasetRunJudgementSummary {
  id: string;
  runId: string;
  state: DatasetRunJudgementState;
  promptVersion: number;
  llmModel: string;
  startedBy: string;
  createdAt: string; // ISO 8601
  startTime?: string | null;
  endTime?: string | null;
  error?: string | null;
  stats: DatasetRunJudgementStats;
}

export interface DatasetRunJudgementEstimate {
  judgeableQuestions: number;
  skipReasonCounts: Record<JudgementSkipReason, number>;
  estimatedInputTokens: number;
  promptVersion: number;
  llmModel: string;
}

/** Mirror of the judge output (strict JSON schema of the orchestrator). */
export interface JudgeOutput {
  subQuestions: { subQuestion: string; addressedByGroundTruth: boolean; addressedByAnswer: boolean }[];
  condensationCheck: {
    result: 'ok' | 'issue';
    issues: ('answered_instead' | 'intent_changed' | 'writing_task' | 'wrong_language' | 'poor_keywords')[];
    explanation: string;
  };
  conclusions: { groundTruth: string; answer: string; polarityIssue: boolean };
  groundTruthFacts: JudgeGroundTruthFact[];
  extraFactsInAnswer: { fact: string; contradictsGroundTruth: boolean; inContext: boolean }[];
  statusCheck: { result: 'consistent' | 'inconsistent' | 'not_evaluable'; explanation: string };
  justification: string;
  verdict: JudgeVerdict;
  groundTruthReviewNeeded: boolean;
  unsupportedExtraFacts: boolean;
}

export interface JudgeGroundTruthFact {
  fact: string;
  importance: 'essential' | 'secondary';
  status: 'stated' | 'omitted' | 'contradicted';
  inContext: boolean;
}

export interface DatasetQuestionJudgement {
  questionId: string;
  state: DatasetQuestionJudgementState;
  skipReason?: JudgementSkipReason | null;
  verdict?: JudgeVerdict | null;
  /** The question had no ground truth when it was judged. */
  groundTruthMissing?: boolean;
  groundTruthReviewNeeded: boolean;
  /** Facts of the answer listed by the judge, and those the retrieved documents support. */
  answerFacts?: number | null;
  groundedFacts?: number | null;
  /** Essential facts of the ground truth, and those found in the retrieved documents (whatever the answer made of them). */
  essentialFacts?: number | null;
  essentialFactsInContext?: number | null;
  /** The answer leaves a sub-question unaddressed. */
  incompleteAnswer?: boolean;
  unsupportedExtraFacts: boolean;
  statusInconsistent: boolean;
  condensationIssue: boolean;
  condensationFallback: boolean;
  polarityIssue: boolean;
  probableCause?: JudgementProbableCause | null;
  output?: JudgeOutput | null;
  rawOutput?: string | null;
  condensingRawOutput?: string | null;
  error?: string | null;
  endedAt?: string | null;
}

export interface DatasetRunJudgement {
  judgement: DatasetRunJudgementSummary;
  promptSnapshot: string;
  questions: DatasetQuestionJudgement[];
}

export interface DatasetQuestion {
  id: string;
  question: string;
  groundTruth: string;
}

export interface Dataset {
  id: string;
  name: string;
  description: string;
  questions: DatasetQuestion[];
  runs: DatasetRun[];
  createdAt: string; // ISO 8601
  createdBy: string;
  updatedAt: string | null; // ISO 8601
  updatedBy: string | null;
  /** Current version of the judge prompt of the bot; absent when the judge is not configured. */
  judgePromptVersion?: number | null;
}

// Front-only — derived from DatasetRunAction.state + action nullability.
// Never sent to or expected from the backend.
export enum DatasetRunActionDisplayState {
  SUCCESS = 'SUCCESS', // state COMPLETED + action présent
  FAILED = 'FAILED', // state FAILED, pas de rapport disponible
  PURGED = 'PURGED' // state COMPLETED + action null, dialogue purgé de la base
}

export interface SourceInfos {
  title: string;
  url?: string;
  content: string;
  /** Metadata of the chunk behind the source (document id, chunk index "3/4", indexing session...). */
  metadata?: { id?: string; chunk?: string; title?: string; index_session_id?: string };
  _detail?: boolean; // Front-only flag to indicate if the source is shown in detail view. Never sent to or expected from the backend.
}

/** Difference between the contexts retrieved for runs A and B: chunks given to the answering LLM of one run only. */
export interface ContextDiffResult {
  /** Chunks in the context of A only. */
  added: number;
  /** Chunks in the context of B only. */
  removed: number;
  /** The runs used different indexing sessions: chunks are matched by document title and chunk index. */
  approximate: boolean;
}

/** Why a source cited by one run only is not cited by the other run. */
export interface SourceContextNote {
  /** Translation key, under quality.dataset-detail-entry. */
  key: 'source_not_in_other_context' | 'source_dismissed_in_other';
  /** The other run. */
  side: 'A' | 'B';
  /** Reason given by the answering LLM of the other run for not using the chunk. */
  reason: string | null;
}

export interface SourcesDiffResult {
  added: SourceInfos[];
  removed: SourceInfos[];
  modified: SourceInfos[];
}
