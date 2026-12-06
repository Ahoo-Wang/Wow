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
  type AnyViewRuntime,
  type Issue,
  type ViewInstance,
} from '../src/index.js';
import { useSaveCommands, useViewRuntime } from '../src/react/index.js';
import {
  DataWorkbench,
  ViewHeader,
  ViewHost,
  ViewSurface,
} from '../src/ui/index.js';
import {
  AddToDashboardDialog,
  addAnswered,
} from '../src/ui/workbench/AddToDashboardDialog.js';
import { ledgerOf } from '../src/runtime/writeLedger.js';
import { InReachContext } from '../src/ui/workbench/engineInReach.js';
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

/**
 * #8104, 放进仪表盘: what an add left in the engine is drawn on its board's
 * row, read from the ledger, and reached from there — never only on a line
 * that the next opening clears.
 */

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

type Answer = 'ok' | 'lost' | 'conflict' | 'forbidden' | 'hold' | 'hold-lost';

function engineWith() {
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
  const save = store.save.bind(store);
  const answers: Answer[] = [];
  let release: () => void = () => {};
  vi.spyOn(store, 'save').mockImplementation(async (...args) => {
    const answer = answers.shift() ?? 'ok';
    if (answer === 'conflict') throw new ViewStoreError('CONFLICT', 'moved on');
    if (answer === 'forbidden')
      throw new ViewStoreError('FORBIDDEN', 'not yours');
    if (answer === 'hold' || answer === 'hold-lost')
      await new Promise<void>(resolve => {
        release = resolve;
      });
    const saved = await save(...args);
    if (answer === 'lost' || answer === 'hold-lost')
      throw new ViewStoreError('UNAVAILABLE', 'Answer lost after commit');
    return saved;
  });
  return {
    store,
    engine,
    answers,
    release: () => release(),
  };
}

