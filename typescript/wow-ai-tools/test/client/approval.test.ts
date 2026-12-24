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

import { afterEach, describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolConfirmationPrompt,
  ToolJsonObject,
  ToolRisk,
  WowTool,
} from '../../src/core/contract.js';
import {
  createWowClientTools,
  resolveToolRisk,
  runWowToolWithApproval,
  type ToolApprovalRequest,
  type WowToolObservation,
  type WowToolObserver,
} from '../../src/client.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

function makeCtx(
  overrides: Partial<ToolCallContext> = {},
): ToolCallContext & { readonly controller: AbortController } {
  const controller = new AbortController();
  return {
    controller,
    callId: 'call-1',
    turnId: 'turn-1',
    conversationId: 'conv-1',
    signal: controller.signal,
    ...overrides,
  };
}

function makeConfirmTool(options: {
  readonly risk?: ToolRisk;
  readonly promptRisk?: 'confirm' | 'destructive';
  readonly promptTone?: 'default' | 'danger';
  readonly withConfirmation?: boolean;
  readonly log?: string[];
  readonly precheck?: WowTool['precheck'];
  readonly onExecute?: (args: ToolJsonObject, ctx: ToolCallContext) => unknown;
}): WowTool {
  const log = options.log ?? [];
  const snapshots = new Map<string, string>();
  const tool: WowTool = {
    name: 'sample_write',
    title: 'Sample Write',
    description: 'Sample confirming write tool',
    domain: 'wow',
    safety: 'write',
    ...(options.risk !== undefined ? { risk: options.risk } : {}),
    confirm: 'user',
    parameters: { type: 'object' },
    precheck:
      options.precheck ??
      (() => {
        log.push('precheck');
        return { allowed: true };
      }),
    ...(options.withConfirmation === false
      ? {}
      : {
          confirmation: (args, ctx): ToolConfirmationPrompt => {
            log.push('confirmation');
            snapshots.set(ctx.callId ?? 'default', JSON.stringify(args));
            return {
              title: 'Confirm Sample Write',
              lines: [{ label: 'Action', value: 'write' }],
              ...(options.promptTone !== undefined
                ? { tone: options.promptTone }
                : {}),
              ...(options.promptRisk !== undefined
                ? { risk: options.promptRisk }
                : {}),
            };
          },
        }),
    execute: (args, ctx) => {
      log.push('execute');
      if (options.onExecute) {
        return options.onExecute(args, ctx) as ToolJsonObject;
      }
      const captured = snapshots.get(ctx.callId ?? 'default') ?? null;
      return {
        ok: true,
        confirmedAt: ctx.confirmedAt ?? null,
        snapshotMatched:
          options.withConfirmation === false
            ? true
            : captured === JSON.stringify(args),
      };
    },
  };
  return tool;
}

describe('resolveToolRisk', () => {
  it('follows precedence: prompt.risk > prompt.tone=danger > tool.risk > confirm/write > safe', () => {
    expect(
      resolveToolRisk(
        { safety: 'write', confirm: 'user', risk: 'destructive' },
        {
          title: 'Safe override',
          lines: [],
          tone: 'danger',
          risk: 'confirm',
        },
      ),
    ).toBe('confirm');

    expect(
      resolveToolRisk(
        { safety: 'write', confirm: 'user', risk: 'confirm' },
        { title: 'Delete', lines: [], tone: 'danger', risk: 'destructive' },
      ),
    ).toBe('destructive');

    expect(
      resolveToolRisk(
        { safety: 'write', confirm: 'user', risk: 'confirm' },
        { title: 'Legacy danger', lines: [], tone: 'danger' },
      ),
    ).toBe('destructive');

    expect(
      resolveToolRisk(
        { safety: 'read', risk: 'destructive' },
        { title: 'Default tone', lines: [], tone: 'default' },
      ),
    ).toBe('destructive');

    expect(resolveToolRisk({ safety: 'write' }, null)).toBe('confirm');
    expect(resolveToolRisk({ safety: 'read', confirm: 'user' })).toBe(
      'confirm',
    );
    expect(resolveToolRisk({ safety: 'draft' })).toBe('safe');
    expect(resolveToolRisk({ safety: 'read' })).toBe('safe');
  });
});

