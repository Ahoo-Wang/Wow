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
import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type ViewInstance,
} from '../src/index.js';
import { useViewList, useViewManager } from '../src/react/index.js';
import {
  dashboardConfig,
  mine,
  ordersDefinition,
  overviewDefinition,
  deferred,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { setup } from './fixtures/manager.js';

afterEach(cleanup);

const board: ViewInstance = {
  id: 'board-1',
  definitionId: 'overview',
  title: 'Daily',
  scope: 'personal',
  revision: '1',
  config: dashboardConfig(),
};

/** One manager, moved between the definitions of one engine, as a workbench moves it. */
async function managerAcross() {
  const store = new MemoryViewStore({ instances: [mine, board] });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  const rendered = renderHook(
    ({ definitionId }: { definitionId: string }) => {
      const list = useViewList(engine, definitionId);
      return { list, manager: useViewManager(engine, definitionId, { list }) };
    },
    { initialProps: { definitionId: 'orders' } },
  );
  const settled = () =>
    waitFor(() =>
      expect(rendered.result.current.list.status).not.toBe('loading'),
    );
  await settled();
  const visit = async (definitionId: string) => {
    rendered.rerender({ definitionId });
    await settled();
  };
  return { store, engine, ...rendered, visit };
}

describe('the manager’s outcomes across definitions (#8104)', () => {
  it('keeps a definition’s unknown through a command under another, to retry it back there', async () => {
    const { store, engine, result, visit } = await managerAcross();
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'answer lost'),
    );
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    expect(result.current.manager.outcomes.get('orders-1')?.kind).toBe(
      'unknown',
    );

    await visit('overview');
    await act(async () => {
      await result.current.manager.rename('board-1', 'Weekly');
    });
    expect((await store.get('board-1')).title).toBe('Weekly');

    // Main: the command under overview replaced orders' outcomes with
    // nothing, and the unknown rename stayed in the engine out of reach.
    await visit('orders');
    expect(result.current.manager.outcomes.get('orders-1')?.kind).toBe(
      'unknown',
    );
    await act(async () => {
      await result.current.manager.retry('orders-1');
    });
    expect((await store.get('orders-1')).title).toBe('Renamed');
    expect(result.current.manager.outcomes.size).toBe(0);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('lets it be abandoned back there, and the next write to it goes', async () => {
    const { store, engine, result, visit } = await managerAcross();
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'answer lost'),
    );
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    await visit('overview');
    await act(async () => {
      await result.current.manager.rename('board-1', 'Weekly');
    });
    await visit('orders');

    act(() => result.current.manager.abandon('orders-1'));
    expect(result.current.manager.outcomes.size).toBe(0);
    expect(engine.pendingWrites().size).toBe(0);
    await act(async () => {
      expect(await result.current.manager.rename('orders-1', 'Again')).toBe(
        true,
      );
    });
  });

  it('drops a kept outcome the ledger settled elsewhere meanwhile, once back there', async () => {
    const { store, engine, result, visit } = await managerAcross();
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'answer lost'),
    );
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    await visit('overview');
    await act(async () => {
      await result.current.manager.rename('board-1', 'Weekly');
    });
    // Settled through another entrance while orders was away.
    const [id] = [...engine.pendingWrites().keys()];
    act(() => engine.abandonWrite({ id: id! }));

    await visit('orders');

    expect(result.current.manager.outcomes.size).toBe(0);
  });

  it.each([
    ['unknown', new ViewStoreError('UNAVAILABLE', 'answer lost again')],
    ['rejected', new ViewStoreError('FORBIDDEN', 'not yours')],
  ] as const)(
    'shows a kept outcome as the ledger holds it now once another entrance retried it into %s, once back there',
    async (kind, answer) => {
      const { store, engine, result, visit } = await managerAcross();
      const rename = vi
        .spyOn(store, 'rename')
        .mockRejectedValueOnce(
          new ViewStoreError('UNAVAILABLE', 'answer lost'),
        );
      await act(async () => {
        await result.current.manager.rename('orders-1', 'Renamed');
      });
      await visit('overview');
      await act(async () => {
        await result.current.manager.rename('board-1', 'Weekly');
      });
      // Retried through another entrance while orders was away: the same
      // request, answered anew.
      const [id] = [...engine.pendingWrites().keys()];
      rename.mockRejectedValueOnce(answer);
      await act(async () => {
        await engine.retryWrite({ id: id! }).catch(() => null);
      });
      const now = engine.pendingWrites().get(id!);
      expect(now?.kind).toBe(kind);

      await visit('orders');

      // The manager's own write, still reachable from its row, as it is now.
      expect(result.current.manager.outcomes.get('orders-1')).toBe(now);
      if (kind === 'unknown') {
        await act(async () => {
          expect(await result.current.manager.retry('orders-1')).toBe(true);
        });
        expect((await store.get('orders-1')).title).toBe('Renamed');
      } else {
        act(() => result.current.manager.abandon('orders-1'));
      }
      expect(result.current.manager.outcomes.size).toBe(0);
      expect(engine.pendingWrites().size).toBe(0);
    },
  );

  it('shows the refusal, not "not confirmed", for an outcome retried elsewhere after a command ran back there', async () => {
    const { store, engine, result, visit } = await managerAcross();
    const rename = vi
      .spyOn(store, 'rename')
      .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'answer lost'));
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    await visit('overview');
    await act(async () => {
      await result.current.manager.rename('board-1', 'Weekly');
    });
    await visit('orders');
    // A command under orders takes its kept outcomes back up.
    await act(async () => {
      expect(await result.current.manager.setDefault('orders-1')).toBe(true);
    });
    expect(result.current.manager.outcomes.get('orders-1')?.kind).toBe(
      'unknown',
    );

    // Retried through another entrance afterwards, and refused.
    const [id] = [...engine.pendingWrites().keys()];
    rename.mockRejectedValueOnce(new ViewStoreError('FORBIDDEN', 'not yours'));
    await act(async () => {
      await engine.retryWrite({ id: id! }).catch(() => null);
    });
    const now = engine.pendingWrites().get(id!);
    expect(now?.kind).toBe('rejected');

    // The next render reads the ledger: no 重试 of a write the store refused.
    await act(async () => {
      expect(await result.current.manager.setDefault(null)).toBe(true);
    });
    expect(result.current.manager.outcomes.get('orders-1')).toBe(now);
  });

  it('brings back no kept outcome settled elsewhere when a command runs back there', async () => {
    const { store, engine, result, visit } = await managerAcross();
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'answer lost'),
    );
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    await visit('overview');
    await act(async () => {
      await result.current.manager.rename('board-1', 'Weekly');
    });
    const [id] = [...engine.pendingWrites().keys()];
    act(() => engine.abandonWrite({ id: id! }));
    await visit('orders');

    // A command under orders takes its kept outcomes back up.
    await act(async () => {
      expect(await result.current.manager.setDefault('orders-1')).toBe(true);
    });

    expect(result.current.manager.outcomes.size).toBe(0);
  });

  it('keeps a failure that comes back after the manager moved on, for when it returns', async () => {
    const { store, result, visit } = await managerAcross();
    const held = deferred<void>();
    vi.spyOn(store, 'rename').mockImplementationOnce(async () => {
      await held.promise;
      throw new ViewStoreError('UNAVAILABLE', 'answer lost');
    });
    let renaming!: Promise<boolean>;
    act(() => {
      renaming = result.current.manager.rename('orders-1', 'Renamed');
    });
    await visit('overview');
    await act(async () => {
      await result.current.manager.rename('board-1', 'Weekly');
    });

    held.resolve();
    await act(async () => {
      expect(await renaming).toBe(false);
    });
    expect(result.current.manager.outcomes.size).toBe(0);
    await visit('orders');

    expect(result.current.manager.outcomes.get('orders-1')?.kind).toBe(
      'unknown',
    );
  });

  it('clears a row back there when its command lands after the manager moved on', async () => {
    const { store, result, visit } = await managerAcross();
    // Refused before it left: an outcome with no handle.
    await act(async () => {
      await result.current.manager.rename('orders-1', '   ');
    });
    expect(result.current.manager.outcomes.get('orders-1')?.kind).toBe(
      'rejected',
    );
    const held = deferred<void>();
    const rename = store.rename.bind(store);
    vi.spyOn(store, 'rename').mockImplementationOnce(async (...args) => {
      await held.promise;
      return rename(...args);
    });
    let renaming!: Promise<boolean>;
    act(() => {
      renaming = result.current.manager.rename('orders-1', 'Renamed');
    });
    await visit('overview');
    await act(async () => {
      await result.current.manager.rename('board-1', 'Weekly');
    });

    held.resolve();
    await act(async () => {
      expect(await renaming).toBe(true);
    });
    await visit('orders');

    expect(result.current.manager.outcomes.size).toBe(0);
    expect((await store.get('orders-1')).title).toBe('Renamed');
  });
});

