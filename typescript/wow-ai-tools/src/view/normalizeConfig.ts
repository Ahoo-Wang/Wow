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

import { CHART_FAMILY, CHART_TYPES } from '@ahoo-wang/wow-view-engine/spi';
import { FilterOperators } from './wire.js';
import type {
  AnalysisGroup,
  AnalysisMetric,
  AnalysisViewConfig,
  ChartSpec,
  ChartType,
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FilterGroupOperator,
  FilterLeaf,
  FilterNode,
  FilterTree,
  RecordColumn,
  RecordSummary,
  RecordViewConfig,
  RuntimeLimits,
  SummaryFunction,
} from '@ahoo-wang/wow-view-engine';
import {
  isFilterGroup,
  isFilterLeaf,
  isSimpleTree,
} from '@ahoo-wang/wow-view-engine/spi';
import type { FieldKindRegistry } from '@ahoo-wang/wow-view-engine';
import {
  analysisScope,
  fitChartSlots,
  momentMetrics,
} from '@ahoo-wang/wow-view-engine/spi';
import { defaultAnalysisConfig } from '@ahoo-wang/wow-view-engine';
import { defaultRecordConfig } from '@ahoo-wang/wow-view-engine';
import { normalizeFilterInput } from './normalizeFilter.js';
import {
  blankConditionRefusal,
  groupOperatorOf,
  readFilterNodes,
  unknownGroupOp,
} from './filterShape.js';
import { filterShapeRefusal, lowerGroupOps } from './filterInputShape.js';
import { isRecordObject, normalizeSortDirection } from './text.js';

const LOWER_BOUNDS: ReadonlySet<string> = new Set([
  FilterOperators.GT,
  FilterOperators.GTE,
]);
const UPPER_BOUNDS: ReadonlySet<string> = new Set([
  FilterOperators.LT,
  FilterOperators.LTE,
]);

function isBoundPair(a: FilterLeaf, b: FilterLeaf): boolean {
  return (
    (LOWER_BOUNDS.has(a.operator) && UPPER_BOUNDS.has(b.operator)) ||
    (UPPER_BOUNDS.has(a.operator) && LOWER_BOUNDS.has(b.operator))
  );
}

interface MergeEntry {
  node: FilterNode;
  fromBase: boolean;
}

function mergeGroupChildren(
  op: FilterGroupOperator,
  existing: readonly FilterNode[],
  incoming: readonly FilterNode[],
): {
  readonly children: FilterNode[];
  readonly replacedFields: readonly string[];
} {
  const entries: MergeEntry[] = existing.map(node => ({
    node,
    fromBase: true,
  }));
  const replacedFields = new Set<string>();

  for (const inc of incoming) {
    if (!isFilterLeaf(inc) || inc.operator === FilterOperators.EXPRESSION) {
      entries.push({ node: inc, fromBase: false });
      continue;
    }
    let replacedAt = -1;
    for (let i = 0; i < entries.length; i++) {
      const entry = entries[i];
      if (
        !entry.fromBase ||
        !isFilterLeaf(entry.node) ||
        entry.node.field !== inc.field ||
        entry.node.operator === FilterOperators.EXPRESSION
      ) {
        continue;
      }
      if (op === FilterOperators.AND && isBoundPair(entry.node, inc)) {
        continue;
      }
      if (replacedAt === -1) {
        entries[i] = { node: inc, fromBase: false };
        replacedAt = i;
      } else {
        entries.splice(i, 1);
        i--;
      }
    }
    if (replacedAt !== -1) {
      replacedFields.add(inc.field);
    } else {
      entries.push({ node: inc, fromBase: false });
    }
  }

  return {
    children: entries.map(entry => entry.node),
    replacedFields: [...replacedFields],
  };
}

function formatReplacedFieldsWarning(
  replacedFields: readonly string[],
): string | null {
  if (replacedFields.length === 0) return null;
  if (replacedFields.length === 1) {
    return `Replaced existing filter condition on field "${replacedFields[0]}" in the current filter group with the new condition.`;
  }
  const listed = replacedFields.map(field => `"${field}"`).join(', ');
  return `Replaced existing filter conditions on fields ${listed} in the current filter group with the new conditions.`;
}

export interface NextFilterResult {
  readonly filter: FilterTree;
  readonly warnings: readonly string[];
  readonly refused?: string; // a group operator not and, or, nor
}

/**
 * Builds an updated filter tree (merge or replace) without modifying host
 * `scopeFilter`. In `"merge"` mode, incoming direct leaves targeting a field
 * already present in the same group replace conflicting existing leaves in
 * place and emit a non-fatal warning instead of causing
 * `filter.field.duplicate-in-group`.
 */
