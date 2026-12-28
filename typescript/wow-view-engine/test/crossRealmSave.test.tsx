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

import vm from 'node:vm';
import { SortDirection } from '@ahoo-wang/wow-client/dsl';
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardRuntime,
  type DashboardViewConfig,
  type DataViewDefinition,
  type RecordViewConfig,
  type RecordViewRuntime,
  type ViewInstance,
  type ViewRuntimeState,
  type ViewSource,
  type ViewStore,
} from '../src/index.js';
import { comparePending } from '../src/runtime/pending.js';
import { RuntimeStore } from '../src/runtime/runtimeStore.js';
import { memorySource } from '../src/testing/index.js';
import { DashboardWorkbench } from '../src/ui/index.js';
import {
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  savedInstance,
  testEnvironment,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';
import { DEALS, dealsDefinition, dealsKanban } from './fixtures/kanban.js';

/**
 * Clones a plain JSON value inside a fresh V8 realm, matching what
 * `structuredClone` in Vitest+happy-dom/jsdom or a browser iframe produces:
 * every object and array carries a foreign realm's `constructor`.
 */
function inForeignRealm<T>(value: T): T {
  if (value === undefined) return value;
  return vm.runInNewContext('JSON.parse(raw)', {
    raw: JSON.stringify(value),
  }) as T;
}

afterEach(() => {
  vi.unstubAllGlobals();
  cleanup();
});

describe('cross-realm dirty checks and MemoryViewStore saves', () => {
  it('treats identical configs across JS realms as clean in RuntimeStore.isDirty and revert', () => {
    const apply = vi.fn();
    const saved = inForeignRealm(savedInstance());
    expect(saved.config.constructor).not.toBe(Object);

    const state: ViewRuntimeState<RecordViewConfig> = {
      saved,
      title: saved.title,
      scope: saved.scope,
      draft: recordConfig(),
      applied: recordConfig(),
      issues: [],
      dirty: false,
      query: { status: 'idle' },
      result: null,
      selection: [],
      write: null,
      editing: false,
      autoApply: false,
      nextRefreshAt: null,
    };
    const store = new RuntimeStore({
      state,
      environment: testEnvironment().environment,
      admit: () => [],
      apply,
      refresh: vi.fn(),
      holding: () => false,
      release: vi.fn(),
    });

    expect(store.isDirty(recordConfig(), saved)).toBe(false);
    expect(store.isDirty(recordConfig({ pageSize: 50 }), saved)).toBe(true);

    store.setState({ draft: recordConfig({ pageSize: 10 }), dirty: true });
    store.revert();
    expect(store.getSnapshot().dirty).toBe(false);
    expect(
      comparePending(
        store.getSnapshot().draft,
        store.getSnapshot().applied,
        store.getSnapshot().issues,
      ).pending,
    ).toBe(false);
    expect(apply).not.toHaveBeenCalled();
  });

  it('keeps comparePending clean after a foreign-realm record save, edit, and revert', async () => {
    const memory = new MemoryViewStore({ instances: [pending] });
    const store: ViewStore = {
      list: memory.list.bind(memory),
      get: async (...args) => inForeignRealm(await memory.get(...args)),
      create: async (...args) => inForeignRealm(await memory.create(...args)),
      save: async (...args) => inForeignRealm(await memory.save(...args)),
      rename: memory.rename.bind(memory),
      changeAudience: memory.changeAudience.bind(memory),
      delete: memory.delete.bind(memory),
      getPreferences: memory.getPreferences.bind(memory),
      setPreferences: memory.setPreferences.bind(memory),
    };
    const source = testSource();
    const paged = vi.spyOn(source, 'paged');

    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => source),
      store,
      environment: testEnvironment().environment,
    });

    const runtime = (await engine.open(pending.id)) as RecordViewRuntime;
    runtime.edit({
      sort: [{ field: 'amount', direction: SortDirection.DESC }],
    });
    runtime.apply();
    await engine.save(runtime);
    const queriesAfterSave = paged.mock.calls.length;

    runtime.edit({ pageSize: 50 });
    expect(runtime.getSnapshot().dirty).toBe(true);
    expect(
      comparePending(
        runtime.getSnapshot().draft,
        runtime.getSnapshot().applied,
        runtime.getSnapshot().issues,
      ).pending,
    ).toBe(true);

    runtime.revert();
    const afterRevert = runtime.getSnapshot();
    expect(afterRevert.dirty).toBe(false);
    expect(
      comparePending(
        afterRevert.draft,
        afterRevert.applied,
        afterRevert.issues,
      ),
    ).toMatchObject({ pending: false, count: 0 });
    expect(paged.mock.calls.length).toBe(queriesAfterSave);

    engine.dispose();
  });

  it('keeps MemoryViewStore copies in the module realm even when structuredClone returns foreign-realm objects', async () => {
    vi.stubGlobal('structuredClone', <T,>(value: T) => inForeignRealm(value));

    const store = new MemoryViewStore();
    const inputConfig = inForeignRealm(recordConfig({ pageSize: 25 }));
    expect(inputConfig.constructor).not.toBe(Object);

    const created = await store.create(
      {
        definitionId: 'orders',
        title: 'Realm view',
        scope: 'personal',
        config: inputConfig,
      },
      { requestId: 'create-1' },
    );
    expect(created.constructor).toBe(Object);
    expect(created.config.constructor).toBe(Object);

    const saved = await store.save(
      created.id,
      recordConfig({ pageSize: 50 }),
      created.revision,
      { requestId: 'save-1' },
    );
    expect(saved.constructor).toBe(Object);
    expect(saved.config.constructor).toBe(Object);

    // Structural isolation still holds: mutating the returned copy does not mutate stored state.
    (saved.config as { pageSize: number }).pageSize = 999;
    const reread = await store.get(created.id);
    expect((reread.config as RecordViewConfig).pageSize).toBe(50);
    expect(reread.config.constructor).toBe(Object);
  });

  it('sets dirty to false and leaves dashboard edit mode after saving across JS realms', async () => {
    vi.stubGlobal('structuredClone', <T,>(value: T) => inForeignRealm(value));

    const board: ViewInstance = {
      id: 'overview-1',
      definitionId: 'overview',
      title: 'Operations',
      scope: 'personal',
      revision: '1',
      config: dashboardConfig({ panels: [panel({ title: 'Pending' })] }),
    };
    const memory = new MemoryViewStore({ instances: [pending, board] });
    // Also wrap save() so even a non-MemoryViewStore returning foreign-realm
    // objects exercises RuntimeStore.isDirty directly.
    const store: ViewStore = {
      list: memory.list.bind(memory),
      get: memory.get.bind(memory),
      create: memory.create.bind(memory),
      save: async (...args) => inForeignRealm(await memory.save(...args)),
      rename: memory.rename.bind(memory),
      changeAudience: memory.changeAudience.bind(memory),
      delete: memory.delete.bind(memory),
      getPreferences: memory.getPreferences.bind(memory),
      setPreferences: memory.setPreferences.bind(memory),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource(),
      ),
      store,
    });
    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="overview-1"
      />,
    );
    const user = userEvent.setup({ pointerEventsCheck: 0 });

    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await screen.findByRole('region', { name: 'Editing' });

    const runtime = engine
      .openRuntimes()
      .find(rt => rt.kind === 'dashboard') as DashboardRuntime;
    expect(runtime).toBeDefined();
    act(() => runtime.setWidth('fixed'));
    expect(runtime.getSnapshot().dirty).toBe(true);

    await user.click(screen.getByRole('button', { name: 'Save' }));

    await waitFor(() => {
      expect(runtime.getSnapshot().dirty).toBe(false);
      expect(screen.queryByRole('region', { name: 'Editing' })).toBeNull();
    });
    expect(
      (runtime.getSnapshot().saved?.config as DashboardViewConfig).width,
    ).toBe('fixed');
    expect(runtime.getSnapshot().history).toEqual({ undo: null, redo: null });
    expect(await screen.findByRole('button', { name: 'Edit' })).toBeTruthy();

    engine.dispose();
  });
});

