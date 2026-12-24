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

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type ViewInstance,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createViewQueryTool } from '../../src/view/queryView.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

const CTX: ToolCallContext = { signal: new AbortController().signal };

async function runQuery(
  tool: ReturnType<typeof createViewQueryTool>,
  args: ToolJsonObject,
): Promise<ToolJsonObject> {
  return (await tool.execute(args, CTX)) as ToolJsonObject;
}

function twoLaneDef(): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: base.fields.map(field =>
      field.name === 'status'
        ? {
            ...field,
            kind: 'enum' as const,
            options: [
              { value: 'NEW', label: 'New' },
              { value: 'PAID', label: 'Paid' },
            ],
          }
        : field,
    ),
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table', 'card', 'kanban'],
    },
  });
}

async function openTwoLaneKanban() {
  const rows = [
    { id: 'n-1', warehouse: 'CN', status: 'NEW', amount: 10 },
    { id: 'p-1', warehouse: 'CN', status: 'PAID', amount: 20 },
    { id: 'p-2', warehouse: 'CN', status: 'PAID', amount: 30 },
    { id: 'p-3', warehouse: 'CN', status: 'PAID', amount: 40 },
  ];
  const source = memorySource(rows);
  const pagedSpy = vi.spyOn(source, 'paged');
  const def = twoLaneDef();
  const instance: ViewInstance = {
    id: 'kanban-1',
    definitionId: def.id,
    title: 'Orders kanban',
    scope: 'personal',
    revision: '1',
    config: recordConfig({
      layout: 'kanban',
      pageSize: 2,
      kanban: { lane: 'status' },
    }),
  };
  const engine = new ViewEngine({
    resources: [{ definition: def, source }],
    store: new MemoryViewStore({ instances: [instance] }),
  });
  const runtime = await engine.open(instance.id);
  if (runtime.kind !== 'record') throw new Error('expected record runtime');
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().query.status).toBe('success'),
  );

  // Load page 2 on the second lane (PAID) and select a card on it.
  const data = runtime.getSnapshot().result?.data;
  if (!data || data.kind !== 'record' || !data.view.lanes)
    throw new Error('expected kanban lanes');
  const paidLane = data.view.lanes[1]!;
  runtime.loadLane(paidLane.id);
  await vi.waitFor(() => {
    const current = runtime.getSnapshot().result?.data;
    expect(
      current?.kind === 'record'
        ? current.view.lanes?.[1]?.rows.map(r => r.key)
        : [],
    ).toEqual(['p-1', 'p-2', 'p-3']);
  });
  runtime.select(['p-3']);

  const registry = createViewToolRegistry();
  registry.registerSurface({
    targetId: 'rec-kanban',
    kind: 'record',
    surfaceRole: 'workbench',
    engine,
    runtime,
  });
  const tool = createViewQueryTool({ registry });
  return { tool, runtime, pagedSpy };
}