describe('the manager’s outcomes as the ledger holds them, across renders (#8104)', () => {
  it('keeps the outcomes’ identity across a render that changed nothing', async () => {
    const { store, engine, result, rerender } = await managerAcross();
    const rename = vi
      .spyOn(store, 'rename')
      .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'answer lost'));
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    // Retried through another entrance: the row is drawn from the ledger.
    const [id] = [...engine.pendingWrites().keys()];
    rename.mockRejectedValueOnce(new ViewStoreError('FORBIDDEN', 'not yours'));
    await act(async () => {
      await engine.retryWrite({ id: id! }).catch(() => null);
    });
    rerender({ definitionId: 'orders' });
    const drawn = result.current.manager.outcomes;
    expect(drawn.get('orders-1')?.kind).toBe('rejected');

    rerender({ definitionId: 'orders' });

    expect(result.current.manager.outcomes).toBe(drawn);
  });

  it('draws a kept outcome again once the ledger moves it a second time, ending on the refusal', async () => {
    const { store, engine, result, rerender } = await managerAcross();
    const rename = vi
      .spyOn(store, 'rename')
      .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'answer lost'));
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    const [id] = [...engine.pendingWrites().keys()];
    // Retried through another entrance into a second "not confirmed"…
    rename.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'again'));
    await act(async () => {
      await engine.retryWrite({ id: id! }).catch(() => null);
    });
    rerender({ definitionId: 'orders' });
    expect(result.current.manager.outcomes.get('orders-1')).toBe(
      engine.pendingWrites().get(id!),
    );

    // …and then into a refusal, with the same outcomes recorded throughout.
    rename.mockRejectedValueOnce(new ViewStoreError('FORBIDDEN', 'not yours'));
    await act(async () => {
      await engine.retryWrite({ id: id! }).catch(() => null);
    });
    rerender({ definitionId: 'orders' });

    expect(result.current.manager.outcomes.get('orders-1')?.kind).toBe(
      'rejected',
    );
  });

  it('draws the row whose command is out as recorded, and the one beside it as the ledger holds it', async () => {
    const { engine, store } = setup();
    const { result, rerender } = renderHook(() => {
      const list = useViewList(engine, 'orders');
      return { list, manager: useViewManager(engine, 'orders', { list }) };
    });
    await waitFor(() => expect(result.current.list.status).toBe('success'));
    const lost = () => new ViewStoreError('UNAVAILABLE', 'answer lost');
    const rename = vi
      .spyOn(store, 'rename')
      .mockRejectedValueOnce(lost())
      .mockRejectedValueOnce(lost());
    await act(async () => {
      await result.current.manager.rename('orders-1', 'One');
    });
    await act(async () => {
      await result.current.manager.rename('orders-2', 'Two');
    });
    const recorded = result.current.manager.outcomes.get('orders-1');
    const idOf = (row: string) =>
      [...engine.pendingWrites().values()].find(
        write => 'id' in write.payload && write.payload.id === row,
      )!.requestId;
    const [first, second] = [idOf('orders-1'), idOf('orders-2')];
    // Both retried through another entrance, into a fresh "not confirmed".
    rename.mockRejectedValueOnce(lost()).mockRejectedValueOnce(lost());
    await act(async () => {
      await engine.retryWrite({ id: first }).catch(() => null);
      await engine.retryWrite({ id: second }).catch(() => null);
    });
    rerender();
    expect(result.current.manager.outcomes.get('orders-1')).toBe(
      engine.pendingWrites().get(first),
    );
    // 重试 on the first row, slow to answer.
    const held = deferred<void>();
    const write = store.rename.bind(store);
    rename.mockImplementationOnce(async (...args) => {
      await held.promise;
      return write(...args);
    });
    let retrying!: Promise<boolean>;
    act(() => {
      retrying = result.current.manager.retry('orders-1');
    });
    await waitFor(() =>
      expect(result.current.manager.pending).toBe('orders-1'),
    );

    expect(result.current.manager.outcomes.get('orders-1')).toBe(recorded);
    expect(result.current.manager.outcomes.get('orders-2')).toBe(
      engine.pendingWrites().get(second),
    );
    held.resolve();
    await act(async () => {
      expect(await retrying).toBe(true);
    });
  });

  it('draws nothing of a write settled elsewhere while a later command on the row is out', async () => {
    const { store, engine, result, rerender } = await managerAcross();
    const rename = vi
      .spyOn(store, 'rename')
      .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'answer lost'));
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    const [id] = [...engine.pendingWrites().keys()];
    act(() => engine.abandonWrite({ id: id! }));
    rerender({ definitionId: 'orders' });
    expect(result.current.manager.outcomes.size).toBe(0);

    // The row is empty, so nobody presses 放弃 on it; the next rename of
    // the row is slow to answer.
    const held = deferred<void>();
    const write = store.rename.bind(store);
    rename.mockImplementationOnce(async (...args) => {
      await held.promise;
      return write(...args);
    });
    let renaming!: Promise<boolean>;
    act(() => {
      renaming = result.current.manager.rename('orders-1', 'Again');
    });
    await waitFor(() =>
      expect(result.current.manager.pending).toBe('orders-1'),
    );

    // While it is out, nothing of the write settled elsewhere is drawn.
    expect(result.current.manager.outcomes.get('orders-1')).toBeUndefined();
    held.resolve();
    await act(async () => {
      expect(await renaming).toBe(true);
    });
  });

  it('says a later command on the row refused before it left, once the write it held was settled elsewhere', async () => {
    const { store, engine, result, rerender } = await managerAcross();
    const rename = vi
      .spyOn(store, 'rename')
      .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'answer lost'));
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Renamed');
    });
    const [id] = [...engine.pendingWrites().keys()];
    act(() => engine.abandonWrite({ id: id! }));
    rerender({ definitionId: 'orders' });
    // A rename of the same view from elsewhere is out.
    const held = deferred<void>();
    const write = store.rename.bind(store);
    rename.mockImplementationOnce(async (...args) => {
      await held.promise;
      return write(...args);
    });
    const elsewhere = engine.rename('orders-1', 'Elsewhere');

    await act(async () => {
      expect(await result.current.manager.rename('orders-1', 'Again')).toBe(
        false,
      );
    });

    expect(result.current.manager.outcomes.get('orders-1')).toMatchObject({
      kind: 'rejected',
      issue: { code: 'view.write.in-flight' },
    });
    held.resolve();
    await act(async () => {
      await elsewhere;
    });
  });
});

