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

import type { ToolSchemaObject } from '../core/contract.js';

/** Read-only actions accepted by `dashboard_control`. */
export const DASHBOARD_READ_ACTIONS = [
  'show_tab',
  'set_filter',
  'clear_filters',
  'set_time_grouping',
  'cross_filter',
  'brush_span',
  'refresh',
  'refresh_panel',
  'open_panel',
] as const;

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

/** Builds the JSON schema for `dashboard_control` parameters. */
export function buildDashboardControlSchema(
  allowEdit: boolean,
): ToolSchemaObject {
  const actions = allowEdit
    ? [...DASHBOARD_READ_ACTIONS, ...DASHBOARD_EDIT_ACTIONS]
    : [...DASHBOARD_READ_ACTIONS];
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
                'Panel payload. For add_panel, kind is required: "view" (requires instanceId or owned), "heading"/"markdown" (requires content), "image" (requires src; optional alt, fit, href), or "links" (requires items: [{ label, href, description? }]), plus optional title or tabId; layout, presentation, and click are not accepted by add_panel — pass them to update_panel with the returned panelId. For update_panel, provide one or more updatable fields (presentation, click, and instanceId apply only to view panels; owned cannot be updated). Every URL (src, href, items[].href, click.url, and each link or image inside markdown content) must be a path inside this application or a #fragment; an absolute http(s) URL is accepted only on an origin the host allows, and the refusal names those origins.',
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
