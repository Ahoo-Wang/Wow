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
 * A list of saved views says what it lacks: definitions not asked, a store
 * that could not be read, a list that was cut, and views past the limit of
 * the answer (#10460).
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type ViewInstance,
  type ViewPermissions,
  type ViewStore,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

const saved = (id: string, definitionId = 'orders'): ViewInstance => ({
  id,
  definitionId,
  title: id,
  scope: 'shared',
  revision: '1',
  config: recordConfig(),
});

async function setup({
  more = [],
  broken = [],
  instances = [],
  maxListedViews,
  isDown = false,
  state,
  maxOutputBytes,
  permissions,
  missing,
}: {
  more?: readonly string[];
  /** Definitions before the sound ones whose source nobody registered. */
  broken?: readonly string[];
  instances?: ViewInstance[];
  maxListedViews?: number;
  isDown?: boolean;
  state?: object;
  maxOutputBytes?: number;
  permissions?: (definitionId: string) => ViewPermissions;
  /** The services that gave the host no list of their datasets. */
  missing?: readonly string[];
} = {}) {
  const store: ViewStore = new MemoryViewStore({
    instances,
    ...(permissions ? { permissions } : {}),
  });
  if (isDown)
    vi.spyOn(store, 'list').mockRejectedValue(
      new Error('no route to 10.0.0.7'),
    );
  const engine = new ViewEngine({
    resources: [...broken, 'orders', ...more].map(id => ({
      ...(broken.includes(id)
        ? { definition: ordersDefinition({ id, source: 'nowhere' }) }
        : { definition: ordersDefinition({ id }), source: memorySource([]) }),
    })),
    store,
    ...(maxListedViews === undefined ? {} : { limits: { maxListedViews } }),
  });
  const runtime = await engine.open('system:orders:all');
  const listed = await engine.list('orders');
  const registry = createViewToolRegistry();
  registry.setHostContext({
    engine,
    ...(missing
      ? { listDatasets: () => Promise.resolve({ datasets: [], missing }) }
      : {}),
  });
  registry.registerSurface({
    kind: 'record',
    targetId: 'view',
    surfaceRole: 'workbench',
    engine,
    runtime,
    listViews: () => listed.items,
    ...(state ? { viewListState: () => state } : {}),
    switchView: () =>
      Promise.resolve({ ok: false, blockedBy: 'not_found', message: 'none' }),
  } as unknown as Parameters<typeof registry.registerSurface>[0]);
  const tools = createViewEngineTools({
    registry,
    ...(maxOutputBytes === undefined ? {} : { maxOutputBytes }),
  });
  return async (
    name: string,
    args: ToolJsonObject,
    signal = new AbortController().signal,
  ) =>
    (await tools
      .find(tool => tool.name === name)!
      .execute(args, { signal })) as ToolJsonObject;
}

const VIEWS = { action: 'list', scope: 'views' };
const many = (count: number, definitionId?: string) =>
  Array.from({ length: count }, (_, i) =>
    saved(`${definitionId ?? 'mine'}-${i}`, definitionId),
  );

describe('catalog_discover, scope views', () => {
  it('says nothing of a list that is whole', async () => {
    const run = await setup({ instances: [saved('mine')] });
    const out = await run('catalog_discover', VIEWS);
    expect(out.views).toHaveLength(2);
    expect(out).not.toHaveProperty('viewListing');
    expect(out).not.toHaveProperty('warnings');
  });

  it('says it beside what the list of datasets lacks, whatever the budget cuts', async () => {
    const run = await setup({
      isDown: true,
      missing: ['ordering'],
      maxOutputBytes: 400,
    });
    const out = await run('catalog_discover', {
      action: 'list',
      scope: 'all',
      definitionId: 'orders',
    });
    expect(out.outputTruncated).toBe(true);
    expect(out.warnings).toEqual([
      expect.stringContaining('"ordering" gave no listing'),
      expect.stringContaining('views of orders could not be read'),
    ]);
  });

  it('names the definitions it did not ask', async () => {
    const run = await setup({ more: ['b', 'c', 'd', 'e', 'f', 'g'] });
    const out = await run('catalog_discover', VIEWS);
    expect(out.viewListing).toEqual({
      notAsked: { count: 2, first: ['f', 'g'] },
    });
    expect(out.warnings).toEqual([expect.stringContaining('of f, g were not')]);
    const one = await run('catalog_discover', { ...VIEWS, definitionId: 'g' });
    expect(one).not.toHaveProperty('viewListing');
  });

  it('counts the definitions it did not ask, and leaves the bytes to the views', async () => {
    const run = await setup({
      more: Array.from({ length: 700 }, (_, i) => `a-service.definition-${i}`),
      instances: many(40),
    });
    const out = await run('catalog_discover', VIEWS);
    expect(out).toMatchObject({
      outputTruncated: false,
      viewListing: {
        notAsked: {
          count: 696,
          first: Array.from(
            { length: 10 },
            (_, i) => `a-service.definition-${i + 4}`,
          ),
        },
      },
    });
    expect(out.views).toHaveLength(30);
    expect(out.warnings).toContainEqual(expect.stringContaining('+686 more'));
  });

  it('counts the views past the limit of the answer, of each definition', async () => {
    const run = await setup({
      more: ['b', 'c'],
      instances: [...many(40), ...many(3, 'b')],
    });
    // Each definition declares one view beside the saved ones.
    const out = await run('catalog_discover', VIEWS);
    expect(out.views).toHaveLength(30);
    expect(out.viewListing).toEqual({
      beyondLimit: [
        { definitionId: 'orders', found: 41 },
        { definitionId: 'b', found: 4 },
        { definitionId: 'c', found: 1 },
      ],
    });
    expect(out.warnings).toEqual([
      expect.stringContaining('orders (41 found), b (4 found), c (1 found)'),
    ]);

    // Only what the keyword matches counts, and a list that just fits is whole.
    const some = await run('catalog_discover', {
      ...VIEWS,
      keyword: 'mine-3',
      limit: 11,
    });
    expect(some.views).toHaveLength(11);
    expect(some).not.toHaveProperty('viewListing');
    const all = await run('catalog_discover', { ...VIEWS, limit: 46 });
    expect(all.views).toHaveLength(46);
    expect(all).not.toHaveProperty('viewListing');
  });

  it('says that the store could not be read, by its code and not its words', async () => {
    const run = await setup({ isDown: true, more: ['b'] });
    const out = await run('catalog_discover', VIEWS);
    expect(out.views).toHaveLength(2);
    expect(out.viewListing).toEqual({
      failed: ['orders', 'b'].map(definitionId => ({
        definitionId,
        code: 'view.list.failed',
      })),
    });
    expect(out.warnings).toEqual([
      expect.stringContaining('of orders could not be read'),
      expect.stringContaining('of b could not be read'),
    ]);
    expect(JSON.stringify(out)).not.toContain('10.0.0.7');
  });

  it('says so of a definition past the limit of the answer, too', async () => {
    const run = await setup({ isDown: true, more: ['b'] });
    const out = await run('catalog_discover', { ...VIEWS, limit: 1 });
    expect(out.views).toHaveLength(1);
    expect(out.viewListing).toMatchObject({
      failed: [{ definitionId: 'orders' }, { definitionId: 'b' }],
      beyondLimit: [{ definitionId: 'b', found: 1 }],
    });
  });

  it('lists the sound definitions beside one that is refused', async () => {
    const run = await setup({ broken: ['a'], instances: [saved('mine')] });
    const out = await run('catalog_discover', VIEWS);
    expect(out.ok).toBe(true);
    expect((out.views as ToolJsonObject[]).map(view => view.id)).toEqual([
      'system:orders:all',
      'mine',
    ]);
    expect(out.viewListing).toEqual({
      failed: [{ definitionId: 'a', code: 'view.definition.invalid' }],
    });
  });

  it('says that a definition is not known, rather than that it has no views', async () => {
    // A host's store may know the permissions of its own definitions alone.
    const run = await setup({
      permissions: id => {
        throw new Error(`No permissions of ${id}.`);
      },
    });
    const out = await run('catalog_discover', { ...VIEWS, definitionId: 'x' });
    expect(out.views).toEqual([]);
    expect(out.viewListing).toEqual({
      failed: [{ definitionId: 'x', code: 'view.definition.not-found' }],
    });
  });

  it('names no failed list where the call was called off', async () => {
    const run = await setup();
    const calledOff = new AbortController();
    const listing = vi
      .spyOn(MemoryViewStore.prototype, 'list')
      .mockImplementation(() => {
        calledOff.abort();
        return Promise.reject(new Error('called off'));
      });
    const out = await run('catalog_discover', VIEWS, calledOff.signal);
    listing.mockRestore();
    expect(out).toMatchObject({ ok: false, message: 'called off' });
    expect(out).not.toHaveProperty('viewListing');
  });

  it('keeps each warning where the views are cut to the byte limit', async () => {
    const run = await setup({
      isDown: true,
      more: ['b', 'c', 'd'],
      maxOutputBytes: 900,
    });
    const out = await run('catalog_discover', VIEWS);
    expect(out.outputTruncated).toBe(true);
    expect(out.warnings).toHaveLength(4);
  });

  it('says where the list was cut', async () => {
    const run = await setup({
      instances: [saved('a'), saved('b')],
      maxListedViews: 1,
    });
    const out = await run('catalog_discover', VIEWS);
    expect(out.viewListing).toEqual({
      cut: [{ definitionId: 'orders', at: 1 }],
    });
    expect(out.warnings).toEqual([
      expect.stringContaining('saved views of orders stopped at 1:'),
    ]);
  });

  it('does not take what was read for what the answer holds', async () => {
    const run = await setup({ instances: many(60), maxListedViews: 50 });
    const out = await run('catalog_discover', VIEWS);
    expect(out.views).toHaveLength(30);
    expect(out.viewListing).toEqual({
      cut: [{ definitionId: 'orders', at: 50 }],
      beyondLimit: [{ definitionId: 'orders', found: 51 }],
    });
    expect(out.warnings).toEqual([
      expect.stringContaining('saved views of orders stopped at 50:'),
      expect.stringContaining('orders (51 found)'),
    ]);
  });
});

describe('the views of an open surface', () => {
  it.each<[string, object, object, string]>([
    [
      'a store that could not be read',
      { status: 'error', error: { code: 'view.list.failed' } },
      { failed: [{ definitionId: 'orders', code: 'view.list.failed' }] },
      'could not be read (view.list.failed)',
    ],
    [
      'a list that was cut',
      { status: 'success', error: null, cut: 7 },
      { cut: [{ definitionId: 'orders', at: 7 }] },
      'stopped at 7:',
    ],
    [
      'a list still being read',
      { status: 'loading', error: null },
      { loading: ['orders'] },
      'not all read yet',
    ],
    [
      'a list a host has not asked for yet',
      { status: 'idle', error: null },
      { loading: ['orders'] },
      'not all read yet',
    ],
  ])(
    'view_inspect and a preset that is not found say: %s',
    async (_n, state, gaps, words) => {
      const run = await setup({ state });
      const inspected = await run('view_inspect', { targetId: 'view' });
      expect(inspected.viewListing).toEqual(gaps);
      expect(JSON.stringify(inspected.warnings)).toContain(words);

      const missed = await run('view_query', {
        targetId: 'view',
        presetId: 'mine',
      });
      expect(missed).toMatchObject({ code: 'not_found', viewListing: gaps });
      expect(missed.hint).toContain(words);

      const navigated = await run('view_explore', {
        targetId: 'view',
        action: 'navigate',
        navigation: { instanceId: 'mine' },
      });
      expect(navigated).toMatchObject({ code: 'refused', viewListing: gaps });
      expect(navigated.hint).toContain(words);
    },
  );

  it('say nothing where the list is whole, or is not asked for', async () => {
    const whole = await setup({ state: { status: 'success', error: null } });
    expect(
      await whole('view_inspect', { targetId: 'view' }),
    ).not.toHaveProperty('viewListing');
    const failed = await setup({
      state: { status: 'error', error: { code: 'x' } },
    });
    const out = await failed('view_inspect', {
      targetId: 'view',
      include: ['data'],
    });
    expect(out).not.toHaveProperty('viewListing');
    expect(JSON.stringify(out.warnings ?? [])).not.toContain('saved views');
  });
});
