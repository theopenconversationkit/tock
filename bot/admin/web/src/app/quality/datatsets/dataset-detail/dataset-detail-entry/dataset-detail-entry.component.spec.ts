import { CommonModule } from '@angular/common';
import { NO_ERRORS_SCHEMA } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { DatasetRunAction, DatasetRunActionState } from '../../models';
import { getTranslocoTestingModule } from '../../../../shared/test-shared.module';
import { DatasetDetailEntryComponent } from './dataset-detail-entry.component';
import translations from '../../../../../assets/i18n/quality/en.json';

const chunk = (id: string, index: string, session = 's1', title = `Doc ${id}`) => ({
  id,
  chunk: index,
  title,
  index_session_id: session
});

/** A RAG answer citing some of the chunks of its context. */
const ragAnswer = (
  questionId: string,
  context: ReturnType<typeof chunk>[],
  cited: ReturnType<typeof chunk>[],
  dismissedReasons: Record<string, string> = {}
): DatasetRunAction => ({
  datasetId: 'd',
  runId: 'r',
  questionId,
  state: DatasetRunActionState.COMPLETED,
  retryCount: 0,
  action: {
    metadata: { isGenAiRagAnswer: true },
    message: {
      text: 'answer',
      footnotes: cited.map((metadata) => ({ title: metadata.title, content: `content ${metadata.id} ${metadata.chunk}`, metadata }))
    },
    ragDebug: {
      user_question: 'question',
      documents: context.map((metadata) => ({ content: 'excerpt...', metadata })),
      answer: {
        status: 'found_in_context',
        context_usage: context.map((metadata) => {
          const key = `${metadata.id}:${metadata.chunk}`;
          return { chunk: key, used_in_response: !dismissedReasons[key], reason: dismissedReasons[key] ?? null };
        })
      }
    }
  }
});

describe('DatasetDetailEntryComponent sources and context differences', () => {
  let component: DatasetDetailEntryComponent;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      declarations: [DatasetDetailEntryComponent],
      imports: [CommonModule, getTranslocoTestingModule({ langs: { en: { quality: translations } } })],
      schemas: [NO_ERRORS_SCHEMA]
    }).compileComponents();
    component = TestBed.createComponent(DatasetDetailEntryComponent).componentInstance;
    component.question = { id: 'q', question: 'question', groundTruth: '' };
  });

  const compare = (current: DatasetRunAction, comparison: DatasetRunAction) => {
    component.currentRunActions = [current];
    component.comparisonRunActions = [comparison];
    component.ngOnChanges({});
  };

  it('tells a source dismissed by the model from a source missing from the context', () => {
    const a1 = chunk('a', '1/2');
    const a2 = chunk('a', '2/2');
    const b1 = chunk('b', '1/1');
    // A cites a1 and b1; B had a1 in its context but dismissed it, and never retrieved b1.
    compare(ragAnswer('q', [a1, a2, b1], [a1, b1]), ragAnswer('q', [a1, a2], [a2], { 'a:1/2': 'Off topic' }));

    expect(component.contextDiff).toEqual({ added: 1, removed: 0, approximate: false });
    const [citedA1, citedB1] = component.currentFootnotesOrdered;
    expect(component.sourceNote(citedA1)).toEqual({ key: 'source_dismissed_in_other', side: 'B', reason: 'Off topic' });
    expect(component.sourceNote(citedB1)).toEqual({ key: 'source_not_in_other_context', side: 'B', reason: null });
    // a2, cited by B only, was in the context of A: dismissed by the model of A.
    const [citedA2] = component.comparisonFootnotesOrdered;
    expect(component.sourceNote(citedA2)).toEqual({ key: 'source_dismissed_in_other', side: 'A', reason: null });
  });

  it('has no context difference when both runs retrieved the same chunks', () => {
    const a1 = chunk('a', '1/1');
    compare(ragAnswer('q', [a1], [a1]), ragAnswer('q', [a1], []));

    expect(component.contextDiff).toBeNull();
  });

  it('matches the chunks by title and index across indexing sessions, and says so', () => {
    compare(
      ragAnswer('q', [chunk('new-id', '1/1', 's2', 'Doc')], []),
      ragAnswer('q', [chunk('old-id', '1/1', 's1', 'Doc'), chunk('x', '1/1')], [])
    );

    expect(component.contextDiff).toEqual({ added: 0, removed: 1, approximate: true });
    expect(component.contextDiffTooltip(component.contextDiff)).toContain('indexing sessions');
  });

  it('shows the run indicators only when a run has a status or a verdict', () => {
    component.currentRunActions = [];
    component.ngOnChanges({});
    expect(component.hasRunPills).toBeFalse();

    compare(ragAnswer('q', [], []), ragAnswer('q', [], []));
    expect(component.hasRunPills).toBeTrue();
  });
});
