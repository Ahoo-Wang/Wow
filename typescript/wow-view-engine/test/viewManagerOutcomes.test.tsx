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
import { ViewStoreError, type ViewInstance } from '../src/index.js';
import type {
  ViewListState,
  ViewManagerController,
} from '../src/react/index.js';
import { ViewManager } from '../src/ui/manage/ViewManager.js';
import { ViewSurface } from '../src/ui/kit/ViewSurface.js';
import { deferred, recordConfig } from './fixtures.js';
import {
  Standalone,
  handle,
  instances,
  manage,
  row,
  rows,
  setup,
} from './fixtures/manager.js';
import { landed } from './fixtures/writes.js';

afterEach(cleanup);

/**
 * Types a new title into the rename field that is open on 'Mine' and
 * presses ✓. A new one: an unchanged title is no rename and writes nothing.
 */
function renameTo(title: string) {
  fireEvent.change(within(row('Mine')).getByLabelText(/^Rename /), {
    target: { value: title },
  });
  fireEvent.click(
    within(row(title)).getByRole('button', { name: 'Save the title' }),
  );
}

describe('ViewManager outcomes', () => {
  it('offers a way out of a conflict under the row that caused it', async () => {
    const { engine, store } = setup();
    await manage(engine);
    // Somebody else renamed it after this list was read.
    await store.rename('orders-1', 'Theirs', '1', { requestId: 'other' });

    fireEvent.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    fireEvent.change(within(row('Mine')).getByLabelText(/^Rename /), {
      target: { value: 'Renamed' },
    });
    fireEvent.click(
      within(row('Renamed')).getByRole('button', { name: 'Save the title' }),
    );

    const conflicted = await screen.findByText(
      'Someone else saved this view first',
    );
    const line = conflicted.closest('[data-slot="view-manager-row"]');
    fireEvent.click(
      within(line as HTMLElement).getByRole('button', { name: 'Keep mine' }),
    );

    await landed(store);
    expect((await store.get('orders-1')).title).toBe('Renamed');
  });

  it('keeps a conflict on its row while its Keep mine is out (#8104)', async () => {
    const { engine, store } = setup();
    await manage(engine);
    await store.rename('orders-1', 'Theirs', '1', { requestId: 'other' });
    fireEvent.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    renameTo('Renamed');
    const conflicted = await screen.findByText(
      'Someone else saved this view first',
    );
    const line = conflicted.closest<HTMLElement>(
      '[data-slot="view-manager-row"]',
    )!;
    // The overwrite is slow to answer.
    const held = deferred<void>();
    const rename = store.rename.bind(store);
    vi.spyOn(store, 'rename').mockImplementationOnce(async (...args) => {
      await held.promise;
      return rename(...args);
    });

    fireEvent.click(within(line).getByRole('button', { name: 'Keep mine' }));

    // The engine settles the conflict before it sends the overwrite; the
    // row still says what the press answers until the answer comes.
    await act(async () => {});
    expect(
      within(line).getByText('Someone else saved this view first'),
    ).toBeTruthy();
    held.resolve();
    await landed(store);
    expect((await store.get('orders-1')).title).toBe('Renamed');
  });

  it('keeps a preference conflict on its line while its Keep mine is out (#8104)', async () => {
    const { engine, store } = setup();
    await manage(engine);
    await store.setPreferences(
      'orders',
      { order: ['orders-2'], defaultInstanceId: null, revision: '0' },
      { requestId: 'other' },
    );
    fireEvent.keyDown(handle('Mine'), { key: 'ArrowDown' });
    await screen.findByText('Someone else saved this view first');
    const held = deferred<void>();
    const put = store.setPreferences.bind(store);
    vi.spyOn(store, 'setPreferences').mockImplementationOnce(
      async (...args) => {
        await held.promise;
        return put(...args);
      },
    );

    fireEvent.click(screen.getByRole('button', { name: 'Keep mine' }));

    await act(async () => {});
    expect(screen.getByText('Someone else saved this view first')).toBeTruthy();
    held.resolve();
    await waitFor(() =>
      expect(
        screen.queryByText('Someone else saved this view first'),
      ).toBeNull(),
    );
  });

  it('says a Reload list that fails after the engine settled the conflict (#8104)', async () => {
    const { engine, store } = setup();
    await manage(engine);
    await store.setPreferences(
      'orders',
      { order: ['orders-2'], defaultInstanceId: null, revision: '0' },
      { requestId: 'other' },
    );
    fireEvent.keyDown(handle('Mine'), { key: 'ArrowDown' });
    await screen.findByText('Someone else saved this view first');
    // The conflict is settled before the preferences are read again, and
    // the read fails.
    vi.spyOn(engine, 'preferences').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'timeout'),
    );

    fireEvent.click(screen.getByRole('button', { name: 'Reload list' }));

    expect(
      await screen.findByText('That conflict could not be resolved.'),
    ).toBeTruthy();
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('says a Keep mine refused after the engine settled the conflict (#8104)', async () => {
    const { engine, store } = setup();
    const runtime = await engine.open('orders-1');
    await manage(engine);
    await store.rename('orders-1', 'Theirs', '1', { requestId: 'other' });
    fireEvent.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    renameTo('Renamed');
    const conflicted = await screen.findByText(
      'Someone else saved this view first',
    );
    const line = conflicted.closest<HTMLElement>(
      '[data-slot="view-manager-row"]',
    )!;
    // The open view's own save of the instance is out, so the overwrite
    // the conflict was settled for is refused before it leaves.
    const held = deferred<void>();
    const save = store.save.bind(store);
    const saved = vi
      .spyOn(store, 'save')
      .mockImplementationOnce(async (...args) => {
        await held.promise;
        return save(...args);
      });
    const saving = engine.save(runtime).catch(() => null);
    await waitFor(() => expect(saved).toHaveBeenCalled());

    fireEvent.click(within(line).getByRole('button', { name: 'Keep mine' }));

    expect(
      await within(line).findByText(
        'This view is already being saved; wait for that to finish.',
      ),
    ).toBeTruthy();
    held.resolve();
    await act(async () => {
      await saving;
    });
  });

  it('reloads the list rather than replaying a preference conflict', async () => {
    const { engine, store } = setup();
    await manage(engine);
    // The stored preferences moved on, so the revision this order carries is
    // a revision behind.
    await store.setPreferences(
      'orders',
      { order: ['orders-2'], defaultInstanceId: null, revision: '0' },
      { requestId: 'other' },
    );

    fireEvent.keyDown(handle('Mine'), { key: 'ArrowDown' });

    await screen.findByText('Someone else saved this view first');
    fireEvent.click(screen.getByRole('button', { name: 'Reload list' }));
    // §7.3: the intent is kept and put to the user again rather than replayed
    // behind their back, so the line stays until they act on it.
    await waitFor(() => expect(rows().length).toBeGreaterThan(0));
  });

  /**
   * The second half of §7.3. Once the list has been reloaded the engine has
   * settled the conflict, so the generic "Keep mine" addresses a write that
   * no longer exists and answers nothing — the button was dead. What is
   * offered instead is the user's own intent, put again at the revision the
   * reload brought in.
   */
  it('offers the kept intent again after a preference reload', async () => {
    const { engine, store } = setup();
    await manage(engine);
    await store.setPreferences(
      'orders',
      { order: ['orders-2'], defaultInstanceId: null, revision: '0' },
      { requestId: 'other' },
    );

    fireEvent.keyDown(handle('Mine'), { key: 'ArrowDown' });
    await screen.findByText('Someone else saved this view first');
    fireEvent.click(screen.getByRole('button', { name: 'Reload list' }));

    const again = await screen.findByRole('button', { name: 'Apply again' });
    expect(screen.queryByRole('button', { name: 'Keep mine' })).toBeNull();
    fireEvent.click(again);

    // It lands this time, and the line goes with it.
    await landed(store);
    expect((await store.getPreferences('orders')).order).toEqual([
      // The store lists shared before personal (the port's order).
      'system:orders:all',
      'orders-3',
      'orders-2',
      'orders-1',
    ]);
    await waitFor(() =>
      expect(
        screen.queryByText('Someone else saved this view first'),
      ).toBeNull(),
    );
  });

  /**
   * §7.4: a delete that conflicts has to be confirmed again. The first
   * confirmation was about the view as the list had it; what the conflict
   * reports is a view that has changed since — it may have become shared,
   * and deleting it now costs other people theirs.
   */
  it('asks again before overwriting a delete that conflicted', async () => {
    const { engine, store } = setup();
    await manage(engine);
    // Somebody else changed it after this list was read, and made it shared.
    await store.save('orders-2', recordConfig({ pageSize: 30 }), '1', {
      requestId: 'other',
    });

    fireEvent.click(
      within(row('Yours')).getByRole('button', { name: 'Delete' }),
    );
    const first = await screen.findByRole('alertdialog');
    fireEvent.click(within(first).getByRole('button', { name: 'Delete' }));

    await screen.findByText('Someone else saved this view first');
    fireEvent.click(screen.getByRole('button', { name: 'Keep mine' }));

    // Not deleted yet: the destructive answer is the dialog's, not the line's.
    const second = await screen.findByRole('alertdialog');
    expect((await store.list('orders')).items.map(item => item.id)).toContain(
      'orders-2',
    );

    fireEvent.click(within(second).getByRole('button', { name: 'Delete' }));
    await landed(store);
    expect(
      (await store.list('orders')).items.map(item => item.id),
    ).not.toContain('orders-2');
  });

  it('retries a result that never came back', async () => {
    const { engine, store } = setup();
    await manage(engine);
    vi.spyOn(store, 'delete').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'timeout'),
    );

    fireEvent.click(
      within(row('Yours')).getByRole('button', { name: 'Delete' }),
    );
    const confirm = await screen.findByRole('alertdialog');
    fireEvent.click(within(confirm).getByRole('button', { name: 'Delete' }));

    await screen.findByText(
      'Deleting got no answer; it may already have gone through',
    );
    // A delete carried no edits: the hint says only what a retry does.
    expect(
      document.querySelector('[data-slot="write-unknown-hint"]')?.textContent,
    ).toBe('Try again sends the same request, which cannot take effect twice.');
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }));

    await landed(store);
    expect(
      (await store.list('orders')).items.map(item => item.id),
    ).not.toContain('orders-2');
  });

  it('lets an unknown result be left alone', async () => {
    const { engine, store } = setup();
    await manage(engine);
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'timeout'),
    );

    fireEvent.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    renameTo('Renamed');

    await screen.findByText(/got no answer; it may already have gone through/);
    fireEvent.click(screen.getByRole('button', { name: 'Abandon' }));

    await waitFor(() =>
      expect(
        screen.queryByText(/got no answer; it may already have gone through/),
      ).toBeNull(),
    );
  });

  /**
   * A refusal has nothing to retry, but the engine is still holding the
   * write it refused: the line would sit over the row for the rest of the
   * session, and the next command on that key would take its slot — handle
   * and all — leaving that write unreachable from the screen.
   */
  it('lets a refusal be dismissed once it has been read', async () => {
    const { engine, store } = setup();
    await manage(engine);
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'not yours'),
    );

    fireEvent.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    renameTo('Renamed');
    await screen.findByText(/You may not write to this view/);
    expect(engine.pendingWrites().size).toBe(1);

    fireEvent.click(screen.getByRole('button', { name: 'Dismiss' }));

    await waitFor(() =>
      expect(screen.queryByText(/You may not write to this view/)).toBeNull(),
    );
    expect(engine.pendingWrites().size).toBe(0);
  });

  /**
   * Commands are serialized, so any write in flight is one a recovery would
   * queue behind — and pressed twice, a recovery addresses the same handle
   * twice. The engine refuses the second with `view.write.in-flight`, which
   * the row would report as a failure of the click rather than of nothing.
   */
  it('takes one recovery at a time', async () => {
    const { engine, store } = setup();
    await manage(engine);
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'timeout'),
    );

    fireEvent.click(
      within(row('Mine')).getByRole('button', { name: 'Rename' }),
    );
    renameTo('Renamed');
    await screen.findByText(/got no answer; it may already have gone through/);

    const held = deferred<ViewInstance>();
    vi.spyOn(store, 'rename').mockReturnValueOnce(held.promise);
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }));

    await waitFor(() =>
      expect(
        screen
          .getByRole('button', { name: 'Try again' })
          .hasAttribute('disabled'),
      ).toBe(true),
    );
    expect(
      screen.getByRole('button', { name: 'Abandon' }).hasAttribute('disabled'),
    ).toBe(true);

    await act(async () => {
      held.resolve({ ...instances()[0], title: 'Mine', revision: '2' });
    });
  });

  it('says why a write never left, under the row that asked', async () => {
    // A refusal never reached the store, so it has no handle and offers no
    // buttons — only the reason, where the row that asked can be seen.
    const { engine } = setup();
    let captured!: ViewListState;
    render(
      <Standalone
        engine={engine}
        hold={parts => {
          captured = parts.list;
        }}
      />,
    );
    await waitFor(() => expect(rows()).toHaveLength(4));

    cleanup();
    const refused: ViewManagerController = {
      rename: () => Promise.resolve(false),
      changeAudience: () => Promise.resolve(false),
      delete: () => Promise.resolve(false),
      publishAsSystem: () => Promise.resolve(false),
      setDefault: () => Promise.resolve(false),
      moveTo: () => Promise.resolve(false),
      placeOf: () => -1,
      outcomes: new Map([
        [
          'orders-1',
          {
            requestId: '',
            kind: 'rejected',
            issue: { code: 'view.title.empty', path: [], severity: 'error' },
            payload: {
              action: 'rename',
              id: 'orders-1',
              revision: '',
              title: '',
            },
          },
        ],
      ]),
      retry: () => Promise.resolve(false),
      abandon: () => undefined,
      resolveConflict: () => Promise.resolve(false),
      resubmit: () => Promise.resolve(false),
      canResubmit: () => false,
      pending: null,
      can: {
        reorder: true,
        setDefault: true,
        publishSystem: false,
        instance: () => ({
          rename: true,
          delete: true,
          changeAudience: false,
          publish: false,
        }),
        anything: true,
      },
    };
    render(
      <ViewSurface>
        <ViewManager
          manager={refused}
          list={captured}
          open
          onOpenChange={() => undefined}
        />
      </ViewSurface>,
    );

    expect(row('Mine').textContent).toContain('A view needs a title.');
    expect(
      within(row('Mine')).queryByRole('button', { name: 'Try again' }),
    ).toBe(null);
  });
});

