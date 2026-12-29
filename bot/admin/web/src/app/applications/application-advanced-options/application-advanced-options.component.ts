import { Component, Input, OnInit } from '@angular/core';
import { StateService } from '../../core-nlp/state.service';
import { Application, NlpApplicationConfiguration, NlpModelConfiguration } from '../../model/application';
import { ApplicationService } from '../../core-nlp/applications.service';
import { NlpEngineType } from '../../model/nlp';
import { forkJoin, Observable, of, Subject } from 'rxjs';
import { NbDialogService, NbToastrService } from '@nebular/theme';
import { ApplicationUploadComponent } from '../application-upload/application-upload.component';
import { TranslocoService } from '@jsverse/transloco';

@Component({
    selector: 'tock-application-advanced-options',
    templateUrl: './application-advanced-options.component.html',
    styleUrls: ['./application-advanced-options.component.scss'],
    standalone: false
})
export class ApplicationAdvancedOptionsComponent implements OnInit {
  @Input()
  application: Application;
  @Input()
  nlpEngineTypeChange: Subject<NlpEngineType>;
  tokenizerProperties: string;
  intentClassifierProperties: string;
  entityClassifierProperties: string;

  private engineConfiguration: NlpApplicationConfiguration;
  /** The displayed configuration of the dedicated entity engine, if any. */
  private entityEngine: NlpEngineType | null = null;
  private entityEngineConfiguration: NlpApplicationConfiguration | null = null;

  constructor(
    private toastrService: NbToastrService,
    private nbDialogService: NbDialogService,
    public state: StateService,
    private applicationService: ApplicationService,
    private transloco: TranslocoService
  ) {}

  ngOnInit(): void {
    this.nlpEngineTypeChange.subscribe((type) => {
      this.application.nlpEngineType = type;
      if (this.tokenizerProperties) {
        this.displayConfiguration();
      }
    });
  }

  showUploadDumpPanel(): void {
    this.nbDialogService.open(ApplicationUploadComponent, {
      context: {
        applicationName: this.application.name
      }
    });
  }

  triggerBuild(): void {
    this.applicationService
      .triggerBuild(this.application)
      .subscribe((_) =>
        this.toastrService.show(
          this.transloco.translate('applications.application-advanced-options.buildStarted'),
          this.transloco.translate('applications.application-advanced-options.buildTitle'),
          { duration: 2000 }
        )
      );
  }

  displayConfiguration(): void {
    const dedicatedEngine = this.application.entityNlpEngineType ?? null;
    // the same engine for the intents and the entities: there is only one configuration to display and to save
    const entityEngine = dedicatedEngine?.name === this.application.nlpEngineType.name ? null : dedicatedEngine;
    forkJoin([
      this.applicationService.getNlpConfiguration(this.application._id, this.application.nlpEngineType),
      entityEngine ? this.applicationService.getNlpConfiguration(this.application._id, entityEngine) : of(null)
    ]).subscribe(([m, entityConfiguration]) => {
      this.entityEngine = entityEngine;
      this.entityEngineConfiguration = entityConfiguration;
      this.tokenizerProperties = m.tokenizerConfiguration.toProperties();
      this.intentClassifierProperties = m.intentConfiguration.toProperties();
      this.entityClassifierProperties = (entityConfiguration ?? m).entityConfiguration.toProperties();
      this.engineConfiguration = m;
    });
  }

  updateConfiguration(): void {
    const entityProperties = NlpModelConfiguration.parseProperties(this.entityClassifierProperties);
    const updates: Observable<unknown>[] = [
      this.applicationService.updateModelConfiguration(
        this.application._id,
        this.application.nlpEngineType,
        new NlpApplicationConfiguration(
          NlpModelConfiguration.parseProperties(this.tokenizerProperties),
          NlpModelConfiguration.parseProperties(this.intentClassifierProperties),
          this.entityEngine ? this.engineConfiguration.entityConfiguration : entityProperties
        )
      )
    ];
    if (this.entityEngine) {
      // the entity properties are those of the dedicated entity engine
      updates.push(
        this.applicationService.updateModelConfiguration(
          this.application._id,
          this.entityEngine,
          new NlpApplicationConfiguration(
            this.entityEngineConfiguration.tokenizerConfiguration,
            this.entityEngineConfiguration.intentConfiguration,
            entityProperties
          )
        )
      );
    }
    forkJoin(updates).subscribe((_) => {
      this.tokenizerProperties = null;
      this.intentClassifierProperties = null;
      this.entityClassifierProperties = null;
    });
  }
}
