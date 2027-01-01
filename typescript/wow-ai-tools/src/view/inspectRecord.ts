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

import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import {
  actionsOver,
  columnHidden,
  columnPinned,
  definitionInForce,
  drawnResultIssues,
  operatorsOf,
  validateKanban,
} from '@ahoo-wang/wow-view-engine/spi';
import type {
  RecordActions,
  RecordKey,
  RecordViewConfig,
  RecordViewRuntime,
  SummaryRow,
  TextResolver,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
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
import { projectRecordView } from './projectedView.js';
import {
  maskedOrNull,
  REDACTED_VALUE,
  redactObjectFields,
  type RedactMatcher,
} from './redact.js';
import {
  questionsOf,
  withheldOrUnnamed,
  type WithholdsPath,
} from './withheldConditions.js';
import {
  containsMarkerValue,
  resolveJsonText,
  summarizeIssues,
  toolError,
  toToolJson,
  toToolJsonObject,
} from './text.js';

const MAX_SELECTION_KEYS = 50;

/** What a record answer's paging is told with: a total that is not exact. */
export function pagingWarnings(paging: RecordInspectPaging | null): string[] {
  return paging?.mode === 'paged' &&
    paging.total !== null &&
    paging.exact === false
    ? ['Total row count is approximate (exact: false).']
    : [];
}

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
  warnings.push(...pagingWarnings(params.paging));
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
      'One or more fields were redacted ([REDACTED]) in this inspection output: sensitive ones, and any the definition does not name.',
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
  matcher: RedactMatcher,
): boolean {
  return laneField !== undefined && matcher(laneField);
}

/**
 * Whether `config` lays its records out as a kanban over a withheld lane
 * field. Its lanes are one query each, so their rows, order and counts
 * tell which lane a record is in: a tool shows none of them.
 */
export function isSensitiveKanban(
  config:
    | {
        readonly layout?: string;
        readonly kanban?: { readonly lane?: string };
      }
    | null
    | undefined,
  matcher: RedactMatcher,
): boolean {
  return (
    config?.layout === 'kanban' && laneIsSensitive(config.kanban?.lane, matcher)
  );
}

/**
 * The question that makes a record view such a kanban, of {@link questionsOf}
 * it: its lanes stay on hand until the next question answers.
 *
 * When a partial snapshot omits `applied`, fall back to `draft` so a sensitive
 * kanban never fails open.
 */
function closingQuestion(
  runtime: RecordViewRuntime,
  snapshot: ReturnType<
    RecordViewRuntime['getSnapshot']
  > = runtime.getSnapshot(),
): RecordViewConfig | undefined {
  const withholds = withheldOrUnnamed(runtime.definition);
  const candidates = snapshot.applied
    ? questionsOf(snapshot)
    : [snapshot.result?.config, snapshot.draft];
  return candidates.find(config => isSensitiveKanban(config, withholds));
}

/** What helps where only the answer on hand is still that kanban's. */
const LEFT_KANBAN_HINT =
  'A view that has left the kanban already shows its records until its next query answers: call view_query(refresh: true) and try again.';

/** Whether a record view asks for, or still shows, a kanban over a withheld lane field. */
export function isClosedKanban(
  runtime: RecordViewRuntime,
  snapshot: ReturnType<
    RecordViewRuntime['getSnapshot']
  > = runtime.getSnapshot(),
): boolean {
  if (closingQuestion(runtime, snapshot) !== undefined) return true;
  if (snapshot.applied || snapshot.result?.config) return false;
  // Fail closed when a partial snapshot carries kanban lanes without the
  // config they answer: a draft is the next question, so it cannot vouch for
  // the lane field of an earlier one.
  const data = snapshot.result?.data as
    | { readonly kind?: string; readonly view?: { readonly lanes?: unknown } }
    | undefined;
  return data?.kind === 'record' && data.view?.lanes !== undefined;
}

/** `view_query`'s refusal of a call that would lay such a kanban out, or read its lanes. */
export function closedKanbanError(): ToolJsonObject {
  return toolError(
    'forbidden',
    'This record view is, or would be, a kanban over a sensitive lane field; the tools neither lay one out nor read its lanes.',
    {
      hint: `Use a table or card layout, or a lane field that is not sensitive; or ask the user to use the kanban in the interface. ${LEFT_KANBAN_HINT}`,
    },
  );
}

/**
 * `view_run_action`'s refusal on a record view that is a kanban over a
 * withheld lane field: which rows it holds tells their lane.
 */
export function closedKanbanRefusal(binding: RecordSurfaceBinding):
  | {
      readonly ok: false;
      readonly code: 'forbidden';
      readonly message: string;
      readonly hint: string;
    }
  | undefined {
  if (!isClosedKanban(binding.runtime)) return undefined;
  return {
    ok: false,
    code: 'forbidden',
    message:
      'This record view is a kanban over a sensitive lane field; the tools run no action on its rows.',
    hint: `Ask the user to run the action in the interface, or switch the view to a table or card layout first. ${LEFT_KANBAN_HINT}`,
  };
}