describe('a manager row drawn a render ago (#8104)', () => {
  it('lets go of nothing its row did not draw: an unknown retried elsewhere into a refusal', async () => {
    const { engine, store } = setup();
    let manager: ViewManagerController | undefined;
    render(
      <Standalone engine={engine} hold={parts => (manager = parts.manager)} />,
    );
    await waitFor(() => expect(rows()).toHaveLength(4));
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'no answer'),
    );
    await act(async () => {
      await manager!.rename('orders-1', 'Renamed');
    });
    const drawn = manager!;
    const unknown = drawn.outcomes.get('orders-1')!;
    expect(unknown.kind).toBe('unknown');

    // Another entrance retries it, and the store refuses it this time; the
    // row has not drawn again since.
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'not yours'),
    );
    await engine.retryWrite({ id: unknown.requestId }).catch(() => null);
    const refused = engine.pendingWrites().get(unknown.requestId)!;
    expect(refused.kind).toBe('rejected');

    act(() => drawn.abandon('orders-1'));

    expect([...engine.pendingWrites().values()]).toEqual([refused]);
    // Drawn again, the row says the refusal the ledger holds.
    await waitFor(() =>
      expect(manager!.outcomes.get('orders-1')).toBe(refused),
    );
  });
});

describe('a manager row drawn a render ago, pressed again (#8104)', () => {
  /** A row that drew `answer`, which another entrance then retried into a refusal. */
  async function drawnThenRetried(answer: ViewStoreError) {
    const { engine, store } = setup();
    let manager: ViewManagerController | undefined;
    render(
      <Standalone engine={engine} hold={parts => (manager = parts.manager)} />,
    );
    await waitFor(() => expect(rows()).toHaveLength(4));
    const rename = vi.spyOn(store, 'rename');
    rename.mockRejectedValueOnce(answer);
    await act(async () => {
      await manager!.rename('orders-1', 'Renamed');
    });
    const drawn = manager!;
    const first = drawn.outcomes.get('orders-1')!;
    rename.mockRejectedValueOnce(new ViewStoreError('FORBIDDEN', 'not yours'));
    await engine.retryWrite({ id: first.requestId }).catch(() => null);
    const refused = engine.pendingWrites().get(first.requestId)!;
    expect(refused.kind).toBe('rejected');
    return { engine, rename, drawn, refused, current: () => manager! };
  }

  it('sends no retry of a write the row did not draw, and draws the row again', async () => {
    const { engine, rename, drawn, refused, current } = await drawnThenRetried(
      new ViewStoreError('UNAVAILABLE', 'no answer'),
    );
    const calls = rename.mock.calls.length;

    let answer: boolean | undefined;
    await act(async () => {
      answer = await drawn.retry('orders-1');
    });

    expect(answer).toBe(false);
    expect(rename.mock.calls.length).toBe(calls);
    expect([...engine.pendingWrites().values()]).toEqual([refused]);
    await waitFor(() =>
      expect(current().outcomes.get('orders-1')).toBe(refused),
    );
  });

  it('sends no conflict choice for a conflict the row drew that was answered again since, and draws the row again', async () => {
    const { engine, rename, drawn, refused, current } = await drawnThenRetried(
      new ViewStoreError('CONFLICT', 'moved on', { instance: instances()[0] }),
    );
    const calls = rename.mock.calls.length;

    let answer: boolean | undefined;
    await act(async () => {
      answer = await drawn.resolveConflict('orders-1', 'overwrite');
    });

    expect(answer).toBe(false);
    expect(rename.mock.calls.length).toBe(calls);
    expect([...engine.pendingWrites().values()]).toEqual([refused]);
    await waitFor(() =>
      expect(current().outcomes.get('orders-1')).toBe(refused),
    );
  });
});

