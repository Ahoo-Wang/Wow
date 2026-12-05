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
  resourcesOf,
  testSource,
} from './fixtures.js';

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
});