/**
 * What was saved is the store's own copy: it equals the config that ran
 * without being the same object, in one realm too. `loadLane` and a redraw go
 * by the object (`result.own === applied`), so a revert has to keep it.
 */
describe('a revert to what already ran, after a save in one realm', () => {
  function landed(runtime: RecordViewRuntime) {
    return vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
  }

  function viewOf(runtime: RecordViewRuntime) {
    const data = runtime.getSnapshot().result?.data;
    if (data?.kind !== 'record') throw new Error('expected a record result');
    return data.view;
  }

  /** Opens `instance`, sorts it by amount, largest first, and saves that. */
  async function openSaved(
    definition: DataViewDefinition,
    instance: ViewInstance,
    source: ViewSource,
  ) {
    const engine = new ViewEngine({
      resources: resourcesOf([definition], () => source),
      store: new MemoryViewStore({ instances: [instance] }),
      environment: testEnvironment().environment,
    });
    const runtime = (await engine.open(instance.id)) as RecordViewRuntime;
    runtime.edit({
      sort: [{ field: 'amount', direction: SortDirection.DESC }],
    });
    runtime.apply();
    await landed(runtime);
    await engine.save(runtime);
    expect(runtime.getSnapshot().dirty).toBe(false);
    return { engine, runtime };
  }

  function editAndRevert(runtime: RecordViewRuntime) {
    runtime.edit({ pageSize: 50 });
    expect(runtime.getSnapshot().dirty).toBe(true);
    runtime.revert();
    expect(runtime.getSnapshot().dirty).toBe(false);
  }

  it("still loads a kanban lane's next cards", async () => {
    const { engine, runtime } = await openSaved(
      dealsDefinition(),
      dealsKanban,
      memorySource(DEALS),
    );
    const lead = () => viewOf(runtime).lanes![0]!;
    const cards = () => lead().rows.map(row => row.key);
    expect(cards()).toEqual(['d-3', 'd-2']);

    editAndRevert(runtime);
    runtime.loadLane(lead().id);
    await vi.waitFor(() => expect(cards()).toEqual(['d-3', 'd-2', 'd-1']));

    engine.dispose();
  });

  it('still redraws a column width in place: no query, same page and selection', async () => {
    const source = memorySource(
      [10, 20, 30, 40, 50].map(amount => ({ id: `o-${amount}`, amount })),
    );
    const paged = vi.spyOn(source, 'paged');
    const { engine, runtime } = await openSaved(
      ordersDefinition(),
      savedInstance({ config: recordConfig({ pageSize: 2 }) }),
      source,
    );
    runtime.page({ index: 2 });
    await landed(runtime);
    runtime.select(['o-20']);
    const asked = paged.mock.calls.length;

    editAndRevert(runtime);
    runtime.edit({
      table: { columns: [{ field: 'id', width: 240 }, { field: 'amount' }] },
    });
    runtime.apply();
    await nextTask();

    expect(paged).toHaveBeenCalledTimes(asked);
    expect(runtime.getSnapshot().applied.table.columns[0]?.width).toBe(240);
    expect(viewOf(runtime).paging).toMatchObject({ mode: 'paged', index: 2 });
    expect(viewOf(runtime).rows.map(row => row.key)).toEqual(['o-30', 'o-20']);
    expect(runtime.getSnapshot().selection).toEqual(['o-20']);

    engine.dispose();
  });
});
