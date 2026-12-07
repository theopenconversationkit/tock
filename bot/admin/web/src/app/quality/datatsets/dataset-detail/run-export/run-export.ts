import {
  Dataset,
  DatasetQuestion,
  DatasetQuestionJudgement,
  DatasetQuestionJudgementState,
  DatasetRun,
  DatasetRunAction,
  DatasetRunActionState,
  DatasetRunBusinessRules,
  DatasetRunJudgement
} from '../../models';

export const RUN_EXPORT_FORMAT = 'tock-dataset-run-export';
export const RUN_EXPORT_VERSION = 1;

/** Where the business rules of an export come from: frozen with the run, or read from the current bot configuration. */
export type BusinessRulesSource = 'run_snapshot' | 'current_configuration' | 'unavailable';

export interface RunExportOptions {
  /** Questions to export, in the dataset order. */
  questionIds: Set<string>;
  /** Add the text of the retrieved chunks, once per chunk in the top-level documents dictionary. */
  includeDocuments: boolean;
  /** Business rules of the bot when the run has none in its snapshot (runs created before they were recorded). */
  currentBusinessRules?: DatasetRunBusinessRules | null;
  exportedAt?: Date;
}

/** A chunk of the documents dictionary. */
type ExportedDocument = { title: string | null; url: string | null; content: string; excerptOnly?: true };

/** Meaning of the export fields, written once so that a reader (human or LLM) needs no other documentation. */
const RUN_EXPORT_GUIDE: Record<string, string> = {
  purpose:
    'Result of one execution (run) of a dataset of questions against a RAG bot, with the judgement of an LLM judge. ' +
    'Meant to analyze the answers and tune the condensing and answering prompts.',
  ragChain:
    'For each question: 1) the condensing LLM rewrites the question into a self-contained one with keywords (condensation); ' +
    '2) documents are retrieved with the condensed question (always, whatever the scope of the question) and may be filtered by a compressor; ' +
    '3) a single answering LLM call receives the answering prompt (with the business rules injected), the retrieved context and the question, ' +
    'and returns a structured answer with a status. The status is decided in this order: injection_attempt, small_talk, ' +
    'out_of_scope (decided from the subject of the question and the business rules, independently of the context), human_escalation, ' +
    'then found_in_context / not_found_in_context.',
  configuration:
    'Settings frozen when the run started: LLM and embedding settings (secrets removed), search settings, compressor, prompt templates. ' +
    'The prompt templates contain placeholders filled at runtime; configuration.businessRules gives the values injected into them ' +
    '(covered and excluded topics, lexicon groups). businessRules.source tells whether they were recorded with the run (run_snapshot) ' +
    'or read from the current bot configuration at export time (current_configuration, possibly different from the run).',
  'entries[].question / groundTruth':
    'Question of the dataset and its expected answer (ground truth); groundTruth is null when the dataset has none.',
  'entries[].execution':
    'COMPLETED, FAILED (the question could not be run), PURGED (the dialog of the answer was deleted, no detail available) or MISSING.',
  'entries[].condensation':
    'status: ok, normalized (output repaired) or fallback (output unusable, the raw question was used); condensedQuestion and keywords used for the retrieval.',
  'entries[].answer':
    'Structured output of the answering LLM: status, text shown to the user, topic, understanding (rephrasing of the request), ' +
    'suggestedTopics, confidenceScore, redirectionIntent. ragAnswer is false when the answer came from a scripted story, not from the RAG.',
  'entries[].context':
    'Chunks given to the answering LLM, in context order. chunk is "<document id>:<chunk index>/<chunk count>", also the key of the documents dictionary. ' +
    'usedInResponse, reason and sentences are reported by the answering LLM itself. ' +
    'truncated: the chunk was shortened before being given to the LLM.',
  'entries[].judge':
    'Judgement of the answer by the LLM judge (its prompt version and model are in judge). state: COMPLETED, SKIPPED (skipReason), FAILED (error) or PENDING. ' +
    'verdict: FAITHFUL, PARTIALLY_FAITHFUL, NOT_FAITHFUL or NOT_EVALUABLE (always NOT_EVALUABLE without ground truth: groundTruthMissing). ' +
    'probableCause: step of the chain that most likely explains a wrong answer (SCOPE, CONDENSATION, RETRIEVAL, GENERATION), derived from the judge output. ' +
    'grounding: facts of the answer supported by the context (groundedFacts) out of the facts it states (answerFacts). ' +
    'contextCoverage: essential facts of the ground truth found in the context (essentialFactsInContext) out of all of them (essentialFacts), ' +
    'whatever the answer made of them: tells whether the expected information was retrieved at all. ' +
    'A fact absent from the context is either missing from the corpus or missed by the retrieval: the judge cannot tell which. ' +
    'groundTruthFacts: facts of the ground truth with their importance, status in the answer (stated, omitted, contradicted) and presence in the context. ' +
    'extraFactsInAnswer: facts of the answer absent from the ground truth. statusCheck: consistency of the answer status. ' +
    'condensationCheck: quality of the condensed question.',
  documents:
    'Optional. Text of every chunk cited in entries[].context, written once per chunk, exactly as the answering LLM read it. ' +
    'excerptOnly: only the beginning of the chunk was available. Absent when the export was made without the document contents.'
};

