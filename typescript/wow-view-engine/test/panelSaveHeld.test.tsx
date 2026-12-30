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
import { ledgerOf } from '../src/runtime/ledgerFeed.js';
import { useViewList, useViewManager } from '../src/react/index.js';
import { DashboardWorkbench, ViewManager } from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { pending } from './fixtures/dashboard.js';

afterEach(cleanup);

/**
 * #8104, a panel's 另存为视图 and 复制…并替换: the dialog holds the one
 * outcome it sent, and does not close on an `unknown` it would strand.
 */

const owned: DashboardPanel = {
  id: 'mine',
  kind: 'view',
  title: 'Mine',
  owned: { definitionId: 'orders', config: analysisConfig() },
  bindings: [],
  layout: { x: 0, y: 0, w: 12, h: 4 },
} as DashboardPanel;

const board = (id: string, title: string): ViewInstance => ({
  id,
  definitionId: 'overview',
  title,
  scope: 'shared',
  revision: '1',
  config: dashboardConfig({ panels: [owned] }),
});

/** A saved orders view titled as the panel, for 发布为系统视图. */
const sameTitle: ViewInstance = {
  id: 'same-title',
  definitionId: 'orders',
  title: 'Mine',
  scope: 'shared',
  revision: '1',
  config: analysisConfig(),
};

type Answer = 'ok' | 'lost' | 'forbidden';

