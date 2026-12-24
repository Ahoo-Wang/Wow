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
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AddToDashboardDialog } from '../src/ui/workbench/AddToDashboardDialog.js';
import type { ViewInstance } from '../src/index.js';
import { ViewSurface } from '../src/ui/kit/ViewSurface.js';
import { dashboardConfig, deferred } from './fixtures.js';
import {
  button,
  engineWith,
  openDialog,
  pressAsTheLedgerMoves,
  row,
} from './fixtures/addToDashboard.js';

afterEach(cleanup);

/**
 * #8104, 放进仪表盘: what an add left in the engine is drawn on its board's
 * row, read from the ledger, and reached from there — never only on a line
 * that the next opening clears.
 */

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

  it('does not close a reopened AddToDashboardDialog when an earlier direct add lands (#9952)', async () => {
    const inflight = deferred<ViewInstance | null>();
    const savedBoard: ViewInstance = {
      id: 'board-1',
      definitionId: 'overview',
      title: 'Daily',
      scope: 'personal',
      revision: '2',
      config: dashboardConfig(),
    };
    const onOpenChange = vi.fn();
    const onAdded = vi.fn();
    const board = {
      id: 'board-1',
      title: 'Daily',
      definitionId: 'overview',
      definitionTitle: 'Overview',
    };
    const commands = {
      dashboards: vi.fn(() => Promise.resolve({ items: [board], failed: [] })),
      addToDashboard: vi.fn(() => inflight.promise),
      state: {
        pending: false,
        error: null,
        dirty: false,
        blocked: false,
        hasErrors: false,
        audience: 'personal' as const,
        isNew: false,
        applies: false,
        lastSavedAt: null,
        write: null,
      },
    };

    const { rerender } = render(
      <ViewSurface>
        <AddToDashboardDialog
          open
          onOpenChange={onOpenChange}
          commands={commands}
          title="Mine"
          onAdded={onAdded}
        />
      </ViewSurface>,
    );

    const dialog = await screen.findByRole('dialog');
    const dailyBtn = await within(dialog).findByRole('button', {
      name: 'Daily',
    });
    fireEvent.click(dailyBtn);
    expect(commands.addToDashboard).toHaveBeenCalledWith('board-1');

    // Close and reopen while the first direct add is still in flight.
    rerender(
      <ViewSurface>
        <AddToDashboardDialog
          open={false}
          onOpenChange={onOpenChange}
          commands={commands}
          title="Mine"
          onAdded={onAdded}
        />
      </ViewSurface>,
    );
    rerender(
      <ViewSurface>
        <AddToDashboardDialog
          open
          onOpenChange={onOpenChange}
          commands={commands}
          title="Mine"
          onAdded={onAdded}
        />
      </ViewSurface>,
    );
    await screen.findByRole('dialog');
    onOpenChange.mockClear();

    // First add lands: must NOT close the new opening, still reports onAdded.
    await act(async () => {
      inflight.resolve(savedBoard);
      await inflight.promise;
    });
    expect(onAdded).toHaveBeenCalledWith(board);
    expect(onOpenChange).not.toHaveBeenCalledWith(false);
  });
});
