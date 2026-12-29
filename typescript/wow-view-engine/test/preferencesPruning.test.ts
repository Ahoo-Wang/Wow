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
 * Causal orphaned `lastTabs` cleanup on preference writes (management.md):
 * deleting a view does not write preferences; the next preference write
 * (`reorder`, `setDefault`, `setAutoRun`, or `rememberTab`) prunes ONLY
 * `lastTabs` entries causally proven gone — either deleted through this engine,
 * or already held in cached preferences before a subsequent whole (neither
 * truncated nor failed) `list()` found them absent. Entries first seen in
 * preferences read after a list started, currently open views, or anything
 * under an unloaded, truncated (`cut`), or failed list are NEVER pruned.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  isViewWriteError,
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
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

function makeEngine(
  store: MemoryViewStore,
  limits?: Partial<RuntimeLimits>,
): ViewEngine {
  return new ViewEngine({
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
  const engine = makeEngine(store, limits);
  return { store, engine };
}

describe('causal orphaned lastTabs pruning on preference writes', () => {
  it('prunes orphaned lastTabs on reorder when cached preferences precede a whole list', async () => {
    const { store, engine } = setup();
    await engine.preferences('overview');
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
    await engine.preferences('overview');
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
    await engine.preferences('overview');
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

  it('prunes orphaned lastTabs on rememberTab while preserving live views', async () => {
    const { store, engine } = setup();
    await engine.preferences('overview');
    await engine.list('overview');

    await engine.rememberTab('overview', 'board-2', 'detail');

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'detail',
    });
  });

  it('prunes a view deleted through this engine even without re-listing, and keeps newly created views', async () => {
    const { store, engine } = setup({
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: { 'board-1': 'detail' },
        revision: '1',
      },
    });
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

  it('keeps tabs of a view opened by link and remembered across subsequent preference writes (R1-1a / B3)', async () => {
    const { store, engine } = setup();
    await engine.preferences('overview');
    await engine.list('overview');

    // A colleague creates board X after the list completed.
    const external = await store.create(
      {
        definitionId: 'overview',
        title: 'Shared X',
        scope: 'shared',
        config: board('x').config,
      },
      { requestId: 'colleague-create' },
    );

    // Reader opens X by direct link and switches tab, then makes two more preference writes.
    const opened = await engine.open(external.id);
    await engine.rememberTab('overview', external.id, 'detail');
    await engine.setAutoRun('overview', false);
    await engine.rememberTab('overview', 'board-2', 'detail');

    expect((await store.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'board-2': 'detail',
      [external.id]: 'detail',
    });
    engine.close(opened);
  });

  it('never prunes entries first seen in preferences read after the list started (B3 cold read & R1-1b conflict reload)', async () => {
    // (a) Cold preference read after list started (another tab created X in between).
    const { store: coldStore, engine: coldEngine } = setup({
      instances: [board('board-1')],
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: { 'board-1': 'detail' },
        revision: '1',
      },
    });
    await coldEngine.list('overview');
    const createdLater = await coldStore.create(
      {
        definitionId: 'overview',
        title: 'Later',
        scope: 'personal',
        config: board('later').config,
      },
      { requestId: 'tab-b-create' },
    );
    await coldStore.setPreferences(
      'overview',
      {
        order: [],
        defaultInstanceId: null,
        lastTabs: { 'board-1': 'detail', [createdLater.id]: 'detail' },
        revision: '1',
      },
      { requestId: 'tab-b-tab' },
    );
    await coldEngine.setAutoRun('overview', false);
    expect((await coldStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      [createdLater.id]: 'detail',
    });

    // (b) Cross-tab CONFLICT + reload + second preference write.
    const sharedStore = new MemoryViewStore({
      instances: [board('board-1')],
      preferences: {
        overview: {
          order: [],
          defaultInstanceId: null,
          lastTabs: { 'board-1': 'detail', 'old-orphan': 'overview' },
          revision: '1',
        },
      },
    });
    const engineA = makeEngine(sharedStore);
    const engineB = makeEngine(sharedStore);

    await engineA.preferences('overview');
    await engineA.list('overview');

    // Engine B creates board X and remembers its tab (bumps revision to 2).
    const createdByB = await sharedStore.create(
      {
        definitionId: 'overview',
        title: 'From B',
        scope: 'personal',
        config: board('b').config,
      },
      { requestId: 'b-create' },
    );
    await engineB.rememberTab('overview', createdByB.id, 'detail');

    // Engine A's setDefault conflicts, reloads preferences (which now contain X), then retries.
    let conflictError: unknown;
    try {
      await engineA.setDefault('overview', 'board-1');
    } catch (error) {
      conflictError = error;
    }
    expect(isViewWriteError(conflictError)).toBe(true);
    if (!isViewWriteError(conflictError)) throw new Error('expected conflict');
    expect(conflictError.state.kind).toBe('conflict');

    await engineA.resolveConflict(conflictError.handle, 'reload');
    await engineA.setDefault('overview', 'board-1');

    expect((await sharedStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      [createdByB.id]: 'detail',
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

    await engine.preferences('overview');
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

  it('stops pruning when a subsequent cut or failed list finishes — even if a rename landed while it was in flight (R1-2 / B2)', async () => {
    // (a) Cut list overtaken by an in-flight rename.
    const { store: cutStore, engine: cutEngine } = setup({
      instances: [board('board-1'), board('board-2')],
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: { 'board-1': 'detail', beyond: 'overview' },
        revision: '1',
      },
      limits: { maxListedViews: 2 },
      pageSize: 1,
    });
    await cutEngine.preferences('overview');
    expect((await cutEngine.list('overview')).cut).toBeUndefined();

    // A third view arrives so the next list is cut.
    await cutStore.create(
      {
        definitionId: 'overview',
        title: 'Third',
        scope: 'personal',
        config: board('third').config,
      },
      { requestId: 'third-create' },
    );

    const realList = cutStore.list.bind(cutStore);
    const listGate = deferred<void>();
    const listStarted = deferred<void>();
    vi.spyOn(cutStore, 'list').mockImplementationOnce(async (defId, opts) => {
      listStarted.resolve();
      await listGate.promise;
      return realList(defId, opts);
    });

    const listing = cutEngine.list('overview');
    await listStarted.promise;
    await cutEngine.rename('board-1', 'Board 1 renamed');
    listGate.resolve();
    expect((await listing).cut).toBe(2);

    await cutEngine.setAutoRun('overview', false);
    expect((await cutStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      beyond: 'overview',
    });

    // (b) Failed list overtaken by an in-flight rename.
    const { store: failStore, engine: failEngine } = setup();
    await failEngine.preferences('overview');
    await failEngine.list('overview');

    const failGate = deferred<void>();
    const failStarted = deferred<void>();
    vi.spyOn(failStore, 'list').mockImplementationOnce(async () => {
      failStarted.resolve();
      await failGate.promise;
      throw new ViewStoreError('UNAVAILABLE', 'down');
    });

    const failedListing = failEngine.list('overview');
    await failStarted.promise;
    await failEngine.rename('board-1', 'Renamed during outage');
    failGate.resolve();
    expect((await failedListing).failed).not.toBeNull();

    await failEngine.setDefault('overview', 'board-1');
    expect((await failStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'deleted-board': 'overview',
    });

    // (c) Whole list overtaken by an in-flight rename still un-marks any listed view.
    const { store: wholeStore, engine: wholeEngine } = setup({
      instances: [board('board-1')],
      preferences: {
        order: [],
        defaultInstanceId: null,
        lastTabs: { 'board-1': 'detail' },
        revision: '1',
      },
    });
    await wholeEngine.preferences('overview');
    await wholeEngine.list('overview');

    const extra = await wholeStore.create(
      {
        definitionId: 'overview',
        title: 'Extra',
        scope: 'personal',
        config: board('extra').config,
      },
      { requestId: 'extra-create' },
    );

    const wholeReal = wholeStore.list.bind(wholeStore);
    const wholeGate = deferred<void>();
    const wholeStarted = deferred<void>();
    vi.spyOn(wholeStore, 'list').mockImplementationOnce(async (defId, opts) => {
      wholeStarted.resolve();
      await wholeGate.promise;
      return wholeReal(defId, opts);
    });

    const wholeListing = wholeEngine.list('overview');
    await wholeStarted.promise;
    await wholeEngine.rename('board-1', 'Renamed during whole list');
    wholeGate.resolve();
    expect((await wholeListing).items.map(i => i.id)).toContain(extra.id);

    await wholeEngine.rememberTab('overview', extra.id, 'detail');
    await wholeEngine.setAutoRun('overview', false);
    expect((await wholeStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      [extra.id]: 'detail',
    });
  });

  it('clears gone knowledge on register, unregister, and forgetCaller (R1-2)', async () => {
    const { store: regStore, engine: regEngine } = setup();
    await regEngine.preferences('overview');
    await regEngine.list('overview');
    regEngine.register({
      definition: overviewDefinition({
        views: [
          {
            id: 'summary',
            title: 'Summary',
            config: board('summary').config,
          },
        ],
      }),
    });
    await regEngine.setDefault('overview', 'board-1');
    expect((await regStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'deleted-board': 'overview',
    });

    const { store: unregStore, engine: unregEngine } = setup();
    await unregEngine.preferences('overview');
    await unregEngine.list('overview');
    unregEngine.unregister('overview');
    await unregEngine.setAutoRun('overview', false);
    expect((await unregStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'deleted-board': 'overview',
    });

    const { store: forgetStore, engine: forgetEngine } = setup();
    await forgetEngine.preferences('overview');
    await forgetEngine.list('overview');
    forgetEngine.forgetCaller();
    await forgetEngine.setDefault('overview', 'board-1');
    expect((await forgetStore.getPreferences('overview')).lastTabs).toEqual({
      'board-1': 'detail',
      'deleted-board': 'overview',
    });
  });
});