function setup() {
  const store = new MemoryViewStore({
    instances: [
      pending,
      sameTitle,
      board('board', 'Operations'),
      board('other', 'Other'),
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
  const create = store.create.bind(store);
  const answers: Answer[] = [];
  vi.spyOn(store, 'create').mockImplementation(async (...args) => {
    const answer = answers.shift() ?? 'ok';
    if (answer === 'forbidden')
      throw new ViewStoreError('FORBIDDEN', 'not yours');
    const made = await create(...args);
    if (answer === 'lost')
      throw new ViewStoreError('UNAVAILABLE', 'Answer lost after commit');
    return made;
  });
  const runtime = () =>
    engine
      .openRuntimes()
      .find(
        (open): open is DashboardViewRuntime =>
          open instanceof DashboardViewRuntime,
      ) ?? null;
  return { engine, store, answers, runtime };
}

type User = ReturnType<typeof userEvent.setup>;

async function promote(user: User) {
  await user.click(await screen.findByRole('button', { name: 'Edit' }));
  await screen.findByRole('region', { name: 'Editing' });
  await user.click(
    await screen.findByRole('button', { name: 'Actions for “Mine”' }),
  );
  const menu = await screen.findByRole('menu');
  await user.click(
    within(menu).getByRole('menuitem', { name: 'Save as a view…' }),
  );
  return screen.findByRole('dialog', { name: 'Save as a view' });
}

/**
 * A press that lands in the turn after the ledger next moves: once the write
 * that moved it is done, and before React draws what it moved to — this
 * listener is subscribed before anything is rendered, so its turn is queued
 * ahead of React's. What it presses is found then, as drawn before the move.
 */
function pressAsTheLedgerMoves(engine: ViewEngine) {
  let armed: (() => HTMLElement) | null = null;
  ledgerOf(engine)!.subscribe(() => {
    const target = armed;
    armed = null;
    if (target) queueMicrotask(() => fireEvent.click(target()));
  });
  return (target: () => HTMLElement) => {
    armed = target;
  };
}

async function opened(answers: Answer[] = []) {
  const user = userEvent.setup({ pointerEventsCheck: 0 });
  const context = setup();
  context.answers.push(...answers);
  const press = pressAsTheLedgerMoves(context.engine);
  const view = render(
    <DashboardWorkbench
      engine={context.engine}
      definitionId="overview"
      instanceId="board"
    />,
  );
  const dialog = await promote(user);
  return { ...context, user, view, dialog, press };
}

const submit = (user: User, dialog: HTMLElement) =>
  user.click(within(dialog).getByRole('button', { name: 'Save view' }));

/** The four ways a user closes a dialog. */
const dismissals: [
  string,
  (user: User, dialog: HTMLElement) => Promise<void>,
][] = [
  [
    'the close control',
    (user, dialog) =>
      user.click(within(dialog).getByRole('button', { name: 'Close' })),
  ],
  [
    'Cancel',
    (user, dialog) =>
      user.click(within(dialog).getByRole('button', { name: 'Cancel' })),
  ],
  ['Escape', user => user.keyboard('{Escape}')],
  [
    'a click outside',
    async user => {
      const backdrop = document.querySelector<HTMLElement>(
        '[data-slot="dialog-overlay"]',
      );
      if (!backdrop) throw new Error('no backdrop');
      await user.click(backdrop);
    },
  ],
];

const unknowns = (engine: ViewEngine) =>
  [...engine.pendingWrites().values()].filter(
    state => state.kind === 'unknown',
  );

describe('a panel’s save dialog holding an unknown (#8104)', () => {
  it.each(dismissals)(
    'refuses %s while it holds an unknown',
    async (_, dismiss) => {
      const { user, dialog, engine } = await opened(['lost']);
      await submit(user, dialog);
      await within(dialog).findByRole('button', { name: 'Try again' });

      await dismiss(user, dialog);

      expect(screen.getByRole('dialog', { name: 'Save as a view' })).toBe(
        dialog,
      );
      expect(unknowns(engine)).toHaveLength(1);
    },
  );

  it.each(dismissals)(
    'closes on %s when nothing is held, as on main',
    async (_, dismiss) => {
      const { user, dialog } = await opened();
      await dismiss(user, dialog);
      await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    },
  );

  it.each(dismissals)(
    'closes on %s after a refusal, which is said and settled',
    async (_, dismiss) => {
      const { user, dialog, engine } = await opened(['forbidden']);
      await submit(user, dialog);
      expect(
        (await within(dialog).findByRole('alert')).textContent,
      ).toBeTruthy();
      await waitFor(() => expect(engine.pendingWrites().size).toBe(0));

      await dismiss(user, dialog);
      await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    },
  );

  it('sends no second create under another title, and says why and what to do', async () => {
    const { user, dialog, store } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });
    const title = within(dialog).getByRole('textbox', { name: 'Title' });
    await user.clear(title);
    await user.type(title, 'Another');

    const save = within(dialog).getByRole('button', {
      name: 'Save view',
    }) as HTMLButtonElement;
    expect(save.disabled).toBe(true);
    expect(
      within(dialog).getByText(
        'It may already have been created, so nothing is saved under another title until you try it again or abandon it.',
      ),
    ).toBeTruthy();
    expect(store.create).toHaveBeenCalledTimes(1);
  });

  it('retries in place, and closes once the view is made, the panel pointing at it', async () => {
    const { user, dialog, engine, runtime, store } = await opened(['lost']);
    await submit(user, dialog);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Try again' }),
    );

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(engine.pendingWrites().size).toBe(0);
    const made = (await store.list('orders')).items.filter(
      item => item.title === 'Mine' && item.id !== 'same-title',
    );
    expect(made).toHaveLength(1);
    expect(runtime()?.getSnapshot().draft.panels[0]).toMatchObject({
      instanceId: made[0]!.id,
    });
  });

  it('says nothing was saved by a retry whose view was deleted since, and saves again', async () => {
    const { user, dialog, engine, runtime, store } = await opened(['lost']);
    await submit(user, dialog);
    const again = await within(dialog).findByRole('button', {
      name: 'Try again',
    });
    const made = async () =>
      (await engine.list('orders')).items.filter(
        item => item.title === 'Mine' && item.id !== 'same-title',
      );
    const [first] = await made();
    await engine.delete(first!.id);
    await user.click(again);

    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(screen.getByRole('dialog', { name: 'Save as a view' })).toBe(dialog);
    expect(runtime()?.getSnapshot().draft.panels[0]).toMatchObject({
      owned: { definitionId: 'orders' },
    });

    await submit(user, dialog);
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const [second] = await made();
    expect(second!.id).not.toBe(first!.id);
    expect(await store.get(second!.id)).toMatchObject({ title: 'Mine' });
  });

  it('says a retry the store refuses, as the first refusal is said, then settles it', async () => {
    const { user, dialog, engine } = await opened(['lost', 'forbidden']);
    await submit(user, dialog);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Try again' }),
    );

    expect((await within(dialog).findByRole('alert')).textContent).toBe(
      'You may not write to this view.',
    );
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(within(dialog).getByRole('alert').textContent).toBe(
      'You may not write to this view.',
    );
    expect(
      (
        within(dialog).getByRole('button', {
          name: 'Save view',
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(false);
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('abandons only once the user confirms the view may have been made, and then closes', async () => {
    const { user, dialog, engine } = await opened(['lost']);
    await submit(user, dialog);
    await user.click(
      await within(dialog).findByRole('button', { name: 'Abandon' }),
    );
    expect(
      within(dialog).getByText(
        'The view may already have been created. Abandon it anyway?',
      ),
    ).toBeTruthy();
    await user.click(within(dialog).getByRole('button', { name: 'Keep it' }));
    expect(unknowns(engine)).toHaveLength(1);

    await user.click(within(dialog).getByRole('button', { name: 'Abandon' }));
    await user.click(within(dialog).getByRole('button', { name: 'Abandon' }));

    expect(engine.pendingWrites().size).toBe(0);
    expect(
      (
        within(dialog).getByRole('button', {
          name: 'Save view',
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(false);
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });
});

describe('a panel’s save dialog whose unknown is settled elsewhere (#8104)', () => {
  it('no longer says the create got no answer once the ledger does not hold it', async () => {
    const { user, dialog, engine, view } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });
    const [unknown] = unknowns(engine);

    // The host settles it through the engine, and draws the board again.
    act(() => engine.abandonWrite({ id: unknown!.requestId }));
    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board"
      />,
    );

    expect(engine.pendingWrites().size).toBe(0);
    expect(
      within(dialog).queryByRole('button', { name: 'Try again' }),
    ).toBeNull();
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });

  it('closes with saved feedback when another entrance retries and lands its unknown create (#8179)', async () => {
    const { user, dialog, engine, runtime, store } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });
    const [unknown] = unknowns(engine);

    // Another entrance (such as a host's `engine.retryWrite`) lands the create.
    await act(async () => {
      await engine.retryWrite({ id: unknown!.requestId });
    });

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(engine.pendingWrites().size).toBe(0);
    expect(
      screen.getByText('“Mine” was saved as a view; this panel shows it now'),
    ).toBeTruthy();
    const made = (await store.list('orders')).items.filter(
      item => item.title === 'Mine' && item.id !== 'same-title',
    );
    expect(made).toHaveLength(1);
    expect(runtime()?.getSnapshot().draft.panels[0]).toMatchObject({
      instanceId: made[0]!.id,
    });
  });

  it('says a refusal another entrance’s retry left under its create, then lets it go, and abandons nothing', async () => {
    const { user, dialog, engine, answers, press } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });
    const [unknown] = unknowns(engine);

    // The host retries it by id, and the store refuses it this time; the
    // confirm lands before the dialog draws again.
    await user.click(within(dialog).getByRole('button', { name: 'Abandon' }));
    answers.push('forbidden');
    press(() => {
      expect(engine.pendingWrites().get(unknown!.requestId)?.kind).toBe(
        'rejected',
      );
      return within(dialog).getByRole('button', { name: 'Abandon' });
    });
    await act(async () => {
      await engine.retryWrite({ id: unknown!.requestId }).catch(() => null);
    });

    // Drawn again from the ledger: the refusal is said, then let go.
    expect((await within(dialog).findByRole('alert')).textContent).toBe(
      'You may not write to this view.',
    );
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(within(dialog).getByRole('alert').textContent).toBe(
      'You may not write to this view.',
    );
  });
});

describe('what a dialog it cannot refuse leaves in the ledger (#8104 left-over)', () => {
  const leftOver = (engine: ViewEngine) => {
    const [state] = unknowns(engine);
    expect(state?.payload).toMatchObject({ action: 'create' });
    return state;
  };

  it('the workbench unmounting leaves the unknown create', async () => {
    const { user, dialog, engine, view } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });

    view.unmount();

    expect(leftOver(engine)).toBeDefined();
  });

  it('the board switched leaves the unknown create', async () => {
    const { user, dialog, engine, view } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });

    view.rerender(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="other"
      />,
    );

    await waitFor(() =>
      expect(screen.queryByRole('button', { name: 'Try again' })).toBeNull(),
    );
    expect(leftOver(engine)).toBeDefined();
  });

  it('the panel no longer owned leaves the unknown create', async () => {
    const { user, dialog, engine, runtime } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });

    act(() => runtime()!.removePanel('mine'));

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(leftOver(engine)).toBeDefined();
  });

  it('exposes retry and abandon in a panel save dialog that hits a left-over unknown (#8179)', async () => {
    const { user, dialog, engine, view } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });
    view.unmount();

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board"
      />,
    );
    const again = await promote(user);
    await submit(user, again);
    expect((await within(again).findByRole('alert')).textContent).toBe(
      'The last create has not been confirmed yet. Retry it or abandon it before writing again.',
    );
    expect(
      within(again).getByRole('button', { name: 'Try again' }),
    ).toBeTruthy();
    expect(within(again).getByRole('button', { name: 'Abandon' })).toBeTruthy();

    // Still dismissible when not holding its own create; retry settles the
    // left-over and unblocks the dialog.
    await user.click(within(again).getByRole('button', { name: 'Try again' }));
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(within(again).queryByRole('alert')).toBeNull();
    expect(
      within(again).queryByRole('button', { name: 'Try again' }),
    ).toBeNull();
    expect(
      (
        within(again).getByRole('button', {
          name: 'Save view',
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(false);
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('lets a panel save dialog abandon a left-over unknown and then save (#8179)', async () => {
    const { user, dialog, engine, runtime, view } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });
    view.unmount();

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="board"
      />,
    );
    const again = await promote(user);
    await submit(user, again);
    await user.click(
      await within(again).findByRole('button', { name: 'Abandon' }),
    );
    await user.click(within(again).getByRole('button', { name: 'Abandon' }));

    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(within(again).queryByRole('alert')).toBeNull();

    await submit(user, again);
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(runtime()?.getSnapshot().draft.panels[0]).toMatchObject({
      instanceId: expect.any(String),
    });
  });

  it('exposes retry and abandon on a manager row when 发布为系统视图 hits a left-over unknown (#8179)', async () => {
    const { user, dialog, engine, view } = await opened(['lost']);
    await submit(user, dialog);
    await within(dialog).findByRole('button', { name: 'Try again' });
    view.unmount();

    // The engine itself still refuses duplicate creates at the runtime boundary.
    const refusal = await engine
      .publishAsSystem('same-title')
      .catch((error: unknown) => error);
    expect(refusal).toMatchObject({
      issue: { code: 'view.write.unknown-pending' },
    });

    function OrdersManager() {
      const list = useViewList(engine, 'orders');
      const manager = useViewManager(engine, 'orders', { list });
      return (
        <ViewManager
          manager={manager}
          list={list}
          open={true}
          onOpenChange={() => {}}
        />
      );
    }

    render(<OrdersManager />);
    const [title] = await screen.findAllByText('Mine');
    const row = title!.closest<HTMLElement>('[data-slot="view-manager-row"]')!;
    const publish = within(row).getByRole('button', {
      name: 'Publish as a system view',
    });
    await user.click(publish);

    const retry = await within(row).findByRole('button', { name: 'Try again' });
    expect(within(row).getByRole('button', { name: 'Abandon' })).toBeTruthy();

    await user.click(retry);
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(within(row).queryByRole('button', { name: 'Try again' })).toBeNull();
  });
});
