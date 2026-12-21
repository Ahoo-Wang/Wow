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

/*
 * A board's save lands after the author went on building (#9942, the
 * owner's decision of 2026-12-20): the baseline moves to what was written,
 * and the edits made while the write was out stay — on the board, dirty,
 * and in the history, so they can still be taken back. A save with nothing
 * made meanwhile starts the history again, as before.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardPanel,
  type DashboardViewConfig,
  type ViewInstance,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import {
  dashboardConfig,
  deferred,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

const pending: ViewInstance = {
  id: 'pending',
  definitionId: 'orders',
  title: 'Pending orders',
  scope: 'shared',
  revision: '1',
  config: recordConfig(),
};

const panel = {
  id: 'a',
  kind: 'view',
  instanceId: 'pending',
  bindings: [],
  layout: { x: 0, y: 0, w: 12, h: 4 },
} as DashboardPanel;

async function building() {
  const store = new MemoryViewStore({ instances: [pending] });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
    environment: testEnvironment().environment,
  });
  const instance = await store.create(
    {
      definitionId: 'overview',
      title: 'Overview',
      scope: 'personal',
      config: dashboardConfig({ panels: [panel] }),
    },
    { requestId: 'r' },
  );
  const runtime = await engine.open(instance.id);
  await nextTask();
  if (!(runtime instanceof DashboardViewRuntime))
    throw new Error('expected a dashboard');
  runtime.setBuilding(true);
  // The store's answer is held until the test lets it go.
  const gate = deferred<void>();
  const save = store.save.bind(store);
  vi.spyOn(store, 'save').mockImplementation(async (...args) => {
    await gate.promise;
    return save(...args);
  });
  return { engine, runtime, release: () => gate.resolve() };
}

const titleOf = (config: DashboardViewConfig) => config.panels[0]?.title;

describe('a board saved while it is still being built (#9942)', () => {
  it('keeps the edits made while the write was out, and their history', async () => {
    const { engine, runtime, release } = await building();
    runtime.renamePanel('a', 'Written');
    const write = engine.save(runtime);
    runtime.place('a', { x: 0, y: 0, w: 24, h: 4 });
    release();
    const written = await write;

    expect(written && titleOf(written.config as DashboardViewConfig)).toBe(
      'Written',
    );
    const after = runtime.getSnapshot();
    // The baseline is what the store holds now…
    expect(after.saved?.revision).toBe(written?.revision);
    // …and the board on screen is not it: still unsaved, still undoable.
    expect(after.draft.panels[0]?.layout.w).toBe(24);
    expect(after.dirty).toBe(true);
    expect(after.write).toBeNull();
    expect(after.history.undo).toEqual({ command: 'place', subject: 'a' });

    runtime.undo();
    const undone = runtime.getSnapshot();
    expect(undone.draft.panels[0]?.layout.w).toBe(12);
    expect(titleOf(undone.draft)).toBe('Written');
    expect(undone.dirty).toBe(false);
  });

  it('starts the history again when nothing was made meanwhile', async () => {
    const { engine, runtime, release } = await building();
    runtime.renamePanel('a', 'Written');
    const write = engine.save(runtime);
    release();
    await write;

    const after = runtime.getSnapshot();
    expect(after.dirty).toBe(false);
    expect(after.history).toEqual({ undo: null, redo: null });
  });
});
