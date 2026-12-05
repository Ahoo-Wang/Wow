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
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { StrictMode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type DashboardViewConfig,
  type ViewInstance,
} from '../src/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import {
  dashboardConfig,
  mine,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';

afterEach(cleanup);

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

const lost = () => new ViewStoreError('UNAVAILABLE', 'answer lost');

async function openWorkbench({ strict = false } = {}) {
  const store = new MemoryViewStore({
    instances: [
      mine,
      pending,
      board('board-1', 'Daily'),
      board('board-2', 'Weekly'),
    ],
  });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  const user = userEvent.setup();
  const workbench = (
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId="orders-1"
    />
  );
  render(strict ? <StrictMode>{workbench}</StrictMode> : workbench);
  await screen.findAllByRole('row');
  return { store, engine, user };
}

const more = () => screen.getByRole('button', { name: 'More view actions' });

async function pickBoards(user: ReturnType<typeof userEvent.setup>) {
  await user.click(more());
  await user.click(
    await screen.findByRole('menuitem', { name: 'Add to dashboard…' }),
  );
  return screen.findByRole('dialog');
}

const lastPanel = async (store: MemoryViewStore, id: string) => {
  const config = (await store.get(id)).config as DashboardViewConfig;
  return config.panels[config.panels.length - 1];
};

describe('放进仪表盘 whose answer never came back (#8104)', () => {
  it('names the board, offers 重试 and 放弃 in the dialog, and the boards wait for it', async () => {
    const { store, engine, user } = await openWorkbench();
    vi.spyOn(store, 'save').mockRejectedValueOnce(lost());
    const dialog = await pickBoards(user);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );

    expect(
      await within(dialog).findByText(
        'Adding to “Daily” got no answer; it may already have gone through',
      ),
    ).toBeTruthy();
    // Main: the handle was dropped here, and nothing could reach it.
    expect([...engine.pendingWrites().values()]).toMatchObject([
      { kind: 'unknown', payload: { action: 'save', id: 'board-1' } },
    ]);
    // Another board would push it off the screen: it waits, beside the line
    // that says why and offers the way out.
    expect(
      within(dialog).getByRole('button', { name: 'Weekly' }),
    ).toHaveProperty('disabled', true);

    await user.click(within(dialog).getByRole('button', { name: 'Try again' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(await screen.findByText('Added to “Daily”')).toBeTruthy();
    expect(await lastPanel(store, 'board-1')).toMatchObject({
      instanceId: 'orders-1',
    });
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('lets it go on 放弃, and the next add goes', async () => {
    const { store, engine, user } = await openWorkbench();
    vi.spyOn(store, 'save').mockRejectedValueOnce(lost());
    const dialog = await pickBoards(user);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );
    await user.click(
      await within(dialog).findByRole('button', { name: 'Abandon' }),
    );

    expect(engine.pendingWrites().size).toBe(0);
    const weekly = within(dialog).getByRole('button', { name: 'Weekly' });
    expect(weekly).toHaveProperty('disabled', false);
    await user.click(weekly);
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(await lastPanel(store, 'board-2')).toMatchObject({
      instanceId: 'orders-1',
    });
  });

  it('keeps it on the band when the dialog is closed, where 重试 still lands it', async () => {
    const { store, engine, user } = await openWorkbench();
    vi.spyOn(store, 'save').mockRejectedValueOnce(lost());
    const dialog = await pickBoards(user);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );
    await within(dialog).findByRole('button', { name: 'Try again' });
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

    expect(
      screen.getByText(
        'Adding to a dashboard got no answer; it may already have gone through',
      ),
    ).toBeTruthy();
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(await lastPanel(store, 'board-1')).toMatchObject({
      instanceId: 'orders-1',
    });
  });

  it('says a conflict, settles it once after saying it (Strict Mode too), and the next press reads the board afresh', async () => {
    const { store, engine, user } = await openWorkbench({ strict: true });
    // Whether the sentence was on screen at the moment it was settled.
    const original = engine.abandonWrite.bind(engine);
    const saidWhenSettled: boolean[] = [];
    const abandon = vi
      .spyOn(engine, 'abandonWrite')
      .mockImplementation(target => {
        saidWhenSettled.push(
          screen.queryAllByText(/Someone else saved that dashboard/).length > 0,
        );
        original(target);
      });
    const dialog = await pickBoards(user);
    const daily = await within(dialog).findByRole('button', { name: 'Daily' });
    // Someone else saved the board after the list was read.
    await store.save('board-1', board('board-1', 'Daily').config, '1', {
      requestId: 'other',
    });
    await user.click(daily);

    expect((await within(dialog).findByRole('alert')).textContent).toMatch(
      /Someone else saved that dashboard meanwhile/,
    );
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(saidWhenSettled).toEqual([true]);
    // No overwrite: it would put back the board as read before that save.
    expect(within(dialog).queryByRole('button', { name: /mine/i })).toBeNull();

    await user.click(within(dialog).getByRole('button', { name: 'Daily' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(await lastPanel(store, 'board-1')).toMatchObject({
      instanceId: 'orders-1',
    });
    expect(abandon).toHaveBeenCalledTimes(1);
  });

  it('says a refusal and leaves nothing held', async () => {
    const { store, engine, user } = await openWorkbench();
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'no'),
    );
    const dialog = await pickBoards(user);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );

    expect((await within(dialog).findByRole('alert')).textContent).toMatch(
      /You may not write to this view/,
    );
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    await user.click(within(dialog).getByRole('button', { name: 'Dismiss' }));
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });
});

describe('a write sent through the view while it shows an outcome of its own (#8104)', () => {
  it('keeps 设为共享’s unknown beside the view’s refused save, with 重试 and 放弃', async () => {
    const { store, engine, user } = await openWorkbench();
    const [runtime] = engine.openRuntimes();
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('INVALID', 'too big'),
    );
    await act(async () => {
      await engine.save(runtime!).catch(() => undefined);
    });
    await screen.findByText(/The server refused this write: too big/);

    vi.spyOn(store, 'changeAudience').mockRejectedValueOnce(lost());
    await user.click(more());
    await user.click(
      await screen.findByRole('menuitem', { name: 'Make shared' }),
    );

    // Main: set on no runtime, and the handle dropped.
    expect(
      await screen.findByText(
        'Changing who can see it got no answer; it may already have gone through',
      ),
    ).toBeTruthy();
    // The view's own refusal is still the band's.
    expect(
      screen.getByText(/The server refused this write: too big/),
    ).toBeTruthy();

    await user.click(screen.getByRole('button', { name: 'Try again' }));
    await waitFor(() =>
      expect(
        screen.queryByText(/Changing who can see it got no answer/),
      ).toBeNull(),
    );
    expect((await store.get('orders-1')).scope).toBe('shared');
    expect(
      [...engine.pendingWrites().values()].map(write => write.kind),
    ).toEqual(['rejected']);
  });
});
