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

/**
 * How an analysis's result is drawn, said once for the three surfaces that
 * draw one: the workbench, a dashboard panel and an embedded view. Each had
 * these rules in its own words, and they came apart (#10806).
 */

import type { AnalysisProjection, ChartData } from '../../analysis/index.js';
import type { AnalysisViewConfig } from '../../model/index.js';
import { emptyWithoutGroups } from './EmptyResult.js';

/** What the result is drawn as. */
type DrawnResult =
  | { kind: 'chart'; data: ChartData }
  | { kind: 'table' }
  /** One sentence in either's place (`AnalysisEmpty`). */
  | { kind: 'empty' };

/**
 * What a result is drawn as in `layout`. One with no groups is the empty
 * state, but for what says something without them: a metric card or a gauge,
 * which reads one number (`emptyWithoutGroups`), and a table's totals
 * (`tableIsEmpty`). A card with no number is its 「—」, which over a source
 * that hides small groups says nothing of why: there it is the sentence too.
 */
export function drawnResult(
  view: Pick<AnalysisProjection, 'rows' | 'totals' | 'hidesGroups'>,
  layout: AnalysisViewConfig['layout'],
  chart: ChartData | undefined,
): DrawnResult {
  if (layout !== 'chart' || !chart)
    return tableIsEmpty(view) ? { kind: 'empty' } : { kind: 'table' };
  const unsaid =
    emptyWithoutGroups(chart) || (view.hidesGroups && !readsNumber(chart));
  return view.rows.length === 0 && unsaid
    ? { kind: 'empty' }
    : { kind: 'chart', data: chart };
}

/**
 * Whether a table has nothing to show. Over a source that hides small groups
 * no row does not mean no records, and the totals, asked without a group, are
 * known: the table stays for them, and says why no row stands above.
 */
export function tableIsEmpty(
  view: Pick<AnalysisProjection, 'rows' | 'totals' | 'hidesGroups'>,
): boolean {
  return view.rows.length === 0 && !(view.hidesGroups && view.totals);
}

function readsNumber(chart: ChartData): boolean {
  return 'value' in chart && chart.value !== null;
}

/**
 * What of its groups the rows a chart draws leave out, as `AnalysisChart`
 * takes it: a total or a share read off them is of the groups shown. Some
 * are past the limit or may be, some 「只保留」 dropped (`cutShort`), and some
 * the source may have left out for their few records (`hidesGroups`).
 */
export function groupsLeftOut(
  view: Pick<
    AnalysisProjection,
    'truncated' | 'atLimit' | 'narrowed' | 'hidesGroups'
  >,
): { cutShort: boolean; hidesGroups: boolean } {
  return {
    cutShort:
      view.truncated || view.atLimit !== undefined || view.narrowed === true,
    hidesGroups: view.hidesGroups === true,
  };
}
