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
 * `predictEdit` predicts the same post-edit board config that `DashboardRuntime`
 * commits for every wire-affecting draft action (#10567).
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import type {
  DashboardField,
  DashboardRuntime,
  DashboardViewConfig,
  DashboardViewPanel,
  DataViewDefinition,
  FilterNode,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import { predictEdit } from '../../src/view/boardEditPrediction.js';
import { panelTimeField } from '../../src/view/panelTimeField.js';
import { openBoard, orders, PHONE } from './withheldOrdersFixture.js';

const panel = (
  id: string,
  wires: Record<string, string>,
  {
    view = 'system:orders:all',
    tab,
    y = 0,
  }: { view?: string; tab?: string; y?: number } = {},
) => ({
  id,
  kind: 'view' as const,
  instanceId: view,
  ...(tab === undefined ? {} : { tab }),
  bindings: Object.entries(wires).map(([panelField, dashboardField]) => ({
    dashboardField,
    panelField,
  })),
  layout: { x: 0, y, w: 6, h: 4 },
});

const text = (name: string, value?: string): DashboardField => ({
  name,
  label: name,
  kind: 'string',
  ...(value === undefined ? {} : { default: [value] }),
});

const date = (name: string): DashboardField => ({
  name,
  label: name,
  kind: 'datetime',
});

const timedOrders = (id = 'orders'): DataViewDefinition => {
  const base = orders({});
  return {
    ...base,
    id,
    timeField: 'createdAt',
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
  };
};

function readingOf(runtime: DashboardRuntime, engine: ViewEngine) {
  const before = runtime.getSnapshot();
  return {
    definitionOf: (entry: DashboardViewPanel): DataViewDefinition | null => {
      const known = runtime.panelDefinition(entry.id);
      if (known) return known;
      const byId = (id: string): DataViewDefinition | null => {
        const found = engine.definitions.get(id);
        return found?.kind === 'data' ? found : null;
      };
      if (entry.owned) return byId(entry.owned.definitionId);
      if (entry.instanceId?.startsWith('system:')) {
        const [, definitionId] = entry.instanceId.split(':');
        return definitionId ? byId(definitionId) : null;
      }
      return null;
    },
    timeOf: panelTimeField(runtime),
    saved:
      before.saved?.config.kind === 'dashboard' ? before.saved.config : null,
  };
}

const nothing = { op: 'and' as const, children: [] as FilterNode[] };

describe('predictEdit matches DashboardRuntime on every wire-moving action', () => {
  it.each<[string, Partial<DashboardViewConfig>, ToolJsonObject]>([
    [
      'remove_panel',
      {
        fields: [text('where')],
        fixed: nothing,
        panels: [
          panel('p1', { warehouse: 'where' }, { y: 0 }),
          panel('p2', { warehouse: 'where' }, { y: 4 }),
        ],
      },
      { action: 'remove_panel', panelId: 'p1' },
    ],
    [
      'update_panel (replace view)',
      {
        fields: [date('when')],
        fixed: nothing,
        panels: [panel('p1', {})],
      },
      {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { instanceId: 'system:other:all' },
      },
    ],
    [
      'manage_tab:remove (with another tab)',
      {
        tabs: [
          { id: 't1', title: 'One' },
          { id: 't2', title: 'Two' },
        ],
        fields: [text('where')],
        fixed: nothing,
        panels: [
          panel('p1', { warehouse: 'where' }, { tab: 't1' }),
          panel('p2', { warehouse: 'where' }, { tab: 't2' }),
        ],
      },
      { action: 'manage_tab', tabSpec: { op: 'remove', tabId: 't1' } },
    ],
    [
      'manage_filter:add (text)',
      {
        fields: [text('where')],
        fixed: nothing,
        panels: [panel('p1', { warehouse: 'where' })],
      },
      {
        action: 'manage_filter',
        filterSpec: { op: 'add', type: 'text', label: 'Status' },
      },
    ],
    [
      'manage_filter:add (second date unwires the first)',
      {
        fields: [date('when')],
        fixed: nothing,
        panels: [panel('p1', {})],
      },
      {
        action: 'manage_filter',
        filterSpec: { op: 'add', type: 'date', label: 'Updated' },
      },
    ],
    [
      'manage_filter:retype',
      {
        fields: [{ ...text('where', 'CN'), required: true, multiple: true }],
        fixed: nothing,
        panels: [panel('p1', { warehouse: 'where' })],
      },
      {
        action: 'manage_filter',
        filterSpec: { op: 'retype', name: 'where', type: 'number' },
      },
    ],
    [
      'manage_filter:retype (same type is a no-op)',
      {
        fields: [text('where', 'CN')],
        fixed: nothing,
        panels: [panel('p1', { warehouse: 'where' })],
      },
      {
        action: 'manage_filter',
        filterSpec: { op: 'retype', name: 'where', type: 'text' },
      },
    ],
    [
      'manage_filter:remove',
      {
        fields: [text('where')],
        fixed: nothing,
        panels: [panel('p1', { warehouse: 'where' })],
      },
      {
        action: 'manage_filter',
        filterSpec: { op: 'remove', name: 'where' },
      },
    ],
    [
      'manage_filter:bind (wires target and auto-connects peer panel)',
      {
        fields: [text('where')],
        fixed: nothing,
        panels: [panel('p1', {}), panel('p2', {})],
      },
      {
        action: 'manage_filter',
        filterSpec: {
          op: 'bind',
          name: 'where',
          panelId: 'p1',
          panelField: 'warehouse',
        },
      },
    ],
    [
      'manage_filter:unbind (text)',
      {
        fields: [text('where')],
        fixed: nothing,
        panels: [panel('p1', { warehouse: 'where' })],
      },
      {
        action: 'manage_filter',
        filterSpec: { op: 'unbind', name: 'where', panelId: 'p1' },
      },
    ],
    [
      'manage_filter:unbind (date sets ignoresTime)',
      {
        fields: [date('when')],
        fixed: nothing,
        panels: [panel('p1', {})],
      },
      {
        action: 'manage_filter',
        filterSpec: { op: 'unbind', name: 'when', panelId: 'p1' },
      },
    ],
  ])('matches runtime draft for %s', async (_label, config, args) => {
    const { engine, runtime, call } = await openBoard(
      config,
      timedOrders('orders'),
      [timedOrders('other')],
    );
    const before = runtime.getSnapshot().draft;
    const predicted = predictEdit(
      before,
      args.action as string,
      args,
      readingOf(runtime, engine),
    );
    const answer = await call('dashboard_control', args);
    expect(answer).toMatchObject({ ok: true });
    expect(predicted).toEqual(runtime.getSnapshot().draft);
  });

  it('returns "unknown" for bindPanel when the target panel fields are unknown', async () => {
    const { engine, runtime } = await openBoard({
      fields: [text('who', PHONE)],
      fixed: nothing,
      panels: [panel('p1', { contact: 'who' }, { view: 'gone' })],
    });
    const before = runtime.getSnapshot().draft;
    const predicted = predictEdit(
      before,
      'manage_filter',
      {
        action: 'manage_filter',
        filterSpec: {
          op: 'bind',
          name: 'who',
          panelId: 'p1',
          panelField: 'warehouse',
        },
      },
      readingOf(runtime, engine),
    );
    expect(predicted).toBe('unknown');
  });

  it('refuses removing the last tab as the last tab even with a withheld wire', async () => {
    const { runtime, call } = await openBoard({
      tabs: [{ id: 't1', title: 'Only' }],
      fields: [text('who', PHONE)],
      fixed: nothing,
      panels: [panel('p1', { contact: 'who' }, { tab: 't1' })],
    });
    const before = runtime.getSnapshot();
    const answer = await call('dashboard_control', {
      action: 'manage_tab',
      tabSpec: { op: 'remove', tabId: 't1' },
    });
    expect(answer).toMatchObject({
      ok: false,
      code: 'refused',
      message: expect.stringContaining('last remaining tab'),
    });
    expect(runtime.getSnapshot().draft).toBe(before.draft);
    expect(runtime.getSnapshot().history).toBe(before.history);
  });
});
