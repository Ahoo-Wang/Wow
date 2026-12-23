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
import type {
  FieldDefinition,
  RecordKey,
  RecordLayout,
  RecordPageTarget,
  RecordSort,
  RecordViewConfig,
} from '@ahoo-wang/wow-view-engine';
import {
  countLeaves,
  isSimpleTree,
  operatorsOf,
  searchFieldOf,
  withRootSearch,
} from '@ahoo-wang/wow-view-engine/spi';
import { validateDataConfig } from '@ahoo-wang/wow-view-engine/spi';
import { isSensitiveKanban } from './inspectRecord.js';
import type { RecordSurfaceBinding } from './types.js';
import {
  buildNextFilterWithWarnings,
  patchRecordColumns,
  patchRecordSummaries,
} from './normalizeConfig.js';
import { topValidationHint } from './normalizeDateValue.js';
import { filterRefusal } from './filterShape.js';
import { withheldPaths, type WithholdsPath } from './withheldConditions.js';
import {
  holdsShownMask,
  issuesShown,
  MASKED_SEARCH,
  shownMaskRefusal,
  withheldChanges,
} from './withheldToken.js';
import {
  formatBoundedList,
  formatUnknownArg,
  isRecordObject,
  normalizeSortDirection,
  toolError,
  toToolJsonObject,
} from './text.js';
import { waitFailureError, waitForRuntimeQueryOutcome } from './wait.js';

export { buildNextFilter } from './normalizeConfig.js';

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

/**
 * Refuses a call that would leave the view a kanban over a sensitive lane
 * field (the default lane included), or load more of one, as applied: its
 * lanes, one query each, would tell which lane each record is in.
 */
function sensitiveKanbanRefusal(
  next: RecordViewConfig,
  applied: RecordViewConfig,
  changed: boolean,
  loadsMore: boolean,
  withholds: WithholdsPath,
): ToolJsonObject | undefined {
  // A view that is such a kanban, and stays one, takes no call at all: a
  // selection or a detail would tell which rows its lanes hold.
  const refused =
    (isSensitiveKanban(next, withholds) &&
      (changed || isSensitiveKanban(applied, withholds))) ||
    (loadsMore && isSensitiveKanban(applied, withholds));
  if (!refused) return undefined;
  return toolError(
    'forbidden',
    'This record view is, or would be, a kanban over a sensitive lane field; the tools neither lay one out nor read its lanes.',
    {
      hint: 'Use a table or card layout, or a lane field that is not sensitive; or ask the user to use the kanban in the interface.',
    },
  );
}

/** What of `names` is not among the `known`, each said once. */
function unknownAmong(
  names: unknown,
  isKnown: (name: unknown) => boolean,
): string[] {
  const list: readonly unknown[] = Array.isArray(names) ? names : [];
  return [
    ...new Set(list.filter(name => !isKnown(name)).map(formatUnknownArg)),
  ];
}

/** The columns a call names that the view has no field for, as it says it. */
function unknownColumnsWarning(
  columns: unknown,
  validFields: ReadonlySet<string>,
): readonly string[] {
  if (!isRecordObject(columns)) return [];
  const unknown = unknownAmong(
    ['show', 'hide', 'order', 'pin', 'unpin'].flatMap(op =>
      Array.isArray(columns[op]) ? (columns[op] as readonly unknown[]) : [],
    ),
    name => typeof name === 'string' && validFields.has(name),
  );
  return unknown.length === 0
    ? []
    : [
        `The view has no field for the columns ${formatBoundedList(unknown)}, which were passed over.`,
      ];
}

