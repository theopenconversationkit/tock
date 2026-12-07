import {
  Dataset,
  DatasetQuestionJudgement,
  DatasetQuestionJudgementState,
  DatasetRun,
  DatasetRunAction,
  DatasetRunActionState,
  DatasetRunJudgement,
  DatasetRunJudgementState,
  DatasetRunState,
  JudgementSkipReason,
  JudgeVerdict
} from '../../models';
import { buildRunExport, extractPromptContext, RUN_EXPORT_FORMAT } from './run-export';

const document = (id: string, chunk: string, content: string) => ({
  content,
  metadata: { id, chunk, title: `Doc ${id}`, url: null, reranker_score: null, truncated: null }
});

/** Rendered answering prompt with the context serialized as the orchestrator does, after an example of the template. */
const renderedPrompt = (chunks: { chunk_id: string; chunk_text: string }[]) =>
  'rendered prompt, never exported\nExample: [{"chunk_id": "example:1/1", "chunk_text": "Example ]"}]\nContext:\n' +
  JSON.stringify(
    chunks.map((chunk) => ({ chunk_id: chunk.chunk_id, title: 'T', source_url: null, chunk_text: chunk.chunk_text })),
    null,
    2
  ) +
  '\nQuestion: ...';

const ragAction = (
  questionId: string,
  documents: any[],
  contextUsage: any[] = [],
  prompt = 'rendered prompt, never exported'
): DatasetRunAction => ({
  datasetId: 'd1',
  runId: 'r1',
  questionId,
  state: DatasetRunActionState.COMPLETED,
  retryCount: 0,
  dialogId: 'dialog-' + questionId,
  action: {
    metadata: { isGenAiRagAnswer: true },
    message: {
      text: 'Answer ' + questionId,
      footnotes: [{ identifier: 'doc1', url: 'https://doc1', content: 'Chunk one, full [text]', metadata: { id: 'doc1', chunk: '1/2' } }]
    },
    ragDebug: {
      user_question: 'Question ' + questionId,
      condensation_status: 'ok',
      condensing_llm_answer: { condensed_question: 'Condensed ' + questionId, key_words: ['key'] },
      question_answering_prompt: prompt,
      documents,
      answer: { status: 'found_in_context', answer: 'raw', topic: 'Topic', suggested_topics: [], context_usage: contextUsage }
    }
  }
});

const dataset: Dataset = {
  id: 'd1',
  name: 'Dataset',
  description: '',
  questions: [
    { id: 'q1', question: 'Question q1', groundTruth: 'Truth 1' },
    { id: 'q2', question: 'Question q2', groundTruth: ' ' },
    { id: 'q3', question: 'Question q3', groundTruth: 'Truth 3' }
  ],
  runs: [],
  createdAt: '2026-01-01T00:00:00Z',
  createdBy: 'me',
  updatedAt: null,
  updatedBy: null
};

const run = (businessRules?: any): DatasetRun => ({
  id: 'r1',
  state: DatasetRunState.COMPLETED,
  startTime: '2026-01-01T10:00:00Z',
  endTime: '2026-01-01T10:05:00Z',
  startedBy: 'me',
  stats: {} as any,
  settingsSnapshot: {
    questionAnsweringLlmSetting: { provider: 'OpenAI', model: 'gpt', apiKey: 'secret' } as any,
    questionAnsweringPrompt: { formatter: 'jinja2', template: 'Answer {{ question }}' } as any,
    ...(businessRules ? { businessRules } : {})
  }
});

const questionJudgement = (questionId: string, overrides: Partial<DatasetQuestionJudgement>): DatasetQuestionJudgement => ({
  questionId,
  state: DatasetQuestionJudgementState.COMPLETED,
  groundTruthReviewNeeded: false,
  unsupportedExtraFacts: false,
  statusInconsistent: false,
  condensationIssue: false,
  condensationFallback: false,
  polarityIssue: false,
  ...overrides
});

const judgement: DatasetRunJudgement = {
  judgement: {
    id: 'j1',
    runId: 'r1',
    state: DatasetRunJudgementState.COMPLETED,
    promptVersion: 3,
    llmModel: 'judge-model',
    startedBy: 'me',
    createdAt: '2026-01-01T11:00:00Z',
    stats: {} as any
  },
  promptSnapshot: 'judge prompt',
  questions: [
    questionJudgement('q1', {
      verdict: JudgeVerdict.FAITHFUL,
      answerFacts: 2,
      groundedFacts: 2,
      essentialFacts: 3,
      essentialFactsInContext: 1,
      rawOutput: 'raw'
    }),
    questionJudgement('q2', { state: DatasetQuestionJudgementState.SKIPPED, skipReason: JudgementSkipReason.NOT_RAG })
  ]
};

const actions = [
  ragAction(
    'q1',
    [document('doc1', '1/2', 'Chunk one...'), document('doc2', '1/1', 'Chunk two...')],
    [
      { chunk: 'doc1:1/2', used_in_response: true, reason: null, sentences: ['Chunk one'] },
      { chunk: 'ghost:1/1', used_in_response: true, reason: null, sentences: [] }
    ],
    renderedPrompt([
      { chunk_id: 'doc1:1/2', chunk_text: 'Chunk one, full [text] with "quotes"' },
      { chunk_id: 'doc2:1/1', chunk_text: 'Chunk two, full text' }
    ])
  ),
  ragAction('q2', [document('doc1', '1/2', 'Chunk one...'), document('doc3', '1/1', 'Chunk three...')]),
  { datasetId: 'd1', runId: 'r1', questionId: 'q3', state: DatasetRunActionState.FAILED, action: null, retryCount: 1, error: 'boom' }
];

