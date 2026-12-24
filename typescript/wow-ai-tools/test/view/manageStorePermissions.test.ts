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
  emptyDashboardConfig,
  type ViewPermissions,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { runWowToolWithApproval } from '../../src/core/approval.js';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createViewManageTool } from '../../src/view/manageView.js';
import { ordersDefinition } from '../fixtures.js';
import { ctx, POLICY } from './manageFixture.js';

const ALLOW_EVERYTHING: ViewPermissions = {
  createPersonal: true,
  createShared: true,
  editSystem: true,
  setDefault: true,
  reorder: true,
  instance: () => ({
    save: true,
    rename: true,
    delete: true,
    changeAudience: true,
  }),
};

async function setup(initialPermissions: ViewPermissions = ALLOW_EVERYTHING) {
  let currentPermissions: ViewPermissions = initialPermissions;
  const store = new MemoryViewStore({
    permissions: () => currentPermissions,
  });
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource([{ id: 'o1', status: 'NEW', amount: 1 }]),
      },
      {
        definition: {
          id: 'dash',
          title: 'Board',
          kind: 'dashboard',
          views: [
            { id: 'main', title: 'Main Board', config: emptyDashboardConfig() },
          ],
        },
      },
    ],
    store,
  });

  const base = await engine.open('system:orders:all');
  const mine = await engine.saveAs(base, {
    title: 'My view',
    scope: 'personal',
  });
  const storedSystem = await engine.publishAsSystem(mine.id);
  const boardBase = await engine.open('system:dash:main');
  const board = await engine.saveAs(boardBase, {
    title: 'My board',
    scope: 'personal',
  });

  const onScreen = await engine.open(mine.id);
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  registry.registerSurface({
    kind: 'record',
    targetId: 'screen',
    surfaceRole: 'workbench',
    engine,
    runtime: onScreen as Extract<typeof onScreen, { kind: 'record' }>,
  });

  let clock = 1_000;
  const manage = createViewManageTool({
    registry,
    policy: POLICY,
    now: () => clock++,
  });

  return {
    engine,
    mine,
    storedSystem,
    board,
    registry,
    manage,
    setPermissions: (next: ViewPermissions) => {
      currentPermissions = next;
    },
  };
}