async function openDialog(engine: ViewEngine) {
  const user = userEvent.setup();
  render(
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId="orders-1"
    />,
  );
  await screen.findAllByRole('row');
  const reopen = async () => {
    await user.click(screen.getByRole('button', { name: 'More view actions' }));
    await user.click(
      await screen.findByRole('menuitem', { name: 'Add to dashboard…' }),
    );
    const dialog = await screen.findByRole('dialog');
    await within(dialog).findByRole('button', { name: 'Daily' });
    return dialog;
  };
  return { user, dialog: await reopen(), reopen };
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

const row = (dialog: HTMLElement, id: string) =>
  dialog.querySelector<HTMLElement>(`[data-board="${id}"]`)!;
// By the board's title alone: a spinner joins the name while its add is out.
const button = (dialog: HTMLElement, name: string) =>
  within(dialog).getByRole('button', {
    name: new RegExp(`${name}$`),
  }) as HTMLButtonElement;

describe('放进仪表盘: an add’s outcome on its board’s row (#8104)', () => {
  it('draws an unknown add on its board, stops only that board, and finds it again after closing', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog, reopen } = await openDialog(engine);
    answers.push('lost');

    await user.click(button(dialog, 'Daily'));

    await within(row(dialog, 'board-1')).findByRole('button', {
      name: 'Try again',
    });
    expect(button(dialog, 'Daily').disabled).toBe(true);
    expect(button(dialog, 'Weekly').disabled).toBe(false);

    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const again = await reopen();
    expect(
      within(row(again, 'board-1')).getByRole('button', { name: 'Try again' }),
    ).toBeTruthy();
    expect(button(again, 'Daily').disabled).toBe(true);
  });

  it('retries the unknown add in place, and once it lands says so as an add does', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    await user.click(
      await within(row(dialog, 'board-1')).findByRole('button', {
        name: 'Try again',
      }),
    );

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(await screen.findByText('Added to “Daily”')).toBeTruthy();
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('abandons the unknown add only once the user confirms it may have landed', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    const daily = row(dialog, 'board-1');

    await user.click(
      await within(daily).findByRole('button', { name: 'Abandon' }),
    );
    expect(
      within(daily).getByText(
        'This add may already have landed on “Daily”. Abandon it anyway?',
      ),
    ).toBeTruthy();
    await user.click(within(daily).getByRole('button', { name: 'Keep it' }));
    expect(engine.pendingWrites().size).toBe(1);

    await user.click(within(daily).getByRole('button', { name: 'Abandon' }));
    await user.click(within(daily).getByRole('button', { name: 'Abandon' }));
    expect(engine.pendingWrites().size).toBe(0);
    expect(
      within(daily).queryByRole('button', { name: 'Try again' }),
    ).toBeNull();
    expect(button(dialog, 'Daily').disabled).toBe(false);
    // Given up on, it is no failure to announce (R1-3).
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });

  it.each([
    [
      'conflict',
      'Someone else saved this dashboard first, so the view was not added. Try again.',
    ],
    ['forbidden', 'You may not write to this view.'],
  ] as const)(
    'says a %s once, settles it, and keeps the sentence for this opening only',
    async (answer, sentence) => {
      const { engine, answers } = engineWith();
      const { user, dialog, reopen } = await openDialog(engine);
      answers.push(answer);
      // Let go only once its sentence is on screen.
      const onScreen: boolean[] = [];
      const abandon = engine.abandonWrite.bind(engine);
      vi.spyOn(engine, 'abandonWrite').mockImplementation(target => {
        onScreen.push(row(dialog, 'board-1').textContent!.includes(sentence));
        abandon(target);
      });

      await user.click(button(dialog, 'Daily'));

      expect(
        await within(row(dialog, 'board-1')).findByText(sentence),
      ).toBeTruthy();
      await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
      expect(onScreen).toEqual([true]);
      expect(within(row(dialog, 'board-1')).getByText(sentence)).toBeTruthy();
      expect(button(dialog, 'Daily').disabled).toBe(false);

      await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
      await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
      const again = await reopen();
      expect(within(again).queryByText(sentence)).toBeNull();
    },
  );

  it('draws every entry a board holds: each definite answer said, the unknown with its ways out', async () => {
    const { engine, answers } = engineWith();
    // Two adds sent while no dialog was open: refused, then unanswered.
    answers.push('forbidden', 'lost');
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    expect(engine.pendingWrites().size).toBe(2);

    const { dialog } = await openDialog(engine);
    const daily = row(dialog, 'board-1');

    expect(
      await within(daily).findByText('You may not write to this view.'),
    ).toBeTruthy();
    expect(
      within(daily).getByRole('button', { name: 'Try again' }),
    ).toBeTruthy();
    // The refusal is settled once drawn; the unknown is the user's.
    await waitFor(() => expect(engine.pendingWrites().size).toBe(1));
    expect([...engine.pendingWrites().values()][0]!.kind).toBe('unknown');
  });

  it('while its add is in flight, stops every board and draws no outcome yet', async () => {
    const { engine, answers, release } = engineWith();
    const { user, dialog } = await openDialog(engine);
    answers.push('hold');

    await user.click(button(dialog, 'Daily'));

    await waitFor(() => expect(button(dialog, 'Daily').disabled).toBe(true));
    expect(button(dialog, 'Weekly').disabled).toBe(true);
    expect(dialog.querySelector('[data-slot="write-outcome"]')).toBeNull();
    release();
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('refuses this view’s add behind another view’s unknown add with main’s sentence, and draws that one nowhere here', async () => {
    const { engine, answers } = engineWith();
    answers.push('lost');
    await engine.addToDashboard('board-1', 'pending').catch(() => null);

    const { user, dialog } = await openDialog(engine);
    expect(button(dialog, 'Daily').disabled).toBe(false);
    expect(dialog.querySelector('[data-slot="write-outcome"]')).toBeNull();

    await user.click(button(dialog, 'Daily'));

    expect((await within(dialog).findByRole('alert')).textContent).toBe(
      'The last save has not been confirmed yet. Retry it or abandon it before writing again.',
    );
    expect(engine.pendingWrites().size).toBe(1);
  });

  it('redraws harmlessly when the add was settled elsewhere before the press', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    const retry = await within(row(dialog, 'board-1')).findByRole('button', {
      name: 'Try again',
    });
    const [id] = [...engine.pendingWrites().keys()];

    // Settled through another entrance in the turn of the press: the press
    // lands on the row as it was drawn, before the ledger draws it again.
    act(() => {
      engine.abandonWrite({ id: id! });
      fireEvent.click(retry);
    });

    await waitFor(() =>
      expect(
        within(row(dialog, 'board-1')).queryByRole('button', {
          name: 'Try again',
        }),
      ).toBeNull(),
    );
    expect(button(dialog, 'Daily').disabled).toBe(false);
    expect(screen.getByRole('dialog')).toBe(dialog);
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });

  it('redraws harmlessly when the add was settled elsewhere before an abandon', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    const daily = row(dialog, 'board-1');
    await user.click(
      await within(daily).findByRole('button', { name: 'Abandon' }),
    );
    const [id] = [...engine.pendingWrites().keys()];

    // As above: the confirm lands on the row as it was drawn.
    act(() => {
      engine.abandonWrite({ id: id! });
      fireEvent.click(within(daily).getByRole('button', { name: 'Abandon' }));
    });

    expect(
      within(daily).queryByRole('button', { name: 'Try again' }),
    ).toBeNull();
    expect(button(dialog, 'Daily').disabled).toBe(false);
    expect(screen.getByRole('dialog')).toBe(dialog);
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });

  it('says nothing of an unknown add settled elsewhere while no press is made here', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    await within(row(dialog, 'board-1')).findByRole('button', {
      name: 'Try again',
    });
    const [id] = [...engine.pendingWrites().keys()];

    // Reader 9's probe (R9-2): no press here clears the command's failure,
    // so only the ledger, which holds no add of the view, ends its sentence.
    act(() => engine.abandonWrite({ id: id! }));

    await waitFor(() =>
      expect(
        within(row(dialog, 'board-1')).queryByRole('button', {
          name: 'Try again',
        }),
      ).toBeNull(),
    );
    expect(button(dialog, 'Daily').disabled).toBe(false);
    expect(within(dialog).queryByRole('alert')).toBeNull();
  });

  it.each([
    ['a retry lands', 'Try again'],
    ['it is abandoned', 'Abandon'],
  ] as const)(
    'no longer says in the header that the add failed once %s in the dialog',
    async (_, press) => {
      const { engine, answers } = engineWith();
      const { user, dialog } = await openDialog(engine);
      answers.push('lost');
      await user.click(button(dialog, 'Daily'));
      const daily = row(dialog, 'board-1');
      await within(daily).findByRole('button', { name: press });
      const header = document.querySelector<HTMLElement>(
        '[data-slot="view-header-band"]',
      )!;
      expect(header.textContent).toContain(
        'It could not be added to the dashboard.',
      );

      await user.click(within(daily).getByRole('button', { name: press }));
      if (press === 'Abandon')
        await user.click(within(daily).getByRole('button', { name: press }));

      await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
      await waitFor(() =>
        expect(header.textContent).not.toContain(
          'It could not be added to the dashboard.',
        ),
      );
    },
  );

  it('lets go of nothing it did not draw: an unknown add retried elsewhere into a refusal is drawn again, not abandoned', async () => {
    const { engine, answers } = engineWith();
    const press = pressAsTheLedgerMoves(engine);
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    const daily = row(dialog, 'board-1');
    await user.click(
      await within(daily).findByRole('button', { name: 'Abandon' }),
    );
    const [unknown] = engine.pendingWrites().values();

    // Another entrance retries it, and the store refuses it this time; the
    // confirm lands in the same turn, before the dialog draws again.
    answers.push('forbidden');
    press(() => {
      expect(engine.pendingWrites().get(unknown!.requestId)?.kind).toBe(
        'rejected',
      );
      return within(daily).getByRole('button', { name: 'Abandon' });
    });
    await act(async () => {
      await engine.retryWrite({ id: unknown!.requestId }).catch(() => null);
    });

    // Drawn again from the ledger: the refusal is said, then let go.
    expect(
      await within(daily).findByText('You may not write to this view.'),
    ).toBeTruthy();
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
  });

  it('replays nothing it did not draw: an unknown add retried elsewhere into a refusal is drawn again, not sent', async () => {
    const { engine, store, answers } = engineWith();
    const press = pressAsTheLedgerMoves(engine);
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    const daily = row(dialog, 'board-1');
    await within(daily).findByRole('button', { name: 'Try again' });
    const [unknown] = engine.pendingWrites().values();

    // Another entrance retries it, and the store refuses it this time; the
    // press lands in the same turn, before the dialog draws again.
    answers.push('forbidden');
    const sends = vi.mocked(store.save).mock.calls.length + 1;
    press(() => {
      expect(engine.pendingWrites().get(unknown!.requestId)?.kind).toBe(
        'rejected',
      );
      return within(daily).getByRole('button', { name: 'Try again' });
    });
    await act(async () => {
      await engine.retryWrite({ id: unknown!.requestId }).catch(() => null);
    });

    // Drawn again from the ledger: the refusal is said, then let go, and
    // the refused add is not sent again.
    expect(
      await within(daily).findByText('You may not write to this view.'),
    ).toBeTruthy();
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(vi.mocked(store.save).mock.calls.length).toBe(sends);
    expect(screen.queryByText('Added to “Daily”')).toBeNull();
  });

  it('replays on the first press an unknown add retried elsewhere into another unknown', async () => {
    const { engine, store, answers } = engineWith();
    const press = pressAsTheLedgerMoves(engine);
    const { user, dialog } = await openDialog(engine);
    answers.push('lost');
    await user.click(button(dialog, 'Daily'));
    const daily = row(dialog, 'board-1');
    await within(daily).findByRole('button', { name: 'Try again' });
    const [unknown] = engine.pendingWrites().values();

    // Another entrance retries it, and it gets no answer again; the press
    // lands in the same turn, on what reads the same before it is drawn
    // again.
    answers.push('lost');
    const sends = vi.mocked(store.save).mock.calls.length + 1;
    press(() => {
      const again = engine.pendingWrites().get(unknown!.requestId);
      expect(again?.kind).toBe('unknown');
      expect(again).not.toBe(unknown);
      return within(daily).getByRole('button', { name: 'Try again' });
    });
    await act(async () => {
      await engine.retryWrite({ id: unknown!.requestId }).catch(() => null);
    });

    // The one press replays the request the ledger still holds unanswered.
    expect(await screen.findByText('Added to “Daily”')).toBeTruthy();
    expect(vi.mocked(store.save).mock.calls.length).toBe(sends + 1);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('keeps saying in the header that an add failed while another add of the view is still unknown', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog } = await openDialog(engine);
    const failure = 'It could not be added to the dashboard.';
    const header = document.querySelector<HTMLElement>(
      '[data-slot="view-header-band"]',
    )!;
    answers.push('lost', 'lost');
    await user.click(button(dialog, 'Daily'));
    const daily = row(dialog, 'board-1');
    await within(daily).findByRole('button', { name: 'Abandon' });
    await user.click(button(dialog, 'Weekly'));
    await within(row(dialog, 'board-2')).findByRole('button', {
      name: 'Abandon',
    });
    expect(engine.pendingWrites().size).toBe(2);

    await user.click(within(daily).getByRole('button', { name: 'Abandon' }));
    await user.click(within(daily).getByRole('button', { name: 'Abandon' }));

    await waitFor(() => expect(engine.pendingWrites().size).toBe(1));
    expect(header.textContent).toContain(failure);
    const weekly = row(dialog, 'board-2');
    await user.click(within(weekly).getByRole('button', { name: 'Abandon' }));
    await user.click(within(weekly).getByRole('button', { name: 'Abandon' }));
    await waitFor(() => expect(header.textContent).not.toContain(failure));
  });

  it('keeps saying in the header that an add failed when the last add sent is abandoned first and another is still unknown', async () => {
    const { engine, answers } = engineWith();
    const { user, dialog } = await openDialog(engine);
    const failure = 'It could not be added to the dashboard.';
    const header = document.querySelector<HTMLElement>(
      '[data-slot="view-header-band"]',
    )!;
    answers.push('lost', 'lost');
    await user.click(button(dialog, 'Daily'));
    await within(row(dialog, 'board-1')).findByRole('button', {
      name: 'Abandon',
    });
    await user.click(button(dialog, 'Weekly'));
    const weekly = row(dialog, 'board-2');
    await within(weekly).findByRole('button', { name: 'Abandon' });

    // An add's `unknown` is not the band's: the line follows every add of
    // the view, not the last one sent.
    await user.click(within(weekly).getByRole('button', { name: 'Abandon' }));
    await user.click(within(weekly).getByRole('button', { name: 'Abandon' }));

    await waitFor(() => expect(engine.pendingWrites().size).toBe(1));
    // Read again at the workbench's next render, here for an edit.
    act(() => engine.openRuntimes()[0]!.edit({ pageSize: 44 }));
    expect(header.textContent).toContain(failure);
  });

  it.each([
    ['forbidden', 'You may not write to this view.'],
    [
      'conflict',
      'Someone else saved this dashboard first, so the view was not added. Try again.',
    ],
  ] as const)(
    'stops saying in the header a %s add the dialog drew and let go',
    async (answer, sentence) => {
      const { engine, answers } = engineWith();
      const { user, dialog } = await openDialog(engine);
      const header = document.querySelector<HTMLElement>(
        '[data-slot="view-header-band"]',
      )!;
      answers.push(answer);
      await user.click(button(dialog, 'Daily'));
      await within(row(dialog, 'board-1')).findByText(sentence);
      await waitFor(() => expect(engine.pendingWrites().size).toBe(0));

      await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
      await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
      // Nothing subscribes to the ledger: the line is read again at the
      // workbench's next render, here for an edit.
      act(() => engine.openRuntimes()[0]!.edit({ pageSize: 44 }));

      expect(header.textContent).not.toContain(
        answer === 'forbidden' ? sentence : 'could not be added',
      );
    },
  );

  it('says a direct add’s refusal in the dialog opened after the one it was sent from', async () => {
    // Through the header the menu is stopped while the add is out; the
    // dialog itself, opened again around it, said the refusal on main.
    const { engine } = engineWith();
    const user = userEvent.setup();
    const sent = deferred<null>();
    const issue = { code: 'view.addToDashboard.full', params: { max: 1 } };
    const commands = {
      dashboards: async () => [
        {
          id: 'board-1',
          title: 'Daily',
          definitionId: 'overview',
          definitionTitle: 'Overview',
        },
      ],
      addToDashboard: () => sent.promise,
      state: { error: issue } as never,
    };
    const dialog = (open: boolean) => (
      <InReachContext.Provider value={{ engine, viewId: 'orders-1' }}>
        <AddToDashboardDialog
          open={open}
          onOpenChange={() => {}}
          title="Mine"
          onAdded={() => {}}
          commands={commands}
        />
      </InReachContext.Provider>
    );
    const view = render(dialog(true));
    await user.click(await screen.findByRole('button', { name: 'Daily' }));
    view.rerender(dialog(false));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    view.rerender(dialog(true));
    const again = await screen.findByRole('dialog');
    await within(again).findByRole('button', { name: /Daily$/ });

    await act(async () => sent.resolve(null));

    expect((await within(again).findByRole('alert')).textContent).toBe(
      'The dashboard already holds 1 panels.',
    );
  });

  it('leaves a reopened dialog’s failure line alone when a retry from the closed opening is answered', async () => {
    const { engine, answers, release } = engineWith();
    // Another view's unknown add to Weekly: this view's add there is refused.
    answers.push('lost');
    await engine.addToDashboard('board-2', 'pending').catch(() => null);
    const { user, dialog, reopen } = await openDialog(engine);
    answers.push('lost', 'hold-lost');
    await user.click(button(dialog, 'Daily'));
    await user.click(
      await within(row(dialog, 'board-1')).findByRole('button', {
        name: 'Try again',
      }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const again = await reopen();
    await user.click(button(again, 'Weekly'));
    const refusal =
      'The last save has not been confirmed yet. Retry it or abandon it before writing again.';
    await waitFor(() =>
      expect(
        within(again)
          .getAllByRole('alert')
          .some(one => one.textContent === refusal),
      ).toBe(true),
    );

    release();

    await waitFor(() =>
      expect(
        within(row(again, 'board-1')).getByRole('button', {
          name: 'Try again',
        }),
      ).toBeTruthy(),
    );
    await act(async () => {});
    expect(
      within(again)
        .getAllByRole('alert')
        .some(one => one.textContent === refusal),
    ).toBe(true);
  });

  it('forgets what an earlier add to a board came to once a new one starts there', async () => {
    const { engine, answers, release } = engineWith();
    const { user, dialog } = await openDialog(engine);
    const sentence =
      'Someone else saved this dashboard first, so the view was not added. Try again.';
    answers.push('conflict', 'hold');
    await user.click(button(dialog, 'Daily'));
    await within(row(dialog, 'board-1')).findByText(sentence);
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));

    await user.click(button(dialog, 'Daily'));

    await waitFor(() => expect(button(dialog, 'Daily').disabled).toBe(true));
    expect(within(row(dialog, 'board-1')).queryByText(sentence)).toBeNull();
    release();
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });

  it('keeps a reopened dialog open when a retry from the closed opening lands', async () => {
    const { engine, answers, release } = engineWith();
    const { user, dialog, reopen } = await openDialog(engine);
    answers.push('lost', 'hold');
    await user.click(button(dialog, 'Daily'));
    await user.click(
      await within(row(dialog, 'board-1')).findByRole('button', {
        name: 'Try again',
      }),
    );
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const again = await reopen();

    release();

    expect(await screen.findByText('Added to “Daily”')).toBeTruthy();
    expect(engine.pendingWrites().size).toBe(0);
    expect(screen.getByRole('dialog')).toBe(again);
    await waitFor(() =>
      expect(
        within(row(again, 'board-1')).queryByRole('button', {
          name: 'Try again',
        }),
      ).toBeNull(),
    );
  });

  it('draws this view’s held adds on boards the list no longer offers, named as one not in the list', async () => {
    const { engine, store, answers } = engineWith();
    answers.push('forbidden', 'lost');
    await engine.addToDashboard('board-2', 'orders-1').catch(() => null);
    await engine.addToDashboard('board-2', 'orders-1').catch(() => null);
    // The reader lost the board: the list leaves it out.
    const list = store.list.bind(store);
    vi.spyOn(store, 'list').mockImplementation(async (id, options) => {
      const page = await list(id, options);
      return {
        ...page,
        items: page.items.filter(item => item.id !== 'board-2'),
      };
    });

    const { user, dialog } = await openDialog(engine);
    const gone = row(dialog, 'board-2');

    expect(within(dialog).queryByRole('button', { name: 'Weekly' })).toBeNull();
    expect(gone.textContent).toContain('A dashboard not in the list');
    expect(gone.textContent).not.toContain('board-2');
    expect(
      await within(gone).findByText('You may not write to this view.'),
    ).toBeTruthy();
    await waitFor(() => expect(engine.pendingWrites().size).toBe(1));
    await user.click(within(gone).getByRole('button', { name: 'Abandon' }));
    expect(
      within(gone).getByText(
        'This add may already have landed on “A dashboard not in the list”. Abandon it anyway?',
      ),
    ).toBeTruthy();
    await user.click(within(gone).getByRole('button', { name: 'Abandon' }));
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('keeps the row of a board the list no longer offers once its only answer is let go', async () => {
    const { engine, store, answers } = engineWith();
    answers.push('forbidden');
    await engine.addToDashboard('board-2', 'orders-1').catch(() => null);
    const list = store.list.bind(store);
    vi.spyOn(store, 'list').mockImplementation(async (id, options) => {
      const page = await list(id, options);
      return {
        ...page,
        items: page.items.filter(item => item.id !== 'board-2'),
      };
    });

    const { dialog } = await openDialog(engine);

    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    expect(
      within(row(dialog, 'board-2')).getByText(
        'You may not write to this view.',
      ),
    ).toBeTruthy();
  });

  it('draws nothing of a write that is not an add: a view’s own save, a rename', async () => {
    const { engine, store, answers } = engineWith();
    answers.push('conflict');
    const other = await engine.open('orders-1');
    act(() => other.edit({ pageSize: 44 }));
    await engine.save(other).catch(() => null);
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'answer lost'),
    );
    await engine.rename('board-1', 'Renamed').catch(() => null);
    expect(engine.pendingWrites().size).toBe(2);

    const { dialog } = await openDialog(engine);

    expect(
      dialog.querySelector(
        '[data-slot="write-outcome"], [data-slot="board-pick-answer"]',
      ),
    ).toBeNull();
    expect(within(dialog).queryByRole('alert')).toBeNull();
    expect(engine.pendingWrites().size).toBe(2);
  });
});