describe('runWowToolWithApproval', () => {
  it('executes read/draft tools directly without confirmation while enforcing hostGate and precheck', async () => {
    const log: string[] = [];
    const readTool: WowTool = {
      name: 'sample_read',
      title: 'Sample Read',
      description: 'Read-only tool',
      domain: 'wow',
      safety: 'read',
      risk: 'safe',
      parameters: { type: 'object' },
      precheck: () => {
        log.push('precheck');
        return true;
      },
      execute: (_args, ctx) => {
        log.push('execute');
        return { ok: true, hasConfirmedAt: ctx.confirmedAt !== undefined };
      },
    };
    const requestApproval = vi.fn();
    const result = await runWowToolWithApproval(
      readTool,
      { id: '1' },
      makeCtx(),
      {
        mode: 'review',
        hostGate: () => {
          log.push('hostGate');
          return true;
        },
        requestApproval,
      },
    );

    expect(log).toEqual(['hostGate', 'precheck', 'execute']);
    expect(requestApproval).not.toHaveBeenCalled();
    expect(result).toEqual({
      status: 'executed',
      ok: true,
      risk: 'safe',
      approval: null,
      prompt: null,
      output: { ok: true, hasConfirmedAt: false },
    });
  });

  it('enforces canonical pipeline order in review mode and records confirmedAt', async () => {
    const log: string[] = [];
    const tool = makeConfirmTool({
      risk: 'confirm',
      promptRisk: 'confirm',
      promptTone: 'default',
      log,
    });
    const seenRequests: ToolApprovalRequest<{ name: string }>[] = [];

    const result = await runWowToolWithApproval(
      tool,
      { name: 'Alice' },
      makeCtx(),
      {
        now: () => 1_700_000_000_000,
        hostGate: () => {
          log.push('hostGate');
          return { allowed: true };
        },
        requestApproval: req => {
          log.push('requestApproval');
          seenRequests.push(req);
          return 'confirmed';
        },
      },
    );

    expect(log).toEqual([
      'hostGate',
      'precheck',
      'confirmation',
      'requestApproval',
      'execute',
    ]);
    expect(seenRequests).toHaveLength(1);
    expect(seenRequests[0]?.risk).toBe('confirm');
    expect(seenRequests[0]?.prompt?.risk).toBe('confirm');
    expect(result).toEqual({
      status: 'executed',
      ok: true,
      risk: 'confirm',
      approval: 'confirmed',
      confirmedAt: 1_700_000_000_000,
      prompt: {
        title: 'Confirm Sample Write',
        lines: [{ label: 'Action', value: 'write' }],
        tone: 'default',
        risk: 'confirm',
      },
      output: {
        ok: true,
        confirmedAt: 1_700_000_000_000,
        snapshotMatched: true,
      },
    });
  });

  it('handles declined, expired, and missing requestApproval (fail-closed) in review mode', async () => {
    const tool = makeConfirmTool({ promptRisk: 'confirm' });

    const noHandler = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'review',
    });
    expect(noHandler.status).toBe('refused');
    if (noHandler.status === 'refused') {
      // Nobody was asked, so nobody declined.
      expect(noHandler.refusedBy).toBe('host');
      expect(noHandler.approval).toBeNull();
      expect(noHandler.reason).toContain('no approval handler');
    }

    const declined = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'review',
      requestApproval: () => ({
        outcome: 'declined',
        reason: 'Operator rejected',
      }),
    });
    expect(declined).toMatchObject({
      status: 'refused',
      refusedBy: 'user',
      approval: 'declined',
      reason: 'Operator rejected',
    });

    const declinedDefault = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'review',
      requestApproval: () => 'declined',
    });
    expect(declinedDefault).toMatchObject({
      status: 'refused',
      refusedBy: 'user',
      approval: 'declined',
      reason: 'User declined tool execution.',
    });

    const expired = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'review',
      requestApproval: () => ({ outcome: 'expired', reason: '   ' }),
    });
    expect(expired).toMatchObject({
      status: 'refused',
      refusedBy: 'expired',
      approval: 'expired',
      reason: 'User confirmation expired.',
    });
  });

  it('auto-approves routine writes in auto mode while still running precheck, confirmation(), and stamping confirmedAt', async () => {
    const log: string[] = [];
    const tool = makeConfirmTool({
      risk: 'confirm',
      promptRisk: 'confirm',
      promptTone: 'default',
      log,
    });
    const requestApproval = vi.fn();

    const result = await runWowToolWithApproval(
      tool,
      { amount: 42 },
      makeCtx(),
      {
        mode: 'auto',
        now: () => 1_700_000_000_123,
        hostGate: () => {
          log.push('hostGate');
          return true;
        },
        requestApproval,
      },
    );

    expect(log).toEqual(['hostGate', 'precheck', 'confirmation', 'execute']);
    expect(requestApproval).not.toHaveBeenCalled();
    expect(result).toEqual({
      status: 'executed',
      ok: true,
      risk: 'confirm',
      approval: 'auto_approved',
      confirmedAt: 1_700_000_000_123,
      prompt: {
        title: 'Confirm Sample Write',
        lines: [{ label: 'Action', value: 'write' }],
        tone: 'default',
        risk: 'confirm',
      },
      output: {
        ok: true,
        confirmedAt: 1_700_000_000_123,
        snapshotMatched: true,
      },
    });
  });

  it('still prompts in auto mode for destructive risk (semantic risk or legacy tone=danger)', async () => {
    const destructiveSemantic = makeConfirmTool({
      promptRisk: 'destructive',
      promptTone: 'danger',
    });
    const ask1 = vi.fn(() => ({ outcome: 'confirmed' as const }));
    const res1 = await runWowToolWithApproval(
      destructiveSemantic,
      { id: 'c1' },
      makeCtx(),
      {
        mode: 'auto',
        now: () => 5000,
        requestApproval: ask1,
      },
    );
    expect(ask1).toHaveBeenCalledTimes(1);
    expect(res1).toMatchObject({
      status: 'executed',
      risk: 'destructive',
      approval: 'confirmed',
      confirmedAt: 5000,
    });

    const legacyDanger = makeConfirmTool({ promptTone: 'danger' });
    const ask2 = vi.fn(() => 'declined' as const);
    const res2 = await runWowToolWithApproval(
      legacyDanger,
      { id: 'c2' },
      makeCtx(),
      {
        mode: 'auto',
        requestApproval: ask2,
      },
    );
    expect(ask2).toHaveBeenCalledTimes(1);
    expect(res2).toMatchObject({
      status: 'refused',
      refusedBy: 'user',
      risk: 'destructive',
      approval: 'declined',
    });
  });

  it('auto-approves destructive writes in turbo mode while still running hostGate, precheck, confirmation(), and stamping confirmedAt', async () => {
    const log: string[] = [];
    const destructiveTool = makeConfirmTool({
      risk: 'destructive',
      promptRisk: 'destructive',
      promptTone: 'danger',
      log,
    });
    const requestApproval = vi.fn();

    const result = await runWowToolWithApproval(
      destructiveTool,
      { purge: true },
      makeCtx(),
      {
        mode: 'turbo',
        now: () => 9_000,
        hostGate: () => {
          log.push('hostGate');
          return true;
        },
        requestApproval,
      },
    );

    expect(log).toEqual(['hostGate', 'precheck', 'confirmation', 'execute']);
    expect(requestApproval).not.toHaveBeenCalled();
    expect(result).toMatchObject({
      status: 'executed',
      risk: 'destructive',
      approval: 'auto_approved',
      confirmedAt: 9_000,
      output: {
        ok: true,
        confirmedAt: 9_000,
        snapshotMatched: true,
      },
    });
  });

  it('supports confirming tools without a confirmation() builder', async () => {
    const tool = makeConfirmTool({
      risk: 'confirm',
      withConfirmation: false,
    });
    const res = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'auto',
      now: () => 1234,
    });
    expect(res).toMatchObject({
      status: 'executed',
      risk: 'confirm',
      approval: 'auto_approved',
      confirmedAt: 1234,
      prompt: null,
    });
  });

  it('short-circuits on hostGate and precheck refusals with custom and fallback reasons', async () => {
    const log: string[] = [];
    const tool = makeConfirmTool({ log });

    const hostRefused = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'turbo',
      hostGate: () => ({ allowed: false, reason: 'Maintenance window' }),
    });
    expect(hostRefused).toEqual({
      status: 'refused',
      refusedBy: 'host',
      risk: 'confirm',
      approval: null,
      prompt: null,
      reason: 'Maintenance window',
    });
    expect(log).toEqual([]);

    const hostBoolRefused = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'turbo',
      hostGate: () => false,
    });
    expect(hostBoolRefused).toMatchObject({
      status: 'refused',
      refusedBy: 'host',
      reason: 'Tool invocation was refused by host policy.',
    });

    const precheckRefusedTool = makeConfirmTool({
      log,
      precheck: () => ({ allowed: false, reason: 'Command not allowlisted' }),
    });
    const precheckRefused = await runWowToolWithApproval(
      precheckRefusedTool,
      {},
      makeCtx(),
      { mode: 'turbo' },
    );
    expect(precheckRefused).toEqual({
      status: 'refused',
      refusedBy: 'precheck',
      risk: 'confirm',
      approval: null,
      prompt: null,
      reason: 'Command not allowlisted',
    });
    expect(log).toEqual([]);

    const precheckBoolTool = makeConfirmTool({
      precheck: () => false,
    });
    const precheckBoolRefused = await runWowToolWithApproval(
      precheckBoolTool,
      {},
      makeCtx(),
      { mode: 'turbo' },
    );
    expect(precheckBoolRefused).toMatchObject({
      status: 'refused',
      refusedBy: 'precheck',
      reason: 'Tool precheck refused execution.',
    });
  });

  it('stops cleanly when aborted before start or during any async stage', async () => {
    const tool = makeConfirmTool({});

    // Already aborted before invocation
    const preAborted = makeCtx();
    preAborted.controller.abort();
    expect(await runWowToolWithApproval(tool, {}, preAborted)).toMatchObject({
      status: 'refused',
      refusedBy: 'aborted',
      approval: null,
    });

    // Aborted during hostGate
    const duringHost = makeCtx();
    expect(
      await runWowToolWithApproval(tool, {}, duringHost, {
        hostGate: async () => {
          duringHost.controller.abort();
          return true;
        },
      }),
    ).toMatchObject({ status: 'refused', refusedBy: 'aborted' });

    // Aborted during precheck
    const duringPrecheck = makeCtx();
    const abortPrecheckTool = makeConfirmTool({
      precheck: async () => {
        duringPrecheck.controller.abort();
        return true;
      },
    });
    expect(
      await runWowToolWithApproval(abortPrecheckTool, {}, duringPrecheck),
    ).toMatchObject({ status: 'refused', refusedBy: 'aborted' });

    // Aborted during confirmation
    const duringConfirm = makeCtx();
    const abortConfirmTool: WowTool = {
      ...tool,
      confirmation: async () => {
        duringConfirm.controller.abort();
        return { title: 'Confirm', lines: [], risk: 'confirm' };
      },
    };
    expect(
      await runWowToolWithApproval(abortConfirmTool, {}, duringConfirm, {
        mode: 'turbo',
      }),
    ).toMatchObject({
      status: 'refused',
      refusedBy: 'aborted',
      prompt: { title: 'Confirm', lines: [], risk: 'confirm' },
    });

    // Aborted during requestApproval
    const duringAsk = makeCtx();
    expect(
      await runWowToolWithApproval(tool, {}, duringAsk, {
        mode: 'review',
        requestApproval: async () => {
          duringAsk.controller.abort();
          return 'confirmed' as const;
        },
      }),
    ).toMatchObject({
      status: 'refused',
      refusedBy: 'aborted',
      approval: null,
    });
  });

  it('integrates end-to-end with wow_command_execute across auto and turbo modes while preserving anti-TOCTOU', async () => {
    const fetchMock = stubFetch(() =>
      jsonResponse({
        format: 1,
        commandId: 'cmd-1',
        requestId: 'req-1',
        correlationId: 'cmd-1',
        ref: {
          type: { context: 'crm', name: 'customer' },
          tenantId: 't1',
          id: 'cust-1',
        },
        hop: { stage: 'committed' },
        function: {
          kind: 'command',
          context: 'crm',
          processor: 'customer',
          name: 'UpdateCustomer',
        },
        status: 'succeeded',
        version: 2,
        duplicate: false,
        results: { updated: true },
        derived: [],
        signalTime: 1000,
      }),
    );

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      profile: 'full',
      now: () => 2000,
      commandPolicy: {
        enabled: true,
        allowedCommands: [
          'crm.customer.UpdateCustomer',
          'crm.customer.PurgeCustomer',
        ],
        allowDestructive: true,
      },
    });
    const cmdTool = tools.find(t => t.name === 'wow_command_execute')!;

    // Routine update auto-approves in auto mode and passes anti-TOCTOU snapshot check
    const askAuto = vi.fn(() => 'confirmed' as const);
    const updateRes = await runWowToolWithApproval(
      cmdTool,
      {
        command: 'crm.customer.UpdateCustomer',
        aggregateId: 'cust-1',
        body: { name: 'Bob' },
        preferForm: false,
      },
      makeCtx({ callId: 'cmd-auto-1' }),
      {
        mode: 'auto',
        now: () => 2050,
        requestApproval: askAuto,
      },
    );
    expect(askAuto).not.toHaveBeenCalled();
    expect(updateRes).toMatchObject({
      status: 'executed',
      risk: 'confirm',
      approval: 'auto_approved',
      confirmedAt: 2050,
      output: {
        ok: true,
        mode: 'executed',
        command: 'crm.customer.UpdateCustomer',
      },
    });
    expect(fetchMock.requests).toHaveLength(1);

    // Destructive purge still prompts in auto mode
    const askPurge = vi.fn(() => 'declined' as const);
    const purgeAutoRes = await runWowToolWithApproval(
      cmdTool,
      {
        command: 'crm.customer.PurgeCustomer',
        aggregateId: 'cust-1',
        body: {},
        preferForm: false,
      },
      makeCtx({ callId: 'cmd-auto-2' }),
      {
        mode: 'auto',
        now: () => 2100,
        requestApproval: askPurge,
      },
    );
    expect(askPurge).toHaveBeenCalledTimes(1);
    expect(purgeAutoRes).toMatchObject({
      status: 'refused',
      refusedBy: 'user',
      risk: 'destructive',
      approval: 'declined',
    });
    expect(fetchMock.requests).toHaveLength(1);

    // Destructive purge auto-approves in turbo mode with anti-TOCTOU snapshot captured
    const purgeTurboRes = await runWowToolWithApproval(
      cmdTool,
      {
        command: 'crm.customer.PurgeCustomer',
        aggregateId: 'cust-1',
        body: {},
        preferForm: false,
      },
      makeCtx({ callId: 'cmd-turbo-1' }),
      {
        mode: 'turbo',
        now: () => 2150,
      },
    );
    expect(purgeTurboRes).toMatchObject({
      status: 'executed',
      risk: 'destructive',
      approval: 'auto_approved',
      confirmedAt: 2150,
      output: {
        ok: true,
        mode: 'executed',
        command: 'crm.customer.PurgeCustomer',
      },
    });
    expect(fetchMock.requests).toHaveLength(2);
  });

  it('invokes observer on executed success, logical/soft failure, and thrown errors with clamped durationMs', async () => {
    const events: WowToolObservation[] = [];
    const readTool: WowTool = {
      name: 'sample_read',
      title: 'Sample Read',
      description: 'Read tool',
      domain: 'wow',
      safety: 'read',
      risk: 'safe',
      parameters: { type: 'object' },
      execute: () => ({ ok: true, items: [1, 2] }),
    };

    // 1. Executed & logical success (read tool)
    let tick = 1000;
    await runWowToolWithApproval(readTool, {}, makeCtx(), {
      now: () => {
        const current = tick;
        tick += 25;
        return current;
      },
      observer: event => events.push(event),
    });
    expect(events).toEqual([
      {
        toolName: 'sample_read',
        risk: 'safe',
        approval: null,
        durationMs: 25,
        ok: true,
      },
    ]);
    expect('errorCode' in events[0]!).toBe(false);

    // 2. Executed & logical { ok: false } failure (auto_approved write tool)
    events.length = 0;
    const softFailTool = makeConfirmTool({
      promptRisk: 'confirm',
      onExecute: () => ({
        ok: false,
        code: 'validation_failed',
        message: 'Invalid payload',
      }),
    });
    const softFailRes = await runWowToolWithApproval(
      softFailTool,
      {},
      makeCtx(),
      {
        mode: 'auto',
        now: () => 5000,
        observer: event => events.push(event),
      },
    );
    expect(softFailRes).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'validation_failed',
    });
    expect(events).toEqual([
      {
        toolName: 'sample_write',
        risk: 'confirm',
        approval: 'auto_approved',
        durationMs: 0,
        ok: false,
        errorCode: 'validation_failed',
      },
    ]);

    // 3. Executed & queryStatus="error" soft failure (non-inspect tool)
    events.length = 0;
    const querySoftFailTool: WowTool = {
      ...readTool,
      name: 'view_query',
      execute: () => ({
        ok: true,
        queryStatus: 'error',
        queryError: 'wow.query.timeout',
      }),
    };
    await runWowToolWithApproval(querySoftFailTool, {}, makeCtx(), {
      now: () => 100,
      observer: event => events.push(event),
    });
    expect(events).toEqual([
      {
        toolName: 'view_query',
        risk: 'safe',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'wow.query.timeout',
      },
    ]);

    // 4. Executed & threw coded error after user confirmation (still rethrows!)
    events.length = 0;
    const codedError = Object.assign(new Error('Backend timeout'), {
      code: '  wow.timeout  ',
    });
    const throwingConfirmTool = makeConfirmTool({
      promptRisk: 'destructive',
      onExecute: () => {
        throw codedError;
      },
    });
    let clockStep = 0;
    const clockTimes = [2000, 2010, 2045];
    await expect(
      runWowToolWithApproval(throwingConfirmTool, {}, makeCtx(), {
        mode: 'review',
        now: () => clockTimes[clockStep++] ?? 2045,
        requestApproval: () => 'confirmed',
        observer: event => events.push(event),
      }),
    ).rejects.toBe(codedError);
    expect(events).toEqual([
      {
        toolName: 'sample_write',
        risk: 'destructive',
        approval: 'confirmed',
        durationMs: 45,
        ok: false,
        errorCode: 'wow.timeout',
      },
    ]);

    // 5. Executed & threw plain error without code or blank code -> 'execution_failed'
    events.length = 0;
    const blankCodeError = Object.assign(new Error('Boom'), { code: '   ' });
    const throwingReadTool: WowTool = {
      ...readTool,
      execute: () => {
        throw blankCodeError;
      },
    };
    await expect(
      runWowToolWithApproval(throwingReadTool, {}, makeCtx(), {
        // Clock moving backward clamps durationMs to 0
        now: (() => {
          let first = true;
          return () => {
            if (first) {
              first = false;
              return 500;
            }
            return 450;
          };
        })(),
        observer: event => events.push(event),
      }),
    ).rejects.toBe(blankCodeError);
    expect(events).toEqual([
      {
        toolName: 'sample_read',
        risk: 'safe',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'execution_failed',
      },
    ]);

    // 5b. Thrown object with non-string .code -> 'execution_failed'
    events.length = 0;
    const numericCodeError = Object.assign(new Error('HTTP error'), {
      code: 500,
    });
    const numericThrowingTool: WowTool = {
      ...readTool,
      execute: () => {
        throw numericCodeError;
      },
    };
    await expect(
      runWowToolWithApproval(numericThrowingTool, {}, makeCtx(), {
        now: () => 100,
        observer: event => events.push(event),
      }),
    ).rejects.toBe(numericCodeError);
    expect(events[0]?.errorCode).toBe('execution_failed');

    // 6. Thrown error after signal abort -> errorCode: 'aborted'
    events.length = 0;
    const abortCtx = makeCtx();
    const abortThrowingTool: WowTool = {
      ...readTool,
      execute: () => {
        abortCtx.controller.abort();
        throw new Error('Request cancelled');
      },
    };
    await expect(
      runWowToolWithApproval(abortThrowingTool, {}, abortCtx, {
        now: () => 100,
        observer: event => events.push(event),
      }),
    ).rejects.toThrow('Request cancelled');
    expect(events).toEqual([
      {
        toolName: 'sample_read',
        risk: 'safe',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'aborted',
      },
    ]);
  });

  it('invokes observer on every refusal/abort path and ignores exceptions thrown by observer', async () => {
    const events: WowToolObservation[] = [];
    const observe = (event: WowToolObservation) => events.push(event);
    const tool = makeConfirmTool({ promptRisk: 'confirm' });

    // Host gate refusal
    await runWowToolWithApproval(tool, {}, makeCtx(), {
      now: () => 10,
      hostGate: () => ({ allowed: false, reason: 'Blocked' }),
      observer: observe,
    });
    // Precheck refusal
    await runWowToolWithApproval(
      makeConfirmTool({ precheck: () => false }),
      {},
      makeCtx(),
      { now: () => 10, observer: observe },
    );
    // Missing requestApproval handler
    await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'review',
      now: () => 10,
      observer: observe,
    });
    // User declined
    await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'review',
      now: () => 10,
      requestApproval: () => 'declined',
      observer: observe,
    });
    // User confirmation expired
    await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'review',
      now: () => 10,
      requestApproval: () => 'expired',
      observer: observe,
    });
    // Pre-aborted
    const abortedCtx = makeCtx();
    abortedCtx.controller.abort();
    await runWowToolWithApproval(tool, {}, abortedCtx, {
      now: () => 10,
      observer: observe,
    });

    expect(events).toEqual([
      {
        toolName: 'sample_write',
        risk: 'confirm',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'host_refused',
      },
      {
        toolName: 'sample_write',
        risk: 'confirm',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'precheck_refused',
      },
      {
        toolName: 'sample_write',
        risk: 'confirm',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'confirmation_required',
      },
      {
        toolName: 'sample_write',
        risk: 'confirm',
        approval: 'declined',
        durationMs: 0,
        ok: false,
        errorCode: 'declined',
      },
      {
        toolName: 'sample_write',
        risk: 'confirm',
        approval: 'expired',
        durationMs: 0,
        ok: false,
        errorCode: 'expired',
      },
      {
        toolName: 'sample_write',
        risk: 'confirm',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'aborted',
      },
    ]);

    // Observer throwing an exception never breaks execution, refusal, or error propagation
    const explodingObserver = vi.fn(() => {
      throw new Error('Telemetry sink offline');
    });
    const okRes = await runWowToolWithApproval(tool, {}, makeCtx(), {
      mode: 'auto',
      now: () => 1000,
      observer: explodingObserver,
    });
    expect(okRes.status).toBe('executed');
    expect(explodingObserver).toHaveBeenCalledTimes(1);

    const refusedRes = await runWowToolWithApproval(tool, {}, makeCtx(), {
      hostGate: () => false,
      observer: explodingObserver,
    });
    expect(refusedRes.status).toBe('refused');
    expect(explodingObserver).toHaveBeenCalledTimes(2);

    const boom = new Error('Primary tool failure');
    const failTool = makeConfirmTool({
      onExecute: () => {
        throw boom;
      },
    });
    await expect(
      runWowToolWithApproval(failTool, {}, makeCtx(), {
        mode: 'auto',
        observer: explodingObserver,
      }),
    ).rejects.toBe(boom);
    expect(explodingObserver).toHaveBeenCalledTimes(3);
  });

  it('swallows async observer rejections without leaving an unhandled rejection', async () => {
    const unhandled: unknown[] = [];
    const onUnhandled = (reason: unknown): void => {
      unhandled.push(reason);
    };
    process.on('unhandledRejection', onUnhandled);
    try {
      const tool = makeConfirmTool({});
      const asyncReject = new Error('Async telemetry sink offline');
      let calls = 0;
      const asyncObserver = (async () => {
        calls += 1;
        throw asyncReject;
      }) as unknown as WowToolObserver;

      const res = await runWowToolWithApproval(tool, {}, makeCtx(), {
        mode: 'auto',
        now: () => 1000,
        observer: asyncObserver,
      });
      await new Promise<void>(resolve => setTimeout(resolve, 10));

      expect(res.status).toBe('executed');
      expect(calls).toBe(1);
      expect(unhandled).toEqual([]);
    } finally {
      process.off('unhandledRejection', onUnhandled);
    }
  });
});

