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
 * `view_manage`'s policy holds the audience of the work a call writes — the
 * saved view it renames, deletes or moves as the store holds it, the board
 * a view is added to, what a pending write sends again — not only the
 * audience its arguments name; a write over work other people see is marked
 * destructive; and a default is never set to another definition's view.
 */
import { describe, expect, it, vi } from 'vitest';
import type { DashboardRuntime } from '@ahoo-wang/wow-view-engine';
import type { ToolJsonObject } from '../../src/core/contract.js';
import type { ViewManagePolicy } from '../../src/view/index.js';
import { createViewManageTool } from '../../src/view/manageView.js';
import { analysisConfig } from '../fixtures.js';
import { ctx, fixture, POLICY, type Fixture } from './manageFixture.js';

/** The default audiences: personal work only, deleting allowed. */
const PERSONAL_ONLY: ViewManagePolicy = {
  enabled: true,
  allowSavePersonal: true,
  allowSaveShared: false,
  allowDelete: true,
};

/** `args` run through every gate of a tool under `policy`: precheck, prompt, confirmed execute. */
async function gates(
  f: Fixture,
  policy: ViewManagePolicy,
  args: ToolJsonObject,
) {
  let clock = 100;
  const tool = createViewManageTool({
    registry: f.registry,
    policy,
    now: () => clock++,
  });
  const signal = new AbortController().signal;
  const precheck = await tool.precheck!(args, { signal });
  const prompt = await tool.confirmation!(args, ctx({ callId: 'c' }));
  const out = (await tool.execute(
    args,
    ctx({ callId: 'c', confirmedAt: clock++ }),
  )) as ToolJsonObject;
  return { precheck, prompt, out };
}

async function sharedBoard(f: Fixture) {
  const base = await f.engine.open('system:dash:main');
  return f.engine.saveAs(base, { title: 'Team board', scope: 'shared' });
}