/** A host's own header under `ViewHost`, with no workbench around it. */
function HostHeader({
  engine,
  runtime,
}: {
  engine: ViewEngine;
  runtime: AnyViewRuntime;
}) {
  const state = useViewRuntime(runtime);
  const commands = useSaveCommands(engine, runtime);
  return (
    <ViewSurface>
      <ViewHeader state={state} kind="record" commands={commands} />
    </ViewSurface>
  );
}

describe('放进仪表盘 under a host’s own header in ViewHost (#8104)', () => {
  it('draws the held add from the host’s engine', async () => {
    const { engine, answers } = engineWith();
    answers.push('lost');
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    const runtime = await engine.open('orders-1');
    const user = userEvent.setup();
    render(
      <ViewHost engine={engine}>
        <HostHeader engine={engine} runtime={runtime} />
      </ViewHost>,
    );

    await user.click(
      await screen.findByRole('button', { name: 'More view actions' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'Add to dashboard…' }),
    );
    const dialog = await screen.findByRole('dialog');

    expect(
      await within(row(dialog, 'board-1')).findByRole('button', {
        name: 'Try again',
      }),
    ).toBeTruthy();
  });
});

/** {@link HostHeader}, whose `ViewHeader` is mounted afresh for each `mount`. */
function RemountedHeader({
  engine,
  runtime,
  mount,
}: {
  engine: ViewEngine;
  runtime: AnyViewRuntime;
  mount: number;
}) {
  const state = useViewRuntime(runtime);
  const commands = useSaveCommands(engine, runtime);
  return (
    <ViewSurface>
      <ViewHeader key={mount} state={state} kind="record" commands={commands} />
    </ViewSurface>
  );
}

