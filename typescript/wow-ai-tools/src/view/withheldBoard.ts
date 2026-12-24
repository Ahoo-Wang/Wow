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
import type {
  AnalysisViewRuntime,
  CrossFilterOutcome,
  DashboardRuntime,
  DashboardRuntimeState,
  DashboardViewConfig,
  FilterLeaf,
  FilterTree,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import {
  bindingsOf,
  filtersOf,
  isFilterGroup,
  isFilterNode,
  isViewPanel,
  panelsOf,
} from '@ahoo-wang/wow-view-engine/spi';
import { stableFingerprint } from '../core/snapshots.js';
import { underCurrentNames } from './definitionFields.js';
import {
  awaitsPanelDefinition,
  hiddenFilterReason,
  knownPanelDefinition,
  ownWithheldReason,
  resolvePanelDefinition,
  shownBoards,
  wiresOf,
  withholdsAnywhere,
} from './lookupModes.js';
import { predictEdit, valuesAfter } from './boardEditPrediction.js';
import type { BoardAnswer } from './insights.js';
import { panelTimeField } from './panelTimeField.js';
import { maskedOrNull } from './redact.js';
import { formatBoundedList, toolError, toToolJson } from './text.js';
import type { DashboardSurfaceBinding } from './types.js';
import {
  holdsNothing,
  leavesIn,
  withheldPaths,
  type Withholds,
} from './withheldConditions.js';

/** Predicate identifying dashboard filters whose values are hidden from the assistant. */
export function withheldOnBoard(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Withholds {
  return field => hiddenFilterReason(field, runtime, engine) !== null;
}

function outerLeaves(tree: FilterTree | null | undefined): FilterLeaf[] {
  if (!isFilterGroup(tree)) return [];
  return tree.children.flatMap(node => {
    if (!isFilterNode(node)) return [];
    return isFilterGroup(node) ? outerLeaves(node) : [node];
  });
}

/**
 * Returns panel field names in `trees` whose board-supplied values are not
 * safe to show to the assistant. The board's wires, what it hands over and an
 * answer on hand may each name a field as it was: they are held together under
 * the names in force.
 */
export function withheldOnPanel(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  panelId: string,
  ...trees: readonly (FilterTree | null | undefined)[]
): ReadonlySet<string> {
  const withholds = withheldOnBoard(runtime, engine);
  const definition = knownPanelDefinition(panelId, runtime, engine);
  const named = <T extends object>(given: T): T =>
    definition ? underCurrentNames(definition, given) : given;
  const shown = new Set(
    runtime.fields.filter(each => !withholds(each)).map(each => each.name),
  );
  const wires = shownBoards(runtime).flatMap(board =>
    panelsOf(board)
      .filter(isViewPanel)
      .filter(panel => panel.id === panelId)
      .flatMap(bindingsOf)
      .map(({ dashboardField, panelField }) => ({
        dashboardField,
        ...named({ field: panelField }),
      })),
  );
  const handed = runtime.handOver?.(panelId) ?? null;
  const present = new Set(
    [handed?.scopeFilter, handed?.filter]
      .flatMap(outerLeaves)
      .map(leaf => stableFingerprint(named(leaf))),
  );
  const isMarked = withholdsAnywhere(engine);
  return new Set(
    trees
      .flatMap(outerLeaves)
      .filter(leaf => {
        if (holdsNothing(leaf.value)) return false;
        const now = named(leaf);
        const from = wires.filter(wire => wire.field === now.field);
        return !(
          from.every(wire => shown.has(wire.dashboardField)) &&
          (!isMarked ||
            (from.length > 0 && present.has(stableFingerprint(now))))
        );
      })
      .map(leaf => leaf.field),
  );
}

/**
 * The question an analysis panel's answer ran as, and the fields the board
 * withholds a value on there: by the scope in force, and by the one the answer
 * ran under, which it outlives until another answers.
 */
export function answerOnPanel(
  { runtime, engine }: DashboardSurfaceBinding,
  panelId: string,
  panel: AnalysisViewRuntime,
): BoardAnswer | undefined {
  const { result } = panel.getSnapshot();
  if (!result) return undefined;
  const { config, own } = result;
  // The view's own conditions are on no wire, which is read as withheld.
  const owned = new Set(outerLeaves(own.filter).map(stableFingerprint));
  const ranUnder = outerLeaves(config.filter).filter(
    leaf => !owned.has(stableFingerprint(leaf)),
  );
  return {
    config,
    withheld: withheldOnPanel(runtime, engine, panelId, panel.scopeFilter, {
      op: 'and',
      children: ranUnder,
    }),
  };
}

/**
 * Returns panel fields whose board-withheld values would become visible if the
 * panel were opened outside the dashboard.
 */
export function shownOffBoard(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  panelId: string,
  ...handed: readonly (FilterTree | null | undefined)[]
): readonly string[] {
  const definition = knownPanelDefinition(panelId, runtime, engine);
  if (!definition) return [];
  const withholds = withheldPaths(definition);
  return [...withheldOnPanel(runtime, engine, panelId, ...handed)].filter(
    name => !withholds(name),
  );
}

/** Projects dashboard filter values with hidden filters masked to `[REDACTED]` or `null`. */
export function maskBoardFilterValues(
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

/** Projects a dashboard cross-filter or brush outcome without leaking withheld filter options/defaults. */
export function maskCrossFilterOutcome(
  outcome: CrossFilterOutcome,
  withholds: Withholds,
): ToolJsonValue {
  if (outcome.kind === 'none' || !withholds(outcome.filter)) {
    return toToolJson(outcome);
  }
  const filter: Partial<typeof outcome.filter> = { ...outcome.filter };
  delete filter.options;
  delete filter.default;
  return toToolJson({ ...outcome, filter });
}

/** Whether dashboard filter `name` hides its value from the assistant. */
export function hidesFilter(
  name: string,
  runtime: DashboardSurfaceBinding['runtime'],
  engine: DashboardSurfaceBinding['engine'],
): boolean {
  const field = runtime.fields.find(entry => entry.name === name);
  return field !== undefined && withheldOnBoard(runtime, engine)(field);
}

/** Refuses opening a dashboard panel when doing so would expose a board-withheld filter value. */
export function openedPanelRefusal(
  { runtime, engine }: DashboardSurfaceBinding,
  panelId: string,
): ToolJsonObject | undefined {
  const handed = runtime.handOver?.(panelId) ?? null;
  const shown = shownOffBoard(
    runtime,
    engine,
    panelId,
    handed?.scopeFilter,
    handed?.filter,
    runtime.panelRuntime?.(panelId)?.scopeFilter,
  );
  return shown.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `Panel "${panelId}" runs under a withheld dashboard filter on ${formatBoundedList(shown)}, whose value the opened view of "${runtime.panelDefinition?.(panelId)?.id ?? ''}" would show.`,
        {
          hint: 'Ask the user to open the panel in the interface, or clear the filter first.',
        },
      );
}

function heldOf(
  name: string,
  board: DashboardViewConfig,
  filters: DashboardRuntimeState['filters'],
): 'clearable' | 'kept' | null {
  const field = filtersOf(board).find(each => each.name === name);
  if (
    !holdsNothing(field?.options) ||
    leavesIn(board.fixed, at => at === name).length > 0
  ) {
    return 'kept';
  }
  // A default is the user's to clear: a tool gives none to a filter that
  // hides its value (`hiddenDefaultRefusal`).
  if (!holdsNothing(field?.default)) return 'kept';
  return holdsNothing(filters.values[name]) ? null : 'clearable';
}

function saidOf(
  name: string,
  board: DashboardViewConfig,
  runtime: DashboardRuntime,
  engine: ViewEngine,
) {
  const field = filtersOf(board).find(each => each.name === name);
  const own = field ? ownWithheldReason(field, engine) : null;
  const wires = wiresOf(
    name,
    board,
    panel => resolvePanelDefinition(panel, runtime, engine),
    panelTimeField(runtime),
  );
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
            (isMarked || awaitsPanelDefinition(wire.panel, runtime, engine))),
      ),
    ],
  };
}

