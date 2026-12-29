import { of } from 'rxjs';
import { Application } from '../../model/application';
import { NlpEngineType } from '../../model/nlp';
import { ApplicationComponent } from './application.component';

describe('ApplicationComponent', () => {
  const opennlp = new NlpEngineType('opennlp');
  const systemone = new NlpEngineType('systemone');

  function saveWith(supportedEntityNlpEngines: NlpEngineType[], selectEngine?: (component: ApplicationComponent) => void): Application {
    const app = Application.fromJSON({
      _id: 'id',
      name: 'app',
      namespace: 'ns',
      intents: [],
      supportedLocales: ['en'],
      namespaceIntents: [],
      nlpEngineType: { name: 'systemone' },
      entityNlpEngineType: { name: 'opennlp' }
    });
    const service = jasmine.createSpyObj('ApplicationService', ['saveApplication', 'refreshCurrentApplication']);
    service.saveApplication.and.callFake((a: Application) => of(a));
    const component = new ApplicationComponent(
      { params: of({ id: 'id' }) } as any,
      jasmine.createSpyObj('NbToastrService', ['show']),
      { applications: [app], supportedNlpEngines: [opennlp, systemone], supportedEntityNlpEngines } as any,
      service,
      jasmine.createSpyObj('Router', ['navigate', 'navigateByUrl']),
      jasmine.createSpyObj('TranslocoService', ['translate'])
    );
    component.appLabel = { nativeElement: { focus: () => {} } };
    component.ngOnInit();
    expect(component.dedicatedEntityNlpEngines.map((e) => e.name)).toEqual(['opennlp']);
    selectEngine?.(component);
    component.saveApplication();
    return service.saveApplication.calls.mostRecent().args[0];
  }

  it('should keep the entity engine if the supported engines are not loaded', () => {
    expect(saveWith(undefined).entityNlpEngineType.name).toBe('opennlp');
  });

  it('should keep the entity engine if it is no more in the supported engines', () => {
    expect(saveWith([]).entityNlpEngineType.name).toBe('opennlp');
  });

  it('should remove the entity engine when the user selects the same engine as the intents', () => {
    const saved = saveWith([opennlp], (component) => {
      component.entityNlpEngineType = null;
      component.changeEntityNlpEngine(null);
    });
    expect(saved.entityNlpEngineType).toBeNull();
  });
});
