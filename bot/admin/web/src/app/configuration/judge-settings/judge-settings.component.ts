/*
 * Copyright (C) 2017/2026 SNCF Connect & Tech
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Component, OnDestroy, OnInit, inject } from '@angular/core';
import { FormControl, FormGroup, Validators } from '@angular/forms';
import { NbToastrService, NbWindowService } from '@nebular/theme';
import { TranslocoService } from '@jsverse/transloco';
import { Observable, Subject, forkJoin, of, takeUntil } from 'rxjs';
import { catchError } from 'rxjs/operators';
import { BotApplicationConfiguration } from '../../core/model/configuration';
import { StateService } from '../../core-nlp/state.service';
import { RestService } from '../../core-nlp/rest/rest.service';
import { BotConfigurationService } from '../../core/bot-configuration.service';
import { AiEngineProvider, EnginesConfiguration, PromptDefinitionFormatter, llmSetting } from '../../shared/model/ai-settings';
import { DebugViewerWindowComponent } from '../../shared/components';
import { deepCopy } from '../../shared/utils';
import { RagSettings } from '../../rag/rag-settings/models/rag-settings';
import { EngineConfigurations } from '../sentence-generation-settings/models/engines-configuration';
import { JudgeDefaultPrompt, JudgeOutputFields, JudgePromptVariables, Judge_prompt } from './models/engines-configuration';
import { JudgeModelMode, JudgePromptVersion, JudgeSettings } from './models/judge-settings';

interface JudgeSettingsForm {
  modelMode: FormControl<JudgeModelMode>;
  llmProvider: FormControl<AiEngineProvider>;
  llmSetting: FormGroup<any>;
  prompt: FormGroup<any>;
}

@Component({
  selector: 'tock-judge-settings',
  templateUrl: './judge-settings.component.html',
  styleUrls: ['./judge-settings.component.scss'],
  standalone: false
})
export class JudgeSettingsComponent implements OnInit, OnDestroy {
  private readonly state = inject(StateService);
  private readonly rest = inject(RestService);
  private readonly toastrService = inject(NbToastrService);
  private readonly botConfiguration = inject(BotConfigurationService);
  private readonly nbWindowService = inject(NbWindowService);
  private readonly transloco = inject(TranslocoService);

  destroy$: Subject<unknown> = new Subject();

  configurations: BotApplicationConfiguration[];

  readonly engineConfigurations = EngineConfigurations;
  readonly judgePrompt = Judge_prompt;
  readonly defaultPrompt = JudgeDefaultPrompt;
  readonly promptVariables = JudgePromptVariables;
  readonly outputFields = JudgeOutputFields;
  readonly JudgeModelMode = JudgeModelMode;

  settingsBackup: JudgeSettings;
  promptVersions: JudgePromptVersion[] = [];
  answeringLlmSetting: llmSetting;

  isSubmitted: boolean = false;
  loading: boolean = false;
  private initializingForm: boolean = false;

  form = new FormGroup<JudgeSettingsForm>({
    modelMode: new FormControl(JudgeModelMode.answering),
    llmProvider: new FormControl(undefined),
    llmSetting: new FormGroup<any>({}),
    prompt: new FormGroup<any>({})
  });

  get modelMode(): FormControl<JudgeModelMode> {
    return this.form.controls.modelMode;
  }

  get llmProvider(): FormControl<AiEngineProvider> {
    return this.form.controls.llmProvider;
  }

  get isDedicatedModel(): boolean {
    return this.modelMode.value === JudgeModelMode.dedicated;
  }

  get currentLlmProvider(): EnginesConfiguration {
    return EngineConfigurations.find((e) => e.key === this.llmProvider.value);
  }

  get currentPromptVersion(): JudgePromptVersion {
    return this.promptVersions.find((version) => version.version === this.settingsBackup?.promptVersion);
  }

  get templateChanged(): boolean {
    return this.form.controls.prompt.get('template')?.value !== this.settingsBackup?.prompt?.template;
  }

  /** Version created by the next save, if it creates one. */
  get nextPromptVersion(): number {
    return (this.settingsBackup?.promptVersion ?? 0) + 1;
  }

  get canSave(): boolean {
    return this.isSubmitted ? this.form.valid : this.form.dirty || !this.settingsBackup;
  }

  ngOnInit(): void {
    this.modelMode.valueChanges.pipe(takeUntil(this.destroy$)).subscribe((mode: JudgeModelMode) => {
      this.setModelModeValidators(mode);
      // Switching to a dedicated model starts from the answering model settings, to tune them.
      if (mode === JudgeModelMode.dedicated && !this.initializingForm && !this.llmProvider.value && this.answeringLlmSetting) {
        this.copyAnsweringSetting();
      }
    });

    this.llmProvider.valueChanges.pipe(takeUntil(this.destroy$)).subscribe((engine: AiEngineProvider) => {
      this.initFormSettings(engine);
    });

    this.botConfiguration.configurations.pipe(takeUntil(this.destroy$)).subscribe((confs: BotApplicationConfiguration[]) => {
      delete this.settingsBackup;
      this.promptVersions = [];
      delete this.answeringLlmSetting;

      this.form.reset({ modelMode: JudgeModelMode.answering });
      this.resetFormGroupControls('llmSetting');
      this.initFormPrompt();

      this.configurations = confs;
      if (confs.length) {
        this.load();
      }
    });
  }

  private get baseUrl(): string {
    return `/gen-ai/bots/${this.state.currentApplication.name}/configuration`;
  }

  load(): void {
    this.loading = true;
    forkJoin({
      settings: this.rest.get<JudgeSettings>(`${this.baseUrl}/judge`, (settings: JudgeSettings) => settings),
      versions: this.rest.get<JudgePromptVersion[]>(`${this.baseUrl}/judge/prompt-versions`, (versions: JudgePromptVersion[]) => versions),
      rag: this.rest
        .get<RagSettings>(`${this.baseUrl}/rag`, (settings: RagSettings) => settings, true)
        .pipe(catchError(() => of(null as RagSettings)))
    }).subscribe({
      next: ({ settings, versions, rag }) => {
        this.promptVersions = versions ?? [];
        this.answeringLlmSetting = rag?.questionAnsweringLlmSetting;
        if (settings?.id) {
          this.settingsBackup = deepCopy(settings);
          setTimeout(() => this.initForm(settings));
        }
        this.loading = false;
      },
      error: () => {
        this.loading = false;
      }
    });
  }

  initFormPrompt(): void {
    this.resetFormGroupControls('prompt');
    Judge_prompt.forEach((param) => {
      this.form.controls.prompt.addControl(param.key, new FormControl(param.defaultValue, Validators.required));
    });
  }

  initFormSettings(provider: AiEngineProvider): void {
    const requiredConfiguration: EnginesConfiguration = EngineConfigurations.find((c) => c.key === provider);
    if (requiredConfiguration) {
      this.resetFormGroupControls('llmSetting');
      requiredConfiguration.params.forEach((param) => {
        const isParamRequired = param.required === undefined ? true : param.required;
        this.form.controls.llmSetting.addControl(
          param.key,
          new FormControl(param.defaultValue, isParamRequired ? Validators.required : null)
        );
      });
      this.form.controls.llmSetting.addControl('provider', new FormControl(provider));
    }
  }

  private setModelModeValidators(mode: JudgeModelMode): void {
    if (mode === JudgeModelMode.dedicated) {
      this.llmProvider.setValidators(Validators.required);
      this.form.controls.llmSetting.enable({ emitEvent: false });
    } else {
      this.llmProvider.clearValidators();
      this.form.controls.llmSetting.disable({ emitEvent: false });
    }
    this.llmProvider.updateValueAndValidity({ emitEvent: false });
  }

  resetFormGroupControls(group: 'llmSetting' | 'prompt'): void {
    Object.keys(this.form.controls[group].controls).forEach((key) => {
      this.form.controls[group].removeControl(key);
    });
  }

  /** Fill the dedicated model settings with a copy of the answering model settings. */
  copyAnsweringSetting(): void {
    if (!this.answeringLlmSetting) return;
    const setting = deepCopy(this.answeringLlmSetting);
    // The provider change rebuilds the llmSetting controls before they are filled.
    this.llmProvider.setValue(setting.provider);
    this.form.controls.llmSetting.patchValue(setting);
    this.form.markAsDirty();
  }

  initForm(settings: JudgeSettings): void {
    this.initializingForm = true;
    try {
      this.patchForm(settings);
    } finally {
      this.initializingForm = false;
    }
  }

  private patchForm(settings: JudgeSettings): void {
    if (settings.llmSetting) {
      this.initFormSettings(settings.llmSetting.provider);
      this.form.patchValue({
        modelMode: JudgeModelMode.dedicated,
        llmProvider: settings.llmSetting.provider,
        llmSetting: settings.llmSetting
      });
    } else {
      this.resetFormGroupControls('llmSetting');
      this.form.patchValue({ modelMode: JudgeModelMode.answering, llmProvider: null });
    }
    this.setModelModeValidators(this.modelMode.value);

    this.initFormPrompt();
    this.form.patchValue({ prompt: settings.prompt });
    this.form.markAsPristine();
  }

  answeringModelLabel(): string {
    const setting = this.answeringLlmSetting;
    if (!setting) return null;
    return [setting.provider, setting.model || setting.deploymentName].filter((part) => !!part).join(' · ');
  }

  isDefaultTemplate(template: string): boolean {
    return template === JudgeDefaultPrompt;
  }

  cancel(): void {
    this.initForm(this.settingsBackup);
  }

  submit(): void {
    this.isSubmitted = true;
    if (!this.form.valid) return;

    this.loading = true;
    const prompt = deepCopy(this.form.controls.prompt.value);
    const payload: JudgeSettings = {
      namespace: this.state.currentApplication.namespace,
      botId: this.state.currentApplication.name,
      llmSetting: this.isDedicatedModel ? deepCopy(this.form.controls.llmSetting.value) : null,
      prompt: { ...prompt, formatter: prompt.formatter ?? PromptDefinitionFormatter.jinja2 },
      defaultPrompt: this.isDefaultTemplate(prompt.template)
    };

    this.rest.post(`${this.baseUrl}/judge`, payload, null, null, true).subscribe({
      next: (settings: JudgeSettings) => {
        this.settingsBackup = deepCopy(settings);
        this.initForm(settings);
        this.isSubmitted = false;
        this.reloadPromptVersions().subscribe((versions) => (this.promptVersions = versions ?? []));
        this.toastrService.success(
          this.transloco.translate('configuration.judge-settings.saveSuccessMessage', { version: settings.promptVersion }),
          this.transloco.translate('common.messages.success'),
          { duration: 5000, status: 'success' }
        );
        this.loading = false;
      },
      error: (error) => {
        this.toastrService.danger(
          this.transloco.translate('configuration.judge-settings.saveErrorMessage'),
          this.transloco.translate('common.messages.error'),
          { duration: 5000, status: 'danger' }
        );
        if (error.error) {
          this.nbWindowService.open(DebugViewerWindowComponent, {
            title: this.transloco.translate('configuration.judge-settings.saveErrorTitle'),
            context: { debug: error.error }
          });
        }
        this.loading = false;
      }
    });
  }

  private reloadPromptVersions(): Observable<JudgePromptVersion[]> {
    return this.rest.get<JudgePromptVersion[]>(`${this.baseUrl}/judge/prompt-versions`, (versions: JudgePromptVersion[]) => versions);
  }

  ngOnDestroy(): void {
    this.destroy$.next(true);
    this.destroy$.complete();
  }
}
