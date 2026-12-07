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

import { issue } from '../filter/index.js';
import type {
  AnalysisViewConfig,
  ChartSpec,
  Issue,
  ViewConfig,
} from '../model/index.js';
import { fitChartSlots } from './chartSlots.js';
import {
  measureColumns,
  momentColumns,
  type AnalysisColumnView,
} from './columns.js';
import { chartUnfit } from './fitCharts.js';

/**
 * The chart drawn over the rows that ran (#8028). While the draft's groups
 * and metrics are the ones that ran, it is the draft's own chart; once a
 * dimension or a metric waits for Apply, it is the draft's chart refitted to
 * the shape that ran (`fitChartSlots`), which is what the result block
 * draws until the draft runs. What is said beside the result
 * (`drawnResultIssues`) judges this chart too, so the sentence and the
 * drawing are about one chart.
 */
export function drawnChart(
  question: Pick<AnalysisViewConfig, 'groups' | 'metrics'>,
  draft: {
    groups: readonly string[];
    metrics: readonly string[];
    chart: ChartSpec;
  },
  columns: readonly AnalysisColumnView[],
): ChartSpec {
  const same = (one: readonly string[], other: readonly string[]) =>
    one.length === other.length &&
    one.every((alias, at) => alias === other[at]);
  return same(
    draft.groups,
    question.groups.map(group => group.alias),
  ) &&
    same(
      draft.metrics,
      question.metrics.map(metric => metric.alias),
    )
    ? draft.chart
    : fitChartSlots(
        draft.chart,
        question.groups,
        question.metrics,
        momentColumns(columns),
        measureColumns(columns),
      );
}

/**
 * Why a chart drawn over these rows cannot draw their shape (`chartUnfit`,
 * read off the result's columns as `drawnChart` reads it), or `null` when it
 * fits or the table layout is chosen.
 */
export function drawnUnfit(
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics' | 'chart' | 'layout'>,
  columns: readonly AnalysisColumnView[],
): string | null {
  return config.layout === 'chart'
    ? chartUnfit(config, momentColumns(columns))
    : null;
}

/**
 * Whether a chart drawn over these rows cannot draw their shape at all
 * (`drawnUnfit`): then it is drawn as the table, the screen says why
 * (`chart.as-table`), and nothing else is said about the chart it is not
 * drawing.
 */
export function drawnAsTable(
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics' | 'chart' | 'layout'>,
  columns: readonly AnalysisColumnView[],
): boolean {
  return drawnUnfit(config, columns) !== null;
}

export interface DrawnAnalysisState<
  TView extends {
    schema?: readonly AnalysisColumnView[];
    columns: readonly AnalysisColumnView[];
  },
> {
  draft: ViewConfig;
  result: {
    config: ViewConfig;
    data: { kind: 'analysis'; view: TView } | { kind: string };
  } | null;
}

/** The chart drawn over the rows that ran, when an analysis result has landed. */
export function drawnAnalysis<
  TView extends {
    schema?: readonly AnalysisColumnView[];
    columns: readonly AnalysisColumnView[];
  },
>(state: DrawnAnalysisState<TView> | null | undefined) {
  const data = state?.result?.data;
  const ran = state?.result?.config;
  const draft = state?.draft;
  if (
    !data ||
    data.kind !== 'analysis' ||
    !('view' in data) ||
    ran?.kind !== 'analysis' ||
    draft?.kind !== 'analysis'
  )
    return null;
  // The chart drawn over these rows, as the result block draws it: the
  // draft's own, or refitted to the shape that ran while a dimension or a
  // metric waits for Apply (`drawnChart`, #8028).
  const columns = data.view.schema ?? data.view.columns;
  const drawn: AnalysisViewConfig = {
    ...ran,
    layout: draft.layout,
    chart: drawnChart(
      ran,
      {
        groups: draft.groups.map(group => group.alias),
        metrics: draft.metrics.map(metric => metric.alias),
        chart: draft.chart,
      },
      columns,
    ),
  };
  return { view: data.view, ran, columns, drawn };
}

/**
 * The `chart.as-table` note for the chart actually drawn over the rows that
 * ran, rather than the draft's own shape (#8066): `undefined` while no
 * analysis result has landed (so the caller keeps the draft's note), `null`
 * when the drawn chart fits or the table layout is chosen, or the note for the
 * unfit drawn chart.
 */
export function drawnAsTableNote<
  TView extends {
    schema?: readonly AnalysisColumnView[];
    columns: readonly AnalysisColumnView[];
  },
>(
  state: DrawnAnalysisState<TView> | null | undefined,
): Issue | null | undefined {
  const active = drawnAnalysis(state);
  if (!active) return undefined;
  const reason = drawnUnfit(active.drawn, active.columns);
  return reason === null
    ? null
    : issue(
        'chart.as-table',
        ['chart', 'type'],
        { type: active.drawn.chart.type, reason },
        'note',
      );
}
