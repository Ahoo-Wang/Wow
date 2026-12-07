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
 * Publishing a stored board as a system view reads the board as the
 * untrusted thing a stored config is (#7897). `publishAsSystem` opens no
 * runtime and runs no admission, so what admission would call a shape fault
 * — `panels` that is not a list — is refused the way every command refuses,
 * a `ViewCommandError` naming what was found; a panel's `click` that is no
 * object names no saved view, and the store answers the copy. Nothing
 * escapes as a `TypeError`.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewCommandError,
  ViewEngine,
  ViewWriteError,
  type ViewInstance,
  type ViewPermissions,
} from '../src/index.js';
import {
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

const ADMIN = (): ViewPermissions => ({
  createPersonal: true,
  createShared: true,
  reorder: true,
  setDefault: true,
  editSystem: true,
  instance: () => ({ save: true, rename: true, delete: true }),
});

const SYSTEM_ORDERS: ViewInstance = {
  id: 'sys-orders',
  definitionId: 'orders',
  title: 'All orders',
  scope: 'system',
  revision: '1',
  config: recordConfig(),
};

const SHARED_ORDERS: ViewInstance = {
  ...SYSTEM_ORDERS,
  id: 'team-orders',
  title: 'Team orders',
  scope: 'shared',
};

const viewPanel = (extra: Record<string, unknown> = {}) => ({
  id: 'p1',
  kind: 'view',
  instanceId: 'sys-orders',
  bindings: [],
  layout: { x: 0, y: 0, w: 12, h: 4 },
  ...extra,
});

/** An engine over a store seeded with `config` as the board `board-1`. */
function engineOver(config: unknown) {
  const board: ViewInstance = {
    id: 'board-1',
    definitionId: 'overview',
    title: 'Ops',
    scope: 'shared',
    revision: '1',
    config: config as ViewInstance['config'],
  };
  // A snapshot brings in a corrupt row the way a hand-edited backend or an
  // older release does, while `instances` seeding refuses invalid configs (#8072).
  let held = {
    instances: [SYSTEM_ORDERS, SHARED_ORDERS, board],
    preferences: {},
  };
  const store = new MemoryViewStore({
    snapshot: {
      load: () => held,
      save: next => {
        held = next;
      },
    },
    permissions: ADMIN,
  });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  return { engine, store };
}

const refusal = (engine: ViewEngine) =>
  engine.publishAsSystem('board-1').then(
    () => null,
    (error: unknown) => error,
  );

describe('publishing a stored board read as untrusted (#7897)', () => {
  it.each([
    ['panels that are a number', { ...dashboardConfig(), panels: 42 }],
    ['no panels member at all', { kind: 'dashboard', columns: 24 }],
    ['panels that are an object', { ...dashboardConfig(), panels: {} }],
  ])(
    'refuses a board with %s, naming the member, and writes nothing',
    async (_name, config) => {
      const { engine, store } = engineOver(config);
      const create = vi.spyOn(store, 'create');
      const found = await refusal(engine);
      expect(found).toBeInstanceOf(ViewCommandError);
      expect(found).toMatchObject({
        issue: {
          code: 'dashboard.shape.invalid',
          path: ['panels'],
          params: { expected: 'array' },
        },
      });
      expect(create).not.toHaveBeenCalled();
    },
  );

  it.each([
    ['a number', 7],
    ['a string', 'sys-orders'],
  ])(
    'answers a board whose panel click is %s with the store’s refusal, a write outcome',
    async (_name, click) => {
      const { engine, store } = engineOver(
        dashboardConfig({ panels: [viewPanel({ click })] as never }),
      );
      const create = vi.spyOn(store, 'create');
      const found = await refusal(engine);
      // The system-board rule reads no saved view in such a click; the copy
      // goes to the store, which keeps no click that is not an object.
      expect(found).toBeInstanceOf(ViewWriteError);
      expect(found).toMatchObject({
        state: {
          kind: 'rejected',
          issue: { code: 'view.write.invalid' },
        },
      });
      expect(create).toHaveBeenCalledTimes(1);
    },
  );

  it('still publishes a board whose panel click is null, which names nothing', async () => {
    const { engine } = engineOver(
      dashboardConfig({ panels: [viewPanel({ click: null })] as never }),
    );
    await expect(engine.publishAsSystem('board-1')).resolves.toMatchObject({
      scope: 'system',
    });
  });

  it('refuses a panel showing a view that is not a system view, its click malformed', async () => {
    const { engine } = engineOver(
      dashboardConfig({
        panels: [viewPanel({ instanceId: 'team-orders', click: 7 })] as never,
      }),
    );
    expect(await refusal(engine)).toMatchObject({
      issue: { code: 'dashboard.system.non-system-panels' },
    });
  });

  it('still publishes an orderly board, and refuses one whose click opens a shared view', async () => {
    const orderly = engineOver(
      dashboardConfig({ panels: [viewPanel()] as never }),
    );
    await expect(
      orderly.engine.publishAsSystem('board-1'),
    ).resolves.toMatchObject({ scope: 'system' });

    const opensShared = engineOver(
      dashboardConfig({
        panels: [
          viewPanel({ click: { kind: 'view', instanceId: 'team-orders' } }),
        ] as never,
      }),
    );
    expect(await refusal(opensShared.engine)).toMatchObject({
      issue: { code: 'dashboard.system.non-system-panels' },
    });
  });

  it.each([
    ['null', null],
    ['missing', undefined],
  ])(
    'refuses a stored view whose config is %s as one it cannot read',
    async (_name, config) => {
      const { engine, store } = engineOver(config);
      const create = vi.spyOn(store, 'create');
      const found = await refusal(engine);
      expect(found).toBeInstanceOf(ViewCommandError);
      expect(found).toMatchObject({ issue: { code: 'config.invalid' } });
      expect(create).not.toHaveBeenCalled();
    },
  );

  it('still answers a board with a panel that is no object with the store’s refusal', async () => {
    const { engine } = engineOver(
      dashboardConfig({ panels: [null, viewPanel()] as never }),
    );
    expect(await refusal(engine)).toMatchObject({
      state: { kind: 'rejected', issue: { code: 'view.write.invalid' } },
    });
  });
});

describe('adding a view to a stored board read as untrusted (#7897)', () => {
  it.each([
    [
      'panels that are a number',
      { ...dashboardConfig(), panels: 42 },
      'dashboard.shape.invalid',
    ],
    [
      'no panels member at all',
      { kind: 'dashboard', columns: 24 },
      'dashboard.shape.invalid',
    ],
    [
      'no kind, its panels a number',
      { columns: 24, panels: 42 },
      'dashboard.shape.invalid',
    ],
    ['a config of null', null, 'config.invalid'],
  ])(
    'refuses a board with %s, naming what it found, and writes nothing',
    async (_name, config, code) => {
      const { engine, store } = engineOver(config);
      const save = vi.spyOn(store, 'save');
      const found = await engine.addToDashboard('board-1', 'sys-orders').then(
        () => null,
        (error: unknown) => error,
      );
      expect(found).toBeInstanceOf(ViewCommandError);
      expect(found).toMatchObject({ issue: { code } });
      expect(save).not.toHaveBeenCalled();
    },
  );

  it('refuses a board open in a runtime whose panels are a number', async () => {
    const { engine, store } = engineOver({ ...dashboardConfig(), panels: 42 });
    const runtime = await engine.open('board-1');
    const save = vi.spyOn(store, 'save');
    await expect(
      engine.addToDashboard('board-1', 'sys-orders'),
    ).rejects.toMatchObject({ issue: { code: 'dashboard.shape.invalid' } });
    expect(save).not.toHaveBeenCalled();
    runtime.dispose();
  });

  it('still refuses saving such a board into the system views, before the system-board rule reads it', async () => {
    const { engine, store } = engineOver({ ...dashboardConfig(), panels: 42 });
    const runtime = await engine.open('board-1');
    const create = vi.spyOn(store, 'create');
    await expect(
      engine.saveAs(runtime, { title: 'For all', scope: 'system' }),
    ).rejects.toMatchObject({ issue: { code: 'view.config.invalid' } });
    expect(create).not.toHaveBeenCalled();
    runtime.dispose();
  });

  it('still adds a view to an orderly board', async () => {
    const { engine } = engineOver(
      dashboardConfig({ panels: [viewPanel()] as never }),
    );
    const saved = await engine.addToDashboard('board-1', 'sys-orders');
    expect((saved.config as { panels: unknown[] }).panels).toHaveLength(2);
  });
});
