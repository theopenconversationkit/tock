import { of, Subject } from 'rxjs';
import { NlpApplicationConfiguration, NlpModelConfiguration } from '../../model/application';
import { NlpEngineType } from '../../model/nlp';
import { ApplicationAdvancedOptionsComponent } from './application-advanced-options.component';

describe('ApplicationAdvancedOptionsComponent', () => {
  const properties = (value: string) => NlpModelConfiguration.parseProperties(`key=${value}`);

  function updatedEngines(intentEngine: string, entityEngine: string | null): string[] {
    const service = jasmine.createSpyObj('ApplicationService', ['getNlpConfiguration', 'updateModelConfiguration']);
    service.getNlpConfiguration.and.callFake(() =>
      of(new NlpApplicationConfiguration(properties('tokenizer'), properties('intent'), properties('entity')))
    );
    service.updateModelConfiguration.and.returnValue(of(true));
    const component = new ApplicationAdvancedOptionsComponent(null, null, null, service, null);
    component.application = {
      _id: 'id',
      nlpEngineType: new NlpEngineType(intentEngine),
      entityNlpEngineType: entityEngine ? new NlpEngineType(entityEngine) : null
    } as any;
    component.nlpEngineTypeChange = new Subject();
    component.displayConfiguration();
    component.updateConfiguration();
    return service.updateModelConfiguration.calls.allArgs().map((args) => args[1].name);
  }

  it('should update the configuration of the two engines', () => {
    expect(updatedEngines('systemone', 'opennlp')).toEqual(['systemone', 'opennlp']);
  });

  it('should update the configuration once without dedicated entity engine', () => {
    expect(updatedEngines('opennlp', null)).toEqual(['opennlp']);
  });

  it('should update the configuration once if the entity engine is the intent engine', () => {
    expect(updatedEngines('opennlp', 'opennlp')).toEqual(['opennlp']);
  });
});
