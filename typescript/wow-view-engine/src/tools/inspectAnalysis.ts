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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import { CHART_TYPES, type TextResolver } from '../model/index.js';
import { describeFilter } from '../filter/index.js';
import {
  analysisScope,
  fitCharts,
  limitBounds,
  momentMetrics,
} from '../analysis/index.js';
import { drawnResultIssues } from '../runtime/execute.js';
import type { AnalysisViewRuntime } from '../runtime/index.js';
import type { AnalysisInspectOutput, ViewInspectBase } from './inspectTypes.js';
import { extractChartInsights } from './insights.js';
import { redactRecordCells } from './redact.js';
import { resolveJsonText, toToolJsonObject } from './text.js';

export interface BuildAnalysisInspectOptions {
  readonly base: ViewInspectBase;
  readonly runtime: AnalysisViewRuntime;
  readonly include: ReadonlySet<string>;
  readonly rowLimit: number;
  readonly resolver: TextResolver;
}

/** Builds a polymorphic `AnalysisInspectOutput` snapshot for an `AnalysisViewRuntime`. */
export function buildAnalysisInspect({
  base,
  runtime,
  include,
  rowLimit,
  resolver,
}: BuildAnalysisInspectOptions): AnalysisInspectOutput {
  const snap = runtime.getSnapshot();
  const draft = snap.draft;
  const def = runtime.definition;
  const cap = def.analysis;
  const scope = cap ? analysisScope(def, cap, draft) : null;
  const bounds = limitBounds(cap, runtime.limits);
  const fieldsByName = new Map(def.fields.map(field => [field.name, field]));
  const resultView =
    snap.result?.data.kind === 'analysis' ? snap.result.data.view : null;

  const appliedFilterSummary = describeFilter(
    def.fields,
    snap.applied.filter,
    runtime.kinds,
  ).map(item => item.text);
  const lockedScopeFilterSummary = runtime.scopeFilter
    ? describeFilter(def.fields, runtime.scopeFilter, runtime.kinds).map(
        item => item.text,
      )
    : [];

  const elementsSummary = (draft.elements ?? []).map((element, index) => {
    const elFields = scope?.elements[index]
      ? [...scope.elements[index].fields.values()]
      : [];
    return {
      path: element.path,
      filterSummary: element.filter
        ? describeFilter(elFields, element.filter, runtime.kinds).map(
            item => item.text,
          )
        : [],
    };
  });

  const unavailable = runtime.unavailable();

  const question = toToolJsonObject({
    elements: elementsSummary,
    appliedFilterSummary,
    lockedScopeFilterSummary,
    groups: draft.groups,
    metrics: draft.metrics,
    having: draft.having ?? null,
    top: draft.top ?? null,
    sort: draft.sort.map(item => ({
      alias: item.alias,
      direction: item.direction,
    })),
    limit: draft.limit,
    totalsEnabled: draft.table.totals === true,
    issues: snap.issues.map(found => ({
      severity: found.severity,
      code: found.code,
      path: found.path.join('.'),
      message: found.code,
    })),
    unavailableCount: unavailable.length,
  });

  const capability =
    include.has('schema') && cap
      ? toToolJsonObject({
          count: cap.count,
          expressions: cap.expressions ?? false,
          dateDiffUnits: cap.dateDiffUnits ?? [],
          having: cap.having ?? false,
          havingMetrics: cap.havingMetrics !== undefined,
          topAllowed: (cap.windows ?? []).length > 0 || true,
          windows: cap.windows ?? [],
          metricSort: cap.metricSort ?? true,
          dense: cap.dense ?? true,
          rootGroups: cap.rootGroups ?? false,
          limits: {
            maxGroups: cap.limits?.maxGroups ?? null,
            maxMetrics: cap.limits?.maxMetrics ?? null,
            maxElements: cap.limits?.maxElements ?? 3,
            maxLimit: bounds.max,
          },
          elementsChain: (cap.elements ?? []).map(el => ({
            path: el.path,
            label: fieldsByName.get(el.path)?.label ?? el.path,
          })),
        })
      : undefined;

  const fieldOptions =
    include.has('schema') && scope
      ? [...scope.aggregations.values()].map(agg => {
          const fieldDef = scope.fields.get(agg.field);
          return toToolJsonObject({
            name: agg.field,
            label: fieldDef?.label ?? agg.field,
            kind: fieldDef?.kind ?? 'string',
            groups: agg.groups,
            dateUnits: agg.dateUnits,
            dateParts: agg.dateParts,
            functions: agg.functions,
            distinctCount: agg.distinctCount === true,
            percentile: agg.percentile === true,
            firstLast: agg.firstLast === true,
            any: agg.any === true,
            expressionInput: agg.expressionInput !== false,
          });
        })
      : undefined;

  const moments = scope
    ? momentMetrics(draft.metrics, scope.fields)
    : new Set<string>();
  const fits = fitCharts({
    groups: draft.groups,
    metrics: draft.metrics,
    moments,
    rows: resultView?.rows,
    chart: draft.chart,
  });
  const recommended =
    CHART_TYPES.find(type => fits[type].recommended === true) ?? null;
  const compatible = CHART_TYPES.filter(type => fits[type].available);
  const incompatibleReasons: Record<string, string> = {};
  for (const type of CHART_TYPES) {
    if (!fits[type].available && fits[type].reason) {
      incompatibleReasons[type] = fits[type].reason;
    }
  }
  const fitChartsOut = include.has('schema')
    ? {
        recommended,
        currentFit: fits[draft.chart.type]?.available ?? false,
        compatible,
        ...(Object.keys(incompatibleReasons).length > 0
          ? { incompatibleReasons }
          : {}),
      }
    : undefined;

  const insights =
    include.has('insights') && resultView?.chart
      ? extractChartInsights(resultView.chart)
      : undefined;

  const drawnIssues = drawnResultIssues(snap);
  const result =
    include.has('data') && resultView
      ? {
          columns: resultView.columns.map(col =>
            toToolJsonObject({
              alias: col.alias,
              label: col.label,
              role: col.role,
              approximate: col.approximate,
            }),
          ),
          rowCount: resultView.rows.length,
          truncated: resultView.truncated || resultView.rows.length > rowLimit,
          atLimit: resultView.atLimit ?? null,
          narrowed: resultView.narrowed === true,
          totals: resultView.totals
            ? redactRecordCells(resultView.totals, fieldsByName)
            : null,
          overall: resultView.overall
            ? redactRecordCells(resultView.overall, fieldsByName)
            : null,
          resultIssues: drawnIssues.map(found =>
            toToolJsonObject({
              severity: found.severity,
              code: found.code,
              message: found.code,
            }),
          ),
          rows: resultView.rows
            .slice(0, rowLimit)
            .map(row => redactRecordCells(row, fieldsByName)),
        }
      : undefined;

  const output: AnalysisInspectOutput = {
    ...base,
    kind: 'analysis',
    layout: draft.layout,
    chartType: draft.chart.type,
    queryStatus: snap.query.status,
    ...(snap.query.error ? { queryError: snap.query.error.code } : {}),
    ...(capability ? { capability } : {}),
    ...(fieldOptions ? { fieldOptions } : {}),
    question,
    ...(fitChartsOut ? { fitCharts: fitChartsOut } : {}),
    ...(insights ? { insights } : {}),
    ...(result ? { result } : {}),
  };

  return resolveJsonText(
    output as unknown as ToolJsonObject,
    resolver,
  ) as unknown as AnalysisInspectOutput;
}
