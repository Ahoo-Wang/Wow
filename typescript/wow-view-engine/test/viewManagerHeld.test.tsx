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
import { ViewStoreError } from '../src/index.js';
import type { ViewManagerController } from '../src/react/index.js';
import { deferred } from './fixtures.js';
import {
  Standalone,
  handle,
  instances,
  manage,
  renameTo,
  row,
  rows,
  setup,
} from './fixtures/manager.js';
import { landed } from './fixtures/writes.js';

afterEach(cleanup);

/**
 * #8104: a manager row's outcome as the ledger holds it — kept while its
 * recovery is out, drawn a render ago, and queued behind another command.
 */

describe('ViewManager outcomes', () => {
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

  it('keeps the conflict on its row when Keep mine is refused before send (#8104, #9904)', async () => {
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
    const [conflictId] = [...engine.pendingWrites().keys()];
    // The open view's own save of the instance is out, so the overwrite is
    // refused before send and the conflict stays pending on the row (#9904).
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

    await act(async () => {});
    expect(engine.pendingWrites().has(conflictId)).toBe(true);
    expect(
      within(line).getByText('Someone else saved this view first'),
    ).toBeTruthy();

    held.resolve();
    await act(async () => {
      await saving;
    });
    // Once the in-flight save lands, the still-pending conflict can be resolved.
    fireEvent.click(within(line).getByRole('button', { name: 'Keep mine' }));
    await landed(store);
    expect((await store.get('orders-1')).title).toBe('Renamed');
    expect(engine.pendingWrites().has(conflictId)).toBe(false);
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
