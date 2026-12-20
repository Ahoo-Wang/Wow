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

/**
 * What a board withholds from the assistant, judged by the board as it is: a
 * filter's value, what it hands a panel, and what `dashboard_control` may do
 * with either — whether a press names a group, whether a panel opened on its
 * own would show one, and whether an edit leaves nothing to say that a value
 * is withheld.
 */

import type { ToolJsonObject, ToolJsonValue } from '@ahoo-wang/wow-client/dsl';
import { bindingsOf, isViewPanel, panelsOf } from '../dashboard/index.js';
import { isFilterGroup, isFilterNode } from '../filter/index.js';
import type {
  DashboardViewConfig,
  FilterLeaf,
  FilterTree,
  RecordData,
} from '../model/index.js';
import {
  rehearsalOf,
  type BoardRehearsal,
  type CrossFilterOutcome,
  type DashboardRuntime,
  type DashboardRuntimeState,
  type EditableBoard,
  type ViewEngine,
} from '../runtime/index.js';
import {
  hiddenFilterReason,
  ownWithheldReason,
  shownBoards,
  wiresOf,
  withholdsAnywhere,
} from './lookupModes.js';
import { maskedOrNull } from './redact.js';
import {
  entriesOf,
  holdsNothing,
  leavesIn,
  withheldPaths,
  type Withholds,
} from './shownConditions.js';
import { maskedGroupRefusal } from './shownMask.js';
import { stableFingerprint } from './snapshots.js';
import { formatBoundedList, toToolJson, toolError } from './text.js';
import type { DashboardSurfaceBinding } from './types.js';

