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

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewCommandError,
  ViewEngine,
  ViewStoreError,
  ViewWriteError,
  type DashboardRuntime,
  type DashboardViewConfig,
  type RecordViewConfig,
  type ViewInstance,
  type ViewStore,
} from '../src/index.js';
import { conditionsDrifted } from '../src/runtime/savedConditions.js';
import { permissionsForRolePreset } from '../src/runtime/viewStoreCapabilities.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

const BOARD_LAYOUT = { x: 0, y: 0, w: 12, h: 4 };

async function settled(): Promise<void> {
  for (let tick = 0; tick < 6; tick++) await nextTask();
}

describe('write, conflict, and load guards for configs carrying unknown requires', () => {
  it('refuses addToDashboard onto a well-formed board with unknown or malformed requires, closed or open', async () => {
    for (const [label, requires, expectedCode] of [
      ['unknown', ['future-grid-v2'], 'config.requires.unsupported'],
      ['malformed', 'not-a-list', 'config.requires.invalid'],
    ] as const) {
      const store = new MemoryViewStore({
        instances: [
          {
            id: 'orders-1',
            definitionId: 'orders',
            title: 'Orders',
            scope: 'personal',
            revision: '1',
            config: recordConfig(),
          },
          {
            id: 'board-future',
            definitionId: 'overview',
            title: 'Future Board',
            scope: 'personal',
            revision: '1',
            config: {
              ...dashboardConfig({
                panels: [
                  {
                    id: 'p1',
                    kind: 'view',
                    instanceId: 'orders-1',
                    bindings: [],
                    layout: BOARD_LAYOUT,
                  },
                ],
              }),
              requires,
            } as unknown as DashboardViewConfig,
          },
        ],
      });
      const saveSpy = vi.spyOn(store, 'save');
      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
          testSource(),
        ),
        store,
        environment: testEnvironment().environment,
      });

      await expect(
        engine.addToDashboard('board-future', 'orders-1'),
      ).rejects.toMatchObject({
        name: ViewCommandError.name,
        issue: expect.objectContaining({ code: expectedCode }),
      });
      expect(saveSpy, `${label} closed`).not.toHaveBeenCalled();

      const openBoard = await engine.open('board-future');
      await settled();
      expect(openBoard.getSnapshot().issues[0]?.code).toBe(expectedCode);
      await expect(
        engine.addToDashboard('board-future', 'orders-1'),
      ).rejects.toMatchObject({
        name: ViewCommandError.name,
        issue: expect.objectContaining({ code: expectedCode }),
      });
      expect(saveSpy, `${label} open`).not.toHaveBeenCalled();
    }
  });

  it('refuses publishAsSystem for record, analysis, and board carrying unknown requires without writing', async () => {
    const store = new MemoryViewStore({
      permissions: () => permissionsForRolePreset('admin'),
      instances: [
        {
          id: 'rec-future',
          definitionId: 'orders',
          title: 'Future Record',
          scope: 'shared',
          revision: '1',
          config: {
            ...recordConfig(),
            requires: ['future-record'],
          },
        },
        {
          id: 'ana-future',
          definitionId: 'orders',
          title: 'Future Analysis',
          scope: 'shared',
          revision: '1',
          config: {
            ...analysisConfig(),
            requires: ['future-analysis'],
          },
        },
        {
          id: 'board-future',
          definitionId: 'overview',
          title: 'Future Board',
          scope: 'shared',
          revision: '1',
          config: {
            ...dashboardConfig({ panels: [] }),
            requires: ['future-board'],
          },
        },
      ],
    });
    const createSpy = vi.spyOn(store, 'create');
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource(),
      ),
      store,
      environment: testEnvironment().environment,
    });

    for (const id of ['rec-future', 'ana-future', 'board-future']) {
      await expect(engine.publishAsSystem(id)).rejects.toMatchObject({
        name: ViewCommandError.name,
        issue: expect.objectContaining({ code: 'config.requires.unsupported' }),
      });
    }
    expect(createSpy).not.toHaveBeenCalled();
  });

  it('refuses overwriting a remote unknown-requires config on rename-conflict reload->save and save-conflict overwrite', async () => {
    const remoteFuture: ViewInstance = {
      id: 'orders-1',
      definitionId: 'orders',
      title: 'Orders v2',
      scope: 'personal',
      revision: '2',
      config: {
        ...recordConfig(),
        requires: ['future-v2'],
        filter: 'future-filter',
      } as unknown as RecordViewConfig,
    };
    const baseStore = new MemoryViewStore({
      instances: [
        {
          id: 'orders-1',
          definitionId: 'orders',
          title: 'Orders v1',
          scope: 'personal',
          revision: '1',
          config: recordConfig(),
        },
      ],
    });
    const saveSpy = vi.fn(async () => {
      throw new ViewStoreError('CONFLICT', 'stale revision', {
        instance: remoteFuture,
      });
    });
    const renameSpy = vi.fn(async () => {
      throw new ViewStoreError('CONFLICT', 'stale revision', {
        instance: remoteFuture,
      });
    });
    const conflictStore: ViewStore = {
      list: (id, opt) => baseStore.list(id, opt),
      get: (id, opt) => baseStore.get(id, opt),
      create: (input, opt) => baseStore.create(input, opt),
      save: saveSpy,
      rename: renameSpy,
      changeAudience: (id, a, r, opt) =>
        baseStore.changeAudience(id, a, r, opt),
      delete: (id, r, opt) => baseStore.delete(id, r, opt),
      getPreferences: (id, opt) => baseStore.getPreferences(id, opt),
      setPreferences: (id, p, opt) => baseStore.setPreferences(id, p, opt),
    };

    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: conflictStore,
      environment: testEnvironment().environment,
    });

    const runtime1 = await engine.open('orders-1');
    await settled();
    let renameConflict: unknown;
    try {
      await engine.rename('orders-1', 'Orders renamed');
    } catch (error) {
      renameConflict = error;
    }
    expect(renameConflict).toBeInstanceOf(ViewWriteError);
    await engine.resolveConflict(
      (renameConflict as ViewWriteError).handle,
      'reload',
    );
    expect(
      conditionsDrifted(
        runtime1.getSnapshot().applied,
        runtime1.getSnapshot().saved,
      ),
    ).toBeNull();
    await expect(engine.save(runtime1)).rejects.toMatchObject({
      name: ViewCommandError.name,
      issue: expect.objectContaining({ code: 'config.requires.unsupported' }),
    });
    expect(saveSpy).not.toHaveBeenCalled();

    const runtime2 = await engine.open('orders-1');
    await settled();
    let saveConflict: unknown;
    try {
      await engine.save(runtime2);
    } catch (error) {
      saveConflict = error;
    }
    expect(saveConflict).toBeInstanceOf(ViewWriteError);
    expect(saveSpy).toHaveBeenCalledTimes(1);
    await expect(
      engine.resolveConflict(runtime2, 'overwrite'),
    ).rejects.toMatchObject({
      name: ViewCommandError.name,
      issue: expect.objectContaining({ code: 'config.requires.unsupported' }),
    });
    expect(saveSpy).toHaveBeenCalledTimes(1);
  });

  it('does not load referenced views or resolve reference labels for a well-formed board with unknown requires', async () => {
    const resolveSpy = vi.fn(async () => []);
    const searchSpy = vi.fn(async () => ({ items: [], nextCursor: null }));
    const optionSource = {
      search: searchSpy,
      resolve: resolveSpy,
    };
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'orders-1',
          definitionId: 'orders',
          title: 'Orders',
          scope: 'personal',
          revision: '1',
          config: recordConfig(),
        },
        {
          id: 'board-future',
          definitionId: 'overview',
          title: 'Future Board',
          scope: 'personal',
          revision: '1',
          config: {
            ...dashboardConfig({
              fields: [
                {
                  name: 'customerId',
                  label: 'Customer',
                  kind: 'reference',
                  default: ['cust-1'],
                  remote: 'customers',
                },
              ],
              panels: [
                {
                  id: 'p1',
                  kind: 'view',
                  instanceId: 'orders-1',
                  bindings: [],
                  layout: BOARD_LAYOUT,
                },
              ],
            }),
            requires: ['future-board'],
          },
        },
      ],
    });
    const getSpy = vi.spyOn(store, 'get');
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource(),
      ),
      store,
      optionSource: () => optionSource,
      environment: testEnvironment().environment,
    });

    const runtime = (await engine.open('board-future')) as DashboardRuntime;
    await settled();

    expect(runtime.getSnapshot().issues).toEqual([
      expect.objectContaining({ code: 'config.requires.unsupported' }),
    ]);
    expect(getSpy.mock.calls.map(([id]) => id)).toEqual(['board-future']);
    expect(resolveSpy).not.toHaveBeenCalled();
    expect(searchSpy).not.toHaveBeenCalled();
  });
});