describe('view_manage refuses a write by the audience of what it writes', () => {
  it.each([
    {
      name: 'rename of a shared view, with shared work disabled',
      policy: PERSONAL_ONLY,
      args: (f: Fixture) => ({
        action: 'rename',
        instanceId: f.team.id,
        title: 'Renamed',
      }),
      reason:
        'Renaming a shared view is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'delete of a shared view, with shared work disabled',
      policy: PERSONAL_ONLY,
      args: (f: Fixture) => ({ action: 'delete', instanceId: f.team.id }),
      reason:
        'Deleting a shared view is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'change_audience of a shared view to personal, with shared work disabled',
      policy: PERSONAL_ONLY,
      args: (f: Fixture) => ({
        action: 'change_audience',
        instanceId: f.team.id,
        audience: 'personal',
      }),
      reason:
        'Changing the audience of a shared view is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'rename of a personal view, with personal work disabled',
      policy: {
        enabled: true,
        allowSavePersonal: false,
        allowSaveShared: true,
      },
      args: (f: Fixture) => ({
        action: 'rename',
        instanceId: f.mine.id,
        title: 'Renamed',
      }),
      reason:
        'Renaming a personal view is disabled by viewManagePolicy.allowSavePersonal.',
    },
    {
      name: 'rename of a stored system view, with system views disabled',
      policy: PERSONAL_ONLY,
      args: async (f: Fixture) => ({
        action: 'rename',
        instanceId: (await f.engine.publishAsSystem(f.mine.id)).id,
        title: 'Renamed',
      }),
      reason:
        'Renaming a system view is disabled by viewManagePolicy.allowPublishSystem.',
    },
    {
      name: 'add_to_dashboard to a shared board, with shared work disabled',
      policy: PERSONAL_ONLY,
      args: async (f: Fixture) => ({
        action: 'add_to_dashboard',
        dashboardId: (await sharedBoard(f)).id,
        instanceId: f.mine.id,
      }),
      reason:
        'Adding a view to a shared dashboard is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'set_default to a view of another definition, every write allowed',
      policy: POLICY,
      args: (f: Fixture) => ({
        action: 'set_default',
        definitionId: 'orders',
        instanceId: f.board.id,
      }),
      reason: 'belongs to definition "dash", not "orders"',
    },
  ])('$name', async ({ policy, args, reason }) => {
    const f = await fixture();
    const sent = await args(f);
    const sentIds = sent as ToolJsonObject;
    const ids = [sentIds.instanceId, sentIds.dashboardId].filter(
      (id): id is string => typeof id === 'string',
    );
    const read = () => Promise.all(ids.map(id => f.store.get(id)));
    const before = await read();
    const { precheck, prompt, out } = await gates(f, policy, sent);

    expect(precheck).toEqual({
      allowed: false,
      reason: expect.stringContaining(reason),
    });
    expect(prompt.lines.map(found => found.value).join(' ')).toContain(reason);
    expect(out).toMatchObject({ ok: false, code: 'forbidden' });
    expect(String(out.message)).toContain(reason);
    // Nothing was written.
    expect(await read()).toEqual(before);
    expect(
      (await f.engine.preferences('orders')).defaultInstanceId ?? null,
    ).toBeNull();
  });

  it.each([
    [
      'rename',
      (f: Fixture) => ({
        action: 'rename',
        instanceId: f.mine.id,
        title: 'Renamed',
      }),
    ],
    ['delete', (f: Fixture) => ({ action: 'delete', instanceId: f.mine.id })],
    [
      'add_to_dashboard',
      (f: Fixture) => ({
        action: 'add_to_dashboard',
        dashboardId: f.board.id,
        instanceId: f.mine.id,
      }),
    ],
    [
      'set_default',
      (f: Fixture) => ({
        action: 'set_default',
        definitionId: 'orders',
        instanceId: f.mine.id,
      }),
    ],
  ])(
    '%s of personal work still runs with shared work disabled',
    async (_name, args) => {
      const f = await fixture();
      const { precheck, out } = await gates(f, PERSONAL_ONLY, args(f));
      expect(precheck).toEqual({ allowed: true });
      expect(out.ok).not.toBe(false);
    },
  );
});