/** Build the JSON export of the selected questions of a run, without its comparison run. */
export function buildRunExport(
  dataset: Dataset,
  run: DatasetRun,
  runActions: DatasetRunAction[],
  judgement: DatasetRunJudgement | null,
  options: RunExportOptions
): Record<string, unknown> {
  const actionsByQuestionId = new Map((runActions ?? []).map((action) => [action.questionId, action]));
  const judgementsByQuestionId = new Map((judgement?.questions ?? []).map((question) => [question.questionId, question]));
  const documents: Record<string, ExportedDocument> = {};

  const entries = dataset.questions
    .filter((question) => options.questionIds.has(question.id))
    .map((question) =>
      exportEntry(question, actionsByQuestionId.get(question.id) ?? null, judgementsByQuestionId.get(question.id) ?? null, documents)
    );

  const snapshot = run.settingsSnapshot ?? {};
  const [businessRulesSource, businessRules] = resolveBusinessRules(run, options.currentBusinessRules);

  return {
    format: RUN_EXPORT_FORMAT,
    version: RUN_EXPORT_VERSION,
    exportedAt: (options.exportedAt ?? new Date()).toISOString(),
    guide: RUN_EXPORT_GUIDE,
    dataset: { id: dataset.id, name: dataset.name, description: dataset.description || null },
    run: {
      id: run.id,
      startTime: run.startTime,
      endTime: run.endTime,
      startedBy: run.startedBy,
      note: run.note ?? null,
      stats: run.stats,
      exportedQuestions: entries.length
    },
    configuration: {
      answeringLlm: withoutSecrets(snapshot.questionAnsweringLlmSetting),
      condensingLlm: withoutSecrets(snapshot.questionCondensingLlmSetting),
      maxMessagesFromHistory: snapshot.maxMessagesFromHistory ?? null,
      embedding: withoutSecrets(snapshot.emSetting),
      search: {
        documentSearchType: snapshot.documentSearchType ?? null,
        maxDocumentsRetrieved: snapshot.maxDocumentsRetrieved ?? null,
        indexSessionId: snapshot.indexSessionId ?? null
      },
      documentCompressor: withoutSecrets(snapshot.documentCompressor),
      businessRules: { source: businessRulesSource, ...businessRules },
      prompts: {
        condensing: snapshot.questionCondensingPrompt ?? null,
        answering: snapshot.questionAnsweringPrompt ?? null
      }
    },
    judge: judgement
      ? {
          state: judgement.judgement.state,
          promptVersion: judgement.judgement.promptVersion,
          llmModel: judgement.judgement.llmModel,
          stats: judgement.judgement.stats
        }
      : null,
    ...(options.includeDocuments ? { documents } : {}),
    entries
  };
}

function resolveBusinessRules(
  run: DatasetRun,
  current: DatasetRunBusinessRules | null | undefined
): [BusinessRulesSource, Partial<DatasetRunBusinessRules>] {
  const recorded = run.settingsSnapshot?.businessRules;
  if (recorded) return ['run_snapshot', recorded];
  if (current) return ['current_configuration', current];
  return ['unavailable', {}];
}

