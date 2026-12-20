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
  CrossFilterOutcome,
  DashboardField,
  DashboardRuntime,
  DashboardRuntimeState,
  DashboardViewConfig,
  DashboardViewPanel,
  FilterLeaf,
  FilterTree,
  RecordData,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import {
  bindingsOf,
  filtersOf,
  isFilterGroup,
  isFilterNode,
  isViewPanel,
  panelsOf,
  panelTab,
} from '@ahoo-wang/wow-view-engine/spi';
import { stableFingerprint } from '../core/snapshots.js';
import {
  awaitsPanelDefinition,
  hiddenFilterReason,
  ownWithheldReason,
  resolvePanelDefinition,
  shownBoards,
  wiresOf,
  withholdsAnywhere,
} from './lookupModes.js';
import { maskedOrNull } from './redact.js';
import {
  formatBoundedList,
  isRecordObject,
  toolError,
  toToolJson,
} from './text.js';
import type { DashboardSurfaceBinding } from './types.js';
import {
  holdsNothing,
  leavesIn,
  withheldPaths,
  type Withholds,
} from './withheldConditions.js';
import { maskedGroupRefusal } from './withheldToken.js';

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
 * safe to show to the assistant.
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
  const handed = runtime.handOver?.(panelId) ?? null;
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
  const definition = runtime.panelDefinition?.(panelId) ?? null;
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

/** Refuses pressing/brushing a dashboard panel row whose wired group alias is masked. */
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
  if (state?.panel.kind !== 'view' || ran?.kind !== 'analysis') {
    return undefined;
  }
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
  return holdsNothing(field?.default) && holdsNothing(filters.values[name])
    ? null
    : 'clearable';
}

function saidOf(
  name: string,
  board: DashboardViewConfig,
  runtime: DashboardRuntime,
  engine: ViewEngine,
) {
  const field = filtersOf(board).find(each => each.name === name);
  const own = field ? ownWithheldReason(field, engine) : null;
  const wires = wiresOf(name, board, panel =>
    resolvePanelDefinition(panel, runtime, engine),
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

const FILTER_TYPE_KIND: Readonly<Record<string, DashboardField['kind']>> = {
  date: 'datetime',
  text: 'string',
  id: 'reference',
  number: 'number',
  boolean: 'boolean',
  search: 'search',
};

/**
 * Purely predicts the post-edit draft config for wire-affecting dashboard
 * edits without mutating the live runtime.
 */
function predictNextDraft(
  draft: DashboardViewConfig,
  action: string,
  args: ToolJsonObject,
): DashboardViewConfig | null {
  if (action === 'remove_panel' && typeof args.panelId === 'string') {
    return {
      ...draft,
      panels: draft.panels.filter(panel => panel.id !== args.panelId),
    };
  }
  if (action === 'manage_tab') {
    const spec = isRecordObject(args.tabSpec) ? args.tabSpec : null;
    if (spec?.op === 'remove' && typeof spec.tabId === 'string') {
      return {
        ...draft,
        tabs: draft.tabs.filter(tab => tab.id !== spec.tabId),
        panels: draft.panels.filter(
          panel => panelTab(draft, panel) !== spec.tabId,
        ),
      };
    }
  }
  if (action === 'update_panel' && typeof args.panelId === 'string') {
    const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
    if (spec && typeof spec.instanceId === 'string') {
      const nextInstanceId = spec.instanceId;
      return {
        ...draft,
        panels: draft.panels.map(panel => {
          if (panel.id !== args.panelId || !isViewPanel(panel)) return panel;
          const updated: DashboardViewPanel = {
            id: panel.id,
            kind: 'view',
            layout: panel.layout,
            bindings: panel.bindings,
            ...(panel.tab !== undefined ? { tab: panel.tab } : {}),
            ...(panel.title !== undefined ? { title: panel.title } : {}),
            ...(panel.ignoresTime !== undefined
              ? { ignoresTime: panel.ignoresTime }
              : {}),
            instanceId: nextInstanceId,
          };
          return updated;
        }),
      };
    }
  }
  if (action === 'manage_filter') {
    const spec = isRecordObject(args.filterSpec) ? args.filterSpec : null;
    if (!spec || typeof spec.op !== 'string') return null;
    if (spec.op === 'add') {
      const type = typeof spec.type === 'string' ? spec.type : 'text';
      const kind = FILTER_TYPE_KIND[type] ?? 'string';
      const synthetic: DashboardField = {
        name: '__predicted_filter__',
        label: 'Filter',
        kind,
      };
      return { ...draft, fields: [...draft.fields, synthetic] };
    }
    const name = typeof spec.name === 'string' ? spec.name : '';
    if (!name) return null;
    if (spec.op === 'unbind' && typeof spec.panelId === 'string') {
      return {
        ...draft,
        panels: draft.panels.map(panel =>
          panel.id === spec.panelId && isViewPanel(panel)
            ? {
                ...panel,
                bindings: panel.bindings.filter(b => b.dashboardField !== name),
              }
            : panel,
        ),
      };
    }
    if (spec.op === 'retype' && typeof spec.type === 'string') {
      const kind = FILTER_TYPE_KIND[spec.type] ?? 'string';
      return {
        ...draft,
        fields: draft.fields.map(field => {
          if (field.name !== name) return field;
          const updated: DashboardField = { ...field, kind };
          delete updated.options;
          delete updated.default;
          delete updated.remote;
          return updated;
        }),
        panels: draft.panels.map(panel =>
          isViewPanel(panel)
            ? {
                ...panel,
                bindings: panel.bindings.filter(b => b.dashboardField !== name),
              }
            : panel,
        ),
      };
    }
    if (spec.op === 'remove') {
      return {
        ...draft,
        fields: draft.fields.filter(field => field.name !== name),
        panels: draft.panels.map(panel =>
          isViewPanel(panel)
            ? {
                ...panel,
                bindings: panel.bindings.filter(b => b.dashboardField !== name),
              }
            : panel,
        ),
      };
    }
  }
  return null;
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
          ? 'Clear the filter first (set_filter with filterValue: null, and manage_filter update with defaultValue: null), or ask the user to make this change in the interface.'
          : 'Ask the user to make this change in the interface.',
      ].join(' '),
    },
  );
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

  const nextDraft = predictNextDraft(before.draft, action, args);
  if (!nextDraft) return undefined;
  const names = new Set([
    ...filtersOf(before.draft).map(field => field.name),
    ...leavesIn(before.draft.fixed, () => true).map(leaf => leaf.field),
  ]);
  // A filter the edit removes holds no value after it.
  const kept = new Set(filtersOf(nextDraft).map(field => field.name));
  const nextFilters = {
    ...before.filters,
    values: Object.fromEntries(
      Object.entries(before.filters.values).filter(([name]) => kept.has(name)),
    ),
  };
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