describe('view_manage refuses a resolve_conflict by what the pending write sends again', () => {
  it.each([
    {
      name: 'retry of a pending delete, with deleting disabled',
      policy: { ...POLICY, allowDelete: false },
      lose: async (f: Fixture) => {
        f.store.loseNextDelete = true;
        await expect(f.engine.delete(f.mine.id)).rejects.toThrow();
        return { instanceId: f.mine.id };
      },
      resolution: 'retry',
      reason:
        'Sending a pending delete again is disabled by viewManagePolicy.allowDelete.',
    },
    {
      name: 'overwrite of a pending rename of a shared view, with shared work disabled',
      policy: PERSONAL_ONLY,
      lose: async (f: Fixture) => {
        f.store.loseNextRename = true;
        await expect(f.engine.rename(f.team.id, 'Lost')).rejects.toThrow();
        return { instanceId: f.team.id };
      },
      resolution: 'overwrite',
      reason:
        'Writing a shared view is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'retry of a pending create of a shared view, with shared work disabled',
      policy: PERSONAL_ONLY,
      lose: async (f: Fixture) => {
        const base = await f.engine.open('system:orders:all');
        f.registry.registerSurface({
          kind: 'record',
          targetId: 'P',
          surfaceRole: 'workbench',
          engine: f.engine,
          runtime: base as Extract<typeof base, { kind: 'record' }>,
        });
        f.store.loseNextCreate = true;
        await expect(
          f.engine.saveAs(base, { title: 'Lost team view', scope: 'shared' }),
        ).rejects.toThrow();
        return { targetId: 'P' };
      },
      resolution: 'retry',
      reason:
        'Creating a shared view is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'retry of a pending move of a personal view to the team, with shared work disabled',
      policy: PERSONAL_ONLY,
      lose: async (f: Fixture) => {
        f.store.loseNextChangeAudience = true;
        await expect(
          f.engine.changeAudience(f.mine.id, 'shared'),
        ).rejects.toThrow();
        return { instanceId: f.mine.id };
      },
      resolution: 'retry',
      reason:
        'Moving a view to shared audience is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'retry of a pending delete of a shared view, with shared work disabled',
      policy: PERSONAL_ONLY,
      lose: async (f: Fixture) => {
        f.store.loseNextDelete = true;
        await expect(f.engine.delete(f.team.id)).rejects.toThrow();
        return { instanceId: f.team.id };
      },
      resolution: 'retry',
      reason:
        'Deleting a shared view is disabled by viewManagePolicy.allowSaveShared.',
    },
    {
      name: 'overwrite of a pending save of a shared view, with shared work disabled',
      policy: PERSONAL_ONLY,
      lose: async (f: Fixture) => {
        const shown = await f.engine.open(f.team.id);
        if (shown.kind !== 'record') throw new Error('expected a record view');
        f.store.loseNextSave = true;
        await expect(f.engine.save(shown)).rejects.toThrow();
        return { instanceId: f.team.id };
      },
      resolution: 'overwrite',
      reason:
        'Writing a shared view is disabled by viewManagePolicy.allowSaveShared.',
    },
  ])('$name', async ({ policy, lose, resolution, reason }) => {
    const f = await fixture();
    const target = await lose(f);
    const pending = f.engine.pendingWrites().size;
    expect(pending).toBe(1);
    const { precheck, out } = await gates(f, policy, {
      action: 'resolve_conflict',
      ...target,
      conflictResolution: resolution,
    });
    expect(precheck).toEqual({ allowed: false, reason });
    expect(out).toMatchObject({
      ok: false,
      code: 'forbidden',
      message: reason,
    });
    expect(f.engine.pendingWrites().size).toBe(pending);
  });

  it('a retry of a pending default is held to the gate set_default has', async () => {
    const f = await fixture();
    f.leaveScreen();
    f.store.loseNextPreferences = true;
    await expect(f.engine.setDefault('orders', f.mine.id)).rejects.toThrow();
    expect(f.engine.pendingWrites().size).toBe(1);
    const args = { action: 'resolve_conflict', conflictResolution: 'retry' };
    const sharedOnly = {
      enabled: true,
      allowSavePersonal: false,
      allowSaveShared: true,
    };
    expect((await gates(f, sharedOnly, args)).precheck).toEqual({
      allowed: true,
    });
  });

  it('a retry of a pending delete of a view gone from the store meanwhile is not held to a gate the call does not touch', async () => {
    const f = await fixture();
    // A view this engine never opened or listed: once gone, it cannot be read.
    const stored = await f.store.get(f.mine.id);
    const other = await f.store.create(
      {
        definitionId: stored.definitionId,
        scope: stored.scope,
        title: 'Written elsewhere',
        config: stored.config,
      },
      { requestId: 'elsewhere-create' },
    );
    f.store.loseNextDelete = true;
    await expect(f.engine.delete(other.id)).rejects.toThrow();
    await f.store.delete(other.id, other.revision, {
      requestId: 'elsewhere-delete',
    });
    await expect(f.engine.instance(other.id)).rejects.toThrow();
    const { precheck, prompt } = await gates(f, PERSONAL_ONLY, {
      action: 'resolve_conflict',
      instanceId: other.id,
      conflictResolution: 'retry',
    });
    expect(precheck).toEqual({ allowed: true });
    expect(prompt.risk).toBe('destructive');
  });

  it('a resend to a view the engine could not read now is refused, not guessed at', async () => {
    const f = await fixture();
    f.store.loseNextRename = true;
    await expect(f.engine.rename(f.team.id, 'Lost')).rejects.toThrow();
    vi.spyOn(f.engine, 'instance').mockRejectedValue(new Error('store down'));
    const { out } = await gates(f, PERSONAL_ONLY, {
      action: 'resolve_conflict',
      instanceId: f.team.id,
      conflictResolution: 'retry',
    });
    expect(out).toMatchObject({ ok: false, code: 'failed' });
    expect(f.engine.pendingWrites().size).toBe(1);
  });

  it('a reload or an abandon, which sends nothing, is not held to the write', async () => {
    const f = await fixture();
    f.store.loseNextDelete = true;
    await expect(f.engine.delete(f.mine.id)).rejects.toThrow();
    const { precheck } = await gates(
      f,
      { ...POLICY, allowDelete: false },
      {
        action: 'resolve_conflict',
        instanceId: f.mine.id,
        conflictResolution: 'abandon',
      },
    );
    expect(precheck).toEqual({ allowed: true });
  });
});

