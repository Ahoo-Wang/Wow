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
  FilterOperators,
  type FieldDefinition,
  type FilterNode,
  type FilterTree,
  type RecordColumn,
  type RecordKey,
  type RecordLayout,
  type RecordPageTarget,
  type RecordSort,
  type RecordSummary,
  type RecordViewConfig,
  type SummaryFunction,
} from '../model/index.js';
import {
  countLeaves,
  isFilterGroup,
  operatorsOf,
  searchFieldOf,
  withRootSearch,
} from '../filter/index.js';
import { validateDataConfig } from '../runtime/execute.js';
import type { RecordSurfaceBinding } from './types.js';
import { validationIssueHint } from './normalizeDateValue.js';
import {
  normalizeFilterInput,
  normalizeQueryCondition,
} from './normalizeFilter.js';
import {
  isRecordObject,
  normalizeSortDirection,
  toolError,
  toToolJsonObject,
} from './text.js';
import { waitForRuntimeQuery } from './wait.js';

/** Builds an updated filter tree (merge or replace) without modifying host `scopeFilter`. */
export function buildNextFilter(
  current: FilterTree,
  clearFilter: boolean,
  filterArg: Record<string, unknown> | null,
  fields: readonly FieldDefinition[] = [],
): FilterTree {
  const base: FilterTree = clearFilter
    ? { op: FilterOperators.AND, children: [] }
    : current;
  if (!filterArg) return base;
  const op =
    filterArg.op === FilterOperators.OR
      ? FilterOperators.OR
      : FilterOperators.AND;

  let nodes: FilterNode[];
  if (Array.isArray(filterArg.conditions)) {
    nodes = filterArg.conditions
      .filter(isRecordObject)
      .flatMap(item => normalizeQueryCondition(item, fields));
  } else if (
    filterArg.conditions === undefined &&
    (Array.isArray(filterArg.children) ||
      Array.isArray(filterArg.operands) ||
      typeof filterArg.field === 'string')
  ) {
    const normalized = normalizeFilterInput(filterArg, fields);
    nodes = isFilterGroup(normalized) ? normalized.children : [];
  } else {
    nodes = [];
  }

  if (filterArg.mode === 'merge') {
    if (base.children.length === 0) return { op, children: nodes };
    if (base.op === op) return { op, children: [...base.children, ...nodes] };
    return {
      op: FilterOperators.AND,
      children: [base, { op, children: nodes }],
    };
  }
  return { op, children: nodes };
}

