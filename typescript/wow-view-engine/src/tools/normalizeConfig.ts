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

import {
  CHART_FAMILY,
  CHART_TYPES,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type ChartSpec,
  type ChartType,
  type DataViewConfig,
  type DataViewDefinition,
  type RecordViewConfig,
  type RuntimeLimits,
} from '../model/index.js';
import { isFilterGroup, isSimpleTree } from '../filter/index.js';
import {
  analysisScope,
  defaultAnalysisConfig,
  fitChartSlots,
  momentMetrics,
} from '../analysis/index.js';
import { defaultRecordConfig } from '../record/index.js';
import { normalizeFilterInput } from './normalizeFilter.js';
import { isRecordObject } from './text.js';

function inferFilterMode(filter: unknown): 'simple' | 'advanced' {
  return isFilterGroup(filter) && !isSimpleTree(filter) ? 'advanced' : 'simple';
}

function normalizeAnalysisAdHoc(
  def: DataViewDefinition,
  limits: RuntimeLimits,
  rawConfig: Record<string, unknown>,
): AnalysisViewConfig {
  const base = defaultAnalysisConfig(def, limits);
  const filter =
    rawConfig.filter === undefined
      ? base.filter
      : normalizeFilterInput(rawConfig.filter, def.fields);
  const filterMode =
    rawConfig.filterMode === undefined
      ? inferFilterMode(filter)
      : rawConfig.filterMode;
  const refresh =
    rawConfig.refresh === undefined ? base.refresh : rawConfig.refresh;

  const rawElements: unknown = rawConfig.elements;
  const preliminaryScope = def.analysis
    ? analysisScope(def, def.analysis, {
        ...(Array.isArray(rawElements)
          ? {
              elements: rawElements.filter(
                (e: unknown): e is { path: string } =>
                  isRecordObject(e) && typeof e.path === 'string',
              ),
            }
          : {}),
      })
    : null;

  const elements: unknown = Array.isArray(rawElements)
    ? rawElements.map((entry: unknown, idx): unknown => {
        if (isRecordObject(entry) && typeof entry.path === 'string') {
          if (entry.filter !== undefined) {
            const elemFields = preliminaryScope?.elements[idx]
              ? [...preliminaryScope.elements[idx].fields.values()]
              : [];
            return {
              path: entry.path,
              filter: normalizeFilterInput(entry.filter, elemFields),
            };
          }
          return { path: entry.path };
        }
        return entry;
      })
    : rawElements;

  const groups: unknown =
    rawConfig.groups !== undefined
      ? rawConfig.groups
      : Array.isArray(rawConfig.groupBy)
        ? rawConfig.groupBy
        : base.groups;

  const metricFilterFields = preliminaryScope
    ? [...preliminaryScope.fields.values()]
    : def.fields;

  const rawMetrics: unknown =
    rawConfig.metrics !== undefined ? rawConfig.metrics : base.metrics;
  const metrics: unknown = Array.isArray(rawMetrics)
    ? rawMetrics.map((entry: unknown): unknown => {
        if (isRecordObject(entry) && entry.filter !== undefined) {
          return {
            ...entry,
            filter: normalizeFilterInput(entry.filter, metricFilterFields),
          };
        }
        return entry;
      })
    : rawMetrics;

  const sort =
    rawConfig.sort !== undefined
      ? rawConfig.sort
      : rawConfig.groups === undefined &&
          rawConfig.groupBy === undefined &&
          rawConfig.metrics === undefined
        ? base.sort
        : [];
  const limit = rawConfig.limit !== undefined ? rawConfig.limit : base.limit;
  const layout =
    rawConfig.layout !== undefined ? rawConfig.layout : base.layout;
  const rawTable = rawConfig.table;
  const table =
    rawTable === undefined || rawTable === null
      ? base.table
      : isRecordObject(rawTable)
        ? {
            ...rawTable,
            columns:
              rawTable.columns === undefined || rawTable.columns === null
                ? []
                : Array.isArray(rawTable.columns)
                  ? rawTable.columns.map((col: unknown) =>
                      typeof col === 'string' ? { alias: col } : col,
                    )
                  : rawTable.columns,
          }
        : rawTable;

  const merged: Record<string, unknown> = {
    ...rawConfig,
    kind: 'analysis',
    filter,
    filterMode,
    refresh,
    groups,
    metrics,
    sort,
    limit,
    layout,
    table,
  };
  delete merged.groupBy;
  if (rawConfig.top === null) {
    delete merged.top;
  }
  if (elements !== undefined) {
    merged.elements = elements;
  }

  const groupsAliased =
    Array.isArray(groups) &&
    groups.every(
      (g: unknown) => isRecordObject(g) && typeof g.alias === 'string',
    );
  const metricsAliased =
    Array.isArray(metrics) &&
    metrics.every(
      (m: unknown) => isRecordObject(m) && typeof m.alias === 'string',
    );

  const rawChart = rawConfig.chart;
  if (rawChart === undefined || rawChart === null) {
    if (groupsAliased && metricsAliased && preliminaryScope) {
      const moments = momentMetrics(
        metrics as readonly AnalysisMetric[],
        preliminaryScope.fields,
      );
      merged.chart = fitChartSlots(
        base.chart,
        groups as readonly AnalysisGroup[],
        metrics as readonly AnalysisMetric[],
        moments,
      );
    } else {
      merged.chart = base.chart;
    }
  } else if (
    isRecordObject(rawChart) &&
    typeof rawChart.type === 'string' &&
    CHART_TYPES.includes(rawChart.type as ChartType) &&
    (rawChart[CHART_FAMILY[rawChart.type as ChartType]] === undefined ||
      rawChart[CHART_FAMILY[rawChart.type as ChartType]] === null) &&
    groupsAliased &&
    metricsAliased &&
    preliminaryScope
  ) {
    const familyKey = CHART_FAMILY[rawChart.type as ChartType];
    const cleanedChart = { ...rawChart };
    delete cleanedChart[familyKey];
    const moments = momentMetrics(
      metrics as readonly AnalysisMetric[],
      preliminaryScope.fields,
    );
    merged.chart = fitChartSlots(
      cleanedChart as unknown as ChartSpec,
      groups as readonly AnalysisGroup[],
      metrics as readonly AnalysisMetric[],
      moments,
    );
  }

  return merged as unknown as AnalysisViewConfig;
}