describe('the manager moved to another engine (#8104)', () => {
  it('lands a command still out under the engine it left nowhere on the new one', async () => {
    const engineOver = (store: MemoryViewStore) =>
      new ViewEngine({
        resources: resourcesOf([ordersDefinition()], () => testSource()),
        store,
      });
    const left = new MemoryViewStore({ instances: [mine] });
    const first = engineOver(left);
    const next = engineOver(new MemoryViewStore({ instances: [mine] }));
    const { result, rerender } = renderHook(
      ({ engine }: { engine: ViewEngine }) => {
        const list = useViewList(engine, 'orders');
        return { list, manager: useViewManager(engine, 'orders', { list }) };
      },
      { initialProps: { engine: first } },
    );
    await waitFor(() => expect(result.current.list.status).toBe('success'));
    const held = deferred<void>();
    vi.spyOn(left, 'rename').mockImplementationOnce(async () => {
      await held.promise;
      throw new ViewStoreError('UNAVAILABLE', 'answer lost');
    });
    let renaming!: Promise<boolean>;
    act(() => {
      renaming = result.current.manager.rename('orders-1', 'Renamed');
    });
    rerender({ engine: next });
    await waitFor(() => expect(result.current.list.status).toBe('success'));
    await act(async () => {
      await result.current.manager.rename('orders-1', 'Other');
    });

    held.resolve();
    await act(async () => {
      expect(await renaming).toBe(false);
    });

    expect(result.current.manager.outcomes.size).toBe(0);
    expect(first.pendingWrites().size).toBe(1);
  });
});
