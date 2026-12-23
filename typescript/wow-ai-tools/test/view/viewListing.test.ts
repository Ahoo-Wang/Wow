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
 * that could not be read, and a list that was cut (#10460).
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type ViewInstance,
  type ViewStore,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

const saved = (id: string): ViewInstance => ({
  id,
  definitionId: 'orders',
  title: id,
  scope: 'shared',
  revision: '1',
  config: recordConfig(),
});

async function setup({
  more = [],
  instances = [],
  maxListedViews,
  isDown = false,
  state,
}: {
  more?: readonly string[];
  instances?: ViewInstance[];
  maxListedViews?: number;
  isDown?: boolean;
  state?: object;
} = {}) {
  const store: ViewStore = new MemoryViewStore({ instances });
  if (isDown)
    vi.spyOn(store, 'list').mockRejectedValue(
      new Error('no route to 10.0.0.7'),
    );
  const engine = new ViewEngine({
    resources: ['orders', ...more].map(id => ({
      definition: ordersDefinition({ id }),
      source: memorySource([]),
    })),
    store,
    ...(maxListedViews === undefined ? {} : { limits: { maxListedViews } }),
  });
  const runtime = await engine.open('system:orders:all');
  const listed = await engine.list('orders');
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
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
  const tools = createViewEngineTools({ registry });
  return async (name: string, args: ToolJsonObject) =>
    (await tools
      .find(tool => tool.name === name)!
      .execute(args, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
}

const VIEWS = { action: 'list', scope: 'views' };

describe('catalog_discover, scope views', () => {
  it('says nothing of a list that is whole', async () => {
    const run = await setup({ instances: [saved('mine')] });
    const out = await run('catalog_discover', VIEWS);
    expect(out.views).toHaveLength(2);
    expect(out).not.toHaveProperty('viewListing');
    expect(out).not.toHaveProperty('warnings');
  });

  it('names the definitions it did not ask', async () => {
    const run = await setup({ more: ['b', 'c', 'd', 'e', 'f', 'g'] });
    const out = await run('catalog_discover', VIEWS);
    expect(out.viewListing).toEqual({ notAsked: ['f', 'g'] });
    expect(out.warnings).toEqual([expect.stringContaining('of f, g were not')]);
    const one = await run('catalog_discover', { ...VIEWS, definitionId: 'g' });
    expect(one).not.toHaveProperty('viewListing');
  });

  it('says that the store could not be read, by its code and not its words', async () => {
    const run = await setup({ isDown: true, more: ['b'] });
    const out = await run('catalog_discover', VIEWS);
    expect(out.views).toHaveLength(2);
    expect(out.viewListing).toMatchObject({
      failed: [{ definitionId: 'orders' }, { definitionId: 'b' }],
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
    });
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
    expect(out.warnings).toEqual([expect.stringContaining('cut at 1')]);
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
      'was cut at 7',
    ],
    [
      'a list still being read',
      { status: 'loading', error: null },
      { loading: ['orders'] },
      'still being read',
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
