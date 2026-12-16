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

import type { ToolSchemaObject, WowTool } from '@ahoo-wang/wow-client/dsl';
import type {
  AggregationDateUnitName,
  FilterValue,
  RecordData,
  TextWords,
} from '../model/index.js';
import type { DashboardSurfaceBinding, ViewToolRegistry } from './types.js';
import { handleDraftEdit } from './controlDashboardDraft.js';
import {
  buildTextResolver,
  isRecordObject,
  resolveJsonText,
  toolError,
  toToolJsonObject,
} from './text.js';
import { resolveSurfaceOrError } from './wait.js';

const READ_ACTIONS = new Set([
  'show_tab',
  'set_filter',
  'clear_filters',
  'set_time_grouping',
  'cross_filter',
  'brush_span',
  'refresh',
  'refresh_panel',
  'open_panel',
]);

/** In-memory draft authoring actions accepted by `dashboard_control`. */
export const DASHBOARD_EDIT_ACTIONS = [
  'enter_edit',
  'exit_edit',
  'add_panel',
  'update_panel',
  'remove_panel',
  'duplicate_panel',
  'manage_tab',
  'manage_filter',
  'set_width',
  'undo',
  'redo',
  'revert',
] as const;

const EDIT_ACTIONS: ReadonlySet<string> = new Set(DASHBOARD_EDIT_ACTIONS);

function buildSchema(allowEdit: boolean): ToolSchemaObject {
  const actions = allowEdit
    ? [...READ_ACTIONS, ...EDIT_ACTIONS]
    : [...READ_ACTIONS];
  return {
    type: 'object',
    additionalProperties: false,
    required: ['action'],
    properties: {
      targetId: { type: 'string' },
      action: { type: 'string', enum: actions },
      tabId: { type: 'string' },
      panelId: { type: 'string' },
      filterName: { type: 'string' },
      filterValue: {},
      timeUnit: {
        type: ['string', 'null'],
        enum: [
          'year',
          'quarter',
          'month',
          'week',
          'day',
          'hour',
          'minute',
          'second',
          null,
        ],
      },
      row: { type: 'object' },
      throughRow: { type: 'object' },
      ...(allowEdit
        ? {
            panelSpec: {
              type: 'object',
              description:
                'Panel payload. For add_panel, kind is required: "view" (requires instanceId or owned), "heading"/"markdown" (requires content), "image" (requires safe src; optional alt, fit, href), or "links" (requires items: [{ label, href, description? }]). For update_panel, provide one or more updatable fields.',
              properties: {
                kind: {
                  type: 'string',
                  enum: ['view', 'heading', 'markdown', 'image', 'links'],
                },
                title: { type: 'string' },
                instanceId: { type: 'string' },
                owned: {
                  type: 'object',
                  properties: {
                    definitionId: { type: 'string' },
                    config: { type: 'object' },
                  },
                },
                content: { type: 'string' },
                src: { type: 'string' },
                alt: { type: ['string', 'null'] },
                fit: {
                  type: ['string', 'null'],
                  enum: ['contain', 'cover', null],
                },
                href: { type: ['string', 'null'] },
                items: {
                  type: 'array',
                  items: {
                    type: 'object',
                    properties: {
                      label: { type: 'string' },
                      href: { type: 'string' },
                      description: { type: 'string' },
                    },
                  },
                },
                tabId: { type: 'string' },
                layout: {
                  type: 'object',
                  properties: {
                    x: { type: 'integer', minimum: 0 },
                    y: { type: 'integer', minimum: 0 },
                    w: { type: 'integer', minimum: 1, maximum: 24 },
                    h: { type: 'integer', minimum: 1 },
                    fixedHeight: { type: 'boolean' },
                  },
                },
                presentation: { type: ['object', 'null'] },
                click: { type: ['object', 'null'] },
              },
            },
            tabSpec: {
              type: 'object',
              additionalProperties: false,
              properties: {
                op: {
                  type: 'string',
                  enum: ['add', 'rename', 'move', 'remove'],
                },
                tabId: { type: 'string' },
                title: { type: 'string', maxLength: 80 },
                toIndex: { type: 'integer', minimum: 0 },
              },
            },
            filterSpec: {
              type: 'object',
              additionalProperties: false,
              properties: {
                op: {
                  type: 'string',
                  enum: [
                    'add',
                    'rename',
                    'retype',
                    'update',
                    'bind',
                    'unbind',
                    'remove',
                  ],
                },
                name: { type: 'string' },
                label: { type: 'string' },
                type: {
                  type: 'string',
                  enum: ['date', 'text', 'id', 'number', 'boolean', 'search'],
                },
                panelId: { type: 'string' },
                panelField: { type: 'string' },
                defaultValue: {},
                required: { type: 'boolean' },
                multiple: { type: 'boolean' },
              },
            },
            width: { type: 'string', enum: ['fixed', 'full'] },
          }
        : {}),
    },
  };
}

