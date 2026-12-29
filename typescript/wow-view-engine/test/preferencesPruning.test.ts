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
 * Orphaned `lastTabs` cleanup on preference writes (management.md): deleting a
 * view does not write preferences; the next preference write (`reorder`,
 * `setDefault`, `setAutoRun`, or `rememberTab`) prunes `lastTabs` entries whose
 * view id is no longer in the definition's known views — but ONLY when the
 * full (untruncated, unfailed) view list for that definition is known.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type RuntimeLimits,
  type ViewInstance,
  type ViewPreferences,
} from '../src/index.js';
import {
  dashboardConfig,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

function board(id: string, title = id): ViewInstance {
  return {
    id,
    definitionId: 'overview',
    title,
    scope: 'personal',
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

function setup({
  instances = [board('board-1'), board('board-2')],
  preferences = {
    order: [],
    defaultInstanceId: null,
    lastTabs: {
      'board-1': 'detail',
      'deleted-board': 'overview',
    },
    revision: '1',
  } as ViewPreferences,
  limits,
  pageSize,
}: {
  instances?: ViewInstance[];
  preferences?: ViewPreferences;
  limits?: Partial<RuntimeLimits>;
  pageSize?: number;
} = {}) {
  const store = new MemoryViewStore({
    instances,
    preferences: { overview: preferences },
    ...(pageSize === undefined ? {} : { pageSize }),
  });
  const engine = new ViewEngine({
    resources: resourcesOf(
      [
        overviewDefinition({
          views: [
            {
              id: 'summary',
              title: 'Summary',
              config: board('summary').config,
            },
          ],
        }),
      ],
      () => testSource(),
    ),
    store,
    environment: testEnvironment().environment,
    ...(limits === undefined ? {} : { limits }),
  });
  return { store, engine };
}

describe('orphaned lastTabs pruning on preference writes', () => {
  it('prunes orphaned lastTabs on reorder when the full view list is known', async () => {
    const { store, engine } = setup();
    await engine.list('overview');

    const written = await engine.reorder('overview', ['board-2', 'board-1']);

    expect(written.lastTabs).toEqual({ 'board-1': 'detail' });
    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
    });
  });

  it('prunes orphaned lastTabs on setDefault and omits lastTabs when all entries were orphaned', async () => {
    const { store, engine } = setup({
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: { 'deleted-1': 'overview', 'deleted-2': 'detail' },
        revision: '1',
      },
    });
    await engine.list('overview');

    const written = await engine.setDefault('overview', 'board-1');

    expect(written.lastTabs).toBeUndefined();
    expect((await store.getPreferences('overview')).lastTabs).toBeUndefined();
  });

  it('prunes orphaned lastTabs on setAutoRun while keeping declared system view tabs', async () => {
    const { store, engine } = setup({
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: {
          'system:overview:summary': 'detail',
          'board-1': 'detail',
          'deleted-board': 'overview',
        },
        revision: '1',
      },
    });
    await engine.list('overview');

    const written = await engine.setAutoRun('overview', false);

    expect(written.lastTabs).toEqual({
      'system:overview:summary': 'detail',
      'board-1': 'detail',
    });
    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'system:overview:summary': 'detail',
      'board-1': 'detail',
    });
  });

  it('prunes orphaned lastTabs on rememberTab while preserving live views and the remembered board', async () => {
    const { store, engine } = setup();
    await engine.list('overview');

    await engine.rememberTab('overview', 'board-2', 'detail');

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'detail',
    });
  });

  it('preserves the newly remembered board even if created elsewhere after the last list', async () => {
    const { store, engine } = setup();
    await engine.list('overview');
    const external = await store.create(
      {
        definitionId: 'overview',
        title: 'Created elsewhere',
        scope: 'personal',
        config: board('x').config,
      },
      { requestId: 'external-create' },
    );

    await engine.rememberTab('overview', external.id, 'detail');

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      [external.id]: 'detail',
    });
  });

  it('tracks views created and deleted through the engine after a full list', async () => {
    const { store, engine } = setup();
    await engine.list('overview');

    const draft = engine.create('overview', {
      title: 'Fresh board',
      audience: 'personal',
      config: board('fresh').config,
    });
    const created = await engine.save(draft);
    await engine.rememberTab('overview', created.id, 'detail');
    await engine.delete('board-1');

    const written = await engine.setAutoRun('overview', false);

    expect(written.lastTabs).toEqual({ [created.id]: 'detail' });
    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      [created.id]: 'detail',
    });
  });

  it('NEVER prunes lastTabs when the view list has not been loaded yet', async () => {
    const { store, engine } = setup();

    await engine.reorder('overview', ['board-1']);
    await engine.setDefault('overview', 'board-1');
    await engine.setAutoRun('overview', false);
    await engine.rememberTab('overview', 'board-2', 'detail');

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'detail',
      'deleted-board': 'overview',
    });
  });

  it('NEVER prunes lastTabs when the view list is truncated (cut)', async () => {
    const { store, engine } = setup({
      instances: [board('board-1'), board('board-2'), board('board-3')],
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: {
          'board-1': 'detail',
          'board-3': 'detail',
          'deleted-board': 'overview',
        },
        revision: '1',
      },
      limits: { maxListedViews: 2 },
      pageSize: 1,
    });

    const listing = await engine.list('overview');
    expect(listing.cut).toBe(2);

    await engine.reorder('overview', ['board-1']);
    await engine.setDefault('overview', 'board-1');
    await engine.setAutoRun('overview', false);
    await engine.rememberTab('overview', 'board-2', 'detail');

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'detail',
      'board-3': 'detail',
      'deleted-board': 'overview',
    });
  });

  it('stops pruning once a subsequent list is truncated or fails', async () => {
    const { store, engine } = setup({
      instances: [board('board-1'), board('board-2')],
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: {
          'board-1': 'detail',
          'beyond-cut': 'overview',
        },
        revision: '1',
      },
      limits: { maxListedViews: 2 },
      pageSize: 1,
    });

    // First list is full.
    expect((await engine.list('overview')).cut).toBeUndefined();

    // A third view arrives and makes the next list truncated.
    await store.create(
      {
        definitionId: 'overview',
        title: 'Third',
        scope: 'personal',
        config: board('x').config,
      },
      { requestId: 'third' },
    );
    expect((await engine.list('overview')).cut).toBe(2);

    await engine.setAutoRun('overview', false);
    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'beyond-cut': 'overview',
    });

    // And when a list fails after a previously full list, pruning is disabled too.
    const { store: failStore, engine: failEngine } = setup();
    await failEngine.list('overview');
    vi.spyOn(failStore, 'list').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'down'),
    );
    const failed = await failEngine.list('overview');
    expect(failed.failed).not.toBeNull();

    await failEngine.setDefault('overview', 'board-1');
    expect((await failStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'deleted-board': 'overview',
    });
  });

  it('clears full-list knowledge on forgetCaller so the next caller never prunes from the previous list', async () => {
    const { store, engine } = setup();
    await engine.list('overview');

    engine.forgetCaller();
    await engine.setDefault('overview', 'board-1');

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'deleted-board': 'overview',
    });
  });
});
