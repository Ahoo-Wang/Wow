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
import { lowerGroupOps } from './filterInputShape.js';
import { filterInputRefusal } from './filterMembers.js';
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

export type ReadFilterArgResult =
  | {
      readonly ok: true;
      readonly op: FilterGroupOperator;
      readonly nodes: FilterNode[];
    }
  | { readonly ok: false; readonly refused: string };

/**
 * Reads and validates a filter argument against the definition alone
 * (members, group operator, shape, and blank conditions) without inspecting
 * the current draft, so callers can refuse an unheld filter before running
 * reset, cleanup, or refresh (#10527).
 */
export function readFilterArg(
  filterArg: Record<string, unknown>,
  fields: readonly FieldDefinition[] = [],
  kinds?: FieldKindRegistry,
): ReadFilterArgResult {
  // A group keeps its operator, at any depth and in any case, and a part
  // that cannot be read (#9912) or held (#10407) refuses the filter.
  const unheld = filterInputRefusal(filterArg, fields);
  if (unheld) return { ok: false, refused: unheld };
  const input = lowerGroupOps(filterArg) as Record<string, unknown>;
  const op = groupOperatorOf(input);
  if (!op) return { ok: false, refused: unknownGroupOp(input) };
  const read = readFilterNodes(input, fields);
  if (typeof read === 'string') return { ok: false, refused: read };
  const nodes: FilterNode[] = read;
  const blank =
    kinds &&
    blankConditionRefusal(
      { op: FilterOperators.AND, children: nodes },
      fields,
      kinds,
    );
  if (blank) return { ok: false, refused: blank };
  return { ok: true, op, nodes };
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
  const parsed = readFilterArg(filterArg, fields, kinds);
  if (!parsed.ok)
    return { filter: base, warnings: [], refused: parsed.refused };
  const { op, nodes } = parsed;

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

const COLUMN_PATCH_OPS: readonly (readonly [
  string,
  boolean,
  (col: RecordColumn) => void,
])[] = [
  ['show', true, col => delete col.hidden],
  ['hide', true, col => void (col.hidden = true)],
  ['pin', true, col => void (col.pinned = true)],
  ['unpin', false, col => delete col.pinned],
];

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
  for (const [key, create, apply] of COLUMN_PATCH_OPS) {
    const items = patch[key];
    if (!Array.isArray(items)) continue;
    for (const field of items) {
      if (typeof field !== 'string') continue;
      const col = create ? ensure(field) : map.get(field);
      if (col) apply(col);
    }
  }
  const list = [...map.values()];
  if (!Array.isArray(patch.order)) return list;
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
  return ordered;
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

function normalizeCommonFields(
  rawConfig: Record<string, unknown>,
  base: Pick<RecordViewConfig | AnalysisViewConfig, 'filter' | 'refresh'>,
  fields: DataViewDefinition['fields'],
) {
  const filter =
    rawConfig.filter === undefined
      ? base.filter
      : normalizeFilterInput(rawConfig.filter, fields);
  const filterMode =
    rawConfig.filterMode === undefined
      ? inferFilterMode(filter)
      : rawConfig.filterMode;
  const refresh =
    rawConfig.refresh === undefined ? base.refresh : rawConfig.refresh;
  return { filter, filterMode, refresh };
}

function normalizeAnalysisTable(
  rawTable: unknown,
  baseTable: AnalysisViewConfig['table'],
): unknown {
  if (rawTable === undefined || rawTable === null) return baseTable;
  if (!isRecordObject(rawTable)) return rawTable;
  const rawCols = rawTable.columns;
  return {
    ...rawTable,
    columns:
      rawCols === undefined || rawCols === null
        ? []
        : Array.isArray(rawCols)
          ? rawCols.map((col: unknown) =>
              typeof col === 'string' ? { alias: col } : col,
            )
          : rawCols,
  };
}

function normalizeAnalysisChart(
  rawChart: unknown,
  baseChart: AnalysisViewConfig['chart'],
  groups: unknown,
  metrics: unknown,
  preliminaryScope: ReturnType<typeof analysisScope> | null,
): unknown {
  const aliased =
    Array.isArray(groups) &&
    groups.every(
      (g: unknown) => isRecordObject(g) && typeof g.alias === 'string',
    ) &&
    Array.isArray(metrics) &&
    metrics.every(
      (m: unknown) => isRecordObject(m) && typeof m.alias === 'string',
    );
  const fit = (spec: ChartSpec) =>
    fitChartSlots(
      spec,
      groups as readonly AnalysisGroup[],
      metrics as readonly AnalysisMetric[],
      momentMetrics(
        metrics as readonly AnalysisMetric[],
        preliminaryScope!.fields,
      ),
    );

  if (rawChart === undefined || rawChart === null) {
    return aliased && preliminaryScope ? fit(baseChart) : baseChart;
  }
  if (
    aliased &&
    preliminaryScope &&
    isRecordObject(rawChart) &&
    typeof rawChart.type === 'string' &&
    CHART_TYPES.includes(rawChart.type as ChartType)
  ) {
    const familyKey = Object.prototype.hasOwnProperty.call(
      CHART_FAMILY,
      rawChart.type,
    )
      ? CHART_FAMILY[rawChart.type as ChartType]
      : undefined;
    if (
      familyKey !== undefined &&
      (rawChart[familyKey] === undefined || rawChart[familyKey] === null)
    ) {
      const cleanedChart = { ...rawChart };
      delete cleanedChart[familyKey];
      return fit(cleanedChart as unknown as ChartSpec);
    }
  }
  return rawChart;
}

function normalizeAnalysisAdHoc(
  def: DataViewDefinition,
  limits: RuntimeLimits,
  rawConfig: Record<string, unknown>,
): AnalysisViewConfig {
  const base = defaultAnalysisConfig(def, limits);
  const { filter, filterMode, refresh } = normalizeCommonFields(
    rawConfig,
    base,
    def.fields,
  );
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
        if (!isRecordObject(entry) || typeof entry.path !== 'string') {
          return entry;
        }
        if (entry.filter === undefined) return { path: entry.path };
        const elemFields = preliminaryScope?.elements[idx]
          ? [...preliminaryScope.elements[idx].fields.values()]
          : [];
        return {
          path: entry.path,
          filter: normalizeFilterInput(entry.filter, elemFields),
        };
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
    ? rawMetrics.map((entry: unknown): unknown =>
        isRecordObject(entry) && entry.filter !== undefined
          ? {
              ...entry,
              filter: normalizeFilterInput(entry.filter, metricFilterFields),
            }
          : entry,
      )
    : rawMetrics;

  const sort =
    rawConfig.sort !== undefined
      ? normalizeSortEntries(rawConfig.sort)
      : rawConfig.groups === undefined &&
          rawConfig.groupBy === undefined &&
          rawConfig.metrics === undefined
        ? base.sort
        : [];
  const merged: Record<string, unknown> = {
    ...rawConfig,
    kind: 'analysis',
    filter,
    filterMode,
    refresh,
    groups,
    metrics,
    sort,
    limit: rawConfig.limit !== undefined ? rawConfig.limit : base.limit,
    layout: rawConfig.layout !== undefined ? rawConfig.layout : base.layout,
    table: normalizeAnalysisTable(rawConfig.table, base.table),
    chart: normalizeAnalysisChart(
      rawConfig.chart,
      base.chart,
      groups,
      metrics,
      preliminaryScope,
    ),
  };
  delete merged.groupBy;
  if (rawConfig.top === null) delete merged.top;
  if (elements !== undefined) merged.elements = elements;
  return merged as unknown as AnalysisViewConfig;
}

function normalizeRecordAdHoc(
  def: DataViewDefinition,
  limits: RuntimeLimits,
  rawConfig: Record<string, unknown>,
): RecordViewConfig {
  const base = defaultRecordConfig(def, limits);
  const { filter, filterMode, refresh } = normalizeCommonFields(
    rawConfig,
    base,
    def.fields,
  );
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