function exportEntry(
  question: DatasetQuestion,
  runAction: DatasetRunAction | null,
  judgement: DatasetQuestionJudgement | null,
  documents: Record<string, ExportedDocument>
): Record<string, unknown> {
  const entry: Record<string, unknown> = {
    questionId: question.id,
    question: question.question,
    groundTruth: question.groundTruth?.trim() ? question.groundTruth : null,
    execution: executionState(runAction)
  };
  if (runAction?.error) entry.error = runAction.error;

  const action = runAction?.action;
  if (action) {
    const debug = action.ragDebug;
    const ragAnswer = !!action.metadata?.isGenAiRagAnswer;
    if (debug?.user_question && debug.user_question.trim() !== question.question.trim()) {
      // The dataset question was edited after the run.
      entry.askedQuestion = debug.user_question;
    }
    if (ragAnswer && debug) {
      entry.condensation = {
        status: debug.condensation_status ?? null,
        condensedQuestion: debug.condensing_llm_answer?.condensed_question ?? null,
        keywords: debug.condensing_llm_answer?.key_words ?? []
      };
    }
    entry.answer = exportAnswer(action, ragAnswer);
    if (ragAnswer && debug) {
      entry.context = exportContext(action, documents);
      if (debug.compressor_fallback_info) entry.compressorFallback = debug.compressor_fallback_info;
    }
  }

  entry.judge = judgement ? exportJudgement(judgement) : null;
  return entry;
}

function executionState(runAction: DatasetRunAction | null): string {
  if (!runAction) return 'MISSING';
  if (runAction.state === DatasetRunActionState.FAILED) return 'FAILED';
  return runAction.action ? 'COMPLETED' : 'PURGED';
}

function exportAnswer(action: any, ragAnswer: boolean): Record<string, unknown> {
  const text = action.message?.text ?? null;
  const answer = action.ragDebug?.answer;
  if (!ragAnswer || !answer) return { ragAnswer, text };
  return {
    ragAnswer,
    status: answer.status ?? null,
    text,
    topic: answer.topic ?? null,
    understanding: answer.understanding ?? null,
    suggestedTopics: answer.suggested_topics ?? [],
    confidenceScore: answer.confidence_score ?? null,
    redirectionIntent: answer.redirection_intent ?? null
  };
}

