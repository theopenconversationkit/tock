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

import { Component, Input, OnInit } from '@angular/core';
import { NbDialogRef } from '@nebular/theme';
import { provideTranslocoScope } from '@jsverse/transloco';

@Component({
    selector: 'tock-nlp-stats-display',
    templateUrl: './nlp-stats-display.component.html',
    styleUrls: ['./nlp-stats-display.component.scss'],
    standalone: false,
    providers: [provideTranslocoScope('test')]
})
export class NlpStatsDisplayComponent {
  @Input() data;

  constructor(public dialogRef: NbDialogRef<NlpStatsDisplayComponent>) {}

  cancel() {
    this.dialogRef.close();
  }
}