const UNDO_MAY_DROP_WIRE = new Set([
  'addPanel',
  'duplicatePanel',
  'bindPanel',
  'replacePanelView',
  'referToSaved',
  'addFilter',
  'retypeFilter',
  'removeFilter',
  'removeFixed',
  'setFilterDefault',
  'setFilterOptions',
]);

const REDO_MAY_DROP_WIRE = new Set([
  'removePanel',
  'removeTab',
  'bindPanel',
  'unbindPanels',
  'replacePanelView',
  'referToSaved',
  'addFilter',
  'retypeFilter',
  'removeFilter',
]);

function lostWireError(
  name: string,
  {
    panelId,
    isRead,
  }: { readonly panelId: string | null; readonly isRead: boolean },
  {
    isGone,
    canClear,
  }: { readonly isGone: boolean; readonly canClear: boolean },
): ToolJsonObject {
  const holds = `Dashboard filter "${name}" holds a value`;
  const unread = isGone ? 'cannot be read' : 'cannot be read yet';
  const said =
    panelId === null
      ? `${holds} that is withheld by what the filter declares`
      : isRead
        ? `${holds}, and is wired in panel "${panelId}" to a withheld field`
        : `${holds}, and its wire in panel "${panelId}" ${unread}`;
  return toolError(
    'forbidden',
    `${said}: after this edit nothing would say whether the value may be shown.`,
    {
      hint: [
        ...(isRead || isGone
          ? []
          : [
              'Read the board again with view_inspect once the panel has loaded.',
            ]),
        canClear
          ? 'Clear the filter first (set_filter with filterValue: null), or ask the user to make this change in the interface.'
          : 'Ask the user to make this change in the interface.',
      ].join(' '),
    },
  );
}

