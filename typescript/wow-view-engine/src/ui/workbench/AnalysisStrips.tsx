/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { CURRENCY_ISSUE_CODES } from '../../analysis/currency.js';
import type { Issue } from '../../model/index.js';
import type { AnalysisEditorController } from '../../react/index.js';
import { CUT_SHORT_CODES, drawnResultIssues } from '../../runtime/execute.js';
import { resultIssues } from '../../runtime/source.js';
import { CurrencyStrip } from '../analysis/CurrencyStrip.js';
import { NoteStrip, WarningStrip } from '../kit/StatusStrip.js';

/**
 * The result's own sentences, drawn just above the rows they are about and
 * left out of the status line (`besideResult`). Nothing where no rows are.
 */
export function AnalysisStrips({
  show,
  state,
  nameIssue,
  analysis,
}: {
  show: boolean;
  state: Parameters<typeof drawnResultIssues>[0];
  nameIssue(found: Issue): Issue;
  analysis: AnalysisEditorController;
}) {
  if (!show) return null;
  // About the groups below the last row, judged for the chart on screen
  // (`drawnResultIssues`).
  const cutShort = drawnResultIssues(state).filter(found =>
    CUT_SHORT_CODES.includes(found.code),
  );
  // What the result says about its money, with the offer to group by the
  // currency field (`CurrencyStrip`).
  const money = resultIssues(state?.result?.data)
    .filter(found => CURRENCY_ISSUE_CODES.includes(found.code))
    .map(nameIssue);
  return (
    <>
      {cutShort.length > 0 && (
        <div data-slot="analysis-cut-short" className="fve:pb-2">
          <WarningStrip issues={cutShort} />
          <NoteStrip issues={cutShort} />
        </div>
      )}
      {money.length > 0 && (
        <div data-slot="analysis-currency" className="fve:pb-2">
          <CurrencyStrip issues={money} analysis={analysis} />
        </div>
      )}
    </>
  );
}
