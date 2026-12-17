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

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NO_ERRORS_SCHEMA } from '@angular/core';
import { NbToastrService } from '@nebular/theme';
import { BehaviorSubject, of } from 'rxjs';
import { JudgeSettingsComponent } from './judge-settings.component';
import { TestSharedModule } from '../../shared/test-shared.module';
import { StateService } from '../../core-nlp/state.service';
import { StateServiceMock } from '../../shared/test-shared/state-service.mock';
import { BotConfigurationService } from '../../core/bot-configuration.service';
import { RestService } from '../../core-nlp/rest/rest.service';
import { JudgeDefaultPrompt } from './models/engines-configuration';
import { JudgeModelMode } from './models/judge-settings';

describe('JudgeSettingsComponent', () => {
  let component: JudgeSettingsComponent;
  let fixture: ComponentFixture<JudgeSettingsComponent>;
  let rest: { get: jasmine.Spy; post: jasmine.Spy };

  beforeEach(async () => {
    rest = {
      get: jasmine.createSpy('get').and.callFake((url: string) => of(url.endsWith('prompt-versions') ? [] : {})),
      post: jasmine.createSpy('post').and.callFake((_url: string, body: any) => of({ ...body, id: 'id', promptVersion: 1 }))
    };

    await TestBed.configureTestingModule({
      declarations: [JudgeSettingsComponent],
      imports: [TestSharedModule],
      providers: [
        { provide: StateService, useClass: StateServiceMock },
        { provide: RestService, useValue: rest },
        { provide: NbToastrService, useValue: { success: jasmine.createSpy('success'), danger: jasmine.createSpy('danger') } },
        {
          provide: BotConfigurationService,
          useValue: { configurations: new BehaviorSubject([{}]) }
        }
      ],
      schemas: [NO_ERRORS_SCHEMA]
    }).compileComponents();

    fixture = TestBed.createComponent(JudgeSettingsComponent);
    component = fixture.componentInstance;
    fixture.detectChanges(false);
  });

  it('should create with the default prompt when nothing is saved yet', () => {
    expect(component).toBeTruthy();
    expect(component.form.controls.prompt.get('template').value).toEqual(JudgeDefaultPrompt);
    expect(component.modelMode.value).toEqual(JudgeModelMode.answering);
    expect(component.nextPromptVersion).toEqual(1);
    expect(component.canSave).toBeTrue();
  });

  it('should save without a dedicated model and flag the default prompt', () => {
    component.submit();

    const payload = rest.post.calls.mostRecent().args[1];
    expect(payload.llmSetting).toBeNull();
    expect(payload.defaultPrompt).toBeTrue();
    expect(payload.prompt.template).toEqual(JudgeDefaultPrompt);
  });

  it('should require a provider for a dedicated model', () => {
    component.modelMode.setValue(JudgeModelMode.dedicated);
    component.submit();

    expect(component.form.valid).toBeFalse();
    expect(rest.post).not.toHaveBeenCalled();
  });

  it('should start a dedicated model from the answering model settings', () => {
    component.answeringLlmSetting = {
      provider: 'OpenAI',
      apiKey: 'key',
      baseUrl: 'https://api.openai.com/v1',
      model: 'gpt',
      reasoningEffort: 'low',
      temperature: 0.2
    } as any;

    component.modelMode.setValue(JudgeModelMode.dedicated);

    expect(component.llmProvider.value).toEqual('OpenAI' as any);
    expect(component.form.controls.llmSetting.value).toEqual(jasmine.objectContaining({ model: 'gpt', reasoningEffort: 'low', apiKey: 'key' }));

    component.form.controls.llmSetting.get('reasoningEffort').setValue('high');
    expect((component.answeringLlmSetting as any).reasoningEffort).toEqual('low');
  });

  it('should keep the saved dedicated model when loading the settings', () => {
    component.answeringLlmSetting = { provider: 'OpenAI', model: 'answering' } as any;
    component.initForm({
      id: 'id',
      namespace: 'ns',
      botId: 'bot',
      llmSetting: { provider: 'OpenAI', model: 'judge' } as any,
      prompt: { formatter: 'jinja2' as any, template: JudgeDefaultPrompt },
      promptVersion: 1
    });

    expect(component.form.controls.llmSetting.get('model').value).toEqual('judge');
  });

  it('should announce a new version only when the template changes', () => {
    component.settingsBackup = {
      id: 'id',
      namespace: 'ns',
      botId: 'bot',
      prompt: { formatter: 'jinja2' as any, template: JudgeDefaultPrompt },
      promptVersion: 3
    };
    expect(component.templateChanged).toBeFalse();

    component.form.controls.prompt.get('template').setValue('changed');
    expect(component.templateChanged).toBeTrue();
    expect(component.nextPromptVersion).toEqual(4);
  });
});