/** The refusal for the first filter that holds a value and has a speaking wire. */
function anySpeakingRefusal(
  { runtime, engine }: DashboardSurfaceBinding,
  before: DashboardRuntimeState,
): ToolJsonObject | undefined {
  for (const field of filtersOf(before.draft)) {
    const held = heldOf(field.name, before.draft, before.filters);
    if (!held) continue;
    const speaking = saidOf(field.name, before.draft, runtime, engine)
      .speaking[0];
    if (!speaking) continue;
    const isGone = before.panels.some(
      ({ id, issues }) =>
        id === speaking.panelId &&
        issues.some(found => found.code === 'dashboard.panel.unavailable'),
    );
    return lostWireError(field.name, speaking, {
      isGone,
      canClear: held === 'clearable',
    });
  }
  return undefined;
}

/**
 * Refuses a dashboard draft edit that would detach the last withheld or
 * unreadable wire of a filter while that filter still holds a value, default,
 * or fixed scope condition.
 */
export function lostWireRefusal(
  binding: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
): ToolJsonObject | undefined {
  const { runtime, engine } = binding;
  const before = runtime.getSnapshot();
  if (action === 'undo' || action === 'redo') {
    const step = action === 'undo' ? before.history.undo : before.history.redo;
    const risky = action === 'undo' ? UNDO_MAY_DROP_WIRE : REDO_MAY_DROP_WIRE;
    if (!step || !risky.has(step.command)) return undefined;
    return anySpeakingRefusal(binding, before);
  }

  const nextDraft = predictEdit(before.draft, action, args, {
    definitionOf: panel => resolvePanelDefinition(panel, runtime, engine),
    timeOf: panelTimeField(runtime),
    saved:
      before.saved?.config.kind === 'dashboard' ? before.saved.config : null,
  });
  if (nextDraft === 'unknown') return anySpeakingRefusal(binding, before);
  if (nextDraft === before.draft) return undefined;
  const nextFilters = valuesAfter(before, nextDraft);
  const names = new Set([
    ...filtersOf(before.draft).map(field => field.name),
    ...leavesIn(before.draft.fixed, () => true).map(leaf => leaf.field),
  ]);
  for (const name of names) {
    const hadHeld = heldOf(name, before.draft, before.filters);
    const staysHeld = heldOf(name, nextDraft, nextFilters);
    if (!hadHeld || !staysHeld) continue;
    const was = saidOf(name, before.draft, runtime, engine);
    const left = saidOf(name, nextDraft, runtime, engine);
    const lost = was.speaking.find(wire => !left.keys.has(wire.key));
    if (!lost || left.isWithheld) continue;
    const isGone = before.panels.some(
      ({ id, issues }) =>
        id === lost.panelId &&
        issues.some(found => found.code === 'dashboard.panel.unavailable'),
    );
    return lostWireError(name, lost, {
      isGone,
      canClear: staysHeld === 'clearable',
    });
  }
  return undefined;
}
