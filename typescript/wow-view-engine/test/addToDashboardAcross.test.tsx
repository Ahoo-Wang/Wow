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
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ViewStoreError } from '../src/index.js';
import { AddToDashboardDialog } from '../src/ui/workbench/AddToDashboardDialog.js';
import { InReachContext } from '../src/ui/workbench/engineInReach.js';
import { deferred } from './fixtures.js';
import {
  button,
  engineWith,
  openDialog,
  row,
} from './fixtures/addToDashboard.js';

afterEach(cleanup);

/**
 * #8104, 放进仪表盘: an add's outcome across the dialog's openings, the
 * header and the boards the list no longer offers.
 */

describe('放进仪表盘: an add’s outcome on its board’s row (#8104)', () => {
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
      dashboards: async () => ({
        items: [
          {
            id: 'board-1',
            title: 'Daily',
            definitionId: 'overview',
            definitionTitle: 'Overview',
          },
        ],
        failed: [],
      }),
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
