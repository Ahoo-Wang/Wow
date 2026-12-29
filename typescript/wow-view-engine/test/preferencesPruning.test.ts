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
 * Confirmed-deletion `lastTabs` cleanup on preference writes (management.md):
 * deleting a view through this engine does not write preferences immediately;
 * the next preference write (`reorder`, `setDefault`, `setAutoRun`, or
 * `rememberTab`) prunes ONLY `lastTabs` entries for views confirmed deleted by
 * this engine in the current session. List responses never erase `lastTabs`,
 * so views moving audience between split list queries, lagging/rebuilding
 * snapshots, truncated lists, and `system:` views declared by other frontend
 * builds are always preserved.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type RuntimeLimits,
  type ViewInstance,
  type ViewPreferences,
} from '../src/index.js';
import {
  dashboardConfig,
  deferred,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

function board(
  id: string,
  title = id,
  scope: ViewInstance['scope'] = 'personal',
): ViewInstance {
  return {
    id,
    definitionId: 'overview',
    title,
    scope,
    revision: '1',
    config: dashboardConfig({
      tabs: [
        { id: 'overview', title: 'Overview' },
        { id: 'detail', title: 'Detail' },
      ],
      panels: [],
    }),
  };
}

function makeEngine(
  store: MemoryViewStore,
  limits?: Partial<RuntimeLimits>,
  declaredViews: {
    id: string;
    title: string;
    config: ViewInstance['config'];
  }[] = [{ id: 'summary', title: 'Summary', config: board('summary').config }],
): ViewEngine {
  return new ViewEngine({
    resources: resourcesOf([overviewDefinition({ views: declaredViews })], () =>
      testSource(),
    ),
    store,
    environment: testEnvironment().environment,
    ...(limits === undefined ? {} : { limits }),
  });
}

function setup({
  instances = [board('board-1'), board('board-2')],
  preferences = {
    order: [],
    defaultInstanceId: null,
    lastTabs: {
      'board-1': 'detail',
      'board-2': 'overview',
    },
    revision: '1',
  } as ViewPreferences,
  limits,
  pageSize,
  declaredViews,
}: {
  instances?: ViewInstance[];
  preferences?: ViewPreferences;
  limits?: Partial<RuntimeLimits>;
  pageSize?: number;
  declaredViews?: {
    id: string;
    title: string;
    config: ViewInstance['config'];
  }[];
} = {}) {
  const store = new MemoryViewStore({
    instances,
    preferences: { overview: preferences },
    ...(pageSize === undefined ? {} : { pageSize }),
  });
  const engine = makeEngine(store, limits, declaredViews);
  return { store, engine };
}

describe('confirmed-deletion lastTabs pruning on preference writes', () => {
  it('prunes a deleted view on reorder, setDefault, setAutoRun, and rememberTab without writing on delete', async () => {
    // 1. reorder
    const r = setup();
    await r.engine.delete('board-1');
    expect((await r.store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'overview',
    });
    const reordered = await r.engine.reorder('overview', ['board-2']);
    expect(reordered.lastTabs).toEqual({ 'board-2': 'overview' });
    expect((await r.store.getPreferences('overview')).lastTabs).toEqual({
      'board-2': 'overview',
    });

    // 2. setDefault omits lastTabs completely when the sole entry was deleted
    const d = setup({
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: { 'board-1': 'detail' },
        revision: '1',
      },
    });
    await d.engine.delete('board-1');
    const defaulted = await d.engine.setDefault('overview', 'board-2');
    expect(defaulted.lastTabs).toBeUndefined();
    expect((await d.store.getPreferences('overview')).lastTabs).toBeUndefined();

    // 3. setAutoRun keeps live views and declared system views while pruning deleted views
    const a = setup({
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: {
          'system:overview:summary': 'detail',
          'board-1': 'detail',
          'board-2': 'overview',
        },
        revision: '1',
      },
    });
    await a.engine.delete('board-1');
    const autoRun = await a.engine.setAutoRun('overview', false);
    expect(autoRun.lastTabs).toEqual({
      'system:overview:summary': 'detail',
      'board-2': 'overview',
    });

    // 4. rememberTab prunes deleted views while recording the active board
    const t = setup();
    await t.engine.delete('board-1');
    await t.engine.rememberTab('overview', 'board-2', 'detail');
    expect((await t.store.getPreferences('overview')).lastTabs).toEqual({
      'board-2': 'detail',
    });
  });

  it('never prunes a live view that moves from personal to shared between split list queries (F1)', async () => {
    const store = new MemoryViewStore({
      instances: [
        board('board-x', 'X', 'personal'),
        board('board-y', 'Y', 'personal'),
      ],
      preferences: {
        overview: {
          order: [],
          defaultInstanceId: null,
          lastTabs: { 'board-x': 'detail', 'board-y': 'detail' },
          revision: '1',
        },
      },
    });
    const engine = makeEngine(store);
    await engine.preferences('overview');

    // Simulate WowViewStore.list split across two requests (shared, then personal):
    // between page 1 (shared: empty) and page 2 (personal), board-x is shared elsewhere,
    // so neither page returns board-x even though board-x is still live.
    let call = 0;
    vi.spyOn(store, 'list').mockImplementation(async () => {
      call += 1;
      if (call === 1) {
        await store.changeAudience('board-x', 'shared', '1', {
          requestId: 'other-device-share',
        });
        return { items: [], nextCursor: 'personal-page' };
      }
      return {
        items: [
          {
            id: 'board-y',
            definitionId: 'overview',
            title: 'Y',
            scope: 'personal',
            kind: 'dashboard',
            revision: '1',
          },
        ],
        nextCursor: null,
      };
    });

    const listing = await engine.list('overview');
    expect(listing.cut).toBeUndefined();
    expect(listing.failed).toBeNull();

    await engine.setAutoRun('overview', false);
    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-x': 'detail',
      'board-y': 'detail',
    });
  });

  it('never prunes an entry when open or rememberTab runs while a list is in flight (F1)', async () => {
    const { store, engine } = setup({
      instances: [board('board-1'), board('board-2')],
      preferences: {
        overview: {
          order: [],
          defaultInstanceId: null,
          lastTabs: { 'board-1': 'detail', 'board-2': 'overview' },
          revision: '1',
        },
      }.overview,
    });
    await engine.preferences('overview');

    const gate = deferred<void>();
    const started = deferred<void>();
    vi.spyOn(store, 'list').mockImplementationOnce(async () => {
      started.resolve();
      await gate.promise;
      return {
        items: [
          {
            id: 'board-1',
            definitionId: 'overview',
            title: 'board-1',
            scope: 'personal',
            kind: 'dashboard',
            revision: '1',
          },
        ],
        nextCursor: null,
      };
    });

    const listing = engine.list('overview');
    await started.promise;
    const opened = await engine.open('board-2');
    await engine.rememberTab('overview', 'board-2', 'detail');
    gate.resolve();
    await listing;

    await engine.setAutoRun('overview', false);
    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'detail',
    });
    engine.close(opened);
  });

  it('never prunes undeclared system: views from another frontend build (F2)', async () => {
    const { store, engine } = setup({
      instances: [board('board-1')],
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: {
          'system:overview:other-build-board': 'detail',
          'board-1': 'detail',
        },
        revision: '1',
      },
      declaredViews: [],
    });

    await engine.preferences('overview');
    await engine.list('overview');
    await engine.setAutoRun('overview', false);
    await engine.setDefault('overview', 'board-1');
    await engine.reorder('overview', ['board-1']);

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'system:overview:other-build-board': 'detail',
      'board-1': 'detail',
    });
  });

  it('allows reorder, setDefault, and setAutoRun to prune a deleted view alongside a legacy-invalid live lastTabs entry (F3)', async () => {
    const longTab = 't'.repeat(257);
    for (const op of ['reorder', 'setDefault', 'setAutoRun'] as const) {
      const { store, engine } = setup({
        instances: [board('live'), board('dead')],
        preferences: {
          order: ['live'],
          defaultInstanceId: null,
          lastTabs: { live: longTab, dead: 'overview' },
          revision: '1',
        },
      });
      await engine.delete('dead');

      if (op === 'reorder') await engine.reorder('overview', ['live']);
      else if (op === 'setDefault') await engine.setDefault('overview', 'live');
      else await engine.setAutoRun('overview', false);

      expect((await store.getPreferences('overview')).lastTabs, op).toEqual({
        live: longTab,
      });
    }
  });

  it('clears confirmed-deletion tracking on forgetCaller so the next caller keeps its tabs', async () => {
    const { store, engine } = setup();
    await engine.delete('board-1');
    engine.forgetCaller();

    await engine.setDefault('overview', 'board-2');
    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'overview',
    });
  });
});
