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

import type { AnalysisProjection } from '../../analysis/index.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import { formatNumber } from '../../runtime/reading/numbers.js';

/** What of an analysis says that its totals hold more than its rows do. */
type TotalsScope = Pick<
  AnalysisProjection,
  'rows' | 'truncated' | 'atLimit' | 'narrowed' | 'hidesGroups'
>;

/**
 * What an analysis's totals hold that no row above them shows: the groups
 * past the first N, those a result filled to its limit may have left out,
 * the groups 「只保留」 dropped, and those the source may have left out for
 * their few records (#10806). The totals keep their meaning — every record
 * in the range — and the difference is said beside them, in the table and in
 * the file alike (#9956).
 */
export function totalsHidden(
  view: TotalsScope,
  messages: MessageFormatters,
  locale: string | undefined,
): string[] {
  const count = (value: number) => formatNumber(value, undefined, locale);
  return [
    ...(view.truncated
      ? [
          messages.label('label.analysis.totals-hidden.cut', {
            limit: count(view.rows.length),
          }),
        ]
      : view.atLimit !== undefined
        ? [
            messages.label('label.analysis.totals-hidden.maybe-cut', {
              limit: count(view.atLimit),
            }),
          ]
        : []),
    ...(view.narrowed
      ? [messages.label('label.analysis.totals-hidden.kept')]
      : []),
    ...(view.hidesGroups
      ? [messages.label('label.analysis.totals-hidden.few')]
      : []),
  ];
}

/**
 * The first cell of a file's totals row: 「合计」, then its scope and what
 * it holds that the rows do not, as the table says them under the word.
 */
export function totalsCellText(
  view: TotalsScope,
  messages: MessageFormatters,
  locale: string | undefined,
): string {
  return [
    messages.label('label.summary.total'),
    messages.label('label.analysis.totals-scope'),
    ...totalsHidden(view, messages, locale),
  ].join(' · ');
}
