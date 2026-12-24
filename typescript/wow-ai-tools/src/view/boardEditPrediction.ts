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
  DashboardFilterType,
  DashboardPanel,
  DashboardRuntimeState,
  DashboardViewConfig,
  DashboardViewPanel,
  DataViewDefinition,
  FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import {
  addFilter,
  bindPanel,
  DASHBOARD_FILTER_TYPES,
  filtersOf,
  isViewPanel,
  type PanelFields,
  panelsOf,
  removeFilter,
  removePanel,
  removeTab,
  replacePanelView,
  retypeFilter,
  unbindPanels,
  withTimeBindings,
} from '@ahoo-wang/wow-view-engine/spi';
import { currentPath } from './definitionFields.js';
import { isRecordObject } from './text.js';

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
 * off, predicted through the view engine's own board-edit functions where it
 * may move one, and `'unknown'` otherwise so an unlisted edit is judged as if
 * it could take any wire off.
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
  let next: DashboardViewConfig;
  switch (key) {
    case 'remove_panel':
      next = removePanel(draft, args.panelId as string);
      break;
    case 'update_panel': {
      const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
      if (typeof spec?.instanceId !== 'string') return draft;
      if (typeof args.panelId !== 'string' || args.panelId === '') return draft;
      next = replacePanelView(draft, args.panelId, spec.instanceId);
      break;
    }
    case 'manage_tab:remove': {
      const spec = args.tabSpec as ToolJsonObject;
      next = removeTab(draft, spec.tabId as string);
      break;
    }
    case 'manage_filter:add': {
      const spec = args.filterSpec as ToolJsonObject;
      const type = (
        typeof spec.type === 'string' ? spec.type : 'text'
      ) as DashboardFilterType;
      const label =
        typeof spec.label === 'string'
          ? spec.label
          : typeof spec.name === 'string'
            ? spec.name
            : 'Filter';
      next = addFilter(draft, { type, label })?.config ?? draft;
      break;
    }
    case 'manage_filter:retype': {
      const spec = args.filterSpec as ToolJsonObject;
      next = retypeFilter(
        draft,
        spec.name as string,
        spec.type as DashboardFilterType,
      );
      break;
    }
    case 'manage_filter:remove': {
      const spec = args.filterSpec as ToolJsonObject;
      next = removeFilter(draft, spec.name as string);
      break;
    }
    case 'manage_filter:unbind': {
      const spec = args.filterSpec as ToolJsonObject;
      next = unbindPanels(
        draft,
        spec.name as string,
        [spec.panelId as string],
        {
          byHand: true,
        },
      );
      break;
    }
    case 'manage_filter:bind': {
      const spec = args.filterSpec as ToolJsonObject;
      const name = spec.name as string;
      const panelId = spec.panelId as string;
      const panelField = spec.panelField as string;
      // `bindPanel` answers unchanged when a panel's fields are unknown; here
      // that has to be `'unknown'` so a wire on an unreadable panel is kept.
      const target = panelsOf(draft).find(
        entry => isViewPanel(entry) && entry.id === panelId,
      );
      const definition =
        target && isViewPanel(target)
          ? reading.definitionOf(target)
          : undefined;
      if (
        filtersOf(draft).some(field => field.name === name) &&
        definition === null
      ) {
        return 'unknown';
      }
      // The board may take the field by the name it had, too.
      const path = definition
        ? currentPath(definition, panelField)
        : panelField;
      const fieldsOf: PanelFields = panel =>
        isViewPanel(panel as DashboardPanel)
          ? (reading.definitionOf(panel as DashboardViewPanel)?.fields ?? null)
          : null;
      next = bindPanel(draft, name, panelId, path, fieldsOf).config;
      break;
    }
    default:
      return 'unknown';
  }
  // The time filter's own wires, read again as the engine reads every board
  // it commits: a second date filter takes them all off, a new view its own.
  return next === draft
    ? draft
    : withTimeBindings(next, panel =>
        reading.timeOf(panel, reading.definitionOf(panel)),
      );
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