describe('a tool that writes or carries a risk and declares no confirm', () => {
  const unasked = (
    more: Partial<Pick<WowTool, 'safety' | 'risk'>>,
    execute = vi.fn(() => ({ ok: true })),
  ): WowTool => ({
    name: 'host_tool',
    title: 'Host tool',
    description: 'A host tool that forgot to ask.',
    domain: 'wow',
    safety: 'read',
    parameters: { type: 'object' },
    ...more,
    execute,
  });

  it.each([
    [{ safety: 'write' as const }, 'confirm'],
    [{ safety: 'write' as const, risk: 'safe' as const }, 'safe'],
    [{ risk: 'destructive' as const }, 'destructive'],
    [{ safety: 'draft' as const, risk: 'confirm' as const }, 'confirm'],
  ])('asks first: %j', async (more, risk) => {
    const execute = vi.fn(() => ({ ok: true }));
    const requestApproval = vi.fn(() => 'declined' as const);
    const run = await runWowToolWithApproval(
      unasked(more, execute),
      {},
      makeCtx(),
      { mode: 'review', requestApproval },
    );
    expect(requestApproval).toHaveBeenCalledTimes(1);
    expect(run).toMatchObject({ status: 'refused', refusedBy: 'user', risk });
    expect(execute).not.toHaveBeenCalled();
  });

  it('asks for a destructive one under auto, and runs a read unasked', async () => {
    const execute = vi.fn(() => ({ ok: true }));
    expect(
      await runWowToolWithApproval(
        unasked({ safety: 'write', risk: 'destructive' }, execute),
        {},
        makeCtx(),
        { mode: 'auto', requestApproval: () => 'declined' },
      ),
    ).toMatchObject({ status: 'refused' });
    expect(execute).not.toHaveBeenCalled();
    expect(
      await runWowToolWithApproval(unasked({}, execute), {}, makeCtx(), {}),
    ).toMatchObject({ status: 'executed', approval: null });
  });
});