describe('what the header still says of an add (#8104)', () => {
  const failure = (code: string): Issue => ({
    code,
    severity: 'error',
    path: [],
  });
  const unknownAdd = failure('view.addToDashboard.failed.unknown');

  it('stops saying an add left unknown once the ledger holds none of the view', async () => {
    const { engine, answers } = engineWith();
    // A refused add stays held beside it: only an `unknown` keeps the line.
    answers.push('forbidden', 'lost');
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    expect(addAnswered(unknownAdd, engine.pendingWrites(), 'orders-1')).toBe(
      false,
    );

    const unknown = [...engine.pendingWrites().values()].find(
      state => state.kind === 'unknown',
    )!;
    engine.abandonWrite({ id: unknown.requestId });

    expect(engine.pendingWrites().size).toBe(1);
    expect(addAnswered(unknownAdd, engine.pendingWrites(), 'orders-1')).toBe(
      true,
    );
  });

  it('keeps every other failure, and an add’s with no ledger or view in reach', () => {
    const { engine } = engineWith();
    const rename = failure('view.rename.failed.rejected');
    expect(addAnswered(rename, engine.pendingWrites(), 'orders-1')).toBe(false);
    expect(addAnswered(null, engine.pendingWrites(), 'orders-1')).toBe(false);
    expect(addAnswered(unknownAdd, null, 'orders-1')).toBe(false);
    expect(addAnswered(unknownAdd, engine.pendingWrites(), null)).toBe(false);
  });
});

