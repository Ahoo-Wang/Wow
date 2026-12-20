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

import type { ToolJsonObject, ToolJsonValue } from '@ahoo-wang/wow-client/dsl';
import {
  columnHidden,
  columnPinned,
  type RecordKey,
  type TextResolver,
} from '../model/index.js';
import { operatorsOf, rootSearch, searchFieldOf } from '../filter/index.js';
import type {
  FieldDefinition,
  FilterTree,
  RecordViewConfig,
} from '../model/index.js';
import { validateKanban } from '../record/kanban.js';
import type { SummaryRow } from '../record/summaries.js';
import type { RecordActions } from '../runtime/actions.js';
import type { RecordViewRuntime, ViewEngine } from '../runtime/index.js';
import type {
  RecordSurfaceBinding,
  SurfaceRegistrationEntry,
} from './types.js';
import type {
  RecordInspectOutput,
  RecordInspectPaging,
  ViewInspectBase,
} from './inspectTypes.js';
import { buildRecordActionsSummary } from './inspectRecordActions.js';
import { resolveFieldLookupModes } from './lookupModes.js';
import {
  conditionLines,
  scopeLines,
  withheldInView,
} from './shownConditions.js';
import {
  isSensitiveFieldDefinition,
  maskedOrNull,
  qualifiedFields,
  REDACTED_VALUE,
  redactObjectFields,
  redactRecordCells,
} from './redact.js';
import {
  containsMarkerValue,
  resolveJsonText,
  toolError,
  toToolJson,
  toToolJsonObject,
} from './text.js';

const MAX_SELECTION_KEYS = 50;

function collectRecordWarnings(params: {
  readonly queryStatus: 'idle' | 'loading' | 'success' | 'error';
  readonly queryErrorCode?: string;
  readonly paging: RecordInspectPaging | null;
  readonly rows?: {
    readonly returnedCount: number;
    readonly pageRowCount: number;
    readonly truncated: boolean;
    readonly items: readonly unknown[];
  };
  readonly detailFields?: ToolJsonObject;
  readonly selectionCount: number;
}): readonly string[] {
  const warnings: string[] = [];
  if (params.queryStatus === 'loading') {
    warnings.push(
      'Record query is currently loading; rows and paging may be stale or empty until loading completes.',
    );
  } else if (params.queryStatus === 'error') {
    warnings.push(
      `Record query failed (${params.queryErrorCode ?? 'error'}). Inspect queryError and adjust filters or sort with view_query.`,
    );
  }
  if (params.paging?.mode === 'paged' && params.paging.exact === false) {
    warnings.push('Total row count is approximate (exact: false).');
  }
  if (params.rows?.truncated) {
    warnings.push(
      `Returned rows were capped at rowLimit (${params.rows.returnedCount} of ${params.rows.pageRowCount} on this page). Pass a higher rowLimit (up to 50) or narrow filters via view_query.`,
    );
  }
  if (params.selectionCount > MAX_SELECTION_KEYS) {
    warnings.push(
      `Selected row keys were truncated to ${MAX_SELECTION_KEYS} of ${params.selectionCount} selected rows.`,
    );
  }
  if (
    containsMarkerValue(params.rows?.items, REDACTED_VALUE) ||
    containsMarkerValue(params.detailFields, REDACTED_VALUE)
  ) {
    warnings.push(
      'One or more sensitive fields were redacted ([REDACTED]) in this inspection output.',
    );
  }
  return warnings;
}

/**
 * Whether a kanban's lane field is sensitive: its lanes, in their order
 * with their counts, would show every record's masked value, so a tool
 * shows none of them.
 */
export function laneIsSensitive(
  laneField: string | undefined,
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
): boolean {
  return (
    laneField !== undefined &&
    isSensitiveFieldDefinition(fieldsByName.get(laneField), laneField)
  );
}

/**
 * Whether `config` lays its records out as a kanban over a sensitive lane
 * field. Its lanes are one query each, so their rows, order and counts
 * tell which lane a record is in: a tool shows none of them.
 */
export function isSensitiveKanban(
  config: {
    readonly layout?: string;
    readonly kanban?: { readonly lane?: string };
  },
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
): boolean {
  return (
    config.layout === 'kanban' &&
    laneIsSensitive(config.kanban?.lane, fieldsByName)
  );
}

/**
 * `view_run_action`'s refusal on a record view that is a kanban over a
 * sensitive lane field: which rows it holds tells their lane.
 */
export function closedKanbanRefusal(binding: RecordSurfaceBinding):
  | {
      readonly ok: false;
      readonly code: 'forbidden';
      readonly message: string;
      readonly hint: string;
    }
  | undefined {
  const { runtime } = binding;
  if (
    !isSensitiveKanban(
      runtime.getSnapshot().applied,
      qualifiedFields(runtime.definition.fields),
    )
  ) {
    return undefined;
  }
  return {
    ok: false,
    code: 'forbidden',
    message:
      'This record view is a kanban over a sensitive lane field; the tools run no action on its rows.',
    hint: 'Ask the user to run the action in the interface, or switch the view to a table or card layout first.',
  };
}