describe('view_manage marks a write over work other people see destructive', () => {
  it.each([
    [
      'a rename of a shared view',
      'destructive',
      (f: Fixture) => ({
        action: 'rename',
        instanceId: f.team.id,
        title: 'Renamed',
      }),
    ],
    [
      'a rename of a personal view',
      'confirm',
      (f: Fixture) => ({
        action: 'rename',
        instanceId: f.mine.id,
        title: 'Renamed',
      }),
    ],
    [
      'an add to a shared board',
      'destructive',
      async (f: Fixture) => ({
        action: 'add_to_dashboard',
        dashboardId: (await sharedBoard(f)).id,
        instanceId: f.mine.id,
      }),
    ],
    [
      'an add to a personal board',
      'confirm',
      (f: Fixture) => ({
        action: 'add_to_dashboard',
        dashboardId: f.board.id,
        instanceId: f.mine.id,
      }),
    ],
  ])('%s is %s', async (_name, risk, args) => {
    const f = await fixture();
    const prompt = await f.manage.confirmation!(
      await args(f),
      ctx({ callId: 'c' }),
    );
    expect(prompt.risk).toBe(risk);
  });

  it.each([
    ['shared', 'destructive'],
    ['personal', 'confirm'],
  ])('a save over a %s view on screen is %s', async (scope, risk) => {
    const f = await fixture();
    const shown = await f.engine.open(
      scope === 'shared' ? f.team.id : f.mine.id,
    );
    f.registry.registerSurface({
      kind: 'record',
      targetId: 'S',
      surfaceRole: 'workbench',
      engine: f.engine,
      runtime: shown as Extract<typeof shown, { kind: 'record' }>,
    });
    const prompt = await f.manage.confirmation!(
      { action: 'save', targetId: 'S' },
      ctx({ callId: 'c' }),
    );
    expect(prompt.risk).toBe(risk);
  });

  it('a retry of a pending move of a personal view to the team is destructive', async () => {
    const f = await fixture();
    f.store.loseNextChangeAudience = true;
    await expect(
      f.engine.changeAudience(f.mine.id, 'shared'),
    ).rejects.toThrow();
    const prompt = await f.manage.confirmation!(
      {
        action: 'resolve_conflict',
        instanceId: f.mine.id,
        conflictResolution: 'retry',
      },
      ctx({ callId: 'c' }),
    );
    expect(prompt.risk).toBe('destructive');
  });

  it('a retry of a pending create of a shared view is destructive', async () => {
    const f = await fixture();
    const base = await f.engine.open('system:orders:all');
    f.registry.registerSurface({
      kind: 'record',
      targetId: 'P',
      surfaceRole: 'workbench',
      engine: f.engine,
      runtime: base as Extract<typeof base, { kind: 'record' }>,
    });
    f.store.loseNextCreate = true;
    await expect(
      f.engine.saveAs(base, { title: 'Lost team view', scope: 'shared' }),
    ).rejects.toThrow();
    const prompt = await f.manage.confirmation!(
      {
        action: 'resolve_conflict',
        targetId: 'P',
        conflictResolution: 'retry',
      },
      ctx({ callId: 'c' }),
    );
    expect(prompt.risk).toBe('destructive');
  });

  it('a retry of a pending rename of a shared view is destructive', async () => {
    const f = await fixture();
    f.store.loseNextRename = true;
    await expect(f.engine.rename(f.team.id, 'Lost')).rejects.toThrow();
    const prompt = await f.manage.confirmation!(
      {
        action: 'resolve_conflict',
        instanceId: f.team.id,
        conflictResolution: 'retry',
      },
      ctx({ callId: 'c' }),
    );
    expect(prompt.risk).toBe('destructive');
  });
});