function applyRecordArgPatch(
  current: RecordViewConfig,
  recordArg: Record<string, unknown>,
  validFields: ReadonlySet<string>,
  savedSummaries: boolean,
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
    const rawSize =
      typeof pageArg.size === 'number'
        ? pageArg.size
        : typeof pageArg.pageSize === 'number'
          ? pageArg.pageSize
          : undefined;
    if (rawSize !== undefined) {
      nextConfig = { ...nextConfig, pageSize: Math.floor(rawSize) };
      configChanged = true;
      needsApply = true;
    }
    const rawIndex =
      typeof pageArg.index === 'number'
        ? pageArg.index
        : typeof pageArg.page === 'number'
          ? pageArg.page
          : undefined;
    if (rawIndex !== undefined) {
      pageTarget = { index: Math.floor(rawIndex) };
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
        columns: patchRecordColumns(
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
    const summaries = patchRecordSummaries(
      nextConfig.summaries,
      recordArg.summaries,
    );
    if (summaries.length > 0) {
      nextConfig = { ...nextConfig, summaries };
    } else {
      // None, spelled as the saved view spells it (`[]` or no member, as
      // the engine's `summariesOf`), so it reads unchanged where it is;
      // `undefined` is what `runtime.edit` takes off (#10163).
      nextConfig = {
        ...nextConfig,
        summaries: savedSummaries ? [] : undefined,
      };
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

function parseRecordSort(
  rawSort: readonly unknown[],
  fields: readonly FieldDefinition[],
):
  | { readonly ok: true; readonly sort: RecordSort[] }
  | { readonly ok: false; readonly error: ToolJsonObject } {
  const sortableFields = fields
    .filter(f => f.sortable === true)
    .map(f => f.name);
  const sortHint =
    sortableFields.length > 0
      ? `Set sort to [{ field: "<sortableField>", direction: "asc" | "desc" }] (sortable fields: ${formatBoundedList(sortableFields)}).`
      : 'Set sort to [{ field: "<fieldName>", direction: "asc" | "desc" }].';
  const extra = {
    ...(sortableFields.length > 0 ? { sortableFields } : {}),
    hint: sortHint,
  };
  const nextSort: RecordSort[] = [];
  for (const item of rawSort) {
    if (!isRecordObject(item) || typeof item.field !== 'string') {
      return {
        ok: false,
        error: toolError(
          'invalid_arguments',
          'Each sort entry must be an object { field, direction }.',
          extra,
        ),
      };
    }
    const dir = normalizeSortDirection(item.direction);
    if (!dir) {
      return {
        ok: false,
        error: toolError(
          'invalid_arguments',
          'Invalid sort direction; expected "asc" or "desc".',
          extra,
        ),
      };
    }
    nextSort.push({ field: item.field, direction: dir });
  }
  return { ok: true, sort: nextSort };
}

async function handleRecordDetailArg(
  binding: RecordSurfaceBinding,
  detailArg: Record<string, unknown>,
): Promise<
  | { readonly ok: true; readonly detail: ToolJsonObject }
  | { readonly ok: false; readonly error: ToolJsonObject }
> {
  if (!binding.detail) {
    return {
      ok: false,
      error: toolError(
        'unsupported',
        'This record surface does not expose a record detail drawer.',
        {
          hint: 'Read row fields from view_inspect(include: ["data"]) instead, or omit record.detail.',
        },
      ),
    };
  }
  if (detailArg.action === 'close') {
    binding.detail.close();
    return { ok: true, detail: toToolJsonObject({ open: false, key: null }) };
  }
  if (detailArg.action === 'open') {
    if (
      typeof detailArg.rowKey !== 'string' &&
      typeof detailArg.rowKey !== 'number'
    ) {
      return {
        ok: false,
        error: toolError(
          'invalid_arguments',
          'record.detail.action="open" requires rowKey.',
          {
            hint: 'Pass rowKey copied from a row in view_inspect(include: ["data"]).',
          },
        ),
      };
    }
    const opened = await binding.detail.open(detailArg.rowKey);
    if (opened && !opened.ok) {
      return {
        ok: false,
        error: toolError(
          'failed',
          opened.message ?? 'Failed to open record detail.',
          {
            hint: 'Verify rowKey exists in view_inspect(include: ["data"]) and retry.',
          },
        ),
      };
    }
    return {
      ok: true,
      detail: toToolJsonObject({ open: true, key: detailArg.rowKey }),
    };
  }
  return {
    ok: false,
    error: toolError(
      'invalid_arguments',
      `Invalid record.detail.action "${formatUnknownArg(detailArg.action)}".`,
      {
        hint: 'Set record.detail to { action: "open", rowKey } or { action: "close" }.',
      },
    ),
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
  const withholds = withheldPaths(def);
  const searched = { field: searchFieldOf(def.fields)?.name };
  const mask = shownMaskRefusal(withholds, args.filter);
  if (mask) return mask;

  let nextConfig: RecordViewConfig = { ...snap.draft };
  let configChanged = false;
  let needsApply = false;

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
    needsApply = true;
  }

  if (args.search !== undefined) {
    const searchField = searchFieldOf(def.fields);
    if (!searchField) {
      const stringFields = def.fields
        .filter(field => field.kind === 'string')
        .map(field => field.name);
      return toolError(
        'unsupported',
        `Definition "${def.id}" does not declare a search field.`,
        {
          ...(stringFields.length > 0 ? { stringFields } : {}),
          hint:
            stringFields.length > 0
              ? `Use filter: { conditions: [{ field: "${stringFields[0]}", operator: "contains", value: "<text>" }] } instead (string fields: ${formatBoundedList(stringFields)}).`
              : 'Use filter.conditions on declared filterable fields (inspect via view_inspect(include: ["schema"])) instead of search.',
        },
      );
    }
    const text = typeof args.search === 'string' ? args.search : '';
    if (withholds(searchField.name) && holdsShownMask(text)) {
      return MASKED_SEARCH;
    }
    nextConfig = {
      ...nextConfig,
      filter: withRootSearch(nextConfig.filter, searchField.name, text),
    };
    configChanged = true;
    needsApply = true;
  }

  if (Array.isArray(args.sort)) {
    const parsedSort = parseRecordSort(args.sort, def.fields);
    if (!parsedSort.ok) return parsedSort.error;
    nextConfig = { ...nextConfig, sort: parsedSort.sort };
    configChanged = true;
    needsApply = true;
  }

  let pageTarget: RecordPageTarget | null = null;
  let loadMoreLaneId: string | null = null;

  if (recordArg) {
    const saved = snap.saved?.config;
    const patched = applyRecordArgPatch(
      nextConfig,
      recordArg,
      validFields,
      saved?.kind === 'record' && saved.summaries !== undefined,
    );
    nextConfig = patched.config;
    configChanged = configChanged || patched.configChanged;
    needsApply = needsApply || patched.needsApply;
    pageTarget = patched.pageTarget;
    loadMoreLaneId = patched.loadMoreLaneId;
  }

  const kanbanRefused = sensitiveKanbanRefusal(
    nextConfig,
    runtime.getSnapshot().applied,
    configChanged,
    loadMoreLaneId !== null,
    withholds,
  );
  if (kanbanRefused) return kanbanRefused;

  if (configChanged) {
    const issues = validateDataConfig(
      { definition: def, kinds: runtime.kinds, limits: runtime.limits },
      nextConfig,
    );
    const errors = issues.filter(found => found.severity === 'error');
    if (errors.length > 0) {
      const issuePayloads = issuesShown(errors, nextConfig, withholds);
      const topHint = topValidationHint(
        errors,
        issuePayloads,
        'Inspect valid fields, operators, layouts, and pageSize via view_inspect(include: ["schema"]) before retrying.',
      );
      return toolError(
        'validation_failed',
        'Record query configuration failed validation; current applied query was left unchanged.',
        {
          issues: issuePayloads,
          hint: topHint,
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
      const outcome = await waitForRuntimeQueryOutcome(
        runtime,
        () => runtime.apply(),
        { signal },
      );
      const failure = waitFailureError(outcome, 'Record query');
      if (failure) return failure;
    }
  }

  if (pageTarget) {
    const target = pageTarget;
    const outcome = await waitForRuntimeQueryOutcome(
      runtime,
      () => runtime.page(target),
      { signal },
    );
    const failure = waitFailureError(outcome, 'Record pagination');
    if (failure) return failure;
  }

  const passedOver: string[] = [
    ...unknownColumnsWarning(recordArg?.columns, validFields),
  ];

  if (loadMoreLaneId !== null) {
    const laneId = loadMoreLaneId;
    const data = runtime.getSnapshot().result?.data;
    const lanes = data?.kind === 'record' ? data.view.lanes : undefined;
    if (!lanes?.find(lane => lane.id === laneId)?.next)
      passedOver.push(
        `No more cards were loaded: the view shows no lane "${laneId}" that has more.`,
      );
    const outcome = await waitForRuntimeQueryOutcome(
      runtime,
      () => runtime.loadLane(laneId),
      {
        signal,
        quiet: true,
      },
    );
    const failure = waitFailureError(outcome, 'Kanban lane load');
    if (failure) return failure;
  }

  if (recordArg && isRecordObject(recordArg.selection)) {
    const mode = recordArg.selection.mode;
    if (
      mode !== 'replace' &&
      mode !== 'add' &&
      mode !== 'remove' &&
      mode !== 'clear'
    ) {
      return toolError(
        'invalid_arguments',
        `Invalid record.selection.mode "${formatUnknownArg(mode)}".`,
        {
          hint: 'Set record.selection.mode to "replace", "add", "remove", or "clear".',
        },
      );
    }
    applySelectionPatch(binding, recordArg.selection);
    if (mode === 'replace' || mode === 'add') {
      const selected = new Set<unknown>(runtime.getSnapshot().selection);
      const missed = unknownAmong(recordArg.selection.keys, key =>
        selected.has(key),
      );
      if (missed.length > 0)
        passedOver.push(
          `No row of this page has the keys ${formatBoundedList(missed)}, so they were not selected.`,
        );
    }
  }

  let detailResult: ToolJsonObject | undefined;
  if (recordArg && isRecordObject(recordArg.detail)) {
    const detailOutcome = await handleRecordDetailArg(
      binding,
      recordArg.detail,
    );
    if (!detailOutcome.ok) return detailOutcome.error;
    detailResult = detailOutcome.detail;
  }

  const finalState = runtime.getSnapshot();
  // A kanban over a sensitive lane field counts none of its rows.
  const rowCount =
    finalState.result?.data.kind === 'record' &&
    !isSensitiveKanban(finalState.applied, withholds)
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
    ...withheldChanges(snap.draft, finalState.draft, withholds, {
      said: [...filterWarnings, ...passedOver],
      given: [args.filter, args.search !== undefined && searched],
    }),
  });
}
