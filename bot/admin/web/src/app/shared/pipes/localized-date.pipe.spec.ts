/*
 * Copyright (C) 2017/2025 SNCF Connect & Tech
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

import { TestBed } from '@angular/core/testing';
import { TranslocoService } from '@jsverse/transloco';
import { getTranslocoTestingModule } from '../test-shared.module';
import { LocalizedDatePipe } from './localized-date.pipe';

describe('LocalizedDatePipe', () => {
  let transloco: TranslocoService;
  let pipe: LocalizedDatePipe;
  const date = new Date(2026, 2, 5, 14, 7, 9);

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [getTranslocoTestingModule()] });
    transloco = TestBed.inject(TranslocoService);
    pipe = new LocalizedDatePipe(transloco);
  });

  it('formats the date and time in the active language', () => {
    transloco.setActiveLang('en');
    expect(pipe.transform(date)).toBe(new Intl.DateTimeFormat('en', LocalizedDatePipe.DATE_TIME).format(date));
    expect(pipe.transform(date)).toContain('March');
    expect(pipe.transform(date)).toContain('07:09');

    transloco.setActiveLang('fr');
    expect(pipe.transform(date)).toContain('mars');
  });

  it('accepts ISO strings and custom options', () => {
    transloco.setActiveLang('en');
    expect(pipe.transform(date.toISOString(), { year: 'numeric' })).toBe('2026');
  });

  it('falls back to the browser locale when the active language is not a valid locale', () => {
    spyOn(transloco, 'getActiveLang').and.returnValue('fr_FR');
    expect(pipe.transform(date)).toBe(new Intl.DateTimeFormat(undefined, LocalizedDatePipe.DATE_TIME).format(date));
  });

  it('returns an empty string for missing or invalid values', () => {
    expect(pipe.transform(null)).toBe('');
    expect(pipe.transform(undefined)).toBe('');
    expect(pipe.transform('not a date')).toBe('');
  });
});
