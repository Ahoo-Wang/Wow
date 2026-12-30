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
  type CallerMark,
  defineConfirmedTool,
  type ConfirmedPlanOutcome,
  type ConfirmedToolSpec,
  sameCaller,
} from '../../src/core/confirmedTool.js';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';

function ctx(overrides: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...overrides,
  };
}

describe('defineConfirmedTool', () => {
  it('runs precheck, confirmation, anti-TOCTOU verification, caller check, and execute', async () => {
    let clock = 1000;
    let liveVersion = 'v1';
    let epoch = 0;
    let enabled = true;
    const executed = vi.fn(
      (
        _args: ToolJsonObject,
        _c: ToolCallContext,
        plan: { id: string; version: string },
      ) => ({
        ok: true,
        ran: `${plan.id}@${plan.version}`,
      }),
    );

    const spec: ConfirmedToolSpec<
      ToolJsonObject,
      { id: string; version: string },
      { id: string; version: string }
    > = {
      name: 'demo_write',
      title: 'Demo Write',
      description: 'Demo confirmed write.',
      domain: 'view',
      risk: 'confirm',
      parameters: { type: 'object', properties: { id: { type: 'string' } } },
      now: () => clock,
      abortedMessage: 'aborted',
      abortedHint: 'retry',
      staleMissingMessage: 'missing snapshot',
      staleChangedMessage: 'changed snapshot',
      staleHint: 'reconfirm',
      beforeExecute: () =>
        enabled
          ? undefined
          : { ok: false, code: 'forbidden', message: 'disabled' },
      afterConfirmedAt: args =>
        args.blocked === true
          ? { ok: false, code: 'forbidden', message: 'blocked' }
          : undefined,
      plan: (args): ConfirmedPlanOutcome<{ id: string; version: string }> => {
        if (typeof args.id !== 'string') {
          return {
            ok: false,
            code: 'invalid_arguments',
            message: 'id required',
            hint: 'pass id',
          };
        }
        return { ok: true, plan: { id: args.id, version: liveVersion } };
      },
      freeze: plan => ({ ...plan }),
      callerOf: () => ({ source: spec, epoch }),
      prompt: plan => ({ title: `Write ${plan.id}`, lines: [] }),
      unavailablePrompt: reason => ({
        title: `Unavailable: ${reason}`,
        lines: [],
      }),
      matches: (frozen, plan) =>
        frozen.id === plan.id && frozen.version === plan.version,
      execute: executed,
    };

    const tool = defineConfirmedTool(spec);

    // Default precheck delegates to plan()
    expect(await tool.precheck!({})).toEqual({
      allowed: false,
      reason: 'id required',
    });
    expect(await tool.precheck!({ id: 'a' })).toEqual({ allowed: true });

    // Unavailable prompt when plan fails during confirmation
    const unavail = await tool.confirmation!({}, ctx({ callId: 'c0' }));
    expect(unavail.title).toBe('Unavailable: id required');

    // Aborted signal fails immediately
    const aborted = new AbortController();
    aborted.abort();
    expect(
      await tool.execute({ id: 'a' }, ctx({ signal: aborted.signal })),
    ).toMatchObject({
      ok: false,
      code: 'aborted',
      hint: 'retry',
      hints: ['retry'],
    });

    // beforeExecute runs before confirmedAt
    enabled = false;
    expect(await tool.execute({ id: 'a' }, ctx())).toMatchObject({
      ok: false,
      code: 'forbidden',
      message: 'disabled',
    });
    enabled = true;

    // Missing confirmedAt fails
    expect(await tool.execute({ id: 'a' }, ctx())).toMatchObject({
      ok: false,
      code: 'confirmation_required',
    });

    // afterConfirmedAt runs after confirmedAt
    expect(
      await tool.execute(
        { id: 'a', blocked: true },
        ctx({ confirmedAt: 1000 }),
      ),
    ).toMatchObject({ ok: false, code: 'forbidden', message: 'blocked' });

    // Plan failure during execute returns structured error
    expect(await tool.execute({}, ctx({ confirmedAt: 1000 }))).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: 'id required',
      hint: 'pass id',
    });

    // Missing snapshot -> stale_confirmation with missing message
    expect(
      await tool.execute(
        { id: 'a' },
        ctx({ callId: 'missing', confirmedAt: 1000 }),
      ),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'missing snapshot',
    });

    // Happy path with callId
    const prompt = await tool.confirmation!({ id: 'a' }, ctx({ callId: 'c1' }));
    expect(prompt.title).toBe('Write a');
    expect(
      await tool.execute({ id: 'a' }, ctx({ callId: 'c1', confirmedAt: 1001 })),
    ).toEqual({ ok: true, ran: 'a@v1' });
    expect(executed).toHaveBeenCalledTimes(1);

    // confirmedAt < shownAt -> stale_confirmation
    clock = 2000;
    await tool.confirmation!({ id: 'a' }, ctx({ callId: 'c2' }));
    expect(
      await tool.execute({ id: 'a' }, ctx({ callId: 'c2', confirmedAt: 1999 })),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'changed snapshot',
    });

    // Another caller -> stale_confirmation
    await tool.confirmation!({ id: 'a' }, ctx({ callId: 'c3' }));
    epoch = 1;
    expect(
      await tool.execute({ id: 'a' }, ctx({ callId: 'c3', confirmedAt: 2001 })),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'changed snapshot',
    });

    // Live version drift -> stale_confirmation
    await tool.confirmation!({ id: 'a' }, ctx({ callId: 'c4' }));
    liveVersion = 'v2';
    expect(
      await tool.execute({ id: 'a' }, ctx({ callId: 'c4', confirmedAt: 2002 })),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'changed snapshot',
    });

    // discardConfirmation with callId removes snapshot
    await tool.confirmation!({ id: 'a' }, ctx({ callId: 'c5' }));
    await tool.discardConfirmation!({ id: 'a' }, ctx({ callId: 'c5' }));
    expect(
      await tool.execute({ id: 'a' }, ctx({ callId: 'c5', confirmedAt: 2003 })),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'missing snapshot',
    });

    // No-callId bounded keying by (turnId, name, stableFingerprint(args)):
    // discard clears it even after version drift, and changing args or turnId
    // without a callId yields stale_confirmation even if the effect is identical.
    for (let i = 0; i < 18; i++) {
      await tool.confirmation!({ id: `item-${i}` }, ctx());
    }
    liveVersion = 'v3';
    await tool.discardConfirmation!({ id: 'item-17' }, ctx());
    liveVersion = 'v2';
    expect(
      await tool.execute({ id: 'item-17' }, ctx({ confirmedAt: 2004 })),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'missing snapshot',
    });

    // No-callId: same args + same turn succeeds; changed turn or changed args fails stale_confirmation
    await tool.confirmation!({ id: 'same-effect' }, ctx({ turnId: 'turn-1' }));
    expect(
      await tool.execute(
        { id: 'same-effect' },
        ctx({ turnId: 'turn-2', confirmedAt: 2005 }),
      ),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'missing snapshot',
    });
    expect(
      await tool.execute(
        { id: 'same-effect', extra: true },
        ctx({ turnId: 'turn-1', confirmedAt: 2005 }),
      ),
    ).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'missing snapshot',
    });
    expect(
      await tool.execute(
        { id: 'same-effect' },
        ctx({ turnId: 'turn-1', confirmedAt: 2005 }),
      ),
    ).toEqual({ ok: true, ran: 'same-effect@v2' });
  });

  it('supports replanOnExecute: false with invalidation when the caller changes and fallback discard', async () => {
    let epoch = 0;
    const source = {};
    const tool = defineConfirmedTool<ToolJsonObject, string, string>({
      name: 'frozen_export',
      title: 'Frozen Export',
      description: 'Delivers frozen payload.',
      domain: 'view',
      risk: 'destructive',
      parameters: { type: 'object', properties: {} },
      requireConfirmedAt: false,
      replanOnExecute: false,
      abortedMessage: 'aborted',
      staleMissingMessage: 'missing export',
      staleChangedMessage: 'caller changed',
      staleHint: 're-export',
      plan: () => ({ ok: true, plan: 'csv-data' }),
      freeze: plan => plan,
      callerOf: () => ({ source, epoch }),
      prompt: () => ({ title: 'Export', lines: [] }),
      unavailablePrompt: reason => ({ title: reason, lines: [] }),
      execute: (_args, _ctx, _plan, frozen) => ({ ok: true, data: frozen }),
    });

    await tool.confirmation!({}, ctx());
    expect(await tool.execute({}, ctx())).toEqual({
      ok: true,
      data: 'csv-data',
    });

    // Caller switch invalidates frozen export
    await tool.confirmation!({}, ctx({ callId: 'e1' }));
    epoch = 1;
    expect(await tool.execute({}, ctx({ callId: 'e1' }))).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'caller changed',
    });

    // Discard without callId clears fallback key
    await tool.confirmation!({}, ctx());
    await tool.discardConfirmation!({}, ctx());
    expect(await tool.execute({}, ctx())).toMatchObject({
      ok: false,
      code: 'stale_confirmation',
      message: 'missing export',
    });
  });

  it.each<[string, () => Promise<never>]>([
    [
      'throws',
      () => {
        throw new Error('offline');
      },
    ],
    ['rejects', () => Promise.reject(new Error('offline'))],
  ])(
    'drops what was shown before for the same call once planning it again %s',
    async (_how, failing) => {
      let offline = false;
      const executed = vi.fn(() => ({ ok: true }));
      const tool = defineConfirmedTool<ToolJsonObject, string>({
        name: 'write',
        title: 'Write',
        description: 'Writes.',
        domain: 'view',
        risk: 'confirm',
        parameters: { type: 'object', properties: {} },
        abortedMessage: 'aborted',
        staleMissingMessage: 'not shown',
        staleChangedMessage: 'changed',
        staleHint: 'ask again',
        plan: () => (offline ? failing() : { ok: true, plan: 'data' }),
        freeze: plan => plan,
        prompt: () => ({ title: 'Write?', lines: [] }),
        unavailablePrompt: reason => ({ title: reason, lines: [] }),
        matches: (frozen, plan) => frozen === plan,
        execute: executed,
      });
      const confirm = async () =>
        tool.confirmation!({}, ctx({ callId: 'again' }));

      expect((await confirm()).title).toBe('Write?');
      offline = true;
      await expect(confirm()).rejects.toThrow('offline');
      // It can be planned again, and nobody has been shown it since.
      offline = false;
      expect(
        await tool.execute(
          {},
          ctx({ callId: 'again', confirmedAt: Date.now() }),
        ),
      ).toMatchObject({
        ok: false,
        code: 'stale_confirmation',
        message: 'not shown',
      });
      expect(executed).not.toHaveBeenCalled();
    },
  );

  it.each([true, false])(
    'keeps nothing to approve where the prompt throws, where the plan is made again on execute: %s',
    async replans => {
      let broken = false;
      const executed = vi.fn(() => ({ ok: true }));
      const tool = defineConfirmedTool<ToolJsonObject, string>({
        name: 'write',
        title: 'Write',
        description: 'Writes.',
        domain: 'view',
        risk: 'confirm',
        parameters: { type: 'object', properties: {} },
        abortedMessage: 'aborted',
        staleMissingMessage: 'not shown',
        staleChangedMessage: 'changed',
        staleHint: 'ask again',
        plan: async () => ({ ok: true, plan: 'data' }),
        freeze: plan => plan,
        prompt: () => {
          if (broken) throw new Error('no words for it');
          return { title: 'Write?', lines: [] };
        },
        unavailablePrompt: reason => ({ title: reason, lines: [] }),
        execute: executed,
        ...(replans
          ? { matches: (frozen, plan) => frozen === plan }
          : { replanOnExecute: false }),
      });
      const confirm = async () => tool.confirmation!({}, ctx({ callId: 'p' }));
      const run = () =>
        tool.execute({}, ctx({ callId: 'p', confirmedAt: Date.now() }));

      broken = true;
      await expect(confirm()).rejects.toThrow('no words for it');
      expect(await run()).toMatchObject({
        ok: false,
        code: 'stale_confirmation',
        message: 'not shown',
      });
      expect(executed).not.toHaveBeenCalled();

      broken = false;
      expect((await confirm()).title).toBe('Write?');
      expect(await run()).toEqual({ ok: true });
    },
  );

  describe('sameCaller', () => {
    const [ENGINE, HOST] = [{}, {}];
    const mark = (host?: CallerMark['host']): CallerMark => ({
      source: ENGINE,
      epoch: 1,
      ...(host === undefined ? {} : { host }),
    });

    it.each<[string, CallerMark, CallerMark, boolean]>([
      [
        'the same engine of the host',
        mark({ source: HOST, epoch: 0 }),
        mark({ source: HOST, epoch: 0 }),
        true,
      ],
      [
        'another engine of the host',
        mark({ source: HOST, epoch: 0 }),
        mark({ source: {}, epoch: 0 }),
        false,
      ],
      [
        'another caller of the host’s engine',
        mark({ source: HOST, epoch: 0 }),
        mark({ source: HOST, epoch: 1 }),
        false,
      ],
      [
        'a host whose engine is gone',
        mark({ source: HOST, epoch: 0 }),
        mark(null),
        false,
      ],
      [
        'a host whose engine is not read any more',
        mark({ source: HOST, epoch: 0 }),
        mark(),
        false,
      ],
      [
        'a host that gave its engine since',
        mark(null),
        mark({ source: HOST, epoch: 0 }),
        true,
      ],
      [
        'a host that was not read before',
        mark(),
        mark({ source: HOST, epoch: 0 }),
        true,
      ],
      [
        'another engine, whatever the host has',
        mark({ source: HOST, epoch: 0 }),
        { source: {}, epoch: 1, host: { source: HOST, epoch: 0 } },
        false,
      ],
    ])('judges %s', (_what, before, after, same) => {
      expect(sameCaller(before, after)).toBe(same);
    });
  });

  describe.each([true, false])(
    'whose call it is, where the plan is made again on execute: %s',
    replans => {
      const ENGINE = {};
      /** A tool that writes for `caller()`, whose plan runs `planning` as it reads. */
      function writer(
        callerOf: (() => CallerMark | null | undefined) | undefined,
        planning: () => void = () => {},
        refusal: () => string | undefined = () => undefined,
      ) {
        const executed = vi.fn(() => ({ ok: true }));
        const tool = defineConfirmedTool<ToolJsonObject, string>({
          name: 'write',
          title: 'Write',
          description: 'Writes.',
          domain: 'view',
          risk: 'confirm',
          parameters: { type: 'object', properties: {} },
          abortedMessage: 'aborted',
          staleMissingMessage: 'not shown',
          staleChangedMessage: 'changed',
          staleHint: 'ask again',
          plan: async () => {
            await Promise.resolve();
            planning();
            const message = refusal();
            return message === undefined
              ? { ok: true, plan: 'data of the caller' }
              : { ok: false, code: 'disabled', message };
          },
          freeze: plan => plan,
          ...(callerOf === undefined ? {} : { callerOf }),
          prompt: plan => ({
            title: 'Write?',
            lines: [{ label: 'What', value: plan }],
          }),
          unavailablePrompt: reason => ({ title: reason, lines: [] }),
          execute: executed,
          ...(replans
            ? { matches: (frozen, plan) => frozen === plan }
            : { replanOnExecute: false }),
        });
        return {
          executed,
          confirm: () => tool.confirmation!({}, ctx({ callId: 'w' })),
          run: () =>
            tool.execute({}, ctx({ callId: 'w', confirmedAt: Date.now() })),
        };
      }

      it('keeps nothing to approve when the caller changes while the plan is made', async () => {
        let epoch = 0;
        const { executed, confirm, run } = writer(
          () => ({ source: ENGINE, epoch }),
          () => {
            epoch += 1;
          },
        );
        const prompt = await confirm();
        expect(prompt.title).toContain('signed in changed');
        expect(JSON.stringify(prompt)).not.toContain('data of the caller');
        expect(await run()).toMatchObject({
          code: 'stale_confirmation',
          message: 'not shown',
        });
        expect(executed).not.toHaveBeenCalled();
      });

      it('drops what an earlier caller was shown for the same call', async () => {
        let epoch = 0;
        let changes = false;
        const { executed, confirm, run } = writer(
          () => ({ source: ENGINE, epoch }),
          () => {
            if (changes) epoch += 1;
          },
        );
        expect((await confirm()).title).toBe('Write?');
        changes = true;
        await confirm();
        changes = false;
        epoch = 0;
        expect(await run()).toMatchObject({
          code: 'stale_confirmation',
          message: 'not shown',
        });
        expect(executed).not.toHaveBeenCalled();
      });

      it('drops what was shown before for the same call once it is shown as unavailable', async () => {
        let refusal: string | undefined;
        const { executed, confirm, run } = writer(
          undefined,
          undefined,
          () => refusal,
        );
        expect((await confirm()).title).toBe('Write?');
        refusal = 'Not now';
        expect((await confirm()).title).toBe('Not now');
        // It can be planned again, and nobody has approved it since.
        refusal = undefined;
        expect(await run()).toMatchObject({
          code: 'stale_confirmation',
          message: 'not shown',
        });
        expect(executed).not.toHaveBeenCalled();
      });

      it('refuses a caller that could not be read when it was shown, also if it can be now', async () => {
        let caller: CallerMark | undefined = undefined;
        const { executed, confirm, run } = writer(() => caller);
        expect((await confirm()).title).toContain('could not be read');
        caller = { source: ENGINE, epoch: 0 };
        expect(await run()).toMatchObject({ code: 'stale_confirmation' });
        expect(executed).not.toHaveBeenCalled();
      });

      it('refuses a caller that can no longer be read', async () => {
        let caller: CallerMark | undefined = { source: ENGINE, epoch: 0 };
        const { executed, confirm, run } = writer(() => caller);
        expect((await confirm()).title).toBe('Write?');
        caller = undefined;
        expect(await run()).toMatchObject({
          code: 'stale_confirmation',
          message: 'changed',
        });
        expect(executed).not.toHaveBeenCalled();
      });

      it('takes another source for another caller, whatever its count says', async () => {
        let source = {};
        const { executed, confirm, run } = writer(() => ({ source, epoch: 0 }));
        await confirm();
        source = {};
        expect(await run()).toMatchObject({
          code: 'stale_confirmation',
          message: 'changed',
        });
        expect(executed).not.toHaveBeenCalled();
      });

      it.each<[string, (() => CallerMark | null) | undefined]>([
        ['the same caller', () => ({ source: ENGINE, epoch: 3 })],
        ['a host with nothing to tell callers by', () => null],
        ['a tool that is not held to a caller', undefined],
      ])('runs for %s', async (_who, callerOf) => {
        const { executed, confirm, run } = writer(callerOf);
        expect((await confirm()).title).toBe('Write?');
        expect(await run()).toEqual({ ok: true });
        expect(executed).toHaveBeenCalledTimes(1);
      });
    },
  );
});