describe('the header’s add failure across a remount (#8104)', () => {
  it('does not say again an add that landed once the header is mounted afresh', async () => {
    const { engine, answers } = engineWith();
    const runtime = await engine.open('orders-1');
    const user = userEvent.setup();
    const host = (mount: number) => (
      <ViewHost engine={engine}>
        <RemountedHeader engine={engine} runtime={runtime} mount={mount} />
      </ViewHost>
    );
    const view = render(host(0));
    await user.click(
      await screen.findByRole('button', { name: 'More view actions' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'Add to dashboard…' }),
    );
    const dialog = await screen.findByRole('dialog');
    answers.push('lost');
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );
    const failure = 'It could not be added to the dashboard.';
    await user.click(
      await within(row(dialog, 'board-1')).findByRole('button', {
        name: 'Try again',
      }),
    );
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    await waitFor(() =>
      expect(document.body.textContent).not.toContain(failure),
    );

    view.rerender(host(1));

    expect(
      await screen.findByRole('button', { name: 'More view actions' }),
    ).toBeTruthy();
    expect(document.body.textContent).not.toContain(failure);
  });
});

describe('放进仪表盘 with no engine in reach (#8104 not-place)', () => {
  it('draws what main drew: the failure line, and nothing from the ledger', async () => {
    const { engine, answers } = engineWith();
    answers.push('lost');
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    const user = userEvent.setup();
    const issue = {
      code: 'view.write.unavailable',
      params: {},
    } as const;
    render(
      <AddToDashboardDialog
        open
        onOpenChange={() => {}}
        title="Mine"
        onAdded={() => {}}
        commands={{
          dashboards: async () => [
            {
              id: 'board-1',
              title: 'Daily',
              definitionId: 'overview',
              definitionTitle: 'Overview',
            },
          ],
          addToDashboard: async () => null,
          state: { error: issue } as never,
        }}
      />,
    );
    const dialog = await screen.findByRole('dialog');
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );

    expect((await within(dialog).findByRole('alert')).textContent).toBe(
      'The server could not be reached.',
    );
    expect(dialog.querySelector('[data-slot="write-outcome"]')).toBeNull();
    expect(engine.pendingWrites().size).toBe(1);
  });
});