export interface ControlDashboardDeps {
  readonly registry: ViewToolRegistry;
  readonly allowDraftEdit: boolean;
  readonly textWords?: TextWords;
}

function handleSetTimeGrouping(
  runtime: DashboardSurfaceBinding['runtime'],
  args: Readonly<Record<string, unknown>>,
): ReturnType<typeof toToolJsonObject> {
  if (
    args.timeUnit !== null &&
    (typeof args.timeUnit !== 'string' || args.timeUnit.trim() === '')
  ) {
    return toolError(
      'invalid_arguments',
      'action="set_time_grouping" requires timeUnit (a valid unit or null to reset to default).',
    );
  }
  const grouping = runtime.getSnapshot().applied.timeGrouping;
  if (!grouping) {
    return toolError(
      'unsupported',
      'This dashboard does not declare time grouping.',
    );
  }
  if (runtime.holdsTimeGrouping?.() === true) {
    return toolError(
      'forbidden',
      'Dashboard time grouping is locked by the host and cannot be modified.',
    );
  }
  if (args.timeUnit === null) {
    runtime.setGroupingUnit(grouping.default);
    return toToolJsonObject({
      ok: true,
      action: 'set_time_grouping',
      currentUnit: runtime.getSnapshot().filters.unit ?? null,
    });
  }
  if (!(grouping.units as readonly string[]).includes(args.timeUnit)) {
    return toolError(
      'validation_failed',
      `Time grouping unit "${args.timeUnit}" is not supported by this dashboard. Allowed units: ${grouping.units.join(', ')}.`,
      { allowedUnits: [...grouping.units] },
    );
  }
  runtime.setGroupingUnit(args.timeUnit as AggregationDateUnitName);
  return toToolJsonObject({
    ok: true,
    action: 'set_time_grouping',
    currentUnit: runtime.getSnapshot().filters.unit ?? null,
  });
}