describe('buildRunExport', () => {
  const exportOf = (questionIds: string[], includeDocuments = false, runValue = run(), currentBusinessRules: any = null): any =>
    buildRunExport(dataset, runValue, actions, judgement, {
      questionIds: new Set(questionIds),
      includeDocuments,
      currentBusinessRules,
      exportedAt: new Date('2026-02-01T00:00:00Z')
    });

  it('exports only the selected questions, in the dataset order, without documents by default', () => {
    const exported = exportOf(['q3', 'q1']);

    expect(exported.format).toBe(RUN_EXPORT_FORMAT);
    expect(exported.entries.map((entry: any) => entry.questionId)).toEqual(['q1', 'q3']);
    expect(exported.run.exportedQuestions).toBe(2);
    expect(exported.documents).toBeUndefined();
    expect(exported.guide).toBeTruthy();
  });

  it('writes the full text of each chunk once when the documents are included', () => {
    const exported = exportOf(['q1', 'q2'], true);

    expect(Object.keys(exported.documents)).toEqual(['doc1:1/2', 'doc2:1/1', 'doc3:1/1']);
    // Read from the rendered prompt, not from the example of the template nor from the debug excerpt.
    expect(exported.documents['doc1:1/2']).toEqual({
      title: 'Doc doc1',
      url: 'https://doc1',
      content: 'Chunk one, full [text] with "quotes"'
    });
    expect(exported.documents['doc2:1/1'].content).toBe('Chunk two, full text');
    expect(exported.documents['doc3:1/1']).toEqual({ title: 'Doc doc3', url: null, content: 'Chunk three...', excerptOnly: true });
  });

  it('falls back to the footnotes when the prompt holds no context', () => {
    const exported: any = buildRunExport(dataset, run(), [ragAction('q2', [document('doc1', '1/2', 'Chunk one...')])], null, {
      questionIds: new Set(['q2']),
      includeDocuments: true
    });

    expect(exported.documents['doc1:1/2']).toEqual({ title: 'Doc doc1', url: 'https://doc1', content: 'Chunk one, full [text]' });
  });

  it('reads every chunk of the JSON context of a rendered prompt', () => {
    const texts = extractPromptContext(renderedPrompt([{ chunk_id: 'a:1/1', chunk_text: 'A }] text' }]));

    expect(texts.get('a:1/1')).toBe('A }] text');
    expect(texts.get('example:1/1')).toBe('Example ]');
    expect(extractPromptContext('no context').size).toBe(0);
    expect(extractPromptContext('[{"chunk_id": broken').size).toBe(0);
  });

  it('merges the context with what the answering LLM reported about it', () => {
    const [entry] = exportOf(['q1']).entries;

    expect(entry.groundTruth).toBe('Truth 1');
    expect(entry.condensation).toEqual({ status: 'ok', condensedQuestion: 'Condensed q1', keywords: ['key'] });
    expect(entry.answer.status).toBe('found_in_context');
    expect(entry.answer.text).toBe('Answer q1');
    expect(entry.context[0]).toEqual(
      jasmine.objectContaining({ chunk: 'doc1:1/2', url: 'https://doc1', usedInResponse: true, sentences: ['Chunk one'] })
    );
    expect(entry.context[1]).toEqual(jasmine.objectContaining({ chunk: 'doc2:1/1', usedInResponse: null }));
    expect(entry.context[2]).toEqual(jasmine.objectContaining({ chunk: 'ghost:1/1', notInContext: true }));
    expect(JSON.stringify(entry)).not.toContain('rendered prompt');
  });

  it('exports the judge assessment according to its state', () => {
    const [judged, skipped, failed] = exportOf(['q1', 'q2', 'q3']).entries;

    expect(judged.judge).toEqual(
      jasmine.objectContaining({
        state: 'COMPLETED',
        verdict: JudgeVerdict.FAITHFUL,
        grounding: { answerFacts: 2, groundedFacts: 2 },
        contextCoverage: { essentialFacts: 3, essentialFactsInContext: 1 }
      })
    );
    expect(JSON.stringify(judged.judge)).not.toContain('raw');
    expect(skipped.groundTruth).toBeNull();
    expect(skipped.judge).toEqual({ state: 'SKIPPED', skipReason: JudgementSkipReason.NOT_RAG });
    expect(failed.execution).toBe('FAILED');
    expect(failed.error).toBe('boom');
    expect(failed.judge).toBeNull();
  });

  it('removes the secrets of the settings', () => {
    const exported = exportOf(['q1']);

    expect(exported.configuration.answeringLlm).toEqual({ provider: 'OpenAI', model: 'gpt' });
    expect(exported.configuration.prompts.answering.template).toBe('Answer {{ question }}');
  });

  it('tells where the business rules come from', () => {
    const rules = { coveredTopics: ['a'], excludedTopics: ['b'], lexiconGroups: [['c', 'd']] };
    const current = { coveredTopics: ['x'], excludedTopics: [], lexiconGroups: [] };

    expect(exportOf(['q1'], false, run(rules), current).configuration.businessRules).toEqual({ source: 'run_snapshot', ...rules });
    expect(exportOf(['q1'], false, run(), current).configuration.businessRules).toEqual({ source: 'current_configuration', ...current });
    expect(exportOf(['q1']).configuration.businessRules).toEqual({ source: 'unavailable' });
  });
});
