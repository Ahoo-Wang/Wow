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
 * `view_inspect` says of a view that it is the default as it is stored, and of
 * a total that it is approximate only where the source counted no further.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

const ROWS = Array.from({ length: 4 }, (_, at) => ({
  id: `o${at}`,
  warehouse: 'CN',
  amount: at,
}));

async function surface(
  kind: 'record' | 'analysis' = 'record',
  change: (memory: ViewSource) => Partial<ViewSource> = () => ({}),
) {
  const memory = memorySource(ROWS);
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition({
          views: [
            { id: 'all', title: 'All', config: recordConfig() },
            { id: 'count', title: 'Count', config: analysisConfig() },
          ],
        }),
        source: { ...memory, ...change(memory) },
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open(
    `system:orders:${kind === 'record' ? 'all' : 'count'}`,
  )) as RecordViewRuntime;
  const listed = await engine.list('orders');
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind,
    targetId: 'view',
    surfaceRole: 'workbench',
    engine,
    runtime,
    listViews: () => listed.items,
  } as unknown as Parameters<typeof registry.registerSurface>[0]);
  runtime.apply();
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().query.status).not.toBe('loading'),
  );
  const inspect = async (args: ToolJsonObject = {}) =>
    (await createViewEngineTools({ registry })
      .find(tool => tool.name === 'view_inspect')!
      .execute(
        { targetId: 'view', ...args },
        {
          signal: new AbortController().signal,
        },
      )) as ToolJsonObject;
  const defaults = async () =>
    ((await inspect()).views as readonly ToolJsonObject[]).map(
      ({ id, isDefault }) => [id, isDefault],
    );
  return { engine, runtime, inspect, defaults };
}

describe('the default view, as view_inspect lists it (#10463)', () => {
  it('is the one that is stored, and no other', async () => {
    const { engine, defaults } = await surface();
    expect(await defaults()).toEqual([
      ['system:orders:all', false],
      ['system:orders:count', false],
    ]);
    await engine.setDefault('orders', 'system:orders:count');
    expect(await defaults()).toEqual([
      ['system:orders:all', false],
      ['system:orders:count', true],
    ]);
  });

  it.each([['record'], ['analysis']] as const)(
    'is left out where it cannot be read, and the answer says so, beside its own warnings: %s',
    async kind => {
      const { engine, inspect } = await surface(kind, () => ({
        paged: () => Promise.reject(new Error('down')),
        aggregate: () => Promise.reject(new Error('down')),
      }));
      vi.spyOn(engine, 'preferences').mockRejectedValue(
        new Error('the store says no'),
      );
      const out = await inspect();
      for (const view of out.views as readonly ToolJsonObject[])
        expect(view).not.toHaveProperty('isDefault');
      expect(out.warnings).toEqual([
        expect.stringContaining('query failed'),
        expect.stringContaining('default view could not be read'),
      ]);
      expect(JSON.stringify(out)).not.toContain('the store says no');
    },
  );

  it('is not asked for when no view is listed', async () => {
    const { engine, inspect } = await surface();
    const read = vi.spyOn(engine, 'preferences');
    expect((await inspect({ include: ['data'] })).views).toBeUndefined();
    expect(read).not.toHaveBeenCalled();
  });
});

describe('the total of a table, as view_inspect says it (#10504)', () => {
  const pagedWith =
    (facts: object) =>
    (memory: ViewSource): Partial<ViewSource> => ({
      paged: async (query, options) => {
        const { list } = await memory.paged!(query, options);
        return { list, ...facts } as never;
      },
    });

  it.each<[string, object, unknown, boolean]>([
    ['an exact total', { total: 4, exact: true }, 4, true],
    ['a total the source says nothing of', { total: 4 }, 4, false],
    ['a lower bound', { total: 4, exact: false }, 4, false],
    ['no total', { exact: false }, null, false],
  ])('%s', async (_n, facts, total, exact) => {
    const { inspect } = await surface('record', pagedWith(facts));
    const out = await inspect();
    expect(out.query).toMatchObject({ paging: { total, exact } });
    const warned = JSON.stringify(out.warnings ?? []).includes('approximate');
    expect(warned).toBe(total !== null && !exact);
  });

  it('treats unknown exactness (exact omitted with no counted pages) as non-exact and emits approximate warning', async () => {
    const { runtime, inspect } = await surface('record');
    const baseSnap = runtime.getSnapshot();
    const recordData = baseSnap.result!.data;
    if (recordData.kind !== 'record') throw new Error('expected record data');
    vi.spyOn(runtime, 'getSnapshot').mockReturnValue({
      ...baseSnap,
      result: {
        ...baseSnap.result!,
        data: {
          ...recordData,
          view: {
            ...recordData.view,
            paging: {
              mode: 'paged',
              index: 1,
              size: 30,
              total: 4,
              hasNext: true,
            },
          },
        },
      },
    });

    const out = await inspect();
    expect(out.query).toMatchObject({
      paging: { total: 4, exact: false, pages: null },
    });
    expect(JSON.stringify(out.warnings ?? [])).toContain('approximate');
  });
});
