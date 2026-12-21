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
import { CHART_FAMILY, CHART_TYPES } from '@ahoo-wang/wow-view-engine/spi';
import type {
  AnalysisElement,
  AnalysisGroup,
  AnalysisHavingExpression,
  AnalysisMetric,
  AnalysisSort,
  AnalysisTop,
  AnalysisViewConfig,
  ChartSpec,
  ChartType,
} from '@ahoo-wang/wow-view-engine';
import {
  analysisScope,
  asksForWhole,
  fitCharts,
  fitChartSlots,
  momentMetrics,
  switchChartType,
} from '@ahoo-wang/wow-view-engine/spi';
import { movingWindow } from '@ahoo-wang/wow-view-engine/spi';
import { foldsSplit } from '@ahoo-wang/wow-view-engine/spi';
import { hiddenMetrics } from '@ahoo-wang/wow-view-engine/spi';
import { countLeaves, isSimpleTree } from '@ahoo-wang/wow-view-engine/spi';
import { validateDataConfig } from '@ahoo-wang/wow-view-engine/spi';
import type { AnalysisSurfaceBinding } from './types.js';
import { buildNextFilterWithWarnings } from './normalizeConfig.js';
import { topValidationHint } from './normalizeDateValue.js';
import { normalizeFilterInput } from './normalizeFilter.js';
import {
  formatBoundedList,
  isRecordObject,
  normalizeSortDirection,
  toolError,
  toToolJsonObject,
} from './text.js';
import { entryFiltersShapeRefusal } from './filterInputShape.js';
import { blankConditionRefusal, filterRefusal } from './filterShape.js';
import type { FieldKindRegistry } from '@ahoo-wang/wow-view-engine';
import { withheldPaths } from './withheldConditions.js';
import {
  issuesShown,
  shownMaskRefusal,
  unmaskedHavingRefusal,
  withHeldParts,
  withheldChanges,
} from './withheldToken.js';
import { waitFailureError, waitForRuntimeQueryOutcome } from './wait.js';

function hasAliasedObjects(
  items: readonly unknown[],
): items is readonly (AnalysisGroup | AnalysisMetric)[] {
  return items.every(
    item => isRecordObject(item) && typeof item.alias === 'string',
  );
}

function mergeChartSpec(
  current: ChartSpec,
  groups: readonly AnalysisGroup[],
  metrics: readonly AnalysisMetric[],
  moments: ReadonlySet<string>,
  chartPatch: Record<string, unknown>,
  canFit: boolean,
): ChartSpec {
  let next = current;
  if (typeof chartPatch.type === 'string') {
    const requested = chartPatch.type as ChartType;
    next = CHART_TYPES.includes(requested)
      ? switchChartType(next, requested)
      : { ...next, type: requested };
  }
  if (isRecordObject(chartPatch.options)) {
    const family = Object.prototype.hasOwnProperty.call(CHART_FAMILY, next.type)
      ? CHART_FAMILY[next.type]
      : undefined;
    if (family) {
      const existingFamily = (next as unknown as Record<string, unknown>)[
        family
      ];
      next = {
        ...next,
        [family]: {
          ...(isRecordObject(existingFamily) ? existingFamily : {}),
          ...chartPatch.options,
        },
      };
    }
  }
  return canFit ? fitChartSlots(next, groups, metrics, moments) : next;
}

