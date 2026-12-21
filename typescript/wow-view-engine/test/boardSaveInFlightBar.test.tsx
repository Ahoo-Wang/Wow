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
 * The edit bar's 保存 while the author goes on building (#9942, the owner's
 * decision of 2026-12-20): the save lands, and the bar stays up while the
 * board on screen is not what was written; with nothing made meanwhile it
 * leaves, as it always has (`dashboardBuilding.test.tsx`).
 */

import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardRuntime,
  type DashboardViewConfig,
  type ViewInstance,
} from '../src/index.js';
import { DashboardWorkbench } from '../src/ui/index.js';
import {
  dashboardConfig,
  deferred,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';

afterEach(cleanup);

function open() {
  const board: ViewInstance = {
    id: 'overview-1',
    definitionId: 'overview',
    title: 'Operations',
    scope: 'personal',
    revision: '1',
    config: dashboardConfig({ panels: [panel({ title: 'Pending' })] }),
  };
  const store = new MemoryViewStore({ instances: [pending, board] });
  // The store's answer is held until the test lets it go.
  const gate = deferred<void>();
  const save = store.save.bind(store);
  vi.spyOn(store, 'save').mockImplementation(async (...args) => {
    await gate.promise;
    return save(...args);
  });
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
  return { engine, store, user, release: () => gate.resolve() };
}

function boardOf(engine: ViewEngine): DashboardRuntime {
  const board = engine
    .openRuntimes()
    .find(runtime => runtime.kind === 'dashboard');
  if (!board) throw new Error('no dashboard is open');
  return board as DashboardRuntime;
}

const editing = () => screen.queryByRole('region', { name: 'Editing' });

describe('the edit bar while a save is out (#9942)', () => {
  it('stays in building when the board was edited before the save landed', async () => {
    const { engine, store, user, release } = open();
    await user.click(await screen.findByRole('button', { name: 'Edit' }));
    await screen.findByRole('region', { name: 'Editing' });
    const board = boardOf(engine);
    const id = board.getSnapshot().draft.panels[0]!.id;
    act(() => board.renamePanel(id, 'Written'));

    await user.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(store.save).toHaveBeenCalled());
    // A drag lands while the store has not answered yet.
    act(() => board.place(id, { x: 0, y: 0, w: 24, h: 4 }));
    await act(async () => {
      release();
      await vi.waitFor(() =>
        expect(board.getSnapshot().saved?.revision).not.toBe('1'),
      );
    });

    const written = await store.get('overview-1');
    expect((written.config as DashboardViewConfig).panels[0]?.title).toBe(
      'Written',
    );
    expect(board.getSnapshot().dirty).toBe(true);
    expect(editing()).not.toBeNull();
    // And the drag can still be taken back.
    const undo = document.querySelector('[data-slot="dashboard-undo"]');
    expect(undo?.hasAttribute('disabled')).toBe(false);
  });
});
