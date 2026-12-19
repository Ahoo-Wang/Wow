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
  ToolConfirmationPrompt,
  ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import { ctx, fixture, line, type Fixture } from './manageFixture.js';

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
      // A rename of a shared view writes over work other people see.
      risk: 'destructive',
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
        'Dashboard audience': 'personal',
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
        Audience: 'shared',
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
      // A rename of a shared view writes over work other people see.
      risk: 'destructive',
    },
    {
      name: 'zero-width, control and isolate characters are spelled out too',
      args: (f: Fixture) => ({
        action: 'rename',
        instanceId: f.team.id,
        title: 'a\u200bb\u0007c\u2066d',
      }),
      lines: () => ({ 'New title': 'a\\u200bb\\u0007c\\u2066d' }),
      // A rename of a shared view writes over work other people see.
      risk: 'destructive',
    },
    {
      name: 'save names the saved view on screen it writes',
      args: () => ({ action: 'save' }),
      lines: (f: Fixture) => ({
        View: `My scratch copy (${f.mine.id})`,
        Audience: 'personal',
      }),
      risk: 'confirm',
    },
    {
      name: 'save_as names the view it copies, the new title and the audience',
      args: () => ({ action: 'save_as', title: 'Copy', audience: 'shared' }),
      lines: (f: Fixture) => ({
        View: `My scratch copy (${f.mine.id})`,
        'New title': 'Copy',
        'New audience': 'shared',
      }),
      risk: 'destructive',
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
    if (!['save', 'save_as'].includes(String(args(f).action)))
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
    async (key, shown, sent) => {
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
      // A default set to a view of another definition is refused as such
      // before it is compared with the prompt.
      expect(out.code).toBe(
        key === 'definitionId' ? 'forbidden' : 'stale_confirmation',
      );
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

  it.each(['publish_as_system', 'duplicate'])(
    '%s acts on what the store holds now: a view changed there since it was listed is refused, not shown as it was',
    async action => {
      const f = await fixture();
      await f.engine.list('orders');
      // Another client renames the view; this engine's list still says the old title.
      const stored = await f.store.get(f.team.id);
      await f.store.rename(f.team.id, 'Payroll', stored.revision, {
        requestId: 'elsewhere',
      });
      const args = { action, instanceId: f.team.id };
      const prompt = await f.manage.confirmation!(args, ctx({ callId: 'c' }));
      expect(prompt.title).toBe('View action unavailable');
      expect(prompt.lines[0]?.value).toContain('changed in the store');
      const writes = [
        vi.spyOn(f.engine, 'publishAsSystem'),
        vi.spyOn(f.engine, 'saveAs'),
      ];
      const out = (await f.manage.execute(
        args,
        ctx({ callId: 'c', confirmedAt: f.tick() }),
      )) as ToolJsonObject;
      expect(out.code).toBe('conflict');
      for (const spy of writes) expect(spy).not.toHaveBeenCalled();
    },
  );

  it('a retry of a pending delete is destructive, and the prompt says the write deletes', async () => {
    const f = await fixture();
    f.store.loseNextDelete = true;
    await expect(f.engine.delete(f.team.id)).rejects.toThrow();
    const prompt = await f.manage.confirmation!(
      {
        action: 'resolve_conflict',
        instanceId: f.team.id,
        conflictResolution: 'retry',
      },
      ctx({ callId: 'r' }),
    );
    expect(line(prompt, 'Pending write')).toBe('delete (unknown)');
    expect(line(prompt, 'View')).toBe(`Team view (${f.team.id})`);
    expect(prompt.risk).toBe('destructive');
  });

  // The view is shared: even a retry writes over work other people see.
  it.each([
    ['retry', 'destructive'],
    ['reload', 'destructive'],
    ['overwrite', 'destructive'],
    ['abandon', 'destructive'],
  ])(
    'resolve_conflict by instanceId with %s shows what the write sends and is %s',
    async (resolution, risk) => {
      const f = await fixture();
      f.store.loseNextRename = true;
      await expect(f.engine.rename(f.team.id, 'Renamed')).rejects.toThrow();
      const prompt = await f.manage.confirmation!(
        {
          action: 'resolve_conflict',
          instanceId: f.team.id,
          conflictResolution: resolution,
        },
        ctx({ callId: 'r' }),
      );
      expect(line(prompt, 'Pending write')).toBe(
        'rename to "Renamed" (unknown)',
      );
      expect(line(prompt, 'View')).toBe(`Team view (${f.team.id})`);
      expect(line(prompt, 'Resolution')).toBe(resolution);
      expect(prompt.risk).toBe(risk);
    },
  );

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
    expect(line(prompt, 'Pending write')).toBe('rename to "B lost" (unknown)');
    expect(line(prompt, 'View')).toBe(`Sales board (${f.board.id})`);
    expect(prompt.risk).toBe('destructive');
    const out = (await f.manage.execute(
      args,
      ctx({ callId: 'r', confirmedAt: f.tick() }),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect(pending()).toEqual([f.team.id]);
  });
});
