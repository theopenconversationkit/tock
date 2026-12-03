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

import { Pipe, PipeTransform } from '@angular/core';
import { TranslocoService } from '@jsverse/transloco';

/**
 * Formats a date in the active Studio language.
 *
 * Relies on Intl.DateTimeFormat, which knows every locale: adding a Studio language needs no Angular locale data.
 * Impure, so that the displayed date follows a language switch.
 */
@Pipe({
  name: 'localizedDate',
  standalone: false,
  pure: false
})
export class LocalizedDatePipe implements PipeTransform {
  static readonly DATE_TIME: Intl.DateTimeFormatOptions = {
    day: 'numeric',
    month: 'long',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit'
  };

  // Cached for the last language and options object, as an impure pipe is called on every change detection
  private formatter?: Intl.DateTimeFormat;
  private formatterLang?: string;
  private formatterOptions?: Intl.DateTimeFormatOptions;

  constructor(private transloco: TranslocoService) {}

  transform(value: Date | string | number | null | undefined, options: Intl.DateTimeFormatOptions = LocalizedDatePipe.DATE_TIME): string {
    if (value === null || value === undefined || value === '') return '';
    const date = value instanceof Date ? value : new Date(value);
    if (isNaN(date.getTime())) return '';
    return this.getFormatter(options).format(date);
  }

  private getFormatter(options: Intl.DateTimeFormatOptions): Intl.DateTimeFormat {
    const lang = this.transloco.getActiveLang();
    if (!this.formatter || this.formatterLang !== lang || this.formatterOptions !== options) {
      this.formatter = LocalizedDatePipe.createFormatter(lang, options);
      this.formatterLang = lang;
      this.formatterOptions = options;
    }
    return this.formatter;
  }

  private static createFormatter(lang: string, options: Intl.DateTimeFormatOptions): Intl.DateTimeFormat {
    try {
      return new Intl.DateTimeFormat(lang, options);
    } catch (e) {
      // Not a valid BCP 47 tag (e.g. a stale 'fr_FR' preferred language): use the browser locale
      return new Intl.DateTimeFormat(undefined, options);
    }
  }
}
