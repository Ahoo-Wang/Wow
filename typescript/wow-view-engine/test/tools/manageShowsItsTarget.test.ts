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
 * `view_manage` shows the saved view it acts on as the engine holds it —
 * its id, its stored title and audience — with every argument that changes
 * what happens, never a title the call wrote in its place; and it runs only
 * what it showed.
 */
import { describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolConfirmationPrompt,
  ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  emptyDashboardConfig,
  type ViewInstance,
} from '../../src/index.js';
import { memorySource } from '../../src/testing/index.js';
import { createViewToolRegistry } from '../../src/tools/index.js';
import { createViewManageTool } from '../../src/tools/manageView.js';
import { executeManageAction } from '../../src/tools/manageViewExec.js';
import { ordersDefinition } from '../fixtures.js';

/** A store whose next rename is lost on the way (`UNAVAILABLE`). */
class FlakyStore extends MemoryViewStore {
  loseNextRename = false;

  override rename(
    ...args: Parameters<MemoryViewStore['rename']>
  ): Promise<ViewInstance> {
    if (this.loseNextRename) {
      this.loseNextRename = false;
      return Promise.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
    }
    return super.rename(...args);
  }
}

const POLICY = {
  enabled: true,
  allowSavePersonal: true,
  allowSaveShared: true,
  allowPublishSystem: true,
  allowDelete: true,
} as const;

function ctx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return { signal: new AbortController().signal, ...extra };
}