export function buildNextFilterWithWarnings(
  current: FilterTree,
  clearFilter: boolean,
  filterArg: Record<string, unknown> | null,
  fields: readonly FieldDefinition[] = [],
  kinds?: FieldKindRegistry,
): NextFilterResult {
  const base: FilterTree = clearFilter
    ? { op: FilterOperators.AND, children: [] }
    : current;
  if (!filterArg) return { filter: base, warnings: [] };
  // A group keeps its operator, at any depth and in any case, and a part
  // that cannot be read refuses the filter (#9912).
  const shape = filterShapeRefusal(filterArg);
  if (shape) return { filter: base, warnings: [], refused: shape };
  const input = lowerGroupOps(filterArg) as Record<string, unknown>;
  const op = groupOperatorOf(input);
  if (!op)
    return { filter: base, warnings: [], refused: unknownGroupOp(input) };
  const read = readFilterNodes(input, fields);
  if (typeof read === 'string')
    return { filter: base, warnings: [], refused: read };
  const nodes: FilterNode[] = read;
  const blank =
    kinds &&
    blankConditionRefusal(
      { op: FilterOperators.AND, children: nodes },
      fields,
      kinds,
    );
  if (blank) return { filter: base, warnings: [], refused: blank };

  if (filterArg.mode === 'merge') {
    if (base.children.length === 0) {
      return { filter: { op, children: nodes }, warnings: [] };
    }
    if (base.op === op) {
      const merged = mergeGroupChildren(op, base.children, nodes);
      const warning = formatReplacedFieldsWarning(merged.replacedFields);
      return {
        filter: { op, children: merged.children },
        warnings: warning ? [warning] : [],
      };
    }
    return {
      filter: {
        op: FilterOperators.AND,
        children: [base, { op, children: nodes }],
      },
      warnings: [],
    };
  }
  return { filter: { op, children: nodes }, warnings: [] };
}

/** Builds an updated filter tree (merge or replace) without modifying host `scopeFilter`. */
export function buildNextFilter(
  current: FilterTree,
  clearFilter: boolean,
  filterArg: Record<string, unknown> | null,
  fields: readonly FieldDefinition[] = [],
): FilterTree {
  return buildNextFilterWithWarnings(current, clearFilter, filterArg, fields)
    .filter;
}

function normalizeSortEntries(raw: unknown): unknown {
  if (!Array.isArray(raw)) return raw;
  return raw.map((entry: unknown) => {
    if (!isRecordObject(entry)) return entry;
    const dir = normalizeSortDirection(entry.direction);
    return dir !== null ? { ...entry, direction: dir } : entry;
  });
}

/** Applies a `view_query` `record.columns` patch onto current table columns. */
export function patchRecordColumns(
  current: readonly RecordColumn[],
  patch: Record<string, unknown>,
  validFields: ReadonlySet<string>,
): RecordColumn[] {
  const map = new Map<string, RecordColumn>(
    current.map(col => [col.field, { ...col }]),
  );
  const ensure = (field: string): RecordColumn | null => {
    if (!validFields.has(field)) return null;
    let col = map.get(field);
    if (!col) {
      col = { field };
      map.set(field, col);
    }
    return col;
  };
  if (Array.isArray(patch.show)) {
    for (const field of patch.show) {
      if (typeof field !== 'string') continue;
      const col = ensure(field);
      if (col) delete col.hidden;
    }
  }
  if (Array.isArray(patch.hide)) {
    for (const field of patch.hide) {
      if (typeof field !== 'string') continue;
      const col = ensure(field);
      if (col) col.hidden = true;
    }
  }
  if (Array.isArray(patch.pin)) {
    for (const field of patch.pin) {
      if (typeof field !== 'string') continue;
      const col = ensure(field);
      if (col) col.pinned = true;
    }
  }
  if (Array.isArray(patch.unpin)) {
    for (const field of patch.unpin) {
      if (typeof field !== 'string') continue;
      const col = map.get(field);
      if (col) delete col.pinned;
    }
  }
  let list = [...map.values()];
  if (Array.isArray(patch.order)) {
    const ordered: RecordColumn[] = [];
    const seen = new Set<string>();
    for (const field of patch.order) {
      if (typeof field !== 'string' || seen.has(field)) continue;
      const col = ensure(field);
      if (col) {
        ordered.push(col);
        seen.add(field);
      }
    }
    for (const col of list) {
      if (!seen.has(col.field)) ordered.push(col);
    }
    list = ordered;
  }
  return list;
}

/** Applies a `view_query` `record.summaries` patch onto current record summaries. */
export function patchRecordSummaries(
  current: readonly RecordSummary[] | undefined,
  raw: readonly unknown[],
): RecordSummary[] {
  const map = new Map<string, SummaryFunction>(
    (current ?? []).map(entry => [entry.field, entry.function]),
  );
  for (const item of raw) {
    if (!isRecordObject(item) || typeof item.field !== 'string') continue;
    const fn = item.function;
    if (fn === null) map.delete(item.field);
    else if (typeof fn === 'string') map.set(item.field, fn as SummaryFunction);
  }
  return [...map.entries()].map(([field, fn]) => ({ field, function: fn }));
}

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
      ? normalizeSortEntries(rawConfig.sort)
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

  const sort =
    rawConfig.sort !== undefined
      ? normalizeSortEntries(rawConfig.sort)
      : base.sort;

  return {
    ...base,
    ...rawConfig,
    kind: 'record',
    filter,
    filterMode,
    refresh,
    sort,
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