function patchAnalysisFields(
  current: AnalysisViewConfig,
  analysisArg: Record<string, unknown>,
  def: AnalysisSurfaceBinding['runtime']['definition'],
  kinds: FieldKindRegistry,
):
  | {
      readonly ok: true;
      readonly config: AnalysisViewConfig;
      readonly configChanged: boolean;
      readonly questionChanged: boolean;
    }
  | { readonly ok: false; readonly error: ToolJsonObject } {
  const shape = entryFiltersShapeRefusal(
    analysisArg.elements,
    analysisArg.metrics,
  );
  if (shape) return { ok: false, error: toolError('invalid_arguments', shape) };
  let nextConfig = current;
  let configChanged = false;
  let questionChanged = false;

  if (Array.isArray(analysisArg.elements)) {
    const preliminaryScope = def.analysis
      ? analysisScope(def, def.analysis, {
          elements: analysisArg.elements.filter(
            (e: unknown): e is { path: string } =>
              isRecordObject(e) && typeof e.path === 'string',
          ),
        })
      : null;
    const normalizedElements = analysisArg.elements.map(
      (entry: unknown, idx) =>
        isRecordObject(entry) &&
        typeof entry.path === 'string' &&
        entry.filter !== undefined
          ? {
              ...entry,
              filter: normalizeFilterInput(
                entry.filter,
                preliminaryScope?.elements[idx]
                  ? [...preliminaryScope.elements[idx].fields.values()]
                  : [],
              ),
            }
          : entry,
    );
    nextConfig = {
      ...nextConfig,
      elements: normalizedElements as AnalysisElement[],
    };
    configChanged = true;
    questionChanged = true;
  }
  if (Array.isArray(analysisArg.groups)) {
    nextConfig = {
      ...nextConfig,
      groups: analysisArg.groups as AnalysisGroup[],
    };
    configChanged = true;
    questionChanged = true;
  }
  if (Array.isArray(analysisArg.metrics)) {
    const metricScope = def.analysis
      ? analysisScope(def, def.analysis, nextConfig)
      : null;
    const metricFields = metricScope
      ? [...metricScope.fields.values()]
      : def.fields;
    const normalizedMetrics = analysisArg.metrics.map((entry: unknown) =>
      isRecordObject(entry) && entry.filter !== undefined
        ? { ...entry, filter: normalizeFilterInput(entry.filter, metricFields) }
        : entry,
    );
    for (const entry of normalizedMetrics) {
      const blank = isRecordObject(entry)
        ? blankConditionRefusal(entry.filter, metricFields, kinds)
        : undefined;
      if (blank)
        return { ok: false, error: toolError('invalid_arguments', blank) };
    }
    nextConfig = {
      ...nextConfig,
      metrics: normalizedMetrics as unknown as [
        AnalysisMetric,
        ...AnalysisMetric[],
      ],
    };
    configChanged = true;
    questionChanged = true;
  }
  if (analysisArg.having !== undefined) {
    // Given as `undefined`, so `runtime.edit` takes it off: a member left
    // out of the patch stays as the draft has it (#10163).
    if (analysisArg.having === null) {
      nextConfig = { ...nextConfig, having: undefined };
    } else {
      nextConfig = {
        ...nextConfig,
        having: analysisArg.having as unknown as AnalysisHavingExpression,
      };
    }
    configChanged = true;
    questionChanged = true;
  }
  if (analysisArg.top !== undefined) {
    if (analysisArg.top === null) {
      nextConfig = { ...nextConfig, top: undefined };
    } else if (isRecordObject(analysisArg.top)) {
      const rawDir = analysisArg.top.direction;
      const dir =
        rawDir === undefined ? undefined : normalizeSortDirection(rawDir);
      if (rawDir !== undefined && !dir) {
        return {
          ok: false,
          error: toolError(
            'invalid_arguments',
            'Invalid top direction; expected "asc" or "desc".',
            {
              hint: 'Set analysis.top to { within: "<groupAlias>", metric: "<metricAlias>", count: <positiveInt>, direction: "asc" | "desc" }.',
            },
          ),
        };
      }
      const within =
        typeof analysisArg.top.within === 'string'
          ? analysisArg.top.within
          : '';
      const metric =
        typeof analysisArg.top.metric === 'string'
          ? analysisArg.top.metric
          : '';
      nextConfig = {
        ...nextConfig,
        top: {
          within,
          metric,
          count: Math.floor(Number(analysisArg.top.count)),
          ...(dir ? { direction: dir } : {}),
        } satisfies AnalysisTop,
      };
    }
    configChanged = true;
    questionChanged = true;
  }
  if (typeof analysisArg.limit === 'number') {
    nextConfig = { ...nextConfig, limit: Math.floor(analysisArg.limit) };
    configChanged = true;
    questionChanged = true;
  }
  if (typeof analysisArg.totals === 'boolean') {
    nextConfig = {
      ...nextConfig,
      table: { ...nextConfig.table, totals: analysisArg.totals },
    };
    configChanged = true;
    questionChanged = true;
  }
  if (analysisArg.layout === 'table' || analysisArg.layout === 'chart') {
    nextConfig = { ...nextConfig, layout: analysisArg.layout };
    configChanged = true;
  }

  return { ok: true, config: nextConfig, configChanged, questionChanged };
}

