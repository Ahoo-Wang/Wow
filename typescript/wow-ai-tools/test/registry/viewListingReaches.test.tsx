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

/**
 * What the list of a mounted workbench lacks reaches `view_inspect`: a store
 * that could not be read and a list that was cut, on views and on a board.
 */

import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type ViewInstance,
} from '@ahoo-wang/wow-view-engine';
import {
  DashboardWorkbench,
  DataWorkbench,
  ViewHost,
} from '@ahoo-wang/wow-view-engine/ui';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  ordersDefinition,
  overviewDefinition,
  recordConfig,
} from '../fixtures.js';

afterEach(cleanup);

const saved = (
  definitionId: string,
  id: string,
  config: ViewInstance['config'],
): ViewInstance => ({
  id,
  definitionId,
  title: id,
  scope: 'personal',
  revision: '1',
  config,
});

async function inspected(kind: 'data' | 'board', isDown: boolean) {
  const definitionId = kind === 'data' ? 'orders' : 'overview';
  const store = new MemoryViewStore({
    instances: ['a', 'b'].flatMap(id => [
      saved('orders', `orders-${id}`, recordConfig()),
      saved('overview', `board-${id}`, emptyDashboardConfig()),
    ]),
  });
  if (isDown) vi.spyOn(store, 'list').mockRejectedValue(new Error('down'));
  const engine = new ViewEngine({
    resources: [
      { definition: ordersDefinition(), source: memorySource([]) },
      {
        definition: {
          ...overviewDefinition(),
          views: [
            { id: 'main', title: 'Main', config: emptyDashboardConfig() },
          ],
        },
      },
    ],
    store,
    limits: { maxListedViews: 1 },
  });
  const registry = createViewToolRegistry();
  const Workbench = kind === 'data' ? DataWorkbench : DashboardWorkbench;
  try {
    render(
      <ViewHost engine={engine} surfaceHost={registry}>
        <Workbench definitionId={definitionId} />
      </ViewHost>,
    );
    await waitFor(() =>
      expect(registry.getSnapshot().surfaces.length).toBeGreaterThan(0),
    );
    const inspect = createViewEngineTools({ registry }).find(
      tool => tool.name === 'view_inspect',
    )!;
    const out = (await inspect.execute(
      { include: ['views'] },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
    return { out, definitionId };
  } finally {
    engine.dispose();
  }
}

describe.each([['data'], ['board']] as const)(
  'view_inspect on a mounted workbench of %s',
  kind => {
    it('says that the store could not be read', async () => {
      const { out, definitionId } = await inspected(kind, true);
      expect(out.viewListing).toMatchObject({ failed: [{ definitionId }] });
    });

    it('says where the list was cut', async () => {
      const { out, definitionId } = await inspected(kind, false);
      expect(out.viewListing).toEqual({ cut: [{ definitionId, at: 1 }] });
    });
  },
);