/**
 * Whether the record view an export of `entry` (or its dashboard panel
 * `panelId`) would read is a kanban over a sensitive lane field.
 */
export function isClosedKanbanEntry(
  entry: SurfaceRegistrationEntry,
  panelId: string | undefined,
): boolean {
  const runtime =
    entry.binding.kind === 'record'
      ? entry.binding.runtime
      : entry.binding.kind === 'dashboard' && panelId
        ? entry.binding.runtime.panelRuntime(panelId)
        : null;
  if (runtime?.kind !== 'record') return false;
  return isSensitiveKanban(
    runtime.getSnapshot().applied,
    qualifiedFields(runtime.definition.fields),
  );
}

/**
 * Refuses an owned panel laid out as a kanban over a field the engine
 * admits as no lane (`validateKanban`): a sensitive field, among others.
 */
export function ownedLaneRefusal(
  engine: ViewEngine,
  panel: unknown,
): ToolJsonObject | undefined {
  const owned = (
    panel as { owned?: { definitionId?: unknown; config?: unknown } }
  ).owned;
  if (!owned || typeof owned.definitionId !== 'string') return undefined;
  const found = engine.definitions.get(owned.definitionId);
  const definition = found && found.kind !== 'dashboard' ? found : undefined;
  const config = owned.config as RecordViewConfig | undefined;
  if (!definition || config?.kind !== 'record') return undefined;
  const issues = validateKanban(definition, config);
  if (issues.length === 0) return undefined;
  return toolError(
    'invalid_arguments',
    `The owned panel's kanban is refused: ${issues.map(found => found.code).join(', ')}.`,
    {
      issues: issues.map(found => ({
        code: found.code,
        path: found.path.join('.'),
      })),
      hint: 'Lay the panel out by a lane field that is not sensitive and has options, or as a table.',
    },
  );
}

/** What a tool says in place of the lanes and rows of a sensitive kanban. */
export const LANES_WITHHELD =
  'The kanban lane field is sensitive, so its lanes and rows are not shown.';

/** A record result's summaries as a tool shows them, masked as its cells are. */
function summariesOf(
  resultRecord: { readonly summaries?: SummaryRow | null } | null,
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
): Readonly<Record<string, ToolJsonValue>> | null {
  if (!resultRecord?.summaries) return null;
  const out: Record<string, ToolJsonValue> = {};
  for (const [index, cell] of Object.entries(resultRecord.summaries.cells)) {
    // A summary of a sensitive field is masked as its cells are.
    const sensitive = isSensitiveFieldDefinition(
      fieldsByName.get(cell.field),
      cell.field,
    );
    out[index] = toToolJson({
      field: cell.field,
      function: cell.function,
      value: sensitive ? maskedOrNull(cell.value) : cell.value,
      scope: resultRecord.summaries.over,
    });
  }
  return out;
}