describe('view_manage judges creation permissions by the new view definition (#10681)', () => {
  async function setupBoardWithOwnedPanel(
    ordersAllowed: boolean,
    dashAllowed: boolean,
  ) {
    const f = await fixture();
    const dash = (await f.engine.open('system:dash:main')) as DashboardRuntime;
    dash.setBuilding(true);
    const panelId = dash.addPanel({
      kind: 'view',
      owned: { definitionId: 'orders', config: analysisConfig() },
      title: 'Owned Orders',
    })!;
    dash.setBuilding(false);
    f.registry.registerSurface({
      kind: 'dashboard',
      targetId: 'B',
      surfaceRole: 'workbench',
      engine: f.engine,
      runtime: dash,
    });
    const origPermissions = f.engine.permissions.bind(f.engine);
    vi.spyOn(f.engine, 'permissions').mockImplementation(defId => {
      const ok = defId === 'orders' ? ordersAllowed : dashAllowed;
      return {
        ...origPermissions(defId),
        createPersonal: ok,
        createShared: ok,
        editSystem: ok,
      };
    });
    return { f, panelId };
  }

  it('allows save_owned_view, duplicate, and publish_as_system for orders when orders allows it and the board does not', async () => {
    const { f, panelId } = await setupBoardWithOwnedPanel(true, false);

    const saved = await gates(f, POLICY, {
      action: 'save_owned_view',
      targetId: 'B',
      panelId,
      title: 'Saved Owned Orders',
      audience: 'personal',
    });
    expect(saved.precheck).toEqual({ allowed: true });
    expect(saved.out.ok).toBe(true);

    const dup = await gates(f, POLICY, {
      action: 'duplicate',
      targetId: 'B',
      instanceId: f.mine.id,
      title: 'Copied Orders',
      audience: 'shared',
    });
    expect(dup.precheck).toEqual({ allowed: true });
    expect(dup.out.ok).toBe(true);

    const pub = await gates(f, POLICY, {
      action: 'publish_as_system',
      targetId: 'B',
      instanceId: f.mine.id,
    });
    expect(pub.precheck).toEqual({ allowed: true });
    expect(pub.out.ok).toBe(true);
  });

  it('refuses save_owned_view, duplicate, and publish_as_system when the target definition denies creation even if the board allows it', async () => {
    const { f, panelId } = await setupBoardWithOwnedPanel(false, true);

    const deniedCases: readonly ToolJsonObject[] = [
      {
        action: 'save_owned_view',
        targetId: 'B',
        panelId,
        title: 'Denied Owned',
        audience: 'personal',
      },
      {
        action: 'duplicate',
        targetId: 'B',
        instanceId: f.mine.id,
        title: 'Denied Copy',
        audience: 'shared',
      },
      {
        action: 'publish_as_system',
        targetId: 'B',
        instanceId: f.mine.id,
      },
    ];
    for (const args of deniedCases) {
      const res = await gates(f, POLICY, args);
      expect(res.precheck).toEqual({
        allowed: false,
        reason: expect.stringMatching(/lacks/i),
      });
      expect(res.out).toMatchObject({ ok: false, code: 'forbidden' });
    }
  });
});