describe('view_query refuses record.page index/cursor under a kanban (#10505)', () => {
  it.each<[string, ToolJsonObject]>([
    ['page index 2', { index: 2 }],
    ['page cursor', { cursor: 'c-2' }],
  ])(
    'refuses %s without hanging or dropping loaded lane cards and selection',
    async (_label, page) => {
      const { tool, runtime, pagedSpy } = await openTwoLaneKanban();
      const callsBefore = pagedSpy.mock.calls.length;

      const out = await runQuery(tool, {
        targetId: 'rec-kanban',
        record: { page },
      });

      expect(out.ok).toBe(false);
      expect(out.code).toBe('invalid_arguments');
      expect(String(out.message)).toContain('record.kanban.loadMoreLaneId');
      expect(pagedSpy.mock.calls.length).toBe(callsBefore);

      const data = runtime.getSnapshot().result?.data;
      expect(data?.kind).toBe('record');
      if (data?.kind === 'record') {
        expect(data.view.lanes?.[0]?.rows.map(r => r.key)).toEqual(['n-1']);
        expect(data.view.lanes?.[1]?.rows.map(r => r.key)).toEqual([
          'p-1',
          'p-2',
          'p-3',
        ]);
      }
      expect(runtime.getSnapshot().selection).toEqual(['p-3']);
      runtime.dispose();
    },
  );

  it('does not hang or drop loaded lane cards and selection when page index 1 is passed on a kanban', async () => {
    const { tool, runtime, pagedSpy } = await openTwoLaneKanban();
    const callsBefore = pagedSpy.mock.calls.length;

    const out = await runQuery(tool, {
      targetId: 'rec-kanban',
      record: { page: { index: 1 } },
    });

    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(pagedSpy.mock.calls.length).toBe(callsBefore);
    const data = runtime.getSnapshot().result?.data;
    expect(data?.kind).toBe('record');
    if (data?.kind === 'record') {
      expect(data.view.lanes?.[0]?.rows.map(r => r.key)).toEqual(['n-1']);
      expect(data.view.lanes?.[1]?.rows.map(r => r.key)).toEqual([
        'p-1',
        'p-2',
        'p-3',
      ]);
    }
    expect(runtime.getSnapshot().selection).toEqual(['p-3']);
    runtime.dispose();
  });

  it('refuses page index 2 when reset would restore a kanban layout without reverting or querying', async () => {
    const rows = [
      { id: 'n-1', warehouse: 'CN', status: 'NEW', amount: 10 },
      { id: 'p-1', warehouse: 'CN', status: 'PAID', amount: 20 },
      { id: 'p-2', warehouse: 'CN', status: 'PAID', amount: 30 },
      { id: 'p-3', warehouse: 'CN', status: 'PAID', amount: 40 },
    ];
    const source = memorySource(rows);
    const pagedSpy = vi.spyOn(source, 'paged');
    const def = twoLaneDef();
    const instance: ViewInstance = {
      id: 'kanban-reset',
      definitionId: def.id,
      title: 'Orders kanban',
      scope: 'personal',
      revision: '1',
      config: recordConfig({
        layout: 'kanban',
        pageSize: 2,
        kanban: { lane: 'status' },
      }),
    };
    const engine = new ViewEngine({
      resources: [{ definition: def, source }],
      store: new MemoryViewStore({ instances: [instance] }),
    });
    const runtime = await engine.open(instance.id);
    if (runtime.kind !== 'record') throw new Error('expected record runtime');
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    runtime.edit({ layout: 'table' });
    runtime.apply();
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().applied.layout).toBe('table'),
    );

    const registry = createViewToolRegistry();
    registry.registerSurface({
      targetId: 'embed-kanban',
      kind: 'record',
      surfaceRole: 'embed',
      engine,
      runtime,
    });
    const tool = createViewQueryTool({ registry });
    const callsBefore = pagedSpy.mock.calls.length;

    const out = await runQuery(tool, {
      targetId: 'embed-kanban',
      reset: true,
      record: { page: { index: 2 } },
    });

    expect(out.ok).toBe(false);
    expect(out.code).toBe('invalid_arguments');
    expect(String(out.message)).toContain('record.kanban.loadMoreLaneId');
    expect(runtime.getSnapshot().applied.layout).toBe('table');
    expect(pagedSpy.mock.calls.length).toBe(callsBefore);
    runtime.dispose();
  });

  it('refuses page index 2 when applied layout is kanban even if an unapplied draft switched to table', async () => {
    const { tool, runtime, pagedSpy } = await openTwoLaneKanban();
    runtime.edit({ layout: 'table' });
    expect(runtime.getSnapshot().draft.layout).toBe('table');
    expect(runtime.getSnapshot().applied.layout).toBe('kanban');
    const callsBefore = pagedSpy.mock.calls.length;

    const plain = await runQuery(tool, {
      targetId: 'rec-kanban',
      record: { page: { index: 2 } },
    });
    expect(plain.ok).toBe(false);
    expect(plain.code).toBe('invalid_arguments');
    expect(String(plain.message)).toContain('record.kanban.loadMoreLaneId');
    expect(pagedSpy.mock.calls.length).toBe(callsBefore);

    const withRefresh = await runQuery(tool, {
      targetId: 'rec-kanban',
      refresh: true,
      record: { page: { index: 2 } },
    });
    expect(withRefresh.ok).toBe(false);
    expect(withRefresh.code).toBe('invalid_arguments');
    expect(String(withRefresh.message)).toContain(
      'record.kanban.loadMoreLaneId',
    );
    expect(pagedSpy.mock.calls.length).toBe(callsBefore);
    expect(runtime.getSnapshot().applied.layout).toBe('kanban');
    expect(runtime.getSnapshot().selection).toEqual(['p-3']);

    // Explicitly passing record.layout: "table" applies the switch and pages.
    const explicitSwitch = await runQuery(tool, {
      targetId: 'rec-kanban',
      record: { layout: 'table', page: { index: 2 } },
    });
    expect(explicitSwitch.ok, JSON.stringify(explicitSwitch)).toBe(true);
    expect(runtime.getSnapshot().applied.layout).toBe('table');
    runtime.dispose();
  });

  it('still allows changing record.page.size on a kanban', async () => {
    const { tool, runtime } = await openTwoLaneKanban();
    const out = await runQuery(tool, {
      targetId: 'rec-kanban',
      record: { page: { size: 3 } },
    });
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(runtime.getSnapshot().applied.pageSize).toBe(3);
    runtime.dispose();
  });

  it('still allows switching from kanban to table with a page index', async () => {
    const { tool, runtime } = await openTwoLaneKanban();
    const out = await runQuery(tool, {
      targetId: 'rec-kanban',
      record: { layout: 'table', page: { index: 2 } },
    });
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(runtime.getSnapshot().applied.layout).toBe('table');
    runtime.dispose();
  });
});