/** Builds a polymorphic `RecordInspectOutput` snapshot for a `RecordViewRuntime`. */
export function buildRecordInspect(options: {
  readonly base: ViewInspectBase;
  readonly runtime: RecordViewRuntime;
  readonly declaredActions?: RecordActions;
  readonly actionProvider?: RecordSurfaceBinding['actionProvider'];
  readonly detail?: RecordSurfaceBinding['detail'];
  readonly include: ReadonlySet<string>;
  readonly rowLimit: number;
  readonly actionRowKeys?: readonly RecordKey[];
  readonly resolver: TextResolver;
  /** The fields a board hands withheld values on (`withheldOnPanel`). */
  readonly withheldScope?: ReadonlySet<string>;
}): RecordInspectOutput {
  const {
    base,
    runtime,
    declaredActions,
    actionProvider,
    detail,
    include,
    rowLimit,
    actionRowKeys,
    resolver,
    withheldScope,
  } = options;
  const snap = runtime.getSnapshot();
  const draft = snap.draft;
  const def = runtime.definition;
  // Element fields too (`items.cost`): a row is masked at every depth.
  const fieldsByName = qualifiedFields(def.fields);
  const colByField = new Map(draft.table.columns.map(col => [col.field, col]));
  const resultRecord =
    snap.result?.data.kind === 'record' ? snap.result.data : null;
  const view = resultRecord?.view ?? null;

  const withholds = withheldInView(def);
  const linesOf = (tree: FilterTree | null | undefined) =>
    conditionLines(def.fields, tree, runtime.kinds, withholds);
  const appliedFilterSummary = linesOf(snap.applied.filter);
  const lockedScopeFilterSummary = scopeLines(runtime, withheldScope);

  let paging: RecordInspectPaging | null = null;
  if (view) {
    if (view.paging.mode === 'paged') {
      paging = {
        mode: 'paged',
        index: view.paging.index,
        size: view.paging.size,
        total: view.paging.total ?? null,
        exact: view.paging.exact ?? false,
        pages: view.paging.pages ?? null,
        hasNext: view.paging.hasNext,
        reachable: view.paging.reachable ?? null,
      };
    } else {
      paging = {
        mode: 'cursor',
        size: draft.pageSize,
        nextCursor: view.paging.nextCursor,
        hasNext: view.paging.hasNext,
      };
    }
  }

  const summaries = summariesOf(resultRecord, fieldsByName);

  const kanban =
    draft.layout === 'kanban' && view?.lanes
      ? isSensitiveKanban(snap.applied, fieldsByName)
        ? {
            laneField: snap.applied.kanban?.lane ?? '',
            withheld: LANES_WITHHELD,
            lanes: [],
          }
        : {
            laneField: draft.kanban?.lane ?? '',
            lanes: view.lanes.map(lane => ({
              id: lane.id,
              label: lane.label || lane.id,
              count: lane.total,
              loaded: lane.rows.length,
              hasMore: lane.next !== null,
            })),
          }
      : undefined;

  const selectionSet = new Set(snap.selection);
  const fields = include.has('schema')
    ? def.fields.map(field => {
        const kind = runtime.kinds.get(field.kind);
        const col = colByField.get(field.name);
        const lookupModes = resolveFieldLookupModes(field, def, { runtime });
        return toToolJsonObject({
          name: field.name,
          label: field.label,
          description: field.description,
          kind: field.kind,
          filterable: kind !== undefined && operatorsOf(field, kind).length > 0,
          operators: kind ? operatorsOf(field, kind) : [],
          sortable: field.sortable === true,
          visible: col ? !columnHidden(col.hidden) : false,
          pinned: col ? columnPinned(col.pinned) : false,
          options: field.options?.map(option => ({
            value: option.value,
            label: option.label,
          })),
          searchable: field.kind === 'reference' && Boolean(field.remote),
          supportsCandidates: runtime.valueCandidates(field.name) !== null,
          ...(lookupModes.length > 0 ? { lookupModes } : {}),
          sensitivity: field.sensitivity,
        });
      })
    : undefined;

  const closed = isSensitiveKanban(snap.applied, fieldsByName);
  const listed = closed ? [] : (view?.rows ?? []);
  // Which rows a sensitive kanban keeps selected tells their lane.
  const shownSelection = closed ? [] : snap.selection;
  const rows =
    include.has('data') && view
      ? {
          returnedCount: Math.min(listed.length, rowLimit),
          pageRowCount: listed.length,
          truncated: listed.length > rowLimit,
          items: listed.slice(0, rowLimit).map(row => ({
            key: row.key,
            selected: selectionSet.has(row.key),
            cells: redactRecordCells(row.data, fieldsByName),
          })),
        }
      : undefined;

  const detailOut =
    include.has('detail') && detail
      ? {
          open: detail.openKey !== null,
          key: detail.openKey,
          status: detail.status,
          ...(detail.record
            ? { fields: redactObjectFields(detail.record, fieldsByName) }
            : {}),
        }
      : undefined;

  const actionsOut =
    include.has('actions') && (declaredActions || actionProvider)
      ? buildRecordActionsSummary({
          declaredActions,
          actionProvider,
          allRows: listed,
          selectedKeys: shownSelection,
          actionRowKeys,
          now: runtime.environment.now(),
          resolver,
        })
      : undefined;

  const searchField = searchFieldOf(def.fields);
  const searched = searchField
    ? rootSearch(snap.applied.filter, searchField.name) || null
    : null;
  const searchText =
    searched !== null && searchField && withholds(searchField)
      ? REDACTED_VALUE
      : searched;

  const output: RecordInspectOutput = {
    ...base,
    kind: 'record',
    layout: draft.layout,
    queryStatus: snap.query.status,
    ...(snap.query.error ? { queryError: snap.query.error.code } : {}),
    ...(fields ? { fields } : {}),
    query: {
      search: searchText,
      appliedFilterSummary,
      lockedScopeFilterSummary,
      hasUnappliedDraft:
        JSON.stringify(snap.draft) !== JSON.stringify(snap.applied),
      sort: draft.sort.map(item => ({
        field: item.field,
        direction: item.direction,
      })),
      // A kanban's paging is its first lane's: none for a sensitive one.
      paging: closed ? null : paging,
      summaries,
      ...(kanban ? { kanban } : {}),
    },
    selection: {
      count: shownSelection.length,
      keys: shownSelection.slice(0, MAX_SELECTION_KEYS),
      truncated: shownSelection.length > MAX_SELECTION_KEYS,
    },
    ...(detailOut ? { detail: detailOut } : {}),
    ...(rows ? { rows } : {}),
    ...(actionsOut ? { actions: actionsOut } : {}),
  };

  const warnings = collectRecordWarnings({
    queryStatus: snap.query.status,
    queryErrorCode: snap.query.error?.code,
    paging,
    rows,
    detailFields: detailOut?.fields,
    selectionCount: shownSelection.length,
  });

  const payload: ToolJsonObject = {
    ...(output as unknown as ToolJsonObject),
    ...(warnings.length > 0 ? { warnings } : {}),
  };
  return resolveJsonText(payload, resolver) as unknown as RecordInspectOutput;
}