function patchColumns(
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

function patchSummaries(
  current: readonly RecordSummary[] | undefined,
  raw: readonly unknown[],
): RecordSummary[] {
  const map = new Map<string, SummaryFunction>(
    (current ?? []).map(entry => [entry.field, entry.function]),
  );
  for (const item of raw) {
    if (!isRecordObject(item) || typeof item.field !== 'string') continue;
    const fn = item.function;
    if (fn === null) {
      map.delete(item.field);
    } else if (typeof fn === 'string') {
      map.set(item.field, fn as SummaryFunction);
    }
  }
  return [...map.entries()].map(([field, fn]) => ({ field, function: fn }));
}

function applySelectionPatch(
  binding: RecordSurfaceBinding,
  sel: Record<string, unknown>,
): void {
  const keys = Array.isArray(sel.keys)
    ? sel.keys.filter(
        (item): item is RecordKey =>
          typeof item === 'string' || typeof item === 'number',
      )
    : [];
  const currentSel = binding.runtime.getSnapshot().selection;
  if (sel.mode === 'clear') {
    binding.runtime.select([]);
  } else if (sel.mode === 'replace') {
    binding.runtime.select([...keys]);
  } else if (sel.mode === 'add') {
    binding.runtime.select([...new Set([...currentSel, ...keys])]);
  } else if (sel.mode === 'remove') {
    const drop = new Set(keys);
    binding.runtime.select(currentSel.filter(key => !drop.has(key)));
  }
}

function applyRecordArgPatch(
  current: RecordViewConfig,
  recordArg: Record<string, unknown>,
  validFields: ReadonlySet<string>,
): {
  readonly config: RecordViewConfig;
  readonly configChanged: boolean;
  readonly needsApply: boolean;
  readonly pageTarget: RecordPageTarget | null;
  readonly loadMoreLaneId: string | null;
} {
  let nextConfig = current;
  let configChanged = false;
  let needsApply = false;
  let pageTarget: RecordPageTarget | null = null;
  let loadMoreLaneId: string | null = null;

  if (isRecordObject(recordArg.page)) {
    const pageArg = recordArg.page;
    if (typeof pageArg.size === 'number') {
      nextConfig = { ...nextConfig, pageSize: Math.floor(pageArg.size) };
      configChanged = true;
      needsApply = true;
    }
    if (typeof pageArg.index === 'number') {
      pageTarget = { index: Math.floor(pageArg.index) };
    } else if (pageArg.cursor !== undefined) {
      pageTarget = {
        cursor: typeof pageArg.cursor === 'string' ? pageArg.cursor : null,
      };
    }
  }

  if (typeof recordArg.layout === 'string') {
    const prevLayout = nextConfig.layout;
    const nextLayout = recordArg.layout as RecordLayout;
    nextConfig = { ...nextConfig, layout: nextLayout };
    configChanged = true;
    if (nextLayout === 'kanban' || prevLayout === 'kanban') needsApply = true;
  }

  if (isRecordObject(recordArg.columns)) {
    nextConfig = {
      ...nextConfig,
      table: {
        ...nextConfig.table,
        columns: patchColumns(
          nextConfig.table.columns,
          recordArg.columns,
          validFields,
        ),
      },
    };
    configChanged = true;
    needsApply = true;
  }

  if (Array.isArray(recordArg.summaries)) {
    const summaries = patchSummaries(nextConfig.summaries, recordArg.summaries);
    if (summaries.length > 0) {
      nextConfig = { ...nextConfig, summaries };
    } else {
      const copy = { ...nextConfig };
      delete copy.summaries;
      nextConfig = copy;
    }
    configChanged = true;
    needsApply = true;
  }

  if (isRecordObject(recordArg.kanban)) {
    if (typeof recordArg.kanban.laneField === 'string') {
      nextConfig = {
        ...nextConfig,
        kanban: {
          ...(nextConfig.kanban ?? { lane: recordArg.kanban.laneField }),
          lane: recordArg.kanban.laneField,
        },
      };
      configChanged = true;
      needsApply = true;
    }
    if (typeof recordArg.kanban.loadMoreLaneId === 'string') {
      loadMoreLaneId = recordArg.kanban.loadMoreLaneId;
    }
  }

  return {
    config: nextConfig,
    configChanged,
    needsApply,
    pageTarget,
    loadMoreLaneId,
  };
}

/** Handles `view_query` operations targeting a `RecordSurfaceBinding`. */
export async function handleRecordQuery(
  binding: RecordSurfaceBinding,
  args: ToolJsonObject,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  const runtime = binding.runtime;
  const snap = runtime.getSnapshot();
  const def = runtime.definition;
  const validFields = new Set(def.fields.map(field => field.name));
  const recordArg = isRecordObject(args.record) ? args.record : null;

  let nextConfig: RecordViewConfig = { ...snap.draft };
  let configChanged = false;
  let needsApply = false;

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
    needsApply = true;
  }

  if (args.search !== undefined) {
    const searchField = searchFieldOf(def.fields);
    if (!searchField) {
      return toolError(
        'unsupported',
        `Definition "${def.id}" does not declare a search field.`,
      );
    }
    const text = typeof args.search === 'string' ? args.search : '';
    nextConfig = {
      ...nextConfig,
      filter: withRootSearch(nextConfig.filter, searchField.name, text),
    };
    configChanged = true;
    needsApply = true;
  }

  if (Array.isArray(args.sort)) {
    const nextSort: RecordSort[] = [];
    for (const item of args.sort) {
      if (!isRecordObject(item) || typeof item.field !== 'string') continue;
      const dir = normalizeSortDirection(item.direction);
      if (!dir) {
        return toolError(
          'invalid_arguments',
          'Invalid sort direction; expected "asc" or "desc".',
        );
      }
      nextSort.push({ field: item.field, direction: dir });
    }
    nextConfig = { ...nextConfig, sort: nextSort };
    configChanged = true;
    needsApply = true;
  }

  let pageTarget: RecordPageTarget | null = null;
  let loadMoreLaneId: string | null = null;

  if (recordArg) {
    const patched = applyRecordArgPatch(nextConfig, recordArg, validFields);
    nextConfig = patched.config;
    configChanged = configChanged || patched.configChanged;
    needsApply = needsApply || patched.needsApply;
    pageTarget = patched.pageTarget;
    loadMoreLaneId = patched.loadMoreLaneId;
  }

  if (configChanged) {
    const issues = validateDataConfig(
      { definition: def, kinds: runtime.kinds, limits: runtime.limits },
      nextConfig,
    );
    const errors = issues.filter(found => found.severity === 'error');
    if (errors.length > 0) {
      return toolError(
        'validation_failed',
        'Record query configuration failed validation; current applied query was left unchanged.',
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
            validFields: def.fields.map(field => field.name),
            filterableFields: def.fields
              .filter(field => {
                const kind = runtime.kinds.get(field.kind);
                return (
                  kind !== undefined && operatorsOf(field, kind).length > 0
                );
              })
              .map(field => field.name),
            layouts: def.record?.layouts ?? ['table'],
            maxPageSize: runtime.limits.maxPageSize,
          },
        },
      );
    }
    runtime.edit(nextConfig);
    if (needsApply) {
      await waitForRuntimeQuery(runtime, () => runtime.apply(), { signal });
    }
  }

  if (pageTarget) {
    const target = pageTarget;
    await waitForRuntimeQuery(runtime, () => runtime.page(target), { signal });
  }

  if (loadMoreLaneId !== null) {
    const laneId = loadMoreLaneId;
    await waitForRuntimeQuery(runtime, () => runtime.loadLane(laneId), {
      signal,
      quiet: true,
    });
  }

  if (recordArg && isRecordObject(recordArg.selection)) {
    applySelectionPatch(binding, recordArg.selection);
  }

  let detailResult: ToolJsonObject | undefined;
  if (recordArg && isRecordObject(recordArg.detail)) {
    const detailArg = recordArg.detail;
    if (!binding.detail) {
      return toolError(
        'unsupported',
        'This record surface does not expose a record detail drawer.',
      );
    }
    if (detailArg.action === 'close') {
      binding.detail.close();
      detailResult = toToolJsonObject({ open: false, key: null });
    } else if (detailArg.action === 'open') {
      if (
        typeof detailArg.rowKey !== 'string' &&
        typeof detailArg.rowKey !== 'number'
      ) {
        return toolError(
          'invalid_arguments',
          'record.detail.action="open" requires rowKey.',
        );
      }
      const opened = await binding.detail.open(detailArg.rowKey);
      if (opened && !opened.ok) {
        return toolError(
          'failed',
          opened.message ?? 'Failed to open record detail.',
        );
      }
      detailResult = toToolJsonObject({ open: true, key: detailArg.rowKey });
    }
  }

  const finalState = runtime.getSnapshot();
  const rowCount =
    finalState.result?.data.kind === 'record'
      ? finalState.result.data.view.rows.length
      : 0;
  return toToolJsonObject({
    ok: true,
    targetId: binding.targetId,
    kind: 'record',
    appliedToWorkbench: true,
    filterConditionCount: countLeaves(finalState.draft.filter),
    layout: finalState.draft.layout,
    queryStatus: finalState.query.status,
    ...(finalState.query.error
      ? { queryError: finalState.query.error.code }
      : {}),
    rowCount,
    selectionCount: finalState.selection.length,
    ...(detailResult ? { detail: detailResult } : {}),
  });
}