function normalizeRecordAdHoc(
  def: DataViewDefinition,
  limits: RuntimeLimits,
  rawConfig: Record<string, unknown>,
): RecordViewConfig {
  const base = defaultRecordConfig(def, limits);
  const filter =
    rawConfig.filter === undefined
      ? base.filter
      : normalizeFilterInput(rawConfig.filter, def.fields);
  const filterMode =
    rawConfig.filterMode === undefined
      ? inferFilterMode(filter)
      : rawConfig.filterMode;
  const refresh =
    rawConfig.refresh === undefined ? base.refresh : rawConfig.refresh;

  return {
    ...base,
    ...rawConfig,
    kind: 'record',
    filter,
    filterMode,
    refresh,
  } as unknown as RecordViewConfig;
}

/**
 * Merges a partial or complete ad-hoc `RecordViewConfig` / `AnalysisViewConfig`
 * onto definition defaults and normalizes `FilterExpression` and date filter
 * values before `validateDataConfig`.
 */
export function normalizeAdHocConfig(
  def: DataViewDefinition,
  limits: RuntimeLimits,
  adHocKind: unknown,
  rawConfig: Record<string, unknown>,
): DataViewConfig {
  const kind =
    adHocKind === 'record' || adHocKind === 'analysis'
      ? adHocKind
      : rawConfig.kind === 'record' || rawConfig.kind === 'analysis'
        ? rawConfig.kind
        : undefined;

  if (kind === 'analysis' && def.analysis) {
    return normalizeAnalysisAdHoc(def, limits, rawConfig);
  }
  if (kind === 'record' && def.record) {
    return normalizeRecordAdHoc(def, limits, rawConfig);
  }
  return {
    ...(kind ? { kind } : {}),
    ...rawConfig,
  } as unknown as DataViewConfig;
}