/** What a board withholds: a filter whose value `hiddenFilterReason` hides. */
export function withheldOnBoard(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Withholds {
  return field => hiddenFilterReason(field, runtime, engine) !== null;
}

/**
 * The fields of panel `panelId` whose value in `trees`, which its board hands
 * it or handed it when it last ran, is not shown. One is shown only while it
 * is what the board hands the panel now, through filters that are all shown: a
 * scope left over from a wire that is gone says nothing of where it came from.
 */
export function withheldOnPanel(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  panelId: string,
  ...trees: readonly (FilterTree | null | undefined)[]
): ReadonlySet<string> {
  const withholds = withheldOnBoard(runtime, engine);
  const shown = new Set(
    runtime.fields.filter(each => !withholds(each)).map(each => each.name),
  );
  const wires = shownBoards(runtime).flatMap(board =>
    panelsOf(board)
      .filter(isViewPanel)
      .filter(panel => panel.id === panelId)
      .flatMap(bindingsOf),
  );
  const handed = runtime.handOver(panelId);
  const present = new Set(
    [handed?.scopeFilter, handed?.filter]
      .flatMap(outerLeaves)
      .map(stableFingerprint),
  );
  const isMarked = withholdsAnywhere(engine);
  return new Set(
    trees
      .flatMap(outerLeaves)
      .filter(leaf => {
        if (holdsNothing(leaf.value)) return false;
        const from = wires.filter(wire => wire.panelField === leaf.field);
        return !(
          from.every(wire => shown.has(wire.dashboardField)) &&
          (!isMarked ||
            (from.length > 0 && present.has(stableFingerprint(leaf))))
        );
      })
      .map(leaf => leaf.field),
  );
}

/** The conditions of `tree` itself, not those a predicate among them holds. */
function outerLeaves(tree: FilterTree | null | undefined): FilterLeaf[] {
  if (!isFilterGroup(tree)) return [];
  return tree.children.flatMap(node => {
    if (!isFilterNode(node)) return [];
    return isFilterGroup(node) ? outerLeaves(node) : [node];
  });
}

/**
 * The fields among what a board hands panel `panelId` whose value is withheld
 * on the board and would be shown by a view of the panel's own data.
 */
export function shownOffBoard(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  panelId: string,
  ...handed: readonly (FilterTree | null | undefined)[]
): readonly string[] {
  const definition = runtime.panelDefinition(panelId);
  if (!definition) return [];
  const withholds = withheldPaths(definition);
  return [...withheldOnPanel(runtime, engine, panelId, ...handed)].filter(
    name => !withholds(name),
  );
}

/** The values of a board's filters by name, the withheld ones masked. */
export function shownFilterValues(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Record<string, ToolJsonValue> {
  const withholds = withheldOnBoard(runtime, engine);
  const fields = new Map(runtime.fields.map(field => [field.name, field]));
  return Object.fromEntries(
    Object.entries(runtime.getSnapshot().filters.values).map(
      ([name, value]): [string, ToolJsonValue] => {
        const field = fields.get(name);
        return [
          name,
          !field || withholds(field) ? maskedOrNull(value) : toToolJson(value),
        ];
      },
    ),
  );
}

/**
 * What a press on a board did, as a tool hands it over: a withheld filter
 * without the values it declares.
 */
export function shownOutcome(
  outcome: CrossFilterOutcome,
  withholds: Withholds,
): ToolJsonValue {
  if (outcome.kind === 'none' || !withholds(outcome.filter))
    return toToolJson(outcome);
  const filter: Partial<typeof outcome.filter> = { ...outcome.filter };
  delete filter.options;
  delete filter.default;
  return toToolJson({ ...outcome, filter });
}

/** Whether the filter `name` is one whose value is not shown. */
export function hidesFilter(
  name: string,
  runtime: DashboardSurfaceBinding['runtime'],
  engine: DashboardSurfaceBinding['engine'],
): boolean {
  const field = runtime.fields.find(entry => entry.name === name);
  return field !== undefined && withheldOnBoard(runtime, engine)(field);
}

/**
 * The refusal of a press on a group that is masked: the one of the panel's
 * groups whose field the filter `name` is wired to there.
 */
export function maskedPressRefusal(
  runtime: DashboardSurfaceBinding['runtime'],
  panelId: string,
  name: string | undefined,
  ...rows: readonly RecordData[]
): ToolJsonObject | undefined {
  const state = runtime
    .getSnapshot()
    .panels.find(entry => entry.id === panelId);
  const ran = state?.runtime?.getSnapshot().result?.config;
  if (state?.panel.kind !== 'view' || ran?.kind !== 'analysis')
    return undefined;
  const withholds = withheldPaths(state.runtime!.definition);
  const wired = new Set(
    state.panel.bindings
      .filter(binding => binding.dashboardField === name)
      .map(binding => binding.panelField),
  );
  return maskedGroupRefusal(
    ran.groups
      .filter(
        group =>
          group.field !== undefined &&
          wired.has(group.field) &&
          withholds(group.field),
      )
      .map(group => group.alias),
    ...rows,
  );
}

/**
 * The refusal to open a panel on its own where a withheld filter is wired to a
 * field its view shows: opened, its conditions are that view's.
 */
export function openedPanelRefusal(
  { runtime, engine }: DashboardSurfaceBinding,
  panelId: string,
): ToolJsonObject | undefined {
  const handed = runtime.handOver(panelId);
  const shown = shownOffBoard(
    runtime,
    engine,
    panelId,
    handed?.scopeFilter,
    handed?.filter,
    // One not in front keeps the scope it last ran under.
    runtime.panelRuntime(panelId)?.scopeFilter,
  );
  return shown.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `Panel "${panelId}" runs under a withheld dashboard filter on ${formatBoundedList(shown)}, whose value the opened view of "${runtime.panelDefinition(panelId)?.id ?? ''}" would show.`,
        {
          hint: 'Ask the user to open the panel in the interface, or clear the filter first.',
        },
      );
}

/** A dashboard's surface to edit, its board the open one or a rehearsal of it. */
export type DraftBinding = Omit<DashboardSurfaceBinding, 'runtime'> & {
  readonly runtime: EditableBoard;
};

/** Whether a board holds a value of the filter: the reader's, its default or the fixed scope. */
function holdsValue(
  name: string,
  { fields, fixed }: DashboardViewConfig,
  filters: DashboardRuntimeState['filters'],
): boolean {
  const stored = entriesOf(fields).find(each => each.name === name)?.default;
  return (
    !holdsNothing(stored) ||
    !holdsNothing(filters.values[name]) ||
    leavesIn(fixed, field => field === name).length > 0
  );
}

/** What says that a filter's value is withheld, on one board. */
function saidOf(
  name: string,
  board: DashboardViewConfig,
  rehearsal: BoardRehearsal,
  engine: ViewEngine,
) {
  const field = entriesOf(board.fields).find(each => each.name === name);
  const own = field ? ownWithheldReason(field, engine) : null;
  const wires = wiresOf(name, board, panel => rehearsal.definitionOf(panel));
  // Where nothing is withheld, a wire that cannot be read says nothing,
  // unless it waits for a definition nobody has seen yet.
  const isMarked = withholdsAnywhere(engine);
  return {
    isWithheld: own !== null || wires.some(wire => wire.withheld !== null),
    keys: new Set([...(own === null ? [] : [own]), ...wires.map(w => w.key)]),
    speaking: [
      ...(own === null ? [] : [{ key: own, panelId: null, isRead: true }]),
      ...wires.filter(
        wire =>
          wire.withheld !== null ||
          (!wire.isRead &&
            (isMarked || rehearsal.awaitsDefinition(wire.panel))),
      ),
    ],
  };
}

/**
 * The refusal of an edit after which nothing would say any more that the value
 * a filter holds is withheld: it loses a wire to a withheld field, or one that
 * cannot be read, and no wire known to lead to a withheld field is left. The
 * edit is made on a rehearsal of the board, and the board it leaves compared
 * with the one before it, so what the edit is called makes no difference.
 */
export function lostWireRefusal(
  binding: DashboardSurfaceBinding,
  edit: (on: DraftBinding) => unknown,
): ToolJsonObject | undefined {
  const { engine } = binding;
  const rehearsal = rehearsalOf(binding.runtime);
  const before = rehearsal.getSnapshot();
  edit({ ...binding, runtime: rehearsal });
  const after = rehearsal.getSnapshot();
  for (const board of ['draft', 'applied'] as const) {
    const names = new Set([
      ...entriesOf(before[board].fields).map(field => field.name),
      ...leavesIn(before[board].fixed, () => true).map(leaf => leaf.field),
    ]);
    for (const name of names) {
      if (
        !holdsValue(name, before[board], before.filters) ||
        !holdsValue(name, after[board], after.filters)
      )
        continue;
      const was = saidOf(name, before[board], rehearsal, engine);
      const left = saidOf(name, after[board], rehearsal, engine);
      const lost = was.speaking.find(wire => !left.keys.has(wire.key));
      if (lost && !left.isWithheld) return lostWire(name, lost);
    }
  }
  return undefined;
}

function lostWire(
  name: string,
  {
    panelId,
    isRead,
  }: { readonly panelId: string | null; readonly isRead: boolean },
): ToolJsonObject {
  const said =
    panelId === null
      ? `Dashboard filter "${name}" is withheld by what it declares`
      : isRead
        ? `Dashboard filter "${name}" holds a value, and is wired in panel "${panelId}" to a withheld field`
        : `Dashboard filter "${name}" holds a value, and its wire in panel "${panelId}" cannot be read yet`;
  return toolError(
    'forbidden',
    `${said}: after this edit nothing would say whether the value may be shown.`,
    {
      hint: `${isRead ? '' : 'Read the board again with view_inspect once the panel has loaded. '}Clear the filter first (set_filter with filterValue: null, and manage_filter update with defaultValue: null), or ask the user to make this change in the interface.`,
    },
  );
}
