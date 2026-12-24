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
 * `view_manage` refuses, before the user is asked, a call whose effect it
 * cannot resolve, and writes nothing for it; a confirmed `resolve_conflict`
 * settles the write its confirmation named and no other.
 */
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { executeManageAction } from '../../src/view/manageViewExec.js';
import { ctx, fixture, line, type Fixture } from './manageFixture.js';

describe('the dispatch of a confirmed resolve_conflict', () => {
  it('settles the write the confirmation named and no other, none when it names none', async () => {
    const f = await fixture();
    f.store.loseNextRename = true;
    await expect(f.engine.rename(f.team.id, 'a')).rejects.toThrow();
    const signal = new AbortController().signal;
    for (const writeId of ['', 'not-a-pending-write']) {
      const out = await executeManageAction(
        {
          action: 'resolve_conflict',
          targetId: null,
          resolution: 'abandon',
          write: {
            id: writeId,
            kind: 'unknown',
            action: 'rename',
            viewId: f.team.id,
            stored: null,
          },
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
      name: 'duplicate of a panel that shows no saved view of its own',
      setup: async f => {
        const { ownedId } = await f.boardOnScreen();
        f.ownedId = ownedId;
      },
      args: f => ({ action: 'duplicate', targetId: 'B', panelId: f.ownedId }),
      says: 'does not show a saved view to copy',
      code: 'refused',
    },
    {
      name: 'an empty instanceId, which would act on the view on screen',
      args: () => ({ action: 'rename', instanceId: '', title: 'x' }),
      says: 'instanceId must be a non-empty string when given.',
      code: 'invalid_arguments',
    },
    {
      name: 'set_default to an empty instanceId, which would clear the default',
      args: () => ({
        action: 'set_default',
        definitionId: 'orders',
        instanceId: '',
      }),
      says: 'instanceId must be a non-empty string when given.',
      code: 'invalid_arguments',
    },
    {
      name: 'a title holding the text marks the engine reads as a key',
      args: f => ({
        action: 'rename',
        instanceId: f.team.id,
        title: '\uE000label.view.title\uE001',
      }),
      says: 'U+E000 or U+E001',
      code: 'invalid_arguments',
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

  it('a copy of a board panel names the saved view the panel shows, its audience, and the board apart', async () => {
    const f = await fixture();
    const { panelId } = await f.boardOnScreen();
    const prompt = await f.manage.confirmation!(
      { action: 'duplicate', targetId: 'B', panelId },
      ctx({ callId: 'c' }),
    );
    expect(line(prompt, 'View')).toBe(`Team view (${f.team.id})`);
    expect(line(prompt, 'Audience')).toBe('shared');
    expect(line(prompt, 'Panel')).toBe(`Team panel (${panelId})`);
    expect(line(prompt, 'Dashboard')).toBe(`Sales board (${f.board.id})`);
    expect(line(prompt, 'New title')).toBe('Team view (Copy)');
  });

  it('save_owned_view names the panel and the board it is on', async () => {
    const f = await fixture();
    const { ownedId } = await f.boardOnScreen();
    const prompt = await f.manage.confirmation!(
      {
        action: 'save_owned_view',
        targetId: 'B',
        panelId: ownedId,
        title: 'Chart of my own',
      },
      ctx({ callId: 'c' }),
    );
    expect(line(prompt, 'Panel')).toBe(`Owned chart (${ownedId})`);
    expect(line(prompt, 'Dashboard')).toBe(`Sales board (${f.board.id})`);
    expect(line(prompt, 'New title')).toBe('Chart of my own');
    expect(line(prompt, 'View')).toBeUndefined();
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