/** Creates the `dashboard_control` tool covering reading mode and optional zero-persistence draft authoring. */
export function createDashboardControlTool(
  deps: ControlDashboardDeps,
): WowTool {
  return {
    name: 'dashboard_control',
    title: 'Control Dashboard',
    description: deps.allowDraftEdit
      ? 'Control dashboard tabs, global filters (respecting fixed/held locks), time grouping, cross-filtering, refreshes, and in-memory draft layout/panel authoring without persisting to storage.'
      : 'Read-only dashboard control for tabs, global filters (respecting fixed/held locks), time grouping, cross-filtering, refreshes, and opening panels in workbench.',
    domain: 'view',
    safety: deps.allowDraftEdit ? 'draft' : 'read',
    parameters: buildSchema(deps.allowDraftEdit),
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Dashboard control was aborted.');
      }
      const action = typeof args.action === 'string' ? args.action : '';
      const targetId =
        typeof args.targetId === 'string' ? args.targetId : undefined;
      const resolved = resolveSurfaceOrError(deps.registry, targetId, [
        'dashboard',
      ]);
      if (!resolved.ok) return resolved.error;
      const binding = resolved.entry.binding as DashboardSurfaceBinding;
      const runtime = binding.runtime;
      const hostWords = deps.registry.getHostContext().textWords;
      const resolver = buildTextResolver(
        binding.textWords ?? deps.textWords,
        hostWords,
        binding.engine,
      );

      if (EDIT_ACTIONS.has(action)) {
        if (!deps.allowDraftEdit || binding.editable === false) {
          return toolError(
            'forbidden',
            `Draft editing action "${action}" is not allowed on this dashboard.`,
          );
        }
        return resolveJsonText(
          handleDraftEdit(binding, action, args),
          resolver,
        );
      }

      if (action === 'show_tab') {
        const tabId = typeof args.tabId === 'string' ? args.tabId : null;
        runtime.showTab(tabId);
        return toToolJsonObject({
          ok: true,
          action,
          activeTabId: runtime.getSnapshot().tab,
        });
      }

      if (action === 'set_filter') {
        const name = typeof args.filterName === 'string' ? args.filterName : '';
        if (!name) {
          return toolError(
            'invalid_arguments',
            'action="set_filter" requires filterName.',
          );
        }
        const value = (
          args.filterValue === undefined ? null : args.filterValue
        ) as FilterValue | null;
        const issues = runtime.setFilterValue(name, value);
        if (issues.length > 0) {
          const held = issues.some(
            found => found.code === 'dashboard.filter.held',
          );
          return toolError(
            held ? 'forbidden' : 'validation_failed',
            held
              ? `Dashboard filter "${name}" is locked by the host and cannot be modified.`
              : `Dashboard filter "${name}" rejected the value.`,
            {
              issues: issues.map(found => ({
                severity: found.severity,
                code: found.code,
                path: found.path.join('.'),
              })),
            },
          );
        }
        return toToolJsonObject({
          ok: true,
          action,
          filterName: name,
          value: runtime.getSnapshot().filters.values[name] ?? null,
        });
      }

      if (action === 'clear_filters') {
        runtime.clearFilters();
        return toToolJsonObject({
          ok: true,
          action,
          filters: runtime.getSnapshot().filters.values,
        });
      }

      if (action === 'set_time_grouping') {
        return handleSetTimeGrouping(runtime, args);
      }

      if (action === 'cross_filter') {
        const panelId = typeof args.panelId === 'string' ? args.panelId : '';
        const row = isRecordObject(args.row) ? (args.row as RecordData) : null;
        if (!panelId || !row) {
          return toolError(
            'invalid_arguments',
            'action="cross_filter" requires panelId and row.',
          );
        }
        const outcome = runtime.crossFilter(panelId, row);
        return toToolJsonObject({ ok: true, action, panelId, outcome });
      }

      if (action === 'brush_span') {
        const panelId = typeof args.panelId === 'string' ? args.panelId : '';
        const filterName =
          typeof args.filterName === 'string' ? args.filterName : '';
        const row = isRecordObject(args.row) ? (args.row as RecordData) : null;
        const throughRow = isRecordObject(args.throughRow)
          ? (args.throughRow as RecordData)
          : null;
        if (!panelId || !filterName || !row || !throughRow) {
          return toolError(
            'invalid_arguments',
            'action="brush_span" requires panelId, filterName, row, and throughRow.',
          );
        }
        const outcome = runtime.pressSpan(panelId, filterName, row, throughRow);
        return toToolJsonObject({
          ok: true,
          action,
          panelId,
          filterName,
          outcome,
        });
      }

      if (action === 'refresh') {
        runtime.refresh();
        return toToolJsonObject({ ok: true, action });
      }

      if (action === 'refresh_panel') {
        const panelId = typeof args.panelId === 'string' ? args.panelId : '';
        if (!panelId) {
          return toolError(
            'invalid_arguments',
            'action="refresh_panel" requires panelId.',
          );
        }
        runtime.refreshPanel(panelId);
        return toToolJsonObject({ ok: true, action, panelId });
      }

      if (action === 'open_panel') {
        const panelId = typeof args.panelId === 'string' ? args.panelId : '';
        if (!panelId) {
          return toolError(
            'invalid_arguments',
            'action="open_panel" requires panelId.',
          );
        }
        if (!binding.openPanelInWorkbench) {
          return toolError(
            'unsupported',
            'This dashboard surface does not expose openPanelInWorkbench.',
          );
        }
        const opened = await binding.openPanelInWorkbench(panelId);
        return opened
          ? toToolJsonObject({ ok: true, action, panelId })
          : toolError(
              'not_found',
              `Could not open panel "${panelId}" in workbench.`,
            );
      }

      return toolError(
        'invalid_arguments',
        `Unsupported dashboard_control action "${action}".`,
      );
    },
  };
}
