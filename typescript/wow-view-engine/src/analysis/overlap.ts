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

import { isPlainObject, issue } from '../filter/index.js';
import type {
  AnalysisGroup,
  AnalysisViewConfig,
  ChartType,
  FieldDefinition,
  Issue,
  IssuePath,
} from '../model/index.js';
import { isAdditiveMetric } from './additive.js';
import { isPercentStacked, stacks } from './chartOptions.js';
import { chartFamilyOf } from './chartSkeleton.js';
import type { AnalysisColumnView } from './columns.js';

/**
 * Groups that overlap: a dimension over a field that holds a list
 * (`FieldDefinition.list`) puts one record in as many groups as it has
 * values. An order tagged 「加急」 and 「大客户」 is in both, so the groups'
 * sums come to more than the orders do. Each group's own number is true, and
 * so is comparing two of them; adding them up is not, whatever the metric
 * (`isAdditiveMetric` says whether a metric adds, this whether its groups
 * do). A chart that adds its groups — a share, a stack, a running total, a
 * folded rest — is therefore not drawn over them, and says so.
 */

/**
 * The aliases of `groups` that overlap: those over a list field. `fields`
 * are the ones a dimension may name (`groupFieldsOfScope`), so under
 * `elements` a list the record holds and a list the element holds are both
 * found, while the expanded element is counted once and does not overlap.
 * The chart picker asks this of a stored config before anything ran, so what
 * is no list of dimensions overlaps nowhere; `validateShape` names it.
 */
export function overlappingGroups(
  groups: readonly AnalysisGroup[],
  fields: ReadonlyMap<string, Pick<FieldDefinition, 'list'>>,
): ReadonlySet<string> {
  const found = new Set<string>();
  if (!Array.isArray(groups)) return found;
  for (const group of groups as readonly AnalysisGroup[])
    if (
      isPlainObject(group) &&
      group.field !== undefined &&
      fields.get(group.field)?.list === true
    )
      found.add(group.alias);
  return found;
}

/** `overlappingGroups` read off a result's columns, by a reader of the rows. */
export function overlappingColumns(
  columns: readonly AnalysisColumnView[],
): ReadonlySet<string> {
  return new Set(
    columns
      .filter(column => column.overlapping === true)
      .map(column => column.alias),
  );
}

/**
 * The charts that add up every group they draw, whatever their options: a
 * slice and a tile are shares of all of them, a parent is the sum of its
 * parts, a step stands on the running total, a river is its streams stacked.
 */
const WHOLES: ReadonlySet<ChartType> = new Set<ChartType>([
  'pie',
  'treemap',
  'sunburst',
  'tree',
  'sankey',
  'waterfall',
  'themeRiver',
]);

/**
 * Whether a chart of this type over `groups` dimensions adds them all up: one
 * of `WHOLES`, or a metric card with a trend, whose headline is the sum of
 * its buckets where the whole was not asked for. Such a chart says nothing true
 * over groups that overlap (`chart.fit.overlapping-groups`).
 */
export function addsUpItsGroups(type: ChartType, groups: number): boolean {
  return WHOLES.has(type) || (type === 'metric' && groups > 0);
}

/** That `alias`'s groups overlap where the chart adds them up. */
export function overlapIssue(
  alias: string,
  path: IssuePath,
  severity?: Issue['severity'],
): Issue {
  return issue('chart.group.overlapping', path, { alias }, severity);
}

/**
 * What a chart that can draw overlapping groups cannot do with them, as a
 * warning beside the result; the table is drawn in its place, as for a share
 * across currencies (`shareRefusals`):
 *
 * - a stack, plain or to 100%, of a metric that adds up, split by such a
 *   dimension: the bar's height counts a record once per value it holds.
 *   A stack along one splits each group by something else, and holds.
 * - a cumulative funnel over one: a stage adds up every later stage.
 *
 * The charts that always add their groups up are not among them: they do
 * not fit the shape at all (`chartUnfit`). Series that are no list stack
 * nothing; what is wrong with them is `validateChart`'s to say.
 */
export function overlapRefusals(
  config: Pick<AnalysisViewConfig, 'metrics' | 'chart' | 'layout'>,
  overlapping: ReadonlySet<string> | undefined,
): Issue[] {
  if (config.layout !== 'chart' || !overlapping?.size) return [];
  const { chart, metrics } = config;
  // The settings of the types a chart was before stay on it, so only its own
  // family's are read.
  const family = chartFamilyOf(chart.type);
  const stages = family === 'funnel' ? chart.funnel?.stages : undefined;
  if (stages?.from === 'group')
    return stages.cumulative === true && overlapping.has(stages.category)
      ? [
          overlapIssue(
            stages.category,
            ['chart', 'funnel', 'stages', 'cumulative'],
            'warning',
          ),
        ]
      : [];
  const spec = family === 'cartesian' ? chart.cartesian : undefined;
  if (spec?.splitBy === undefined || !overlapping.has(spec.splitBy)) return [];
  if (!Array.isArray(spec.series) || !spec.series.every(isPlainObject))
    return [];
  const stacked = spec.series.findIndex(
    series =>
      series.stack !== undefined &&
      stacks(chart.type, series) &&
      isAdditiveMetric(metrics.find(metric => metric.alias === series.metric)),
  );
  if (stacked < 0) return [];
  // A combo never draws to 100% (`stackPlan`): its stack is its series'.
  const at: IssuePath =
    chart.type !== 'combo' && isPercentStacked(spec, chart.type)
      ? ['percentStack']
      : ['series', stacked, 'stack'];
  return [overlapIssue(spec.splitBy, ['chart', 'cartesian', ...at], 'warning')];
}
