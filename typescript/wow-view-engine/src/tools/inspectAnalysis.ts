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
import {
  CHART_TYPES,
  WindowFunctions,
  type FieldDefinition,
  type FilterTree,
  type TextResolver,
} from '../model/index.js';
import {
  analysisScope,
  fitCharts,
  limitBounds,
  momentMetrics,
} from '../analysis/index.js';
import { drawnResultIssues } from '../runtime/execute.js';
import type { AnalysisViewRuntime, ViewEngine } from '../runtime/index.js';
import type { AnalysisInspectOutput, ViewInspectBase } from './inspectTypes.js';
import { buildAnalysisExportFieldMaps } from './exploreExport.js';
import { chartInsightsShown } from './insights.js';
import { resolveFieldLookupModes } from './lookupModes.js';
import { REDACTED_VALUE, redactRecordCells } from './redact.js';
import { resolveAnalysisConfigLabels } from './resolveLabels.js';
import {
  conditionLines,
  scopeLines,
  shownHaving,
  shownLabel,
  shownMetrics,
  withheldInView,
  withheldPaths,
} from './shownConditions.js';
import {
  containsMarkerValue,
  resolveJsonText,
  toToolJsonObject,
} from './text.js';

function buildAnalysisCapability(
  cap: NonNullable<AnalysisViewRuntime['definition']['analysis']>,
  maxLimit: number,
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
): ToolJsonObject {
  return toToolJsonObject({
    count: cap.count,
    expressions: cap.expressions ?? false,
    dateDiffUnits: cap.dateDiffUnits ?? [],
    having: cap.having ?? false,
    havingMetrics: cap.havingMetrics !== undefined,
    topAllowed:
      cap.having === true && (cap.windows ?? []).includes(WindowFunctions.RANK),
    windows: cap.windows ?? [],
    metricSort: cap.metricSort ?? true,
    dense: cap.dense ?? true,
    rootGroups: cap.rootGroups ?? false,
    limits: {
      maxGroups: cap.limits?.maxGroups ?? null,
      maxMetrics: cap.limits?.maxMetrics ?? null,
      maxElements: cap.limits?.maxElements ?? 3,
      maxLimit,
    },
    elementsChain: (cap.elements ?? []).map(el => ({
      path: el.path,
      label: fieldsByName.get(el.path)?.label ?? el.path,
    })),
  });
}

function collectAnalysisWarnings(params: {
  readonly queryStatus: 'idle' | 'loading' | 'success' | 'error';
  readonly queryErrorCode?: string;
  readonly draftIssueCount: number;
  readonly drawnIssueCount: number;
  readonly rowLimit: number;
  readonly resultView: {
    readonly rows: readonly unknown[];
    readonly truncated: boolean;
    readonly atLimit?: number;
    readonly columns: readonly { readonly approximate?: boolean }[];
  } | null;
  readonly redactedResult?: {
    readonly rows: readonly ToolJsonObject[];
    readonly totals: ToolJsonObject | null;
    readonly overall: ToolJsonObject | null;
  };
}): readonly string[] {
  const warnings: string[] = [];
  if (params.queryStatus === 'loading') {
    warnings.push(
      'Analysis query is currently loading; result rows and insights may be stale or empty until loading completes.',
    );
  } else if (params.queryStatus === 'error') {
    warnings.push(
      `Analysis query failed (${params.queryErrorCode ?? 'error'}). Inspect queryError and question.issues, then update the query with view_query.`,
    );
  }
  if (params.resultView) {
    if (params.resultView.atLimit != null) {
      warnings.push(
        `Analysis result hit the group limit (${params.resultView.atLimit} groups); remaining groups were truncated. Narrow filters, add a top/having clause, or increase limit via view_query.`,
      );
    } else if (params.resultView.truncated) {
      warnings.push(
        'Analysis result groups were truncated by the backend; narrow filters or adjust limit/sort via view_query.',
      );
    } else if (params.resultView.rows.length > params.rowLimit) {
      warnings.push(
        `Returned analysis rows were capped at rowLimit (${params.rowLimit} of ${params.resultView.rows.length}). Pass a higher rowLimit (up to 50) to inspect more buckets.`,
      );
    }
    if (params.resultView.columns.some(col => col.approximate === true)) {
      warnings.push('One or more analysis metric columns are approximate.');
    }
  }
  if (params.draftIssueCount > 0) {
    warnings.push(
      `Draft analysis configuration has ${params.draftIssueCount} validation issue(s) (see question.issues); fix them via view_query.`,
    );
  }
  if (params.drawnIssueCount > 0) {
    warnings.push(
      `Analysis result reported ${params.drawnIssueCount} issue(s) (see result.resultIssues).`,
    );
  }
  if (
    params.redactedResult &&
    (containsMarkerValue(params.redactedResult.rows, REDACTED_VALUE) ||
      containsMarkerValue(params.redactedResult.totals, REDACTED_VALUE) ||
      containsMarkerValue(params.redactedResult.overall, REDACTED_VALUE))
  ) {
    warnings.push(
      'One or more sensitive fields were redacted ([REDACTED]) in this analysis output.',
    );
  }
  return warnings;
}

