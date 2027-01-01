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

import type { ToolJsonObject } from '../core/contract.js';
import { setOwnKey } from '../core/ownKeys.js';
import { CHART_TYPES } from '@ahoo-wang/wow-view-engine/spi';
import { WindowFunctions } from './wire.js';
import type {
  AnalysisViewConfig,
  FieldDefinition,
  RecordData,
  TextResolver,
} from '@ahoo-wang/wow-view-engine';
import {
  analysisCellValue,
  analysisScope,
  fitCharts,
  limitBounds,
  momentMetrics,
} from '@ahoo-wang/wow-view-engine/spi';
import { drawnResultIssues } from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisColumnView,
  AnalysisProjection,
  AnalysisViewRuntime,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import { GROUPS_HIDDEN } from '../core/groupsHidden.js';
import type { AnalysisInspectOutput, ViewInspectBase } from './inspectTypes.js';
import {
  chartInsightsShown,
  PERIODS_WITHHELD,
  withholdsPeriods,
  type BoardAnswer,
} from './insights.js';
import { resolveFieldLookupModes } from './lookupModes.js';
import { overlappingGroupsIn } from './overlappingGroups.js';
import { projectAnalysisView } from './projectedView.js';
import { questionsOf, type WithholdsPath } from './withheldConditions.js';
import {
  REDACTED_VALUE,
  redactObjectFields,
  type RedactMatcher,
} from './redact.js';
import { resolveAnalysisConfigLabels } from './resolveLabels.js';
import {
  containsMarkerValue,
  resolveJsonText,
  toToolJsonObject,
} from './text.js';

/** The column aliases named by an analysis projection (or its question when columns are omitted in a mock). */
export function namedAnalysisColumns(
  view: Pick<AnalysisProjection, 'columns'>,
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics'>,
): ReadonlySet<string> {
  return new Set(
    view.columns.length > 0
      ? view.columns.map(column => column.alias)
      : [
          ...config.groups.map(group => group.alias),
          ...config.metrics.map(metric => metric.alias),
        ],
  );
}

/**
 * Reads an analysis row (bucket row, `totals`, or `overall`) for the
 * assistant: keeping only columns named by the question (dropping internal
 * companions such as `<alias>__records` and `<alias>__currency*`), reading
 * each cell through `analysisCellValue` so a sum over no records reads as
 * `0` just as the table and charts show it, and redacting withheld aliases.
 */
export function analysisRowShown(
  row: RecordData,
  named: ReadonlySet<string>,
  withholdsAlias: RedactMatcher,
): ToolJsonObject {
  const shown: Record<string, unknown> = {};
  for (const key of Object.keys(row)) {
    if (!named.has(key)) continue;
    setOwnKey(shown, key, analysisCellValue(row, key));
  }
  return redactObjectFields(shown, withholdsAlias);
}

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
    hidesGroups: cap.hidesGroups ?? false,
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

/**
 * Whether the source estimates a column: what the projection says of it,
 * else whether its function is one of those the projection names. A source
 * that declares nothing leaves its percentiles to the second.
 */
function isEstimated(
  column: { readonly approximate?: boolean; readonly function?: string },
  estimated: readonly string[] | undefined,
): boolean {
  return (
    column.approximate ??
    (column.function !== undefined &&
      estimated?.includes(column.function) === true)
  );
}

/**
 * The key of a date column's period still under way: none where the column is
 * withheld, as the key is one of its values.
 */
function unfinishedOf(
  column: AnalysisColumnView,
  withholdsAlias: WithholdsPath,
): unknown {
  return withholdsAlias(column.alias) ? undefined : column.unfinished;
}

function cutPeriodsOf(
  column: AnalysisColumnView,
  withholdsAlias: WithholdsPath,
): readonly unknown[] | undefined {
  return withholdsAlias(column.alias) || !column.cutPeriods?.length
    ? undefined
    : column.cutPeriods;
}

