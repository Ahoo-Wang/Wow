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
  CHART_FAMILY,
  CHART_TYPES,
  type AnalysisElement,
  type AnalysisGroup,
  type AnalysisHavingExpression,
  type AnalysisMetric,
  type AnalysisSort,
  type AnalysisTop,
  type AnalysisViewConfig,
  type ChartSpec,
  type ChartType,
} from '../model/index.js';
import {
  analysisScope,
  asksForWhole,
  fitCharts,
  fitChartSlots,
  momentMetrics,
  switchChartType,
} from '../analysis/index.js';
import { movingWindow } from '../analysis/derived.js';
import { foldsSplit } from '../analysis/splitOther.js';
import { hiddenMetrics } from '../analysis/serverLines.js';
import { countLeaves } from '../filter/index.js';
import { validateDataConfig } from '../runtime/execute.js';
import type { AnalysisSurfaceBinding } from './types.js';
import { validationIssueHint } from './normalizeDateValue.js';
import { buildNextFilter } from './queryRecord.js';
import {
  isRecordObject,
  normalizeSortDirection,
  toolError,
  toToolJsonObject,
} from './text.js';
import { waitForRuntimeQuery } from './wait.js';

function mergeChartSpec(
  current: ChartSpec,
  groups: readonly AnalysisGroup[],
  metrics: readonly AnalysisMetric[],
  moments: ReadonlySet<string>,
  chartPatch: Record<string, unknown>,
): ChartSpec {
  let next = current;
  if (typeof chartPatch.type === 'string') {
    const requested = chartPatch.type as ChartType;
    next = switchChartType(next, requested);
  }
  if (isRecordObject(chartPatch.options)) {
    const family = CHART_FAMILY[next.type];
    const existingFamily = (next as unknown as Record<string, unknown>)[family];
    next = {
      ...next,
      [family]: {
        ...(isRecordObject(existingFamily) ? existingFamily : {}),
        ...chartPatch.options,
      },
    };
  }
  return fitChartSlots(next, groups, metrics, moments);
}

function patchAnalysisFields(
  current: AnalysisViewConfig,
  analysisArg: Record<string, unknown>,
):
  | {
      readonly ok: true;
      readonly config: AnalysisViewConfig;
      readonly configChanged: boolean;
      readonly questionChanged: boolean;
    }
  | { readonly ok: false; readonly error: ToolJsonObject } {
  let nextConfig = current;
  let configChanged = false;
  let questionChanged = false;

  if (Array.isArray(analysisArg.elements)) {
    nextConfig = {
      ...nextConfig,
      elements: analysisArg.elements as AnalysisElement[],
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
  if (Array.isArray(analysisArg.metrics) && analysisArg.metrics.length > 0) {
    nextConfig = {
      ...nextConfig,
      metrics: analysisArg.metrics as [AnalysisMetric, ...AnalysisMetric[]],
    };
    configChanged = true;
    questionChanged = true;
  }
  if (analysisArg.having !== undefined) {
    if (analysisArg.having === null) {
      const copy = { ...nextConfig };
      delete copy.having;
      nextConfig = copy;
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
      const copy = { ...nextConfig };
      delete copy.top;
      nextConfig = copy;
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
  const analysisArg = isRecordObject(args.analysis) ? args.analysis : null;

  let nextConfig: AnalysisViewConfig = { ...snap.draft };
  let configChanged = false;
  let questionChanged = false;

  const filterArg = isRecordObject(args.filter) ? args.filter : null;
  if (args.clearFilter === true || filterArg) {
    nextConfig = {
      ...nextConfig,
      filter: buildNextFilter(
        nextConfig.filter,
        args.clearFilter === true,
        filterArg,
        def.fields,
      ),
    };
    configChanged = true;
    questionChanged = true;
  }

  if (Array.isArray(args.sort)) {
    const nextSort: AnalysisSort[] = [];
    for (const item of args.sort) {
      if (!isRecordObject(item) || typeof item.field !== 'string') continue;
      const dir = normalizeSortDirection(item.direction);
      if (!dir) {
        return toolError(
          'invalid_arguments',
          'Invalid sort direction; expected "asc" or "desc".',
        );
      }
      nextSort.push({ alias: item.field, direction: dir });
    }
    nextConfig = { ...nextConfig, sort: nextSort };
    configChanged = true;
    questionChanged = true;
  }

  if (analysisArg) {
    const patched = patchAnalysisFields(nextConfig, analysisArg);
    if (!patched.ok) return patched.error;
    nextConfig = patched.config;
    configChanged = configChanged || patched.configChanged;
    questionChanged = questionChanged || patched.questionChanged;
  }

  const scope = cap ? analysisScope(def, cap, nextConfig) : null;
  const moments = scope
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
      ),
    };
    configChanged = true;
  } else if (questionChanged) {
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
      const fits = fitCharts({
        groups: nextConfig.groups,
        metrics: nextConfig.metrics,
        moments,
        chart: nextConfig.chart,
      });
      return toolError(
        'validation_failed',
        'Analysis configuration failed validation; current applied query was left unchanged.',
        {
          issues: errors.map(found => {
            const hint = validationIssueHint(found.code);
            return {
              severity: found.severity,
              code: found.code,
              path: found.path.join('.'),
              params: found.params,
              ...(hint ? { hint } : {}),
            };
          }),
          hints: {
            recommendedChart:
              CHART_TYPES.find(type => fits[type].recommended === true) ?? null,
            compatibleCharts: CHART_TYPES.filter(type => fits[type].available),
          },
        },
      );
    }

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
      await waitForRuntimeQuery(runtime, () => runtime.apply(), { signal });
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
  });
}