describe('a manager recovery queued behind another command (#8104)', () => {
  const conflict = () =>
    new ViewStoreError('CONFLICT', 'moved on', { instance: instances()[0] });

  it.each([
    [
      'retry',
      'a refusal',
      new ViewStoreError('UNAVAILABLE', 'no answer'),
      new ViewStoreError('FORBIDDEN', 'not yours'),
      (manager: ViewManagerController) => manager.retry('orders-1'),
    ],
    [
      'conflict choice',
      'another conflict',
      conflict(),
      conflict(),
      (manager: ViewManagerController) =>
        manager.resolveConflict('orders-1', 'overwrite'),
    ],
  ] as const)(
    'sends no %s once another entrance answered the write again into %s while it waited',
    async (_, _into, first, again, press) => {
      const { engine, store } = setup();
      let manager: ViewManagerController | undefined;
      render(
        <Standalone
          engine={engine}
          hold={parts => (manager = parts.manager)}
        />,
      );
      await waitFor(() => expect(rows()).toHaveLength(4));
      const real = store.rename.bind(store);
      const rename = vi.spyOn(store, 'rename');
      rename.mockRejectedValueOnce(first);
      await act(async () => {
        await manager!.rename('orders-1', 'Renamed');
      });
      const drawn = manager!.outcomes.get('orders-1')!;

      // Another row's rename is out, slow to answer, and the press on this
      // row waits behind it.
      const held = deferred<void>();
      rename.mockImplementationOnce(async (...args) => {
        await held.promise;
        return real(...args);
      });
      const calls = rename.mock.calls.length;
      let other!: Promise<boolean>;
      let pressed!: Promise<boolean>;
      act(() => {
        other = manager!.rename('orders-2', 'Other');
        pressed = press(manager!);
      });
      await waitFor(() => expect(rename.mock.calls.length).toBe(calls + 1));

      // Meanwhile another entrance retries this row's write, under the same
      // request id, and gets another answer.
      rename.mockRejectedValueOnce(again);
      await engine.retryWrite({ id: drawn.requestId }).catch(() => null);
      const now = engine.pendingWrites().get(drawn.requestId)!;
      expect(now).not.toBe(drawn);
      const sent = rename.mock.calls.length;

      held.resolve();
      await act(async () => {
        await other;
      });
      let answer: boolean | undefined;
      await act(async () => {
        answer = await pressed;
      });

      expect(answer).toBe(false);
      expect(rename.mock.calls.length).toBe(sent);
      expect([...engine.pendingWrites().values()]).toEqual([now]);
    },
  );
});
