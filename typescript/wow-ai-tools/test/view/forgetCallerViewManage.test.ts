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
  ViewEngine,
  ViewStoreError,
  type ViewInstance,
  type ViewPermissions,
  type ViewStore,
} from '@ahoo-wang/wow-view-engine';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { executeManageAction } from '../../src/view/manageViewExec.js';
import {
  deferred,
  ordersDefinition,
  recordConfig,
  testSource,
} from '../fixtures.js';

const ADMIN = (): ViewPermissions => ({
  createPersonal: true,
  createShared: true,
  reorder: true,
  setDefault: true,
  editSystem: true,
  instance: () => ({
    save: true,
    rename: true,
    delete: true,
    changeAudience: true,
  }),
});

const WRITES = [
  'create',
  'save',
  'rename',
  'changeAudience',
  'delete',
  'setPreferences',
] as const satisfies readonly (keyof ViewStore)[];

const shared = (
  id: string,
  over: Partial<ViewInstance> = {},
): ViewInstance => ({
  id,
  definitionId: 'orders',
  title: id,
  scope: 'shared',
  revision: '1',
  config: recordConfig(),
  ...over,
});

describe('forgetCaller with view_manage', () => {
  it.each<{
    what: string;
    /** What happens while the view to copy is being opened. */
    during(engine: ViewEngine, abort: AbortController): void;
    /** What the store answers the read with, where it does not find the view. */
    fails?: Error;
    told: object;
  }>([
    {
      what: 'opened for the last caller',
      during: engine => engine.forgetCaller(),
      told: { issue: { code: 'view.write.caller-changed' } },
    },
    {
      what: 'whose call was aborted',
      during: (_engine, abort) => abort.abort(),
      told: { name: 'AbortError' },
    },
    {
      what: 'whose call was aborted before the caller changed',
      during: (engine, abort) => {
        abort.abort();
        engine.forgetCaller();
      },
      told: { name: 'AbortError' },
    },
    {
      what: 'over an engine that was disposed',
      during: engine => engine.dispose(),
      told: { name: 'AbortError' },
    },
    {
      what: 'the store does not give',
      during: () => {},
      fails: new ViewStoreError('UNAVAILABLE', 'gone'),
      told: { name: 'ViewStoreError', code: 'UNAVAILABLE' },
    },
  ])(
    'copies no view $what, and says so',
    async ({ during, fails, told: expected }) => {
      const store = new MemoryViewStore({
        instances: [shared('view')],
        permissions: ADMIN,
      });
      const engine = new ViewEngine({
        resources: [{ definition: ordersDefinition(), source: testSource() }],
        store,
      });
      const go = deferred<void>();
      const get = store.get.bind(store);
      const read = vi
        .spyOn(store, 'get')
        .mockImplementation(async (...args) => {
          const found = await get(...args);
          await go.promise;
          if (fails) throw fails;
          return found;
        });
      const create = vi.spyOn(store, 'create');
      const abort = new AbortController();
      const told = expect(
        executeManageAction(
          {
            action: 'duplicate',
            targetId: null,
            view: {
              id: 'view',
              title: 'view',
              scope: 'shared',
              definitionId: 'orders',
              revision: '1',
            },
            newTitle: 'view (Copy)',
            audience: 'personal',
          },
          undefined,
          engine,
          abort.signal,
        ),
      ).rejects.toMatchObject(expected);
      await vi.waitFor(() => expect(read).toHaveBeenCalled());
      during(engine, abort);
      go.resolve();
      await told;
      expect(create).not.toHaveBeenCalled();
      expect(engine.openRuntimes()).toEqual([]);
    },
  );

  const CALLS: ToolJsonObject[] = [
    { action: 'rename', instanceId: 'view', title: 'Alice’s' },
    { action: 'delete', instanceId: 'view' },
    { action: 'set_default', definitionId: 'orders', instanceId: 'view' },
    { action: 'publish_as_system', instanceId: 'view' },
    { action: 'change_audience', instanceId: 'view', audience: 'personal' },
    { action: 'duplicate', instanceId: 'view', audience: 'personal' },
  ];

  it.each(
    CALLS.flatMap(args =>
      [false, true].map(reading => ({ args, reading, action: args.action })),
    ),
  )(
    'is not run for the next caller: $action, changed while it reads: $reading',
    async ({ args, reading }) => {
      const store = new MemoryViewStore({
        instances: [shared('view')],
        permissions: ADMIN,
      });
      const engine = new ViewEngine({
        resources: [{ definition: ordersDefinition(), source: testSource() }],
        store,
      });
      const registry = createViewToolRegistry();
      registry.setHostContext({ engine });
      const manage = createViewEngineTools({
        registry,
        profile: 'full',
        viewManagePolicy: {
          enabled: true,
          allowSavePersonal: true,
          allowSaveShared: true,
          allowPublishSystem: true,
          allowDelete: true,
        },
      }).find(tool => tool.name === 'view_manage')!;
      const ctx = { signal: new AbortController().signal, callId: 'c' };
      await manage.confirmation!(args, ctx);

      const go = deferred<void>();
      const get = store.get.bind(store);
      const read = vi.spyOn(store, 'get').mockImplementation(async (...of) => {
        if (reading) await go.promise;
        return get(...of);
      });
      const writes = WRITES.map(member => vi.spyOn(store, member));
      if (!reading) engine.forgetCaller();
      const running = manage.execute(args, { ...ctx, confirmedAt: Date.now() });
      if (reading) {
        await vi.waitFor(() => expect(read).toHaveBeenCalled());
        engine.forgetCaller();
        go.resolve();
      }
      expect(await running).toMatchObject({
        ok: false,
        code: 'stale_confirmation',
      });
      for (const write of writes) expect(write).not.toHaveBeenCalled();
    },
  );
});