describe('view_manage checks store permissions before asking the user', () => {
  it.each([
    {
      name: 'save denied by store instance.save',
      permissions: (): ViewPermissions => ({
        ...ALLOW_EVERYTHING,
        instance: () => ({
          save: false,
          rename: true,
          delete: true,
          changeAudience: true,
        }),
      }),
      args: () => ({ action: 'save', targetId: 'screen' }),
    },
    {
      name: 'rename denied by store instance.rename',
      permissions: (): ViewPermissions => ({
        ...ALLOW_EVERYTHING,
        instance: () => ({
          save: true,
          rename: false,
          delete: true,
          changeAudience: true,
        }),
      }),
      args: (s: Awaited<ReturnType<typeof setup>>) => ({
        action: 'rename',
        instanceId: s.mine.id,
        title: 'Renamed',
      }),
    },
    {
      name: 'delete denied by store instance.delete',
      permissions: (): ViewPermissions => ({
        ...ALLOW_EVERYTHING,
        instance: () => ({
          save: true,
          rename: true,
          delete: false,
          changeAudience: true,
        }),
      }),
      args: (s: Awaited<ReturnType<typeof setup>>) => ({
        action: 'delete',
        instanceId: s.mine.id,
      }),
    },
    {
      name: 'change_audience denied by store instance.changeAudience',
      permissions: (): ViewPermissions => ({
        ...ALLOW_EVERYTHING,
        instance: () => ({
          save: true,
          rename: true,
          delete: true,
          changeAudience: false,
        }),
      }),
      args: (s: Awaited<ReturnType<typeof setup>>) => ({
        action: 'change_audience',
        instanceId: s.mine.id,
        audience: 'shared',
      }),
    },
    {
      name: 'set_default denied by store setDefault',
      permissions: (): ViewPermissions => ({
        ...ALLOW_EVERYTHING,
        setDefault: false,
      }),
      args: (s: Awaited<ReturnType<typeof setup>>) => ({
        action: 'set_default',
        definitionId: 'orders',
        instanceId: s.mine.id,
      }),
    },
    {
      name: 'add_to_dashboard denied by store instance.save on target board',
      permissions: (s: Awaited<ReturnType<typeof setup>>): ViewPermissions => ({
        ...ALLOW_EVERYTHING,
        instance: id => ({
          save: id !== s.board.id,
          rename: true,
          delete: true,
          changeAudience: true,
        }),
      }),
      args: (s: Awaited<ReturnType<typeof setup>>) => ({
        action: 'add_to_dashboard',
        dashboardId: s.board.id,
        instanceId: s.mine.id,
      }),
    },
  ])(
    'refuses $name without showing a confirmation prompt',
    async ({ permissions, args }) => {
      const s = await setup();
      s.setPermissions(permissions(s));
      const requestApproval = vi.fn().mockResolvedValue('confirmed');
      const sent = args(s) as ToolJsonObject;

      const run = await runWowToolWithApproval(s.manage, sent, ctx(), {
        mode: 'review',
        requestApproval,
      });

      expect(requestApproval).not.toHaveBeenCalled();
      expect(run.status).toBe('refused');
      if (run.status === 'refused') {
        expect(run.refusedBy).toBe('precheck');
      }

      // Confirmation prompt also refuses directly, never showing a normal confirm prompt.
      const prompt = await s.manage.confirmation!(sent, ctx({ callId: 'c1' }));
      expect(prompt.tone).toBe('danger');
      expect(prompt.title).toBe('View action unavailable');
    },
  );

  it('refuses execute with a permission hint (not MANUAL_HINT) if store permission is revoked after confirmation', async () => {
    const s = await setup();
    const sent: ToolJsonObject = {
      action: 'rename',
      instanceId: s.mine.id,
      title: 'Renamed',
    };
    const prompt = await s.manage.confirmation!(sent, ctx({ callId: 'c2' }));
    expect(prompt.tone).toBe('default');
    expect(prompt.title).not.toBe('View action unavailable');

    s.setPermissions({
      ...ALLOW_EVERYTHING,
      instance: () => ({
        save: true,
        rename: false,
        delete: true,
        changeAudience: true,
      }),
    });

    const out = (await s.manage.execute(
      sent,
      ctx({ callId: 'c2', confirmedAt: 5_000 }),
    )) as ToolJsonObject;
    expect(out).toMatchObject({ ok: false, code: 'forbidden' });
    expect(String(out.hint ?? '')).not.toContain('ask the user to do it');
  });

  it('allows save, rename and delete on a stored system view when editSystem is granted, and refuses change_audience', async () => {
    const s = await setup();
    const systemRuntime = await s.engine.open(s.storedSystem.id);
    s.registry.registerSurface({
      kind: 'record',
      targetId: 'sys-screen',
      surfaceRole: 'workbench',
      engine: s.engine,
      runtime: systemRuntime as Extract<
        typeof systemRuntime,
        { kind: 'record' }
      >,
    });

    for (const sent of [
      { action: 'save', targetId: 'sys-screen' },
      {
        action: 'rename',
        instanceId: s.storedSystem.id,
        title: 'System Renamed',
      },
      { action: 'delete', instanceId: s.storedSystem.id },
    ] as ToolJsonObject[]) {
      const precheck = await s.manage.precheck!(sent, {
        signal: new AbortController().signal,
      });
      expect(precheck).toEqual({ allowed: true });
    }

    // System views never change audience.
    const requestApproval = vi.fn().mockResolvedValue('confirmed');
    const move = await runWowToolWithApproval(
      s.manage,
      {
        action: 'change_audience',
        instanceId: s.storedSystem.id,
        audience: 'personal',
      },
      ctx(),
      { mode: 'review', requestApproval },
    );
    expect(requestApproval).not.toHaveBeenCalled();
    expect(move.status).toBe('refused');

    // Without editSystem, stored system views are refused before asking.
    s.setPermissions({ ...ALLOW_EVERYTHING, editSystem: false });
    const renameDenied = await runWowToolWithApproval(
      s.manage,
      {
        action: 'rename',
        instanceId: s.storedSystem.id,
        title: 'Denied',
      },
      ctx(),
      { mode: 'review', requestApproval },
    );
    expect(requestApproval).not.toHaveBeenCalled();
    expect(renameDenied.status).toBe('refused');
  });
});
