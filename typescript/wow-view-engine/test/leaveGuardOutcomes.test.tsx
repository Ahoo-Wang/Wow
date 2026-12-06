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
import {
  act,
  cleanup,
  render,
  renderHook,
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
  type AnyViewRuntime,
  type ViewInstance,
  type WriteState,
} from '../src/index.js';
import { useLeaveGuard } from '../src/react/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { issue } from '../src/filter/index.js';
import {
  dashboardConfig,
  mine,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';
import { row } from './fixtures/manager.js';

afterEach(cleanup);

const payload = {
  action: 'rename',
  id: 'orders-1',
  revision: '1',
  title: 'Renamed',
} as const;

const outcomes: Record<WriteState['kind'], WriteState> = {
  conflict: { kind: 'conflict', requestId: 'r', payload, remote: mine },
  rejected: {
    kind: 'rejected',
    requestId: 'r',
    payload,
    issue: issue('view.write.forbidden', []),
  },
  unknown: { kind: 'unknown', requestId: 'r', payload },
};

function guard(write: WriteState | null, dirty = false) {
  const onLeave = vi.fn();
  const next = vi.fn();
  const { result } = renderHook(() =>
    useLeaveGuard({ dirty, write }, { onLeave, guardUnload: false }),
  );
  act(() => result.current.request(next));
  return { result, onLeave, next };
}

describe('leaving a view that holds an outcome (#8104)', () => {
  // Each row: the outcome, whether the draft is dirty, and whether the guard
  // asks (as on main). The guard settles nothing unasked: where a leave
  // happens is the workbench's to know (below).
  it.each([
    ['conflict', false, false],
    ['rejected', false, false],
    ['unknown', false, true],
    ['conflict', true, true],
    ['rejected', true, true],
  ] as const)('%s (dirty: %s) asks %s', (kind, dirty, asks) => {
    const { result, onLeave, next } = guard(outcomes[kind], dirty);
    expect(result.current.asking).toBe(asks);
    expect(onLeave).not.toHaveBeenCalled();
    expect(next).toHaveBeenCalledTimes(asks ? 0 : 1);
  });

  it.each(['conflict', 'rejected', 'unknown'] as const)(
    'stays with a %s held when the reader stays, and settles it once they leave',
    kind => {
      const { result, onLeave, next } = guard(outcomes[kind], true);
      act(() => result.current.cancel());
      expect(onLeave).not.toHaveBeenCalled();
      expect(next).not.toHaveBeenCalled();

      act(() => result.current.request(next));
      act(() => result.current.confirm());
      expect(onLeave).toHaveBeenCalledTimes(1);
      expect(next).toHaveBeenCalledTimes(1);
    },
  );

  it('leaves a view with no outcome and a clean draft without settling anything', () => {
    const { onLeave, next } = guard(null);
    expect(onLeave).not.toHaveBeenCalled();
    expect(next).toHaveBeenCalledTimes(1);
  });
});

const board = (id: string, title: string): ViewInstance => ({
  id,
  definitionId: 'overview',
  title,
  scope: 'personal',
  revision: '1',
  config: dashboardConfig({
    panels: [panel({ id: 'p0', layout: { x: 0, y: 0, w: 6, h: 4 } })],
  }),
});

function engineOf() {
  const store = new MemoryViewStore({
    instances: [mine, pending, board('board-1', 'Daily')],
  });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  return { store, engine };
}

/** `orders-1`'s own save, refused by the store: an outcome its band holds. */
async function refuseSave(store: MemoryViewStore, engine: ViewEngine) {
  const runtime = engine
    .openRuntimes()
    .find(open => open.getSnapshot().saved?.id === 'orders-1') as
    AnyViewRuntime | undefined;
  vi.spyOn(store, 'save').mockRejectedValueOnce(
    new ViewStoreError('INVALID', 'too big'),
  );
  await act(async () => {
    await engine.save(runtime!).catch(() => undefined);
  });
  await screen.findByText(/The server refused this write: too big/);
}

/**
 * A copy of `orders-1` made from the header's 另存为, refused by the store: a
 * write the workbench's own command left, which the band holds.
 */
async function refuseOwnCopy(
  store: MemoryViewStore,
  user: ReturnType<typeof userEvent.setup>,
) {
  vi.spyOn(store, 'create').mockRejectedValueOnce(
    new ViewStoreError('INVALID', 'too big'),
  );
  await user.click(screen.getByRole('button', { name: 'More view actions' }));
  await user.click(await screen.findByRole('menuitem', { name: 'Save as' }));
  const dialog = await screen.findByRole('dialog');
  await user.type(within(dialog).getByLabelText('Title'), 'Copy');
  await user.click(within(dialog).getByRole('button', { name: 'Create view' }));
  await within(dialog).findByText(/The server refused this write: too big/);
  await user.keyboard('{Escape}');
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  // The band holds it too.
  screen.getByText(/The server refused this write: too big/);
}

/** The manager, opened from the switcher as a reader with the sidebar closed does. */
async function manageViews(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole('button', { name: /, Switch view$/ }));
  await user.click(
    await screen.findByRole('menuitem', { name: 'Manage views' }),
  );
}