export interface BuildAnalysisInspectOptions {
  readonly base: ViewInspectBase;
  readonly runtime: AnalysisViewRuntime;
  readonly include: ReadonlySet<string>;
  readonly rowLimit: number;
  readonly resolver: TextResolver;
  /** The fields a board hands withheld values on (`withheldOnPanel`). */
  readonly withheldScope?: ReadonlySet<string>;
}

/** Builds a polymorphic `AnalysisInspectOutput` snapshot for an `AnalysisViewRuntime`. */
export function buildAnalysisInspect({
  base,
  runtime,
  include,
  rowLimit,
  resolver,
  withheldScope,
}: BuildAnalysisInspectOptions): AnalysisInspectOutput {
  const snap = runtime.getSnapshot();
  const draft = snap.draft;
  const def = runtime.definition;
  const cap = def.analysis;
  const scope = cap ? analysisScope(def, cap, draft) : null;
  const appliedScope = cap ? analysisScope(def, cap, snap.applied) : null;
  const bounds = limitBounds(cap, runtime.limits);
  const fieldsByName = new Map(def.fields.map(field => [field.name, field]));
  const analysisFieldsByAlias = buildAnalysisExportFieldMaps(
    def.fields,
    snap.applied,
    appliedScope?.reachable,
  ).redactionMap;
  const resultView =
    snap.result?.data.kind === 'analysis' ? snap.result.data.view : null;

  const withholds = withheldInView(def);
  const linesOf = (
    tree: FilterTree | null | undefined,
    fields: readonly FieldDefinition[] = def.fields,
  ) => conditionLines(fields, tree, runtime.kinds, withholds);
  // A trend card reads its own dates as of the period its board holds
  // (`panelAnchor`), so they say that period.
  const appliedFilterSummary = conditionLines(
    def.fields,
    snap.applied.filter,
    runtime.kinds,
    field => withholds(field) || withheldScope?.has(field.name) === true,
  );
  const lockedScopeFilterSummary = scopeLines(runtime, withheldScope);
  const withholdsPath = withheldPaths(def);

  const elementsSummary = (draft.elements ?? []).map((element, index) => {
    const elFields = scope?.elements[index]
      ? [...scope.elements[index].fields.values()]
      : [];
    return {
      path: element.path,
      filterSummary: linesOf(element.filter, elFields),
    };
  });

  const unavailable = runtime.unavailable();

  const question = toToolJsonObject({
    elements: elementsSummary,
    appliedFilterSummary,
    lockedScopeFilterSummary,
    groups: draft.groups,
    metrics: shownMetrics(draft.metrics, withholdsPath),
    having: shownHaving(draft, withholdsPath),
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
      ? buildAnalysisCapability(cap, bounds.max, fieldsByName)
      : undefined;

  const fieldOptions =
    include.has('schema') && scope
      ? [...scope.aggregations.values()].map(agg => {
          const fieldDef = scope.fields.get(agg.field);
          const rootField = fieldsByName.get(agg.field);
          const lookupModes = rootField
            ? resolveFieldLookupModes(rootField, def, { runtime })
            : [];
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
            ...(lookupModes.length > 0 ? { lookupModes } : {}),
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

  const drawn =
    include.has('insights') && resultView?.chart
      ? chartInsightsShown(
          resultView.chart,
          snap.applied,
          analysisFieldsByAlias,
        )
      : undefined;
  // The period an anchored card reads is the one its board holds.
  const insights =
    drawn?.period && withheldScope?.size ? { ...drawn, period: null } : drawn;

  const drawnIssues = drawnResultIssues(snap);
  const result =
    include.has('data') && resultView
      ? {
          columns: resultView.columns.map(col =>
            toToolJsonObject({
              alias: col.alias,
              label: shownLabel(col.label),
              role: col.role,
              approximate: col.approximate,
            }),
          ),
          rowCount: resultView.rows.length,
          truncated: resultView.truncated || resultView.rows.length > rowLimit,
          atLimit: resultView.atLimit ?? null,
          narrowed: resultView.narrowed === true,
          totals: resultView.totals
            ? redactRecordCells(resultView.totals, analysisFieldsByAlias)
            : null,
          overall: resultView.overall
            ? redactRecordCells(resultView.overall, analysisFieldsByAlias)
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
            .map(row => redactRecordCells(row, analysisFieldsByAlias)),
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

  const warnings = collectAnalysisWarnings({
    queryStatus: snap.query.status,
    queryErrorCode: snap.query.error?.code,
    draftIssueCount: snap.issues.length,
    drawnIssueCount: drawnIssues.length,
    rowLimit,
    resultView,
    redactedResult: result,
  });

  const payload: ToolJsonObject = {
    ...(output as unknown as ToolJsonObject),
    ...(warnings.length > 0 ? { warnings } : {}),
  };
  return resolveJsonText(payload, resolver) as unknown as AnalysisInspectOutput;
}

/** Enriches an `AnalysisInspectOutput` payload with `resolvedLabels` for group keys when `resolveLabels` is enabled. */
export async function attachAnalysisResolvedLabels(params: {
  readonly output: ToolJsonObject;
  readonly runtime: AnalysisViewRuntime;
  readonly engine: ViewEngine;
  readonly include: ReadonlySet<string>;
  readonly rowLimit: number;
  readonly resolver: TextResolver;
  readonly signal: AbortSignal;
}): Promise<ToolJsonObject> {
  const { output, runtime, engine, include, rowLimit, resolver, signal } =
    params;
  const snap = runtime.getSnapshot();
  const resultView =
    snap.result?.data.kind === 'analysis' ? snap.result.data.view : null;
  if (!resultView || resultView.rows.length === 0) return output;

  const rows =
    include.has('data') && rowLimit > 0
      ? resultView.rows.slice(0, rowLimit)
      : resultView.rows;

  const resolved = await resolveAnalysisConfigLabels(
    runtime.definition,
    snap.applied,
    rows,
    { engine, runtime, resolver, signal },
  );

  const hasLabels = Object.keys(resolved.resolvedLabels).length > 0;
  if (!hasLabels && resolved.warnings.length === 0) return output;

  const existingWarnings = Array.isArray(output.warnings)
    ? (output.warnings as readonly string[])
    : [];
  const mergedWarnings = [...existingWarnings, ...resolved.warnings];
  const enriched = toToolJsonObject({
    ...output,
    ...(hasLabels ? { resolvedLabels: resolved.resolvedLabels } : {}),
    ...(mergedWarnings.length > 0 ? { warnings: mergedWarnings } : {}),
  });
  return resolveJsonText(enriched, resolver) as ToolJsonObject;
}
