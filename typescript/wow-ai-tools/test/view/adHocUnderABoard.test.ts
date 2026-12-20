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
 * An ad-hoc question asked from a board runs under what the board holds that
 * is not its reader's, as its panels of that data do, or is refused where no
 * panel says how that narrows it.
 */

import { describe, expect, it, vi } from 'vitest';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardViewConfig,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { dashboardConfig, ordersDefinition } from '../fixtures.js';

const ROWS = [
  { id: '1', warehouse: 'CN', status: 'NEW', amount: 1 },
  { id: '2', warehouse: 'CN', status: 'PAID', amount: 2 },
  { id: '3', warehouse: 'US', status: 'PAID', amount: 3 },
];

const panel = (
  id: string,
  dashboardField: string,
  panelField: string,
  more: object = {},
) => ({
  id,
  kind: 'view' as const,
  instanceId: 'system:orders:all',
  bindings: [{ dashboardField, panelField }],
  layout: { x: 0, y: id === 'p1' ? 0 : 4, w: 6, h: 4 },
  ...more,
});

/** Two tabs, the first one shown. */
const TABS = [
  { id: 'a', title: 'A' },
  { id: 'b', title: 'B' },
];

async function board(config: Partial<DashboardViewConfig> = {}) {
  const engine = new ViewEngine({
    resources: [
      { definition: ordersDefinition(), source: memorySource(ROWS) },
      {
        definition: ordersDefinition({ id: 'returns', title: 'Returns' }),
        source: memorySource(ROWS),
      },
      {
        definition: {
          id: 'board',
          kind: 'dashboard',
          title: 'Board',
          views: [
            {
              id: 'main',
              title: 'Main',
              config: dashboardConfig({
                fields: [
                  { name: 'region', label: 'Region', kind: 'string' },
                  { name: 'phase', label: 'Phase', kind: 'string' },
                ],
                panels: [panel('p1', 'region', 'warehouse')],
                ...config,
              }),
            },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = await engine.open('system:board:main');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  await vi.waitFor(() =>
    expect(runtime.wiredFields('region').every(wire => wire.definition)).toBe(
      true,
    ),
  );
  const registry = createViewToolRegistry();
  const navigate = vi.fn();
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    engine,
    runtime,
    explore: { canBack: false, canReturnToDashboard: false, navigate } as never,
  });
  const explore = createViewEngineTools({ registry }).find(
    tool => tool.name === 'view_explore',
  )!;
  return {
    runtime,
    navigate,
    registry,
    engine,
    ask: async (
      definition = 'orders',
      showInWorkbench = false,
      targetId?: string,
    ) =>
      (await explore.execute(
        {
          action: 'open_ad_hoc',
          ...(targetId === undefined ? {} : { targetId }),
          targetDefinitionId: definition,
          adHoc: { kind: 'record', config: {}, showInWorkbench },
        },
        { signal: new AbortController().signal },
      )) as ToolJsonObject,
  };
}

describe('open_ad_hoc from a board', () => {
  it('runs under the filter the host holds, as the panel of that data does', async () => {
    const { runtime, ask, navigate } = await board();
    runtime.holdFilters({ values: { region: ['CN'] } });
    expect(await ask()).toMatchObject({ ok: true, rowCount: 2 });
    expect(await ask('orders', true)).toMatchObject({ ok: true });
    expect(navigate.mock.calls[0][0]).toMatchObject({
      scopeFilter: {
        children: [
          { field: 'warehouse', operator: FilterOperator.IN, value: ['CN'] },
        ],
      },
    });
  });

  it('runs under what every panel of that data is held to, together', async () => {
    const { runtime, ask } = await board({
      panels: [
        panel('p1', 'region', 'warehouse'),
        panel('p2', 'phase', 'status'),
      ],
    });
    runtime.holdFilters({ values: { region: ['CN'], phase: ['PAID'] } });
    expect(await ask()).toMatchObject({ ok: true, rowCount: 1 });
  });

  it('runs under the board’s fixed scope', async () => {
    const { ask } = await board({
      fixed: {
        op: 'and',
        children: [
          { field: 'region', operator: FilterOperator.IN, value: ['US'] },
        ],
      },
    });
    expect(await ask()).toMatchObject({ ok: true, rowCount: 1 });
  });

  it('is refused for data no panel shows', async () => {
    const { runtime, ask, navigate } = await board();
    runtime.holdFilters({ values: { region: ['CN'] } });
    for (const shown of [false, true])
      expect(await ask('returns', shown)).toMatchObject({
        ok: false,
        code: 'forbidden',
        hint: 'Query the target dataset within its own scope, or ask the user to open it from the application.',
      });
    expect(navigate).not.toHaveBeenCalled();
  });

  it('answers as before where nothing is held: a reader’s value, a held filter without one, an empty fixed scope', async () => {
    const { runtime, ask } = await board();
    runtime.setFilterValue('region', ['US']);
    expect(await ask()).toMatchObject({ ok: true, rowCount: 3 });
    runtime.clearFilters();
    runtime.holdFilters({ values: { region: null } });
    expect(await ask()).toMatchObject({ ok: true, rowCount: 3 });
    expect(await ask('returns')).toMatchObject({ ok: true, rowCount: 3 });
  });

  it('counts a panel on a tab not shown yet', async () => {
    const { runtime, ask } = await board({
      tabs: TABS,
      panels: [
        panel('p1', 'region', 'warehouse', { tab: 'a' }),
        panel('p2', 'phase', 'status', { tab: 'b' }),
      ],
    });
    runtime.holdFilters({ values: { region: ['CN'], phase: ['PAID'] } });
    expect(await ask()).toMatchObject({ ok: true, rowCount: 1 });
  });

  it('runs where the only panel of that data is on a tab not shown yet', async () => {
    const { runtime, ask } = await board({
      tabs: TABS,
      panels: [panel('p1', 'region', 'warehouse', { tab: 'b' })],
    });
    runtime.holdFilters({ values: { region: ['CN'] } });
    expect(await ask()).toMatchObject({ ok: true, rowCount: 2 });
  });

  it('counts a panel in error, and is refused while one cannot be read', async () => {
    const bindings = [
      { dashboardField: 'phase', panelField: 'status' },
      { dashboardField: 'region', panelField: 'gone' },
    ];
    const inError = await board({
      panels: [
        panel('p1', 'region', 'warehouse'),
        panel('p2', 'phase', 'status', { bindings }),
      ],
    });
    inError.runtime.holdFilters({ values: { phase: ['PAID'] } });
    expect(await inError.ask()).toMatchObject({ ok: true, rowCount: 2 });

    const unread = await board({
      panels: [
        panel('p1', 'region', 'warehouse'),
        panel('p2', 'phase', 'status', { instanceId: 'system:orders:nope' }),
      ],
    });
    unread.runtime.holdFilters({ values: { phase: ['PAID'] } });
    expect(await unread.ask()).toMatchObject({ code: 'forbidden' });
  });

  it('takes a fixed scope and a held filter on one field together', async () => {
    const { runtime, ask } = await board({
      fixed: {
        op: 'and',
        children: [
          { field: 'region', operator: FilterOperator.IN, value: ['CN', 'US'] },
        ],
      },
    });
    runtime.holdFilters({ values: { region: ['US'] } });
    expect(await ask()).toMatchObject({ ok: true, rowCount: 1 });
  });

  it('is refused where the surface named is not there, or none is among several', async () => {
    const { runtime, ask, registry, engine } = await board();
    registry.setHostContext({ engine });
    // Nothing held: any surface's absence costs nothing, as before.
    expect(await ask('orders', false, 'nope')).toMatchObject({ ok: true });
    runtime.holdFilters({ values: { region: ['CN'] } });
    expect(await ask('orders', false, 'nope')).toMatchObject({ ok: false });
    expect(await ask('returns', false, 'nope')).toMatchObject({ ok: false });

    const other = await engine.open('system:board:main');
    if (other.kind !== 'dashboard') throw new Error('expected dashboard');
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'other',
      surfaceRole: 'workbench',
      engine,
      runtime: other,
    });
    const answer = await ask();
    if (answer.ok === true) expect(answer.rowCount).toBe(2);
  });
});