async function fixture() {
  const store = new FlakyStore();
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
  const team = await engine.saveAs(base, {
    title: 'Team view',
    scope: 'shared',
  });
  const mine = await engine.saveAs(base, {
    title: 'My scratch copy',
    scope: 'personal',
  });
  const boardBase = await engine.open('system:dash:main');
  const board = await engine.saveAs(boardBase, {
    title: 'Sales board',
    scope: 'personal',
  });
  // The surface on screen shows a third view, which the calls below do not name.
  const onScreen = await engine.open(mine.id);
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  const leaveScreen = registry.registerSurface({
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
    now: () => clock,
  });
  const tick = () => (clock += 1);
  /** Puts the saved board on screen as surface `B`, with one view panel. */
  const boardOnScreen = async () => {
    const runtime = await engine.open(board.id);
    if (runtime.kind !== 'dashboard') throw new Error('expected a board');
    runtime.setBuilding(true);
    const panelId = runtime.addPanel({
      kind: 'view',
      instanceId: team.id,
      title: 'Team panel',
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'B',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    return panelId;
  };
  return {
    store,
    engine,
    registry,
    manage,
    team,
    mine,
    board,
    tick,
    leaveScreen,
    boardOnScreen,
  };
}

function line(prompt: ToolConfirmationPrompt, label: string) {
  return prompt.lines.find(found => found.label === label)?.value;
}

describe('view_manage shows the saved view it acts on and the effect, never a title the call wrote in its place', () => {
  it.each([
    {
      name: 'delete names the view it deletes, not the title the call passed',
      args: (f: Fixture) => ({
        action: 'delete',
        instanceId: f.team.id,
        title: 'My scratch copy',
      }),
      lines: (f: Fixture) => ({
        View: `Team view (${f.team.id})`,
        Audience: 'shared',
      }),
      risk: 'destructive',
    },
    {
      name: 'rename names the view it renames and the new title apart',
      args: (f: Fixture) => ({
        action: 'rename',
        instanceId: f.team.id,
        title: 'Renamed',
      }),
      lines: (f: Fixture) => ({
        View: `Team view (${f.team.id})`,
        'New title': 'Renamed',
      }),
      risk: 'confirm',
    },
    {
      name: 'change_audience names the view it moves, and moving one out of the team is destructive',
      args: (f: Fixture) => ({
        action: 'change_audience',
        instanceId: f.team.id,
        audience: 'personal',
      }),
      lines: (f: Fixture) => ({
        View: `Team view (${f.team.id})`,
        Audience: 'shared',
        'New audience': 'personal',
      }),
      risk: 'destructive',
    },
    {
      name: 'add_to_dashboard names the board by its title and the view it adds',
      args: (f: Fixture) => ({
        action: 'add_to_dashboard',
        dashboardId: f.board.id,
        instanceId: f.team.id,
      }),
      lines: (f: Fixture) => ({
        View: `Team view (${f.team.id})`,
        Dashboard: `Sales board (${f.board.id})`,
      }),
      risk: 'confirm',
    },
    {
      name: 'set_default names the definition and the view made its default',
      args: (f: Fixture) => ({
        action: 'set_default',
        definitionId: 'orders',
        instanceId: f.team.id,
      }),
      lines: (f: Fixture) => ({
        Definition: 'Orders (orders)',
        'Default view': `Team view (${f.team.id})`,
      }),
      risk: 'confirm',
    },
    {
      name: 'set_default without a view says it clears the default',
      args: () => ({ action: 'set_default', definitionId: 'orders' }),
      lines: () => ({
        Definition: 'Orders (orders)',
        'Default view': 'none (the default is cleared)',
      }),
      risk: 'confirm',
    },
    {
      name: 'publish_as_system names the view it publishes',
      args: (f: Fixture) => ({
        action: 'publish_as_system',
        instanceId: f.team.id,
      }),
      lines: (f: Fixture) => ({ View: `Team view (${f.team.id})` }),
      risk: 'destructive',
    },
    {
      name: 'duplicate names the view it copies and the title the copy gets',
      args: (f: Fixture) => ({ action: 'duplicate', instanceId: f.team.id }),
      lines: (f: Fixture) => ({
        View: `Team view (${f.team.id})`,
        'New title': 'Team view (Copy)',
        'New audience': 'personal',
      }),
      risk: 'confirm',
    },
    {
      name: 'a title with characters a prompt draws as nothing shows each of them',
      args: (f: Fixture) => ({
        action: 'rename',
        instanceId: f.team.id,
        title: 'Q3\u202e fdp.exe',
      }),
      lines: () => ({ 'New title': 'Q3\\u202e fdp.exe' }),
      risk: 'confirm',
    },
  ])('$name', async ({ args, lines, risk }) => {
    const f = await fixture();
    const prompt = (await f.manage.confirmation!(
      args(f),
      ctx({ callId: 'c' }),
    )) as ToolConfirmationPrompt;
    for (const [label, value] of Object.entries(lines(f)))
      expect(line(prompt, label), label).toBe(value);
    expect(prompt.risk).toBe(risk);
    expect(prompt.lines.map(found => found.value).join('\n')).not.toContain(
      'My scratch copy (',
    );
  });

  it.each([
    ['title', { title: 'Shown' }, { title: 'Sent instead' }],
    ['audience', { audience: 'personal' }, { audience: 'shared' }],
    ['dashboardId', { dashboardId: 'BOARD' }, { dashboardId: 'MINE' }],
    ['definitionId', { definitionId: 'orders' }, { definitionId: 'dash' }],
  ] as const)(
    'runs only what it showed: a %s other than the one shown is refused as stale',
    async (_key, shown, sent) => {
      const f = await fixture();
      const action =
        'title' in shown
          ? 'rename'
          : 'audience' in shown
            ? 'change_audience'
            : 'dashboardId' in shown
              ? 'add_to_dashboard'
              : 'set_default';
      const ids = (values: Record<string, string>) => ({
        ...values,
        ...(values.dashboardId === 'BOARD'
          ? { dashboardId: f.board.id }
          : values.dashboardId === 'MINE'
            ? { dashboardId: f.mine.id }
            : {}),
      });
      const base = { action, instanceId: f.team.id };
      await f.manage.confirmation!(
        { ...base, ...ids(shown) },
        ctx({ callId: 'c' }),
      );
      const spies = [
        vi.spyOn(f.engine, 'rename'),
        vi.spyOn(f.engine, 'changeAudience'),
        vi.spyOn(f.engine, 'addToDashboard'),
        vi.spyOn(f.engine, 'setDefault'),
      ];
      const out = (await f.manage.execute(
        { ...base, ...ids(sent) },
        ctx({ callId: 'c', confirmedAt: f.tick() }),
      )) as ToolJsonObject;
      expect(out.code).toBe('stale_confirmation');
      for (const spy of spies) expect(spy).not.toHaveBeenCalled();
    },
  );

  it('runs only what it showed: a view changed in the store after the prompt is refused as stale', async () => {
    const f = await fixture();
    await f.manage.confirmation!(
      { action: 'delete', instanceId: f.team.id },
      ctx({ callId: 'c' }),
    );
    await f.engine.rename(f.team.id, 'Renamed elsewhere');
    const remove = vi.spyOn(f.engine, 'delete');
    const out = (await f.manage.execute(
      { action: 'delete', instanceId: f.team.id },
      ctx({ callId: 'c', confirmedAt: f.tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(remove).not.toHaveBeenCalled();
  });

  it('an id that names no saved view is refused, not shown as if it were one', async () => {
    const f = await fixture();
    const prompt = await f.manage.confirmation!(
      { action: 'delete', instanceId: 'no-such-view', title: 'Old notes' },
      ctx({ callId: 'c' }),
    );
    expect(prompt.lines.map(found => found.value).join('\n')).not.toContain(
      'Old notes',
    );
    const remove = vi.spyOn(f.engine, 'delete');
    const out = (await f.manage.execute(
      { action: 'delete', instanceId: 'no-such-view' },
      ctx({ callId: 'c', confirmedAt: f.tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('not_found');
    expect(remove).not.toHaveBeenCalled();
  });

  it('a prompt not approved leaves nothing an execute without a callId can run', async () => {
    const f = await fixture();
    const args = { action: 'delete', instanceId: f.team.id };
    await f.manage.confirmation!(args, ctx());
    expect(f.manage.discardConfirmation).toBeTypeOf('function');
    await f.manage.discardConfirmation!(args, ctx());
    const remove = vi.spyOn(f.engine, 'delete');
    const out = (await f.manage.execute(
      args,
      ctx({ confirmedAt: f.tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(remove).not.toHaveBeenCalled();
  });

  it('resolve_conflict settles the pending write of the view it targets, shows the resolution, and is destructive', async () => {
    const f = await fixture();
    const first = await f.engine.open(f.team.id);
    const second = await f.engine.open(f.board.id);
    f.registry.registerSurface({
      kind: 'record',
      targetId: 'A',
      surfaceRole: 'workbench',
      engine: f.engine,
      runtime: first as Extract<typeof first, { kind: 'record' }>,
    });
    f.registry.registerSurface({
      kind: 'dashboard',
      targetId: 'B',
      surfaceRole: 'workbench',
      engine: f.engine,
      runtime: second as Extract<typeof second, { kind: 'dashboard' }>,
    });
    f.store.loseNextRename = true;
    await expect(f.engine.rename(f.team.id, 'A lost')).rejects.toThrow();
    f.store.loseNextRename = true;
    await expect(f.engine.rename(f.board.id, 'B lost')).rejects.toThrow();
    const pending = () =>
      [...f.engine.pendingWrites().values()].map(state =>
        'id' in state.payload ? state.payload.id : null,
      );
    expect(pending()).toEqual([f.team.id, f.board.id]);

    const args = {
      action: 'resolve_conflict',
      targetId: 'B',
      conflictResolution: 'abandon',
    };
    const prompt = await f.manage.confirmation!(args, ctx({ callId: 'r' }));
    expect(line(prompt, 'Resolution')).toBe('abandon');
    expect(line(prompt, 'Pending write')).toContain(f.board.id);
    expect(prompt.risk).toBe('destructive');
    const out = (await f.manage.execute(
      args,
      ctx({ callId: 'r', confirmedAt: f.tick() }),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect(pending()).toEqual([f.team.id]);
  });
});

describe('the dispatch of a confirmed resolve_conflict', () => {
  it('settles the write the confirmation named and no other, none when it names none', async () => {
    const f = await fixture();
    f.store.loseNextRename = true;
    await expect(f.engine.rename(f.team.id, 'a')).rejects.toThrow();
    const signal = new AbortController().signal;
    for (const writeId of [undefined, 'not-a-pending-write']) {
      const out = await executeManageAction(
        'resolve_conflict',
        {
          conflictResolution: 'abandon',
          ...(writeId === undefined ? {} : { writeId }),
        },
        undefined,
        f.engine,
        signal,
      );
      expect(out).toMatchObject({ ok: false, code: 'not_found' });
    }
    expect(f.engine.pendingWrites().size).toBe(1);
  });
});

describe('view_manage refuses, before the user is asked, a call whose effect it cannot resolve', () => {
  type Row = {
    readonly name: string;
    readonly setup?: (f: Fixture) => Promise<unknown> | void;
    readonly args: (f: Fixture) => ToolJsonObject;
    /** What the prompt says instead of asking. */
    readonly says: string;
    /** What execute answers (the policy check answers some first). */
    readonly code: string;
  };
  const rows: Row[] = [
    {
      name: 'rename of no view: no instanceId and no saved view on screen',
      setup: f => f.leaveScreen(),
      args: () => ({ action: 'rename', title: 'x' }),
      says: 'rename requires instanceId.',
      code: 'invalid_arguments',
    },
    {
      name: 'a view the engine cannot read',
      setup: f => {
        vi.spyOn(f.engine, 'instance').mockRejectedValue(
          new Error('store down'),
        );
      },
      args: f => ({ action: 'delete', instanceId: f.team.id }),
      says: 'could not be read: store down',
      code: 'failed',
    },
    {
      name: 'a read that rejects with what is not an Error',
      setup: f => {
        vi.spyOn(f.engine, 'instance').mockRejectedValue('down');
      },
      args: f => ({ action: 'rename', instanceId: f.team.id, title: 'x' }),
      says: 'could not be read: down',
      code: 'failed',
    },
    {
      name: 'save with no surface on screen',
      setup: f => f.leaveScreen(),
      args: () => ({ action: 'save' }),
      says: 'save requires an active view surface.',
      code: 'forbidden',
    },
    {
      name: 'save_as without a title',
      args: () => ({ action: 'save_as' }),
      says: 'save_as requires a non-empty title.',
      code: 'invalid_arguments',
    },
    {
      name: 'save_as to an audience that is none',
      args: () => ({ action: 'save_as', title: 't', audience: 'everyone' }),
      says: 'Invalid audience',
      code: 'forbidden',
    },
    {
      name: 'rename to a blank title',
      args: f => ({ action: 'rename', instanceId: f.team.id, title: '  ' }),
      says: 'rename requires a non-empty title.',
      code: 'invalid_arguments',
    },
    {
      name: 'duplicate to an audience that is none',
      args: f => ({
        action: 'duplicate',
        instanceId: f.team.id,
        audience: 'everyone',
      }),
      says: 'Invalid audience',
      code: 'forbidden',
    },
    {
      name: 'duplicate of a view no store holds',
      args: () => ({ action: 'duplicate', instanceId: 'gone' }),
      says: '"gone" could not be read',
      code: 'not_found',
    },
    {
      name: 'duplicate of a panel the board does not hold',
      setup: f => f.boardOnScreen(),
      args: () => ({ action: 'duplicate', targetId: 'B', panelId: 'nope' }),
      says: 'Panel "nope" was not found',
      code: 'not_found',
    },
    {
      name: 'change_audience to an audience that is none',
      args: f => ({
        action: 'change_audience',
        instanceId: f.team.id,
        audience: 'everyone',
      }),
      says: 'Invalid audience',
      code: 'forbidden',
    },
    {
      name: 'change_audience of a view no store holds',
      args: () => ({ action: 'change_audience', instanceId: 'gone' }),
      says: '"gone" could not be read',
      code: 'not_found',
    },
    {
      name: 'delete without an instanceId',
      args: () => ({ action: 'delete' }),
      says: 'delete requires instanceId.',
      code: 'forbidden',
    },
    {
      name: 'set_default of a definition not registered',
      args: () => ({ action: 'set_default', definitionId: 'nope' }),
      says: 'View definition "nope" is not registered.',
      code: 'not_found',
    },
    {
      name: 'set_default with no definition and none on screen',
      setup: f => f.leaveScreen(),
      args: () => ({ action: 'set_default' }),
      says: 'set_default requires definitionId.',
      code: 'invalid_arguments',
    },
    {
      name: 'set_default to a view no store holds',
      args: () => ({
        action: 'set_default',
        definitionId: 'orders',
        instanceId: 'gone',
      }),
      says: '"gone" could not be read',
      code: 'not_found',
    },
    {
      name: 'add_to_dashboard of a view no store holds',
      args: f => ({
        action: 'add_to_dashboard',
        dashboardId: f.board.id,
        instanceId: 'gone',
      }),
      says: '"gone" could not be read',
      code: 'not_found',
    },
    {
      name: 'save_owned_view on a record surface',
      args: () => ({ action: 'save_owned_view', panelId: 'p', title: 't' }),
      says: 'save_owned_view requires an active dashboard surface.',
      code: 'kind_mismatch',
    },
    {
      name: 'save_owned_view without a title',
      setup: f => f.boardOnScreen(),
      args: () => ({ action: 'save_owned_view', targetId: 'B', panelId: 'p' }),
      says: 'save_owned_view requires panelId and title.',
      code: 'invalid_arguments',
    },
    {
      name: 'save_owned_view of a panel the board does not hold',
      setup: f => f.boardOnScreen(),
      args: () => ({
        action: 'save_owned_view',
        targetId: 'B',
        panelId: 'nope',
        title: 't',
      }),
      says: 'Panel "nope" was not found',
      code: 'not_found',
    },
    {
      name: 'resolve_conflict without a resolution',
      args: () => ({ action: 'resolve_conflict' }),
      says: 'resolve_conflict requires conflictResolution',
      code: 'invalid_arguments',
    },
    {
      name: 'resolve_conflict on a view with no pending write',
      args: () => ({ action: 'resolve_conflict', conflictResolution: 'retry' }),
      says: 'The targeted view has no pending write to resolve.',
      code: 'not_found',
    },
    {
      name: 'resolve_conflict that names no view while two writes are pending',
      setup: async f => {
        f.leaveScreen();
        f.store.loseNextRename = true;
        await expect(f.engine.rename(f.team.id, 'a')).rejects.toThrow();
        f.store.loseNextRename = true;
        await expect(f.engine.rename(f.board.id, 'b')).rejects.toThrow();
      },
      args: () => ({ action: 'resolve_conflict', conflictResolution: 'retry' }),
      says: '2 pending writes match',
      code: 'ambiguous',
    },
  ];

  it.each(rows)('$name', async ({ setup, args, says, code }) => {
    const f = await fixture();
    await setup?.(f);
    const prompt = await f.manage.confirmation!(args(f), ctx({ callId: 'c' }));
    expect(prompt.title).toBe('View action unavailable');
    expect(prompt.lines[0]?.value).toContain(says);
    const writes = [
      'save',
      'saveAs',
      'rename',
      'delete',
      'changeAudience',
      'publishAsSystem',
      'setDefault',
      'addToDashboard',
      'copyPanelView',
      'saveOwnedView',
      'retryWrite',
      'abandonWrite',
      'resolveConflict',
    ].map(name => vi.spyOn(f.engine, name as 'save'));
    const out = (await f.manage.execute(
      args(f),
      ctx({ callId: 'c', confirmedAt: f.tick() }),
    )) as ToolJsonObject;
    expect(out).toMatchObject({ ok: false, code });
    for (const spy of writes) expect(spy).not.toHaveBeenCalled();
  });

  it('a board panel copied is named by its title on the board', async () => {
    const f = await fixture();
    const panelId = await f.boardOnScreen();
    const prompt = await f.manage.confirmation!(
      { action: 'duplicate', targetId: 'B', panelId, title: 'Copy' },
      ctx({ callId: 'c' }),
    );
    expect(line(prompt, 'Panel')).toBe(`Team panel (${panelId})`);
    expect(line(prompt, 'View')).toBe(`Sales board (${f.board.id})`);
    expect(line(prompt, 'New title')).toBe('Copy');
  });

  it('a prompt not approved, with a callId, leaves nothing the call can run', async () => {
    const f = await fixture();
    const args = { action: 'delete', instanceId: f.team.id };
    await f.manage.confirmation!(args, ctx({ callId: 'c' }));
    await f.manage.discardConfirmation!(args, ctx({ callId: 'c' }));
    const remove = vi.spyOn(f.engine, 'delete');
    const out = (await f.manage.execute(
      args,
      ctx({ callId: 'c', confirmedAt: f.tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(remove).not.toHaveBeenCalled();
  });
});

type Fixture = Awaited<ReturnType<typeof fixture>>;
