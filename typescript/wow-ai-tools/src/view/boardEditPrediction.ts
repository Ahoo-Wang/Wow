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
 * What a tool's draft edit of a board leaves of its wires and filter values,
 * predicted without touching the board, for the check that no edit takes off
 * what says a filter's value is withheld.
 */

import type { ToolJsonObject } from '../core/contract.js';
import type {
  DashboardField,
  DashboardPanel,
  DashboardRuntimeState,
  DashboardViewConfig,
  DashboardViewPanel,
  DataViewDefinition,
  FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import {
  DASHBOARD_FILTER_TYPES,
  filterTypeOf,
  filtersOf,
  isViewPanel,
  panelsOf,
  panelTab,
  withTimeBindings,
} from '@ahoo-wang/wow-view-engine/spi';
import { isRecordObject } from './text.js';

const FILTER_TYPE_KIND: Readonly<Record<string, DashboardField['kind']>> = {
  date: 'datetime',
  text: 'string',
  id: 'reference',
  number: 'number',
  boolean: 'boolean',
  search: 'search',
};

/** Edits of a board that take no wire off, by `action` or `action:op`. */
const KEEPS_WIRES: ReadonlySet<string> = new Set([
  'enter_edit',
  'exit_edit',
  'set_width',
  'add_panel',
  'duplicate_panel',
  'manage_tab:add',
  'manage_tab:rename',
  'manage_tab:move',
  'manage_filter:rename',
  'manage_filter:update',
]);

/** Edits that may take a wire off, each predicted by `predictNextDraft`. */
const MOVES_WIRES: ReadonlySet<string> = new Set([
  'remove_panel',
  'manage_filter:add',
  'update_panel',
  'manage_tab:remove',
  'manage_filter:retype',
  'manage_filter:bind',
  'manage_filter:unbind',
  'manage_filter:remove',
]);

const TAB_OPS: ReadonlySet<string> = new Set([
  'add',
  'rename',
  'move',
  'remove',
]);
const FILTER_TYPES: ReadonlySet<string> = new Set(DASHBOARD_FILTER_TYPES);
const FILTER_OPS: ReadonlySet<string> = new Set([
  'add',
  'rename',
  'retype',
  'update',
  'bind',
  'unbind',
  'remove',
]);

/**
 * Whether the edit's handler refuses it for its arguments before it touches
 * the board (`controlDashboardDraft.ts`): no spec, an op it does not know,
 * a filter op without a name. Such an edit moves no wire.
 */
function rejectedByHandler(action: string, args: ToolJsonObject): boolean {
  const filled = (value: unknown): boolean =>
    typeof value === 'string' && value.trim() !== '';
  if (action === 'remove_panel') {
    return typeof args.panelId !== 'string' || args.panelId === '';
  }
  if (action !== 'manage_tab' && action !== 'manage_filter') return false;
  const spec = action === 'manage_tab' ? args.tabSpec : args.filterSpec;
  if (!isRecordObject(spec) || typeof spec.op !== 'string') return true;
  if (action === 'manage_tab') {
    return (
      !TAB_OPS.has(spec.op) ||
      (spec.op !== 'add' &&
        (typeof spec.tabId !== 'string' || spec.tabId === ''))
    );
  }
  const typed = (type: unknown): boolean =>
    typeof type === 'string' && FILTER_TYPES.has(type);
  if (!FILTER_OPS.has(spec.op)) return true;
  if (spec.op === 'add') return spec.type !== undefined && !typed(spec.type);
  if (typeof spec.name !== 'string' || spec.name === '') return true;
  if (spec.op === 'retype') return !typed(spec.type);
  if (spec.op === 'bind') {
    return !filled(spec.panelId) || !filled(spec.panelField);
  }
  if (spec.op === 'unbind') return !filled(spec.panelId);
  return false;
}

function editKey(action: string, args: ToolJsonObject): string {
  const spec =
    action === 'manage_tab'
      ? args.tabSpec
      : action === 'manage_filter'
        ? args.filterSpec
        : undefined;
  if (spec === undefined) return action;
  return `${action}:${isRecordObject(spec) && typeof spec.op === 'string' ? spec.op : ''}`;
}

/** How the board an edit leaves is read, as the engine reads it. */
export interface BoardReading {
  /** The definition of a panel's data, where it is known. */
  readonly definitionOf: (
    panel: DashboardViewPanel,
  ) => DataViewDefinition | null;
  /** The field the time filter reaches a panel at on its own (`panelTimeField`). */
  readonly timeOf: (
    panel: DashboardViewPanel,
    definition: DataViewDefinition | null,
  ) => FieldDefinition | null | undefined;
  /** The saved board a revert goes back to. */
  readonly saved: DashboardViewConfig | null;
}

/**
 * The board an edit leaves: unchanged where it is listed as taking no wire
 * off, predicted where it is listed as moving one, and unknown otherwise, so
 * an edit nobody listed is judged as if it could take any wire off.
 */
export function predictEdit(
  draft: DashboardViewConfig,
  action: string,
  args: ToolJsonObject,
  reading: BoardReading,
): DashboardViewConfig | 'unknown' {
  if (rejectedByHandler(action, args)) return draft;
  // A revert leaves the board as saved, as the engine reads it.
  if (action === 'revert') return reading.saved ?? 'unknown';
  const key = editKey(action, args);
  if (KEEPS_WIRES.has(key)) return draft;
  if (!MOVES_WIRES.has(key)) return 'unknown';
  const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
  if (action === 'update_panel' && typeof spec?.instanceId !== 'string') {
    return draft;
  }
  if (leftAsItIs(draft, action, args, reading.definitionOf)) return draft;
  const next = predictNextDraft(draft, action, args);
  if (next === null) return 'unknown';
  // The time filter's own wires, read again as the engine reads every board
  // it commits: a second date filter takes them all off, a new view its own.
  return next === draft
    ? draft
    : withTimeBindings(next, panel =>
        reading.timeOf(panel, reading.definitionOf(panel)),
      );
}

/**
 * Whether the engine leaves the board as it is for this filter edit
 * (`retypeFilter`, `bindPanel`): a filter given the type it has, or bound to
 * a field its panel's data lacks or holds in another type.
 */
function leftAsItIs(
  draft: DashboardViewConfig,
  action: string,
  args: ToolJsonObject,
  definitionOf: (panel: DashboardViewPanel) => DataViewDefinition | null,
): boolean {
  const spec = isRecordObject(args.filterSpec) ? args.filterSpec : null;
  if (action !== 'manage_filter' || !spec) return false;
  const filter = filtersOf(draft).find(field => field.name === spec.name);
  if (!filter) return false;
  if (spec.op === 'retype') return filterTypeOf(filter.kind) === spec.type;
  if (spec.op !== 'bind') return false;
  const panel = panelsOf(draft).find(entry => entry.id === spec.panelId);
  const definition = panel && isViewPanel(panel) ? definitionOf(panel) : null;
  if (!definition) return false;
  const target = definition.fields.find(
    field => field.name === spec.panelField,
  );
  if (!target) return true;
  const type = filterTypeOf(filter.kind);
  return type === null
    ? filter.kind !== target.kind
    : type !== filterTypeOf(target.kind);
}

/**
 * Purely predicts the post-edit draft config for wire-affecting dashboard
 * edits without mutating the live runtime.
 */
/** The well-formed panels of a stored board: an empty entry holds no wire. */
function panelsIn(draft: DashboardViewConfig): DashboardPanel[] {
  return panelsOf(draft).filter((panel): panel is DashboardPanel =>
    isRecordObject(panel),
  );
}

function predictNextDraft(
  draft: DashboardViewConfig,
  action: string,
  args: ToolJsonObject,
): DashboardViewConfig | null {
  if (action === 'remove_panel' && typeof args.panelId === 'string') {
    return {
      ...draft,
      panels: panelsIn(draft).filter(panel => panel.id !== args.panelId),
    };
  }
  if (action === 'manage_tab') {
    const spec = isRecordObject(args.tabSpec) ? args.tabSpec : null;
    if (spec?.op === 'remove' && typeof spec.tabId === 'string') {
      return {
        ...draft,
        tabs: draft.tabs.filter(tab => tab.id !== spec.tabId),
        panels: panelsIn(draft).filter(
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
        panels: panelsIn(draft).map(panel => {
          if (panel.id !== args.panelId || !isViewPanel(panel)) return panel;
          const updated: DashboardViewPanel = {
            id: panel.id,
            kind: 'view',
            layout: panel.layout,
            // A wire made from the old view goes with it, as in the engine.
            bindings: panel.bindings.filter(wire => wire.derived !== true),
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
      // Only its type counts here: a second date filter unwires the first.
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
      // A panel unwired by hand from a date filter reads whole from then on.
      const dated =
        filterTypeOf(
          filtersOf(draft).find(field => field.name === name)?.kind,
        ) === 'date';
      return {
        ...draft,
        panels: panelsIn(draft).map(panel =>
          panel.id === spec.panelId &&
          isViewPanel(panel) &&
          panel.bindings.some(b => b.dashboardField === name)
            ? {
                ...panel,
                bindings: panel.bindings.filter(b => b.dashboardField !== name),
                ...(dated ? { ignoresTime: true as const } : {}),
              }
            : panel,
        ),
      };
    }
    if (
      spec.op === 'bind' &&
      typeof spec.panelId === 'string' &&
      typeof spec.panelField === 'string'
    ) {
      const panelField = spec.panelField;
      return {
        ...draft,
        panels: panelsIn(draft).map(panel =>
          panel.id === spec.panelId && isViewPanel(panel)
            ? {
                ...panel,
                bindings: [
                  ...panel.bindings.filter(b => b.dashboardField !== name),
                  { dashboardField: name, panelField },
                ],
              }
            : panel,
        ),
      };
    }
    if (spec.op === 'retype' && typeof spec.type === 'string') {
      const kind = FILTER_TYPE_KIND[spec.type] ?? 'string';
      return {
        ...draft,
        fields: filtersOf(draft).map(field => {
          if (field.name !== name) return field;
          const updated: DashboardField = { ...field, kind };
          delete updated.options;
          delete updated.default;
          delete updated.remote;
          return updated;
        }),
        panels: panelsIn(draft).map(panel =>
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
        fields: filtersOf(draft).filter(field => field.name !== name),
        panels: panelsIn(draft).map(panel =>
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

/**
 * The filter values `next` holds: none for a filter it no longer has, whose
 * value goes with it.
 */
export function valuesAfter(
  before: DashboardRuntimeState,
  next: DashboardViewConfig,
): DashboardRuntimeState['filters'] {
  const names = new Set(filtersOf(next).map(field => field.name));
  return {
    ...before.filters,
    values: Object.fromEntries(
      Object.entries(before.filters.values).filter(([name]) => names.has(name)),
    ),
  };
}
