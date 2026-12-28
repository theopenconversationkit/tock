import { Application } from './application';
import { NlpEngineType } from './nlp';

describe('Application', () => {
  const json = {
    name: 'app',
    namespace: 'ns',
    intents: [],
    supportedLocales: ['en'],
    namespaceIntents: [],
    nlpEngineType: { name: 'systemone' }
  };

  it('should keep the entity engine when cloned', () => {
    const app = Application.fromJSON({ ...json, _id: 'id', entityNlpEngineType: { name: 'opennlp' } });

    const clone = app.clone();

    expect(clone._id).toBe('id');
    expect(clone.nlpEngineType.name).toBe('systemone');
    expect(clone.entityNlpEngineType).toBeInstanceOf(NlpEngineType);
    expect(clone.entityNlpEngineType.name).toBe('opennlp');
  });

  it('should support applications without entity engine', () => {
    expect(Application.fromJSON(json).clone().entityNlpEngineType).toBeNull();
  });
});