function parseAnalysisSort(
  rawSort: readonly unknown[],
  config: AnalysisViewConfig,
):
  | { readonly ok: true; readonly sort: AnalysisSort[] }
  | { readonly ok: false; readonly error: ToolJsonObject } {
  const validAliases = [
    ...config.groups.map(g => g.alias),
    ...config.metrics.map(m => m.alias),
  ];
  const sortHint =
    validAliases.length > 0
      ? `Set sort to [{ field: "<groupOrMetricAlias>", direction: "asc" | "desc" }] (current aliases: ${formatBoundedList(validAliases)}).`
      : 'Set sort to [{ field: "<groupOrMetricAlias>", direction: "asc" | "desc" }].';
  const nextSort: AnalysisSort[] = [];
  for (const item of rawSort) {
    const targetAlias = isRecordObject(item)
      ? typeof item.field === 'string'
        ? item.field
        : typeof item.alias === 'string'
          ? item.alias
          : null
      : null;
    if (targetAlias === null) {
      return {
        ok: false,
        error: toolError(
          'invalid_arguments',
          'Each sort entry must be an object { field, direction }.',
          { hint: sortHint },
        ),
      };
    }
    const dir = normalizeSortDirection(
      (item as Record<string, unknown>).direction,
    );
    if (!dir) {
      return {
        ok: false,
        error: toolError(
          'invalid_arguments',
          'Invalid sort direction; expected "asc" or "desc".',
          { hint: sortHint },
        ),
      };
    }
    nextSort.push({ alias: targetAlias, direction: dir });
  }
  return { ok: true, sort: nextSort };
}