/**
 * In what an analysis's answer is not whole or not exact, for a summary that
 * lists no columns: that a group it lacks may have been left out
 * ({@link GROUPS_HIDDEN}), the estimated metrics by alias, and each date's
 * period still under way or cut short, or that the periods are withheld. A
 * withheld column is not named.
 */
export function analysisMarks(
  view: AnalysisProjection,
  withholdsAlias: WithholdsPath,
  answer: BoardAnswer | undefined,
): ToolJsonObject {
  const approximate = view.columns
    .filter(
      column =>
        isEstimated(column, view.approximate) && !withholdsAlias(column.alias),
    )
    .map(column => column.alias);
  const unfinished = view.columns.flatMap(column => {
    const key = unfinishedOf(column, withholdsAlias);
    return key === undefined ? [] : [[column.alias, key] as const];
  });
  const cutPeriods = view.columns.flatMap(column => {
    const keys = cutPeriodsOf(column, withholdsAlias);
    return keys === undefined ? [] : [[column.alias, [...keys]] as const];
  });
  return toToolJsonObject({
    truncated: view.truncated,
    atLimit: view.atLimit ?? null,
    ...(view.narrowed ? { narrowed: true } : {}),
    ...(view.hidesGroups ? { hidesGroups: true } : {}),
    ...(approximate.length > 0 ? { approximate } : {}),
    ...(withholdsPeriods(answer)
      ? { periodsWithheld: PERIODS_WITHHELD }
      : {
          ...(unfinished.length > 0
            ? { unfinished: Object.fromEntries(unfinished) }
            : {}),
          ...(cutPeriods.length > 0
            ? { cutPeriods: Object.fromEntries(cutPeriods) }
            : {}),
        }),
  });
}

/** The issues an analysis's answer has of its own, as a tool lists them. */
export function analysisIssuesShown(
  issues: ReturnType<typeof drawnResultIssues>,
): ToolJsonObject[] {
  return issues.map(found =>
    toToolJsonObject({
      severity: found.severity,
      code: found.code,
      message: found.code,
    }),
  );
}

/**
 * What an analysis's answer is told with (internal): where it is not whole or
 * is estimated. `changedBy` says how the question is put again.
 */
export function answerWarnings(
  view: {
    readonly rows: readonly unknown[];
    readonly truncated: boolean;
    readonly atLimit?: number;
    readonly hidesGroups?: true;
    readonly columns: readonly {
      readonly approximate?: boolean;
      readonly function?: string;
    }[];
    readonly approximate?: readonly string[];
  },
  options: {
    readonly changedBy: string;
    /** How many of the rows the tool shows, where it shows them. */
    readonly rowLimit?: number;
    readonly arePeriodsWithheld?: boolean;
  },
): string[] {
  const { changedBy, rowLimit, arePeriodsWithheld } = options;
  const warnings: string[] = [];
  if (view.atLimit != null) {
    // Told only at the ceiling, where one group more cannot be asked for.
    warnings.push(
      `Analysis result reached the group limit (${view.atLimit} groups); there may be more groups, so do not call it complete. Narrow filters or add a top/having clause ${changedBy} to be sure.`,
    );
  } else if (view.truncated) {
    warnings.push(
      `Analysis result groups were truncated by the backend; narrow filters or adjust limit/sort ${changedBy}.`,
    );
  } else if (rowLimit !== undefined && view.rows.length > rowLimit) {
    warnings.push(
      `Returned analysis rows were capped at rowLimit (${rowLimit} of ${view.rows.length}). Pass a higher rowLimit (up to 50) to inspect more buckets.`,
    );
  }
  if (view.columns.some(column => isEstimated(column, view.approximate))) {
    warnings.push('One or more analysis metric columns are approximate.');
  }
  if (view.hidesGroups) warnings.push(GROUPS_HIDDEN);
  if (arePeriodsWithheld) warnings.push(PERIODS_WITHHELD);
  return warnings;
}

/** That an answer has `count` issues of its own, listed in it as `listedAs`. */
export function resultIssueWarnings(
  kind: 'Analysis' | 'Record',
  count: number,
  listedAs: 'resultIssues' | 'result.resultIssues',
): string[] {
  return count > 0
    ? [`${kind} result reported ${count} issue(s) (see ${listedAs}).`]
    : [];
}