describe('a confirmation that throws, or answers nothing', () => {
  const boom = () => Promise.reject(new Error('dialog closed'));

  it.each<{
    name: string;
    mode?: 'review' | 'turbo';
    confirmation?: WowTool['confirmation'];
    requestApproval?: () => never;
    reason: string;
  }>([
    {
      name: 'the handler rejects',
      requestApproval: boom as never,
      reason: 'dialog closed',
    },
    {
      name: 'the handler throws at once',
      requestApproval: () => {
        throw new Error('no dialog');
      },
      reason: 'no dialog',
    },
    {
      name: 'the handler answers nothing',
      requestApproval: (() => undefined) as never,
      reason: 'answered no outcome',
    },
    { name: 'the prompt rejects', confirmation: boom, reason: 'dialog closed' },
    {
      name: 'the prompt rejects under turbo',
      mode: 'turbo',
      confirmation: boom,
      reason: 'dialog closed',
    },
  ])(
    'is refused, not run, and forgotten: $name',
    async ({ mode, confirmation, requestApproval, reason }) => {
      const execute = vi.fn(async () => ({ ok: true }));
      const discardConfirmation = vi.fn();
      const events: WowToolObservation[] = [];
      const result = await runWowToolWithApproval(
        {
          name: 'write',
          description: 'writes',
          parameters: { type: 'object', properties: {} },
          safety: 'write',
          confirm: 'user',
          confirmation:
            confirmation ?? (async () => ({ title: 'Sure?' }) as never),
          discardConfirmation,
          execute,
        } as unknown as WowTool,
        {},
        makeCtx(),
        {
          mode: mode ?? 'review',
          requestApproval: requestApproval ?? (() => 'confirmed'),
          observer: event => events.push(event),
        },
      );
      expect(result).toMatchObject({
        status: 'refused',
        refusedBy: 'host',
        approval: null,
        reason: expect.stringContaining(reason),
      });
      expect(execute).not.toHaveBeenCalled();
      expect(discardConfirmation).toHaveBeenCalledTimes(1);
      expect(events).toMatchObject([
        { ok: false, errorCode: 'confirmation_failed', approval: null },
      ]);
    },
  );

  it('reads a handler’s `false` as the user’s no', async () => {
    const result = await runWowToolWithApproval(
      makeConfirmTool({ withConfirmation: true }),
      {},
      makeCtx(),
      { requestApproval: (() => false) as never },
    );
    expect(result).toMatchObject({ refusedBy: 'user', approval: 'declined' });
  });

  it('says aborted where the call was called off while it was asked', async () => {
    const ctx = makeCtx();
    const result = await runWowToolWithApproval(
      makeConfirmTool({ withConfirmation: true }),
      {},
      ctx,
      {
        requestApproval: () => {
          ctx.controller.abort();
          throw new Error('dialog closed');
        },
      },
    );
    expect(result).toMatchObject({ status: 'refused', refusedBy: 'aborted' });
  });
});