/**
 * Whether the record view an export of `entry` (or its dashboard panel
 * `panelId`) would read is a kanban over a withheld lane field.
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
  return (
    runtime?.kind === 'record' && isClosedKanban(runtime as RecordViewRuntime)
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
  const found = definitionInForce(engine, owned.definitionId);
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
  withholdsPath: WithholdsPath,
): Readonly<Record<string, ToolJsonValue>> | null {
  if (!resultRecord?.summaries) return null;
  const out: Record<string, ToolJsonValue> = {};
  for (const [index, cell] of Object.entries(resultRecord.summaries.cells)) {
    // A summary of a withheld field is masked as its cells are.
    const sensitive = withholdsPath(cell.field);
    out[index] = toToolJson({
      field: cell.field,
      function: cell.function,
      value: sensitive ? maskedOrNull(cell.value) : cell.value,
      scope: resultRecord.summaries.over,
    });
  }
  return out;
}

/** Whether a paged result's reported total is exact (unknown exactness is never exact). */
export function isExactPagedTotal(
  paging: { readonly exact?: boolean; readonly pages?: number } | undefined,
): boolean {
  return (
    paging?.exact === true ||
    (paging?.exact === undefined && paging?.pages !== undefined)
  );
}

/**
 * Paging summary of a record view's current result, matching `view_inspect`.
 * Returns `null` when no result is loaded or when the view is a closed kanban
 * over a sensitive lane field (whose paging would reveal whether lanes have more).
 */
export function recordPagingOf(
  runtime: RecordViewRuntime,
  snap: ReturnType<RecordViewRuntime['getSnapshot']> = runtime.getSnapshot(),
): RecordInspectPaging | null {
  if (isClosedKanban(runtime, snap)) return null;
  const view =
    snap.result?.data.kind === 'record' ? snap.result.data.view : null;
  if (!view) return null;
  if (view.paging.mode === 'paged') {
    const total = view.paging.total ?? null;
    return {
      mode: 'paged',
      index: view.paging.index,
      size: view.paging.size,
      total,
      exact: total !== null && isExactPagedTotal(view.paging),
      pages: view.paging.pages ?? null,
      hasNext: view.paging.hasNext,
      reachable: view.paging.reachable ?? null,
    };
  }
  return {
    mode: 'cursor',
    size: snap.draft.pageSize,
    nextCursor: view.paging.nextCursor,
    hasNext: view.paging.hasNext,
  };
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
  /** Fields carrying board-withheld scope values (`withheldOnPanel`). */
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
  const colByField = new Map(draft.table.columns.map(col => [col.field, col]));
  const resultRecord =
    snap.result?.data.kind === 'record' ? snap.result.data : null;
  const view = resultRecord?.view ?? null;

  const projected = projectRecordView(runtime, { withheldScope });
  const appliedFilterSummary = [...projected.appliedFilterSummary];
  const lockedScopeFilterSummary = [...projected.lockedScopeFilterSummary];
  const paging = recordPagingOf(runtime, snap);

  const summaries = summariesOf(resultRecord, projected.withholdsPath);

  const closed = closingQuestion(runtime, snap);
  const kanban = !view?.lanes
    ? undefined
    : closed
      ? {
          laneField: closed.kanban?.lane ?? '',
          withheld: LANES_WITHHELD,
          lanes: [],
        }
      : draft.layout === 'kanban'
        ? {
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
            cells: redactObjectFields(row.data, projected.withholdsPath),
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
            ? {
                fields: redactObjectFields(
                  detail.record,
                  projected.withholdsPath,
                ),
              }
            : {}),
        }
      : undefined;

  const detailRow =
    !closed && detail && detail.openKey !== null
      ? detail.record
        ? { key: detail.openKey, data: detail.record }
        : (listed.find(row => row.key === detail.openKey) ?? null)
      : null;

  const actionsOut =
    include.has('actions') && (declaredActions || actionProvider)
      ? buildRecordActionsSummary({
          declaredActions: actionsOver(declaredActions, runtime),
          actionProvider,
          allRows: listed,
          detailRow,
          selectedKeys: shownSelection,
          actionRowKeys,
          now: runtime.environment.now(),
          resolver,
        })
      : undefined;

  const searchText = projected.search;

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
      // A kanban's paging tells whether a lane has more: none for a
      // sensitive one.
      paging: closed ? null : paging,
      summaries,
      issues: summarizeIssues(snap.issues),
      resultIssues: summarizeIssues(drawnResultIssues(snap)),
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