/** Handles `view_query` operations targeting an `AnalysisSurfaceBinding`. */
export async function handleAnalysisQuery(
  binding: AnalysisSurfaceBinding,
  args: ToolJsonObject,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  const runtime = binding.runtime;
  const snap = runtime.getSnapshot();
  const def = runtime.definition;
  const cap = def.analysis;
  const withholds = withheldPaths(def);
  const analysisArg = isRecordObject(args.analysis)
    ? withHeldParts(args.analysis, snap.draft, withholds)
    : null;
  const mask = shownMaskRefusal(withholds, args.filter, analysisArg);
  if (mask) return mask;

  let nextConfig: AnalysisViewConfig = { ...snap.draft };
  let configChanged = false;
  let questionChanged = false;

  let filterWarnings: readonly string[] = [];
  const filterArg = isRecordObject(args.filter) ? args.filter : null;
  if (args.clearFilter === true || filterArg) {
    const next = buildNextFilterWithWarnings(
      nextConfig.filter,
      args.clearFilter === true,
      filterArg,
      def.fields,
      runtime.kinds,
    );
    if (next.refused) return filterRefusal(next.refused);
    filterWarnings = next.warnings;
    nextConfig = {
      ...nextConfig,
      filter: next.filter,
      ...(isSimpleTree(next.filter) ? {} : { filterMode: 'advanced' }),
    };
    configChanged = true;
    questionChanged = true;
  }

  if (Array.isArray(args.sort)) {
    const parsedSort = parseAnalysisSort(args.sort, nextConfig);
    if (!parsedSort.ok) return parsedSort.error;
    nextConfig = { ...nextConfig, sort: parsedSort.sort };
    configChanged = true;
    questionChanged = true;
  }

  if (analysisArg) {
    const patched = patchAnalysisFields(
      nextConfig,
      analysisArg,
      def,
      runtime.kinds,
    );
    if (!patched.ok) return patched.error;
    nextConfig = patched.config;
    configChanged = configChanged || patched.configChanged;
    questionChanged = questionChanged || patched.questionChanged;
  }

  const canInspectShape =
    hasAliasedObjects(nextConfig.groups) &&
    hasAliasedObjects(nextConfig.metrics);
  const scope = cap ? analysisScope(def, cap, nextConfig) : null;
  const moments =
    scope && canInspectShape
      ? momentMetrics(nextConfig.metrics, scope.fields)
      : new Set<string>();

  if (analysisArg && isRecordObject(analysisArg.chart)) {
    nextConfig = {
      ...nextConfig,
      chart: mergeChartSpec(
        nextConfig.chart,
        nextConfig.groups,
        nextConfig.metrics,
        moments,
        analysisArg.chart,
        canInspectShape,
      ),
    };
    configChanged = true;
  } else if (questionChanged && canInspectShape) {
    nextConfig = {
      ...nextConfig,
      chart: fitChartSlots(
        nextConfig.chart,
        nextConfig.groups,
        nextConfig.metrics,
        moments,
      ),
    };
  }

  if (configChanged) {
    const issues = validateDataConfig(
      { definition: def, kinds: runtime.kinds, limits: runtime.limits },
      nextConfig,
    );
    const errors = issues.filter(found => found.severity === 'error');
    if (errors.length > 0) {
      const fits = canInspectShape
        ? fitCharts({
            groups: nextConfig.groups,
            metrics: nextConfig.metrics,
            moments,
            chart: nextConfig.chart,
          })
        : null;
      const issuePayloads = issuesShown(errors, nextConfig, withholds);
      const recommendedChart = fits
        ? (CHART_TYPES.find(type => fits[type].recommended === true) ?? null)
        : null;
      const compatibleCharts = fits
        ? CHART_TYPES.filter(type => fits[type].available)
        : [];
      const topHint = topValidationHint(
        errors,
        issuePayloads,
        'Inspect supported analysis fields, groups, metrics, and charts via view_inspect(include: ["schema"]).',
      );
      return toolError(
        'validation_failed',
        'Analysis configuration failed validation; current applied query was left unchanged.',
        {
          issues: issuePayloads,
          hint: topHint,
          hints: {
            recommendedChart,
            compatibleCharts,
          },
        },
      );
    }

    const unmasked = unmaskedHavingRefusal(snap.draft, nextConfig, withholds);
    if (unmasked) return unmasked;

    const prevApplied = snap.applied;
    const prevRows =
      snap.result?.data.kind === 'analysis' ? snap.result.data.view.rows : [];
    const offeredWindows = def.analysis?.windows ?? [];
    const needsServerDataForChart =
      (asksForWhole(nextConfig) && !asksForWhole(prevApplied)) ||
      (foldsSplit(nextConfig, prevRows) &&
        !foldsSplit(prevApplied, prevRows)) ||
      JSON.stringify(
        hiddenMetrics(offeredWindows, nextConfig, line =>
          movingWindow(nextConfig, line),
        ),
      ) !==
        JSON.stringify(
          hiddenMetrics(offeredWindows, prevApplied, line =>
            movingWindow(prevApplied, line),
          ),
        );

    runtime.edit(nextConfig);
    if (questionChanged || needsServerDataForChart || snap.result === null) {
      const outcome = await waitForRuntimeQueryOutcome(
        runtime,
        () => runtime.apply(),
        { signal },
      );
      const failure = waitFailureError(outcome, 'Analysis query');
      if (failure) return failure;
    }
  }

  const finalState = runtime.getSnapshot();
  const rowCount =
    finalState.result?.data.kind === 'analysis'
      ? finalState.result.data.view.rows.length
      : 0;
  return toToolJsonObject({
    ok: true,
    targetId: binding.targetId,
    kind: 'analysis',
    appliedToWorkbench: true,
    filterConditionCount: countLeaves(finalState.draft.filter),
    layout: finalState.draft.layout,
    chartType: finalState.draft.chart.type,
    queryStatus: finalState.query.status,
    ...(finalState.query.error
      ? { queryError: finalState.query.error.code }
      : {}),
    rowCount,
    ...withheldChanges(snap.draft, finalState.draft, withholds, {
      said: filterWarnings,
      given: [args.filter, args.analysis],
    }),
  });
}