/** Start of the JSON context serialized into the answering prompt by the orchestrator (format_documents_as_context). */
const PROMPT_CONTEXT_START = /\[\s*\{\s*"chunk_id"/g;

/**
 * Full text of the chunks given to the answering LLM, keyed by chunk id, read from the rendered answering prompt.
 * The debug documents only keep an excerpt of each chunk; the prompt holds the exact text the LLM read.
 * Every JSON array of chunks found is read, so that an example of the template cannot hide the real context.
 */
export function extractPromptContext(prompt: string | null | undefined): Map<string, string> {
  const texts = new Map<string, string>();
  if (!prompt) return texts;
  for (const match of prompt.matchAll(PROMPT_CONTEXT_START)) {
    const json = balancedJsonArray(prompt, match.index);
    if (!json) continue;
    try {
      for (const chunk of JSON.parse(json)) {
        if (typeof chunk?.chunk_id === 'string' && typeof chunk.chunk_text === 'string' && !texts.has(chunk.chunk_id)) {
          texts.set(chunk.chunk_id, chunk.chunk_text);
        }
      }
    } catch {
      // Not a JSON context: ignored.
    }
  }
  return texts;
}

/** The JSON array starting at start, up to its closing bracket (brackets inside strings ignored). */
function balancedJsonArray(text: string, start: number): string | null {
  let depth = 0;
  let inString = false;
  for (let i = start; i < text.length; i++) {
    const char = text[i];
    if (inString) {
      if (char === '\\') i++;
      else if (char === '"') inString = false;
    } else if (char === '"') {
      inString = true;
    } else if (char === '[' || char === '{') {
      depth++;
    } else if (char === ']' || char === '}') {
      depth--;
      if (depth === 0) return text.slice(start, i + 1);
    }
  }
  return null;
}

/** The chunks given to the answering LLM, merged with what it reported about their use. */
function exportContext(action: any, documents: Record<string, ExportedDocument>) {
  const debug = action.ragDebug;
  const footnotes: any[] = action.message?.footnotes ?? [];
  const urlsByDocumentId = new Map<string, string>(
    footnotes.filter((footnote) => footnote.url).map((footnote) => [footnote.identifier, footnote.url])
  );
  // Full chunk text: the rendered prompt first, then the footnotes (chunks cited by the answer only).
  const fullTexts = extractPromptContext(debug.question_answering_prompt);
  footnotes
    .filter((footnote) => footnote.metadata?.id && footnote.metadata?.chunk && footnote.content)
    .forEach((footnote) => {
      const chunk = `${footnote.metadata.id}:${footnote.metadata.chunk}`;
      if (!fullTexts.has(chunk)) fullTexts.set(chunk, footnote.content);
    });
  const usageByChunk = new Map<string, any>((debug.answer?.context_usage ?? []).map((usage: any) => [usage.chunk, usage]));

  const context = (debug.documents ?? []).map((document: any) => {
    const metadata = document.metadata ?? {};
    const chunk = `${metadata.id}:${metadata.chunk}`;
    const url = metadata.url ?? urlsByDocumentId.get(metadata.id) ?? null;
    if (!documents[chunk] || documents[chunk].excerptOnly) {
      const content = fullTexts.get(chunk);
      if (content != null) {
        documents[chunk] = { title: metadata.title ?? null, url, content };
      } else if (document.content != null && !documents[chunk]) {
        // The debug data only keeps the beginning of the chunk.
        documents[chunk] = { title: metadata.title ?? null, url, content: document.content, excerptOnly: true };
      }
    }
    const usage = usageByChunk.get(chunk);
    usageByChunk.delete(chunk);
    return {
      chunk,
      title: metadata.title ?? null,
      url,
      rerankerScore: metadata.reranker_score ?? null,
      ...(metadata.truncated ? { truncated: true } : {}),
      usedInResponse: usage?.used_in_response ?? null,
      reason: usage?.reason ?? null,
      sentences: usage?.sentences ?? []
    };
  });

  // Chunks reported by the answering LLM but absent from its context: a hallucinated reference.
  for (const [chunk, usage] of usageByChunk) {
    context.push({
      chunk,
      notInContext: true,
      usedInResponse: usage.used_in_response ?? null,
      reason: usage.reason ?? null,
      sentences: usage.sentences ?? []
    });
  }
  return context;
}

function exportJudgement(judgement: DatasetQuestionJudgement): Record<string, unknown> {
  switch (judgement.state) {
    case DatasetQuestionJudgementState.SKIPPED:
      return { state: judgement.state, skipReason: judgement.skipReason ?? null };
    case DatasetQuestionJudgementState.FAILED:
      return { state: judgement.state, error: judgement.error ?? null };
    case DatasetQuestionJudgementState.PENDING:
      return { state: judgement.state };
  }
  const output = judgement.output;
  return {
    state: judgement.state,
    verdict: judgement.verdict ?? null,
    groundTruthMissing: !!judgement.groundTruthMissing,
    probableCause: judgement.probableCause ?? null,
    flags: {
      statusInconsistent: judgement.statusInconsistent,
      condensationIssue: judgement.condensationIssue,
      condensationFallback: judgement.condensationFallback,
      polarityIssue: judgement.polarityIssue,
      unsupportedExtraFacts: judgement.unsupportedExtraFacts,
      groundTruthReviewNeeded: judgement.groundTruthReviewNeeded,
      incompleteAnswer: !!judgement.incompleteAnswer
    },
    grounding: judgement.answerFacts != null ? { answerFacts: judgement.answerFacts, groundedFacts: judgement.groundedFacts } : null,
    contextCoverage:
      judgement.essentialFacts != null
        ? { essentialFacts: judgement.essentialFacts, essentialFactsInContext: judgement.essentialFactsInContext }
        : null,
    justification: output?.justification ?? null,
    conclusions: output?.conclusions ?? null,
    subQuestions: output?.subQuestions ?? [],
    groundTruthFacts: output?.groundTruthFacts ?? [],
    extraFactsInAnswer: output?.extraFactsInAnswer ?? [],
    statusCheck: output?.statusCheck ?? null,
    condensationCheck: output?.condensationCheck ?? null
  };
}

const SECRET_KEY = /api_?key|secret|password|credential/i;

/** Copy of a settings object without its secrets (already removed by the server, kept as a safeguard). */
function withoutSecrets(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(withoutSecrets);
  if (value && typeof value === 'object') {
    return Object.fromEntries(
      Object.entries(value)
        .filter(([key]) => !SECRET_KEY.test(key))
        .map(([key, nested]) => [key, withoutSecrets(nested)])
    );
  }
  return value ?? null;
}
