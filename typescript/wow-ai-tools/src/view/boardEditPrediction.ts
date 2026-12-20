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
  DashboardRuntimeState,
  DashboardViewConfig,
  DashboardViewPanel,
} from '@ahoo-wang/wow-view-engine';
import {
  filtersOf,
  isViewPanel,
  panelTab,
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
  'revert',
  'manage_tab:add',
  'manage_tab:rename',
  'manage_tab:move',
  'manage_filter:add',
  'manage_filter:rename',
  'manage_filter:update',
]);

/** Edits that may take a wire off, each predicted by `predictNextDraft`. */
const MOVES_WIRES: ReadonlySet<string> = new Set([
  'remove_panel',
  'update_panel',
  'manage_tab:remove',
  'manage_filter:retype',
  'manage_filter:bind',
  'manage_filter:unbind',
  'manage_filter:remove',
]);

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

/**
 * The board an edit leaves: unchanged where it is listed as taking no wire
 * off, predicted where it is listed as moving one, and unknown otherwise, so
 * an edit nobody listed is judged as if it could take any wire off.
 */
export function predictEdit(
  draft: DashboardViewConfig,
  action: string,
  args: ToolJsonObject,
): DashboardViewConfig | 'unknown' {
  const key = editKey(action, args);
  if (KEEPS_WIRES.has(key)) return draft;
  if (!MOVES_WIRES.has(key)) return 'unknown';
  const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
  if (action === 'update_panel' && typeof spec?.instanceId !== 'string') {
    return draft;
  }
  return predictNextDraft(draft, action, args) ?? 'unknown';
}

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
    if (
      spec.op === 'bind' &&
      typeof spec.panelId === 'string' &&
      typeof spec.panelField === 'string'
    ) {
      const panelField = spec.panelField;
      return {
        ...draft,
        panels: draft.panels.map(panel =>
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