function collectAnalysisWarnings(params: {
  readonly queryStatus: 'idle' | 'loading' | 'success' | 'error';
  readonly queryErrorCode?: string;
  readonly draftIssueCount: number;
  readonly drawnIssueCount: number;
  readonly rowLimit: number;
  readonly resultView: Parameters<typeof answerWarnings>[0] | null;
  readonly arePeriodsWithheld: boolean;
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
    warnings.push(
      ...answerWarnings(params.resultView, {
        changedBy: 'via view_query',
        rowLimit: params.rowLimit,
        arePeriodsWithheld: params.arePeriodsWithheld,
      }),
    );
  }
  if (params.draftIssueCount > 0) {
    warnings.push(
      `Draft analysis configuration has ${params.draftIssueCount} validation issue(s) (see question.issues); fix them via view_query.`,
    );
  }
  warnings.push(
    ...resultIssueWarnings(
      'Analysis',
      params.drawnIssueCount,
      'result.resultIssues',
    ),
  );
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
  /** Fields carrying board-withheld scope values (`withheldOnPanel`). */
  readonly withheldScope?: ReadonlySet<string>;
  /** What the answer of a board's panel ran as (`answerOnPanel`). */
  readonly answer?: BoardAnswer;
}

/** Builds a polymorphic `AnalysisInspectOutput` snapshot for an `AnalysisViewRuntime`. */
export function buildAnalysisInspect({
  base,
  runtime,
  include,
  rowLimit,
  resolver,
  withheldScope,
  answer,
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

  const projected = projectAnalysisView(runtime, { withheldScope });
  const [asked] = questionsOf(snap);
  const unavailable = runtime.unavailable();

  const question = toToolJsonObject({
    elements: projected.elements,
    appliedFilterSummary: projected.appliedFilterSummary,
    lockedScopeFilterSummary: projected.lockedScopeFilterSummary,
    groups: draft.groups,
    metrics: projected.metrics,
    having: projected.having,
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
    overlapping: overlappingGroupsIn(def, draft),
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
      ? chartInsightsShown(
          resultView.chart,
          asked,
          projected.withholdsAlias,
          answer,
          resultView.columns,
        )
      : undefined;

  const arePeriodsWithheld = withholdsPeriods(answer);
  const drawnIssues = drawnResultIssues(snap);
  const namedColumns = resultView
    ? namedAnalysisColumns(resultView, asked)
    : undefined;
  const result =
    include.has('data') && resultView
      ? {
          columns: resultView.columns.map(col =>
            toToolJsonObject({
              alias: col.alias,
              label: projected.maskLabel(col.label),
              role: col.role,
              approximate:
                col.role === 'metric'
                  ? isEstimated(col, resultView.approximate)
                  : undefined,
              unfinished: arePeriodsWithheld
                ? undefined
                : unfinishedOf(col, projected.withholdsAlias),
              cutPeriods: arePeriodsWithheld
                ? undefined
                : cutPeriodsOf(col, projected.withholdsAlias),
            }),
          ),
          rowCount: resultView.rows.length,
          truncated: resultView.truncated || resultView.rows.length > rowLimit,
          atLimit: resultView.atLimit ?? null,
          narrowed: resultView.narrowed === true,
          hidesGroups: resultView.hidesGroups === true,
          totals: resultView.totals
            ? analysisRowShown(
                resultView.totals,
                namedColumns!,
                projected.withholdsAlias,
              )
            : null,
          overall: resultView.overall
            ? analysisRowShown(
                resultView.overall,
                namedColumns!,
                projected.withholdsAlias,
              )
            : null,
          resultIssues: analysisIssuesShown(drawnIssues),
          rows: resultView.rows
            .slice(0, rowLimit)
            .map(row =>
              analysisRowShown(row, namedColumns!, projected.withholdsAlias),
            ),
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
    arePeriodsWithheld,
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
    questionsOf(snap)[0],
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
