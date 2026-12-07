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
 * Board-scoped dialogs belong to the board they were opened on (#8178):
 * switching to another board (via `instanceId`, browser navigation, or
 * creating a new board) closes every panel/board dialog immediately,
 * ignores stale in-flight save callbacks from the previous board, and
 * clears `heldId` without abandoning an `unknown` create in the engine
 * ledger (#8104). Saving in place does not remount the board.
 */

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type DashboardPanel,
  type ViewInstance,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { DashboardWorkbench } from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const personalView: ViewInstance = {
  id: 'personal-a',
  definitionId: 'orders',
  title: 'Personal A',
  scope: 'personal',
  revision: '1',
  config: analysisConfig(),
};

const sharedView: ViewInstance = {
  id: 'shared-b',
  definitionId: 'orders',
  title: 'Shared B',
  scope: 'shared',
  revision: '1',
  config: analysisConfig(),
};

const ownedPanel = (title: string): DashboardPanel =>
  ({
    id: 'p-owned',
    kind: 'view',
    title,
    owned: { definitionId: 'orders', config: analysisConfig() },
    bindings: [],
    layout: { x: 0, y: 0, w: 6, h: 4 },
  }) as DashboardPanel;

const refPanel = (instanceId: string, title: string): DashboardPanel =>
  ({
    id: 'p-ref',
    kind: 'view',
    title,
    instanceId,
    bindings: [],
    layout: { x: 6, y: 0, w: 6, h: 4 },
  }) as DashboardPanel;

function makeBoard(
  id: string,
  title: string,
  panels: DashboardPanel[],
): ViewInstance {
  return {
    id,
    definitionId: 'overview',
    title,
    scope: 'shared',
    revision: '1',
    config: dashboardConfig({ panels }),
  };
}

function setup() {
  const store = new MemoryViewStore({
    instances: [
      personalView,
      sharedView,
      makeBoard('board-a', 'Board A', [
        ownedPanel('Owned A'),
        refPanel('personal-a', 'Personal A'),
      ]),
      makeBoard('board-b', 'Board B', [
        ownedPanel('Owned B'),
        refPanel('shared-b', 'Shared B'),
      ]),
    ],
    permissions: () => ({
      createPersonal: true,
      createShared: true,
      reorder: true,
      setDefault: true,
      editSystem: true,
      instance: () => ({ save: true, rename: true, delete: true }),
    }),
  });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  const runtime = () =>
    engine
      .openRuntimes()
      .find(
        (open): open is DashboardViewRuntime =>
          open instanceof DashboardViewRuntime,
      ) ?? null;
  return { engine, store, runtime };
}

type User = ReturnType<typeof userEvent.setup>;

async function waitForBoard(
  runtime: () => DashboardViewRuntime | null,
  id: string,
) {
  await waitFor(() => expect(runtime()?.getSnapshot().saved?.id).toBe(id));
}

async function enterEdit(user: User) {
  await user.click(await screen.findByRole('button', { name: 'Edit' }));
  await screen.findByRole('region', { name: 'Editing' });
}

async function openPanelMenu(user: User, panelTitle: string) {
  await user.click(
    await screen.findByRole('button', { name: `Actions for “${panelTitle}”` }),
  );
  return screen.findByRole('menu');
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe('board panel dialogs close across board switches (#8178)', () => {
  it('closes the share-copy dialog when switching to another board with the same panel id', async () => {
    const { engine, runtime } = setup();
    const copySpy = vi.spyOn(engine, 'copyPanelView');
    const user = userEvent.setup();
    const view = render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-a"
      />,
    );
    await waitForBoard(runtime, 'board-a');
    await enterEdit(user);

    const menu = await openPanelMenu(user, 'Personal A');
    await user.click(
      within(menu).getByRole('menuitem', {
        name: 'Copy as a shared view and replace…',
      }),
    );
    await screen.findByRole('dialog', {
      name: 'Copy as a shared view and replace',
    });

    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-b"
      />,
    );
    await waitForBoard(runtime, 'board-b');

    expect(screen.queryByRole('dialog')).toBeNull();
    expect(copySpy).not.toHaveBeenCalled();
  });

  it('closes the save-owned-as-view dialog when switching to another board with the same owned panel id', async () => {
    const { engine, runtime } = setup();
    const saveSpy = vi.spyOn(engine, 'saveOwnedView');
    const user = userEvent.setup();
    const view = render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-a"
      />,
    );
    await waitForBoard(runtime, 'board-a');
    await enterEdit(user);

    const menu = await openPanelMenu(user, 'Owned A');
    await user.click(
      within(menu).getByRole('menuitem', { name: 'Save as a view…' }),
    );
    await screen.findByRole('dialog', { name: 'Save as a view' });

    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-b"
      />,
    );
    await waitForBoard(runtime, 'board-b');

    expect(screen.queryByRole('dialog')).toBeNull();
    expect(saveSpy).not.toHaveBeenCalled();
  });

  it('closes new-analysis and presentation dialogs across a board switch', async () => {
    const { engine, runtime } = setup();
    const user = userEvent.setup();
    const view = render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-a"
      />,
    );
    await waitForBoard(runtime, 'board-a');
    await enterEdit(user);

    await user.click(screen.getByRole('button', { name: 'Add' }));
    const addMenu = await screen.findByRole('menu');
    await user.click(
      within(addMenu).getByRole('menuitem', { name: 'New analysis…' }),
    );
    await screen.findByRole('dialog', { name: /^New analysis/ });

    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-b"
      />,
    );
    await waitForBoard(runtime, 'board-b');
    expect(screen.queryByRole('dialog')).toBeNull();

    // Now open PresentationDialog on Board B and switch back to Board A.
    await enterEdit(user);
    const menu = await openPanelMenu(user, 'Owned B');
    await user.click(
      within(menu).getByRole('menuitem', {
        name: 'Change how it looks here…',
      }),
    );
    await screen.findByRole('dialog', { name: /How “Owned B” looks here/ });

    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-a"
      />,
    );
    await waitForBoard(runtime, 'board-a');
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('ignores stale in-flight save callbacks (resolve and reject) after switching boards', async () => {
    const { engine, store, runtime } = setup();
    const realCreate = store.create.bind(store);
    const first = deferred<ViewInstance>();
    const second = deferred<ViewInstance>();
    let call = 0;
    vi.spyOn(store, 'create').mockImplementation(async (...args) => {
      call += 1;
      if (call === 1) return first.promise;
      if (call === 2) return second.promise;
      return realCreate(...args);
    });
    const user = userEvent.setup();
    const view = render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-a"
      />,
    );
    await waitForBoard(runtime, 'board-a');
    await enterEdit(user);

    const menuA = await openPanelMenu(user, 'Owned A');
    await user.click(
      within(menuA).getByRole('menuitem', { name: 'Save as a view…' }),
    );
    const dialogA = await screen.findByRole('dialog', {
      name: 'Save as a view',
    });
    await user.click(
      within(dialogA).getByRole('button', { name: 'Save view' }),
    );

    // Switch to Board B while Board A's saveOwnedView is still in flight.
    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-b"
      />,
    );
    await waitForBoard(runtime, 'board-b');
    expect(screen.queryByRole('dialog')).toBeNull();

    // Board A's create resolves after Board B is open: must not announce on B.
    const made: ViewInstance = {
      id: 'created-from-a',
      definitionId: 'orders',
      title: 'Owned A',
      scope: 'shared',
      revision: '1',
      config: analysisConfig(),
    };
    await act(async () => {
      first.resolve(made);
      await Promise.resolve();
    });
    const announcer = document.querySelector(
      '[data-slot="dashboard-announcement"]',
    );
    expect(announcer?.textContent ?? '').not.toContain('Owned A');

    // Now switch back to Board A, start a share-copy save, switch to Board B while pending, then fail with UNAVAILABLE.
    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-a"
      />,
    );
    await waitForBoard(runtime, 'board-a');
    await enterEdit(user);
    const shareMenu = await openPanelMenu(user, 'Personal A');
    await user.click(
      within(shareMenu).getByRole('menuitem', {
        name: 'Copy as a shared view and replace…',
      }),
    );
    const shareDialog = await screen.findByRole('dialog', {
      name: 'Copy as a shared view and replace',
    });
    await user.click(
      within(shareDialog).getByRole('button', { name: 'Copy and replace' }),
    );

    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-b"
      />,
    );
    await waitForBoard(runtime, 'board-b');

    await act(async () => {
      second.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
      await Promise.resolve();
    });
    expect(screen.queryByRole('dialog')).toBeNull();
    // Ledger keeps the unknown write (#8104).
    expect(
      [...engine.pendingWrites().values()].some(
        entry => entry.kind === 'unknown',
      ),
    ).toBe(true);
    // Opening a fresh dialog on Board B starts with clean saving state (no stale error).
    await enterEdit(user);
    const freshMenu = await openPanelMenu(user, 'Owned B');
    await user.click(
      within(freshMenu).getByRole('menuitem', { name: 'Save as a view…' }),
    );
    const freshDialog = await screen.findByRole('dialog', {
      name: 'Save as a view',
    });
    expect(within(freshDialog).queryByRole('alert')).toBeNull();
  });

  it('closes an unknown-holding dialog on board switch without abandoning it or letting go in the background', async () => {
    const { engine, store, runtime } = setup();
    let attempt = 0;
    vi.spyOn(store, 'create').mockImplementation(async () => {
      attempt += 1;
      if (attempt === 1) throw new ViewStoreError('UNAVAILABLE', 'answer lost');
      throw new ViewStoreError('FORBIDDEN', 'not allowed');
    });
    const user = userEvent.setup();
    const view = render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-a"
      />,
    );
    await waitForBoard(runtime, 'board-a');
    await enterEdit(user);

    const menu = await openPanelMenu(user, 'Owned A');
    await user.click(
      within(menu).getByRole('menuitem', { name: 'Save as a view…' }),
    );
    const dialog = await screen.findByRole('dialog', {
      name: 'Save as a view',
    });
    await user.click(within(dialog).getByRole('button', { name: 'Save view' }));
    await within(dialog).findByRole('button', { name: 'Try again' });

    const [held] = [...engine.pendingWrites().values()];
    expect(held?.kind).toBe('unknown');

    // Switch to Board B (which also has owned panel 'p-owned'): dialog must close.
    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board-b"
      />,
    );
    await waitForBoard(runtime, 'board-b');
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(engine.pendingWrites().get(held!.requestId)?.kind).toBe('unknown');

    // Another entrance retries and gets a definite refusal: closed hook must NOT letGo.
    await act(async () => {
      await engine.retryWrite({ id: held!.requestId }).catch(() => null);
    });
    expect(engine.pendingWrites().get(held!.requestId)?.kind).toBe('rejected');
  });

  it('resets board-owned dialogs across saved->new and new->new switches, without remounting on in-place save', async () => {
    const { engine, runtime } = setup();
    const user = userEvent.setup();
    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        defaultSidebarOpen
      />,
    );
    await waitForBoard(runtime, 'board-a');

    // In-place save on Board A keeps the same DashboardBoard DOM node (no spurious remount).
    const gridBefore = document.querySelector('[data-slot="dashboard-grid"]');
    expect(gridBefore).not.toBeNull();
    await enterEdit(user);
    act(() => {
      runtime()!.addPanel({ kind: 'heading', content: 'Section' });
    });
    const editBar = screen.getByRole('region', { name: 'Editing' });
    await user.click(within(editBar).getByRole('button', { name: 'Save' }));
    const confirm = await screen.findByRole('alertdialog');
    await user.click(within(confirm).getByRole('button', { name: /Update/ }));
    await waitFor(() =>
      expect(screen.queryByRole('region', { name: 'Editing' })).toBeNull(),
    );
    expect(document.querySelector('[data-slot="dashboard-grid"]')).toBe(
      gridBefore,
    );

    // Saved -> new board (direct runtime switch): ViewPicker must close.
    await enterEdit(user);
    await user.click(screen.getByRole('button', { name: 'Add' }));
    const addMenu = await screen.findByRole('menu');
    await user.click(
      within(addMenu).getByRole('menuitem', { name: 'Saved view…' }),
    );
    await screen.findByRole('dialog', { name: 'Add a saved view' });

    // Click sidebar "New dashboard" while dialog is open (bypassing backdrop inertness).
    const newButton = document.querySelector<HTMLButtonElement>(
      'button[aria-label="New dashboard"]',
    );
    expect(newButton).not.toBeNull();
    const savedId = runtime()?.id;
    fireEvent.click(newButton!);
    await waitFor(() => {
      expect(runtime()?.getSnapshot().saved).toBeNull();
    });
    const firstNewId = runtime()?.id;
    expect(firstNewId).toBeDefined();
    expect(firstNewId).not.toBe(savedId);
    expect(screen.queryByRole('dialog')).toBeNull();

    // Consecutive new -> new board: distinct runtime id closes a dialog on the first new board.
    await user.click(
      await screen.findByRole('button', { name: 'Add a view…' }),
    );
    await screen.findByRole('dialog', { name: 'Add a saved view' });

    fireEvent.click(newButton!);
    await waitFor(() => expect(runtime()?.id).not.toBe(firstNewId));
    expect(screen.queryByRole('dialog')).toBeNull();
  });
});
