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
import { StrictMode, useEffect } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type AnyViewRuntime,
  type DashboardViewConfig,
  type ViewInstance,
} from '../src/index.js';
import {
  useSaveCommands,
  useViewRuntime,
  type SaveCommands,
} from '../src/react/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { ViewSurface } from '../src/ui/kit/ViewSurface.js';
import { ViewHeader } from '../src/ui/workbench/ViewHeader.js';
import type { ViewWriteCallbacks } from '../src/ui/workbench/WriteOutcome.js';
import {
  dashboardConfig,
  deferred,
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

function engineOf() {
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
  return { store, engine };
}

async function openWorkbench({
  strict = false,
  before,
}: {
  strict?: boolean;
  /** Done to the engine before the workbench opens its view. */
  before?: (engine: ViewEngine) => Promise<unknown>;
} = {}) {
  const { store, engine } = engineOf();
  await before?.(engine);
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

/** The view's header alone, its save commands handed out after each commit. */
function Header({
  engine,
  runtime,
  onCommands,
  ...callbacks
}: {
  engine: ViewEngine;
  runtime: AnyViewRuntime;
  onCommands(commands: SaveCommands): void;
} & ViewWriteCallbacks) {
  const state = useViewRuntime(runtime);
  const commands = useSaveCommands(engine, runtime);
  useEffect(() => onCommands(commands));
  return (
    <ViewSurface>
      <ViewHeader
        state={state}
        kind="record"
        commands={commands}
        {...callbacks}
      />
    </ViewSurface>
  );
}

/**
 * The header of `orders-1`, for writes no gesture of the workbench sends:
 * two commands at once, a delete through the save commands.
 */
async function openHeader(callbacks: ViewWriteCallbacks = {}) {
  const { store, engine } = engineOf();
  const runtime = await engine.open('orders-1');
  let latest: SaveCommands | undefined;
  render(
    <Header
      engine={engine}
      runtime={runtime}
      onCommands={commands => {
        latest = commands;
      }}
      {...callbacks}
    />,
  );
  await screen.findByRole('button', { name: 'More view actions' });
  return {
    store,
    engine,
    runtime,
    user: userEvent.setup(),
    commands: () => latest!,
  };
}

/** The view's own save, refused by the store: an outcome its band holds. */
async function refuseSave(
  store: MemoryViewStore,
  engine: ViewEngine,
  runtime: AnyViewRuntime,
) {
  vi.spyOn(store, 'save').mockRejectedValueOnce(
    new ViewStoreError('INVALID', 'too big'),
  );
  await act(async () => {
    await engine.save(runtime).catch(() => undefined);
  });
  await screen.findByText(/The server refused this write: too big/);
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

describe('an aside outcome a retry turns into the view’s own (#8104)', () => {
  it('takes the aside down when the retried 设为共享 is answered on the band, and the next add goes', async () => {
    const { store, engine, user } = await openWorkbench();
    const [runtime] = engine.openRuntimes();
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('INVALID', 'too big'),
    );
    await act(async () => {
      await engine.save(runtime!).catch(() => undefined);
    });
    await screen.findByText(/The server refused this write: too big/);
    vi.spyOn(store, 'changeAudience')
      .mockRejectedValueOnce(lost())
      .mockRejectedValueOnce(new ViewStoreError('FORBIDDEN', 'no'));
    await user.click(more());
    await user.click(
      await screen.findByRole('menuitem', { name: 'Make shared' }),
    );
    await screen.findByText(/Changing who can see it got no answer/);

    // The band's refusal settled: the view holds nothing of its own now.
    await user.click(screen.getByRole('button', { name: 'Dismiss' }));
    await user.click(screen.getByRole('button', { name: 'Try again' }));

    // The replay's refusal is the band's, and the aside's unknown is gone.
    expect(
      await screen.findByText(/You may not write to this view/),
    ).toBeTruthy();
    expect(
      screen.queryByText(/Changing who can see it got no answer/),
    ).toBeNull();
    expect(
      [...engine.pendingWrites().values()].map(write => write.kind),
    ).toEqual(['rejected']);

    const dialog = await pickBoards(user);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(await lastPanel(store, 'board-1')).toMatchObject({
      instanceId: 'orders-1',
    });
  });

  it('keeps no aside for a 设为共享 whose unknown the view open in another runtime shows', async () => {
    let elsewhere: AnyViewRuntime | undefined;
    const { store, engine, user } = await openWorkbench({
      before: async engine => {
        elsewhere = await engine.open('orders-1');
      },
    });
    expect(engine.openRuntimes()).toHaveLength(2);
    vi.spyOn(store, 'changeAudience').mockRejectedValueOnce(lost());
    await user.click(more());
    await user.click(
      await screen.findByRole('menuitem', { name: 'Make shared' }),
    );

    // The engine shows it on the runtime it went out through, the first that
    // holds the view; that band answers for it.
    await waitFor(() =>
      expect(elsewhere!.getSnapshot().write?.kind).toBe('unknown'),
    );
    expect(screen.queryByRole('button', { name: 'Try again' })).toBeNull();
  });
});

describe('a command queued behind one that fills the aside slot (#8104)', () => {
  it('refuses a 设为共享 queued behind an add that ends unknown, and keeps the add’s', async () => {
    const { store, engine, runtime, commands } = await openHeader();
    await refuseSave(store, engine, runtime);
    const answer = deferred<ViewInstance>();
    let sent = false;
    vi.spyOn(store, 'save').mockImplementationOnce(() => {
      sent = true;
      return answer.promise;
    });
    const audience = vi
      .spyOn(store, 'changeAudience')
      .mockRejectedValueOnce(lost());

    await act(async () => {
      // Both pressed before the add answers: the second waits in the queue.
      const add = commands().addToDashboard!('board-1');
      const share = commands().changeAudience!('shared');
      await vi.waitFor(() => expect(sent).toBe(true));
      answer.reject(lost());
      await Promise.all([add, share]);
    });

    expect(commands().state.error?.code).toBe('view.write.unknown-pending');
    expect(commands().aside?.state).toMatchObject({
      kind: 'unknown',
      payload: { action: 'save', id: 'board-1' },
    });
    expect(audience).not.toHaveBeenCalled();
  });

  it('lets go of a conflict a 设为共享 queued behind the add takes down before it was drawn', async () => {
    const { store, engine, runtime, commands } = await openHeader();
    await refuseSave(store, engine, runtime);
    const answer = deferred<ViewInstance>();
    let sent = false;
    vi.spyOn(store, 'save').mockImplementationOnce(() => {
      sent = true;
      return answer.promise;
    });

    await act(async () => {
      // Both pressed before the add answers: the second waits in the queue.
      const add = commands().addToDashboard!('board-1');
      const share = commands().changeAudience!('shared');
      await vi.waitFor(() => expect(sent).toBe(true));
      // Someone else saved the board meanwhile.
      await store.save('board-1', board('board-1', 'Daily').config, '1', {
        requestId: 'other',
      });
      answer.reject(
        new ViewStoreError('CONFLICT', 'moved', {
          instance: await store.get('board-1'),
        }),
      );
      await Promise.all([add, share]);
    });

    // Main: the conflict stayed, and the next add conflicted on it again.
    expect(
      [...engine.pendingWrites().values()].map(write => write.kind),
    ).not.toContain('conflict');
    await act(async () => {
      await commands().addToDashboard!('board-1');
    });
    expect(await lastPanel(store, 'board-1')).toMatchObject({
      instanceId: 'orders-1',
    });
  });
});

describe('an aside unknown the host settles through the engine (#8104)', () => {
  it('sends the next add rather than waiting for an unknown the engine no longer holds', async () => {
    const { store, engine, commands } = await openHeader();
    vi.spyOn(store, 'save').mockRejectedValueOnce(lost());
    await act(async () => {
      await commands().addToDashboard!('board-1');
    });
    const [held] = [...engine.pendingWrites().values()];
    expect(held).toMatchObject({ kind: 'unknown' });

    // A host with buttons of its own, which never reads `aside`.
    act(() => engine.abandonWrite({ id: held!.requestId }));
    await act(async () => {
      await commands().addToDashboard!('board-2');
    });

    expect(commands().state.error).toBeNull();
    expect(await lastPanel(store, 'board-2')).toMatchObject({
      instanceId: 'orders-1',
    });
    expect(engine.pendingWrites().size).toBe(0);
  });
});

describe('a failure beside an aside outcome that is not its own (#8104)', () => {
  /** An add ending unknown in the slot, then a rename refused before it went. */
  async function refusedBesideAnAdd() {
    const opened = await openHeader();
    vi.spyOn(opened.store, 'save').mockRejectedValueOnce(lost());
    await act(async () => {
      await opened.commands().addToDashboard!('board-1');
    });
    await screen.findByText(/Adding to a dashboard got no answer/);
    await act(async () => {
      await opened.commands().rename('');
    });
    return opened;
  }

  it('says on the band a refusal that is not the aside write’s', async () => {
    const { commands } = await refusedBesideAnAdd();

    expect(commands().state.error?.code).toBe('view.title.empty');
    expect(screen.getByText('A view needs a title.')).toBeTruthy();
    expect(
      screen.getByText(/Adding to a dashboard got no answer/),
    ).toBeTruthy();
  });

  it('leaves that refusal in the error when the aside is abandoned', async () => {
    const { commands, user } = await refusedBesideAnAdd();
    await user.click(screen.getByRole('button', { name: 'Abandon' }));

    expect(commands().aside).toBeNull();
    expect(commands().state.error?.code).toBe('view.title.empty');
  });
});

describe('an aside write that is not an add, retried from 放进仪表盘’s dialog (#8104)', () => {
  it('tells the host a retried delete landed', async () => {
    const onDeleted = vi.fn();
    const onRecovered = vi.fn();
    const { store, engine, runtime, commands, user } = await openHeader({
      onDeleted,
      onRecovered,
    });
    await refuseSave(store, engine, runtime);
    vi.spyOn(store, 'delete').mockRejectedValueOnce(lost());
    await act(async () => {
      await commands().delete();
    });
    expect(commands().aside?.state).toMatchObject({
      kind: 'unknown',
      payload: { action: 'delete' },
    });

    const dialog = await pickBoards(user);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Try again' }),
    );

    await waitFor(() => expect(onDeleted).toHaveBeenCalledTimes(1));
    expect(onRecovered).toHaveBeenCalledWith('delete');
  });
});