describe('leaving a view that holds a refusal, at the workbench (#8104)', () => {
  it('lets the refusal go in the engine as the switcher opens another view', async () => {
    const { store, engine } = engineOf();
    const user = userEvent.setup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await screen.findAllByRole('row');
    await refuseOwnCopy(store, user);
    expect(engine.pendingWrites().size).toBe(1);

    await user.click(screen.getByRole('button', { name: /, Switch view$/ }));
    await user.click(
      await screen.findByRole('menuitemradio', { name: /Pending orders/ }),
    );

    await screen.findByRole('heading', { level: 2, name: 'Pending orders' });
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('leaves a conflict the manager’s rename left on the view to the manager’s row as the switcher opens another view', async () => {
    const { store, engine } = engineOf();
    const user = userEvent.setup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await screen.findAllByRole('row');
    await manageViews(user);
    // Somebody else renamed it after the list was read.
    await store.rename('orders-1', 'Theirs', '1', { requestId: 'other' });
    await user.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    const field = within(row('Mine')).getByLabelText(/^Rename /);
    await user.clear(field);
    await user.type(field, 'Renamed{Enter}');
    await within(screen.getByRole('dialog')).findByText(
      'Someone else saved this view first',
    );
    await user.keyboard('{Escape}');

    await user.click(screen.getByRole('button', { name: /, Switch view$/ }));
    await user.click(
      await screen.findByRole('menuitemradio', { name: /Pending orders/ }),
    );
    await screen.findByRole('heading', { level: 2, name: 'Pending orders' });

    // The view's band showed it, but the switch lets go only of what the
    // view's own commands left: the manager's row still answers for it.
    expect(engine.pendingWrites().size).toBe(1);
    await manageViews(user);
    const line = (
      await within(await screen.findByRole('dialog')).findByText(
        'Someone else saved this view first',
      )
    ).closest<HTMLElement>('[data-slot="view-manager-row"]')!;
    await user.click(within(line).getByRole('button', { name: 'Keep mine' }));
    await waitFor(async () =>
      expect((await store.get('orders-1')).title).toBe('Renamed'),
    );
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('leaves a refusal the manager’s rename left on the view to the manager’s row when the reader confirms leaving their edits', async () => {
    const { store, engine } = engineOf();
    const user = userEvent.setup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await screen.findAllByRole('row');
    await manageViews(user);
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'not yours'),
    );
    await user.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    const field = within(row('Mine')).getByLabelText(/^Rename /);
    await user.clear(field);
    await user.type(field, 'Renamed{Enter}');
    const refusal = 'You may not write to this view.';
    await within(screen.getByRole('dialog')).findByText(refusal);
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    // The view's band holds it too, over edits the reader has not saved.
    const [open] = engine.openRuntimes();
    expect(open!.getSnapshot().write?.kind).toBe('rejected');
    act(() => open!.edit({ pageSize: 44 }));

    await user.click(screen.getByRole('button', { name: /, Switch view$/ }));
    await user.click(
      await screen.findByRole('menuitemradio', { name: /Pending orders/ }),
    );
    await user.click(await screen.findByRole('button', { name: 'Leave' }));
    await screen.findByRole('heading', { level: 2, name: 'Pending orders' });

    expect(engine.pendingWrites().size).toBe(1);
    await manageViews(user);
    expect(
      await within(await screen.findByRole('dialog')).findByText(refusal),
    ).toBeTruthy();
  });

  it('keeps the refusal, on the band too, when the host’s route declines the way back to the board', async () => {
    const { store, engine } = engineOf();
    const user = userEvent.setup();
    // The host's route, which goes nowhere.
    const onNavigate = vi.fn();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        onNavigate={onNavigate}
        handOver={{
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'orders-1',
          scopeFilter: null,
          filter: null,
          from: {
            title: 'Operations',
            back: {
              kind: 'dashboard',
              definitionId: 'overview',
              instanceId: 'board-1',
              filters: { values: {} },
            },
          },
        }}
      />,
    );
    await screen.findByRole('heading', { level: 2, name: 'Mine' });
    await refuseSave(store, engine);
    const [refused] = engine.pendingWrites().values();

    await user.click(
      await screen.findByRole('button', { name: 'Back to Operations' }),
    );

    expect(onNavigate.mock.lastCall?.[0]).toMatchObject({ kind: 'dashboard' });
    expect([...engine.pendingWrites().values()]).toEqual([refused]);
    expect(
      screen.getByText(/The server refused this write: too big/),
    ).toBeTruthy();
  });
});
