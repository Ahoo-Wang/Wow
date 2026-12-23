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
  CommandFormOpener,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { WowHeaders } from '@ahoo-wang/wow-client';
import { createWowClientTools } from '../../src/client.js';
import { REDACTED_VALUE } from '../../src/client/redact.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

function okCommandResult(overrides: Record<string, unknown> = {}) {
  return {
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
      name: 'CreateCustomer',
    },
    status: 'succeeded',
    version: 1,
    duplicate: false,
    results: { created: true, secret: 'should-redact' },
    derived: [],
    signalTime: 1000,
    ...overrides,
  };
}

describe('createWowClientTools profiles & fail-closed defaults', () => {
  it('registers only read tools by default and blocks writes under readonly/analyst profiles', () => {
    const defaultTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    });
    expect(defaultTools.map(t => t.name)).toEqual([
      'wow_query',
      'wow_aggregate',
    ]);

    for (const profile of ['readonly', 'analyst'] as const) {
      const tools = createWowClientTools({
        services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
        profile,
        commandPolicy: {
          enabled: true,
          allowedCommands: ['crm.customer.CreateCustomer'],
        },
        routePolicy: {
          enabled: true,
          allowedRoutes: ['crm:summary'],
        },
      });
      expect(tools.map(t => t.name)).toEqual(['wow_query', 'wow_aggregate']);
    }

    const fullTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      profile: 'full',
      includeCatalogTool: true,
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.CreateCustomer'],
      },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary'],
      },
    });
    expect(fullTools.map(t => t.name)).toEqual([
      'catalog_discover',
      'wow_query',
      'wow_aggregate',
      'wow_command_execute',
      'wow_service_route',
    ]);
  });
});

describe('wow_command_execute', () => {
  it('enforces whitelist, internal permanent exclusion, destructive gate, $defs validation, and V10 CommandClient.wait headers', async () => {
    let clock = 10_000;
    const { requests } = stubFetch(req => {
      if (req.method === 'POST' && req.url.endsWith('/crm/customer')) {
        return jsonResponse(
          okCommandResult({
            requestId: req.headers.get(WowHeaders.REQUEST_ID) ?? 'req',
          }),
        );
      }
      if (req.method === 'POST' && req.url.endsWith('/crm/customer/patch')) {
        return jsonResponse(
          okCommandResult({
            version: null,
            requestId: req.headers.get(WowHeaders.REQUEST_ID) ?? 'req',
          }),
        );
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: {
        crm: {
          fetcher: testFetcher(),
          manifest: TEST_MANIFEST,
          bodyNumbers: {
            'crm.customer.CreateCustomer': { creditLimit: true, balance: true },
          },
        },
      },
      defaultService: 'crm',
      now: () => clock,
      commandPolicy: {
        enabled: true,
        allowedCommands: [
          'crm.customer.CreateCustomer',
          'crm.customer.UpdateCustomer',
          'crm.customer.PatchByBodyId',
          'crm.customer.InternalReindex',
          'crm.customer.PurgeCustomer',
        ],
        allowDestructive: false,
      },
    });
    const cmd = tools.find(t => t.name === 'wow_command_execute')!;
    expect(cmd.confirm).toBe('user');
    const signal = new AbortController().signal;

    // Validation & policy gates
    expect(await cmd.precheck!({ command: '' })).toMatchObject({
      allowed: false,
    });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.CreateCustomer',
        wait: 'bad',
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.CreateCustomer',
        body: 'bad',
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.CreateCustomer',
        expectedVersion: -1,
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({
        service: 'missing',
        command: 'crm.customer.CreateCustomer',
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({ command: 'crm.customer.NotExist' }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({ command: 'crm.customer.InternalReindex' }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.PurgeCustomer',
        aggregateId: 'cust-1',
      }),
    ).toMatchObject({ allowed: false });
    expect(await cmd.precheck!({ command: 'wow.job.RunSync' })).toMatchObject({
      allowed: false,
    });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.CreateCustomer',
        body: { name: 'Acme', tier: 'pro' },
        headers: { 'X-Evil': '1' },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.UpdateCustomer',
        body: { name: 'Acme' },
      }),
    ).toMatchObject({ allowed: false });

    // Manifest $defs validation across all JSON Schema constraints & types
    expect(
      await cmd.precheck!({
        command: 'crm.customer.CreateCustomer',
        body: {
          name: 'A',
          tier: 'invalid',
          unknownKey: 1,
          score: 200,
          tags: [],
          active: 'nope',
          creditLimit: 'not-an-int',
          balance: 'not-a-dec',
          meta: 'not-an-obj',
          note: 123,
        },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.CreateCustomer',
        body: {
          name: 'x'.repeat(80),
          tier: 'pro',
          score: -5,
          tags: ['a', 'b', 'c', 'd', 'e', 'f', 123],
          creditLimit: 1.5,
          balance: true,
        },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.precheck!({
        command: 'crm.customer.CreateCustomer',
        body: {},
      }),
    ).toMatchObject({ allowed: false });

    // Confirmation on invalid args returns danger prompt
    expect(
      await cmd.confirmation!({ command: 'crm.customer.NotExist' }, { signal }),
    ).toMatchObject({ tone: 'danger' });

    // Valid body with exact int64/decimal string numbers
    const args = {
      command: 'crm.customer.CreateCustomer',
      body: {
        name: 'Acme Corp',
        tier: 'enterprise',
        creditLimit: '9007199254740995',
        balance: '12345.67',
        score: 80,
        active: true,
        tags: ['vip'],
        note: null,
        apiKey: 'secret-key-123',
        meta: { source: 'web' },
      },
      expectedVersion: 0,
      wait: 'committed',
      summary: 'Create Acme Corp customer',
    };
    expect(await cmd.precheck!(args)).toEqual({ allowed: true });

    // Execute forbidden / unconfirmed / invalid / expired / tampered
    expect(
      await cmd.execute(
        { ...args, space: 's2' },
        { signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden_argument' });
    expect(await cmd.execute(args, { signal })).toMatchObject({
      ok: false,
      code: 'confirmation_required',
    });
    expect(
      await cmd.execute(
        { command: 'crm.customer.NotExist' },
        { signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'not_found' });
    expect(
      await cmd.execute(args, {
        callId: 'missing',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });

    const prompt = await cmd.confirmation!(args, { callId: 'call-1', signal });
    expect(prompt.title).toContain('CreateCustomer');
    // The confirmation shows the whole body the command sends, as written.
    expect(prompt.lines.some(l => l.value.includes(REDACTED_VALUE))).toBe(
      false,
    );
    expect(prompt.lines.some(l => l.value.includes('secret-key-123'))).toBe(
      true,
    );

    // Mutating payload after confirmation fails Anti-TOCTOU
    clock += 100;
    expect(
      await cmd.execute(
        { ...args, body: { ...args.body, name: 'Tampered Corp' } },
        { callId: 'call-1', signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });

    // Re-confirm and execute cleanly
    await cmd.confirmation!(args, { callId: 'call-2', signal });
    clock += 100;
    expect(
      await cmd.execute(args, { callId: 'call-2', signal, confirmedAt: clock }),
    ).toMatchObject({
      ok: true,
      mode: 'executed',
      command: 'crm.customer.CreateCustomer',
      aggregateId: 'cust-1',
      version: 1,
      status: 'succeeded',
      results: { created: true, secret: REDACTED_VALUE },
    });

    const sent = requests[0];
    expect(sent.headers.get(WowHeaders.REQUEST_ID)).toBeTruthy();
    expect(sent.headers.get(WowHeaders.IF_MATCH)).toBe('"0"');
    expect(sent.headers.get(WowHeaders.WAIT)).toBe('committed');
    expect(sent.text).toContain('"creditLimit":9007199254740995');
    expect(sent.text).toContain('"balance":12345.67');

    // PatchByBodyId with idProperty satisfied by aggregateId, no callId fallback key, null version
    const patchArgs = {
      command: 'crm.customer.PatchByBodyId',
      aggregateId: 'cust-1',
      body: { name: 'Renamed', extraAllowed: 'yes' },
    };
    await cmd.confirmation!(patchArgs, { signal });
    clock += 10;
    expect(
      await cmd.execute(patchArgs, { signal, confirmedAt: clock }),
    ).toMatchObject({ ok: true, version: null });

    // PatchByBodyId without aggregateId (id supplied in body directly)
    const patchNoId = {
      command: 'crm.customer.PatchByBodyId',
      body: { customerId: 'cust-1', name: 'Renamed' },
    };
    await cmd.confirmation!(patchNoId, { signal });
    clock += 10;
    expect(
      await cmd.execute(patchNoId, { signal, confirmedAt: clock }),
    ).toMatchObject({ ok: true });

    // Nested object required property & loose/typeless schema branches
    const customManifest = {
      ...TEST_MANIFEST,
      $defs: {
        ...TEST_MANIFEST.$defs,
        LooseCmd: {
          type: 'object',
          properties: {
            nested: {
              type: 'object',
              required: ['inner'],
              properties: { inner: { type: 'string' } },
            },
            anyVal: {},
            untypedArr: { type: 'array' },
            rawObj: { type: 'object' },
            nonObjSchema: 'ignored',
          },
        },
      },
      contexts: [
        {
          ...TEST_MANIFEST.contexts[0],
          aggregates: [
            {
              ...TEST_MANIFEST.contexts[0].aggregates[0],
              commands: [
                ...TEST_MANIFEST.contexts[0].aggregates[0].commands,
                {
                  name: 'LooseCmd',
                  aliases: [],
                  schema: '#/$defs/LooseCmd',
                  creation: 'required',
                  routes: [{ method: 'POST', path: '/crm/customer/loose' }],
                },
              ],
            },
          ],
        },
      ],
    };
    const looseTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: customManifest } },
      defaultService: 'crm',
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.LooseCmd'],
      },
    });
    const looseCmd = looseTools.find(t => t.name === 'wow_command_execute')!;
    expect(
      await looseCmd.precheck!({
        command: 'crm.customer.LooseCmd',
        body: { nested: {} },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await looseCmd.precheck!({
        command: 'crm.customer.LooseCmd',
        body: {
          nested: { inner: 'ok' },
          anyVal: 42,
          untypedArr: [1, 2],
          rawObj: { k: 'v' },
          nonObjSchema: 'anything',
        },
      }),
    ).toEqual({ allowed: true });

    // Precheck handles manifest fetch failure cleanly
    stubFetch(() => new Response(null, { status: 500 }));
    const failingTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.CreateCustomer'],
      },
    });
    expect(
      await failingTools.find(t => t.name === 'wow_command_execute')!.precheck!(
        { command: 'crm.customer.CreateCustomer' },
      ),
    ).toMatchObject({ allowed: false });
  });

  it('freezes resolvedMode=open_form in Anti-TOCTOU snapshot, handles opener failure, and refuses HTTP fallback when canOpen turns false', async () => {
    let clock = 5_000;
    let formAvailable = true;
    let openResult:
      | { readonly ok: true; readonly formId: string; readonly title: string }
      | { readonly ok: false; readonly message: string } = {
      ok: true,
      formId: 'drawer-1',
      title: 'Create Customer',
    };
    const openSpy = vi.fn(async () => openResult);
    const opener: CommandFormOpener = {
      canOpen: () => formAvailable,
      open: openSpy,
    };

    const { requests } = stubFetch(() => jsonResponse(okCommandResult()));

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      now: () => clock,
      commandPolicy: {
        enabled: true,
        allowedCommands: [
          'crm.customer.CreateCustomer',
          'crm.customer.UpdateCustomer',
        ],
        preferFormOpener: opener,
      },
    });
    const cmd = tools.find(t => t.name === 'wow_command_execute')!;
    const signal = new AbortController().signal;
    const args = {
      command: 'crm.customer.UpdateCustomer',
      aggregateId: 'cust-1',
      body: { name: 'Acme' },
    };

    // Case A: canOpen stays true -> opens form, zero HTTP calls
    const prompt1 = await cmd.confirmation!(args, { callId: 'c-open', signal });
    expect(prompt1.title).toContain('Open command form');
    expect(prompt1.tone).toBe('default');
    clock += 50;
    expect(
      await cmd.execute(args, { callId: 'c-open', signal, confirmedAt: clock }),
    ).toEqual({
      ok: true,
      mode: 'opened_form',
      service: 'crm',
      command: 'crm.customer.UpdateCustomer',
      formId: 'drawer-1',
      title: 'Create Customer',
    });
    expect(openSpy).toHaveBeenCalledTimes(1);
    expect(requests).toHaveLength(0);

    // Case A2: open_form without aggregateId (creation command)
    const createOpenArgs = {
      command: 'crm.customer.CreateCustomer',
      body: { name: 'Acme', tier: 'pro' },
    };
    await cmd.confirmation!(createOpenArgs, {
      callId: 'c-open-create',
      signal,
    });
    clock += 50;
    expect(
      await cmd.execute(createOpenArgs, {
        callId: 'c-open-create',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, mode: 'opened_form' });

    // Case B: opener returns { ok: false, message }
    openResult = { ok: false, message: 'Drawer closed' };
    await cmd.confirmation!(args, { callId: 'c-fail-open', signal });
    clock += 50;
    expect(
      await cmd.execute(args, {
        callId: 'c-fail-open',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'failed', message: 'Drawer closed' });

    // Case C: canOpen turns false before execute() -> stale_confirmation, ZERO HTTP fallback!
    await cmd.confirmation!(args, { callId: 'c-drift', signal });
    formAvailable = false;
    clock += 50;
    expect(
      await cmd.execute(args, {
        callId: 'c-drift',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });
    expect(requests).toHaveLength(0);

    // Case D: preferForm mutated from true to false between confirmation() and execute() -> stale_confirmation, ZERO HTTP!
    formAvailable = true;
    await cmd.confirmation!(args, { callId: 'c-prefer-drift', signal });
    clock += 50;
    expect(
      await cmd.execute(
        { ...args, preferForm: false },
        { callId: 'c-prefer-drift', signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });
    expect(requests).toHaveLength(0);
  });

  it('supports allowDestructive lifecycle commands, canExecute hook, and formats CommandRejectedError / CommandFailedError', async () => {
    let clock = 1_000;
    let mode: 'ok' | 'rejected' | 'failed' = 'ok';
    stubFetch(req => {
      if (mode === 'rejected') {
        return jsonResponse({
          ...okCommandResult({
            requestId: req.headers.get(WowHeaders.REQUEST_ID) ?? 'req',
            status: 'rejected',
            error: {
              code: 'crm.duplicate',
              message: 'Already exists',
              violations: [
                { path: 'name', code: 'Unique', message: 'duplicate name' },
              ],
            },
          }),
        });
      }
      if (mode === 'failed') {
        return jsonResponse({
          ...okCommandResult({
            requestId: req.headers.get(WowHeaders.REQUEST_ID) ?? 'req',
            status: 'failed',
            error: { code: 'wow.command.failed', message: 'Boom' },
          }),
        });
      }
      return jsonResponse(
        okCommandResult({
          requestId: req.headers.get(WowHeaders.REQUEST_ID) ?? 'req',
        }),
      );
    });

    const canExecute = vi.fn(async () => ({ allowed: true }));
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      now: () => clock,
      commandPolicy: {
        enabled: true,
        allowedCommands: [
          'wow.lifecycle.DeleteAggregate',
          'crm.customer.CreateCustomer',
        ],
        allowDestructive: true,
        canExecute,
      },
    });
    const cmd = tools.find(t => t.name === 'wow_command_execute')!;
    const signal = new AbortController().signal;

    const delArgs = {
      command: 'wow.lifecycle.DeleteAggregate',
      aggregateId: 'cust-1',
      wait: 'snapshot',
    };
    expect(await cmd.precheck!(delArgs)).toEqual({ allowed: true });
    expect(canExecute).toHaveBeenCalledTimes(1);
    const delPrompt = await cmd.confirmation!(delArgs, {
      callId: 'del-1',
      signal,
    });
    expect(delPrompt.tone).toBe('danger');
    clock += 10;
    expect(
      await cmd.execute(delArgs, {
        callId: 'del-1',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, mode: 'executed' });

    // Multi-aggregate lifecycle ambiguity rejected unless targetAggregate disambiguates
    const multiAggManifest = {
      ...TEST_MANIFEST,
      contexts: [
        {
          ...TEST_MANIFEST.contexts[0],
          aggregates: [
            TEST_MANIFEST.contexts[0].aggregates[0],
            {
              ...TEST_MANIFEST.contexts[0].aggregates[1],
              commands: [
                {
                  name: 'wow.lifecycle.DeleteAggregate',
                  aliases: [],
                  schema: '#/$defs/Empty',
                  creation: 'none',
                  system: true,
                  routes: [{ method: 'DELETE', path: '/crm/profile/{id}' }],
                },
              ],
            },
          ],
        },
      ],
    };
    const multiAggCmd = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: multiAggManifest } },
      defaultService: 'crm',
      now: () => clock,
      commandPolicy: {
        enabled: true,
        allowedCommands: ['wow.lifecycle.DeleteAggregate'],
        allowDestructive: true,
      },
    }).find(t => t.name === 'wow_command_execute')!;

    expect(
      await multiAggCmd.precheck!({
        command: 'wow.lifecycle.DeleteAggregate',
        aggregateId: 'cust-1',
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await multiAggCmd.precheck!({
        command: 'wow.lifecycle.DeleteAggregate',
        aggregateId: 'cust-1',
        targetAggregate: { context: '', name: 'customer' },
      }),
    ).toMatchObject({ allowed: false });

    const disambigArgs = {
      command: 'wow.lifecycle.DeleteAggregate',
      aggregateId: 'cust-1',
      targetAggregate: { context: 'crm', name: 'customer' },
    };
    expect(await multiAggCmd.precheck!(disambigArgs)).toEqual({
      allowed: true,
    });
    mode = 'ok';
    await multiAggCmd.confirmation!(disambigArgs, {
      callId: 'disambig-1',
      signal,
    });
    clock += 10;
    expect(
      await multiAggCmd.execute(disambigArgs, {
        callId: 'disambig-1',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, mode: 'executed' });

    // Rejected error formatting
    mode = 'rejected';
    const createArgs = {
      command: 'crm.customer.CreateCustomer',
      body: { name: 'Dup', tier: 'free' },
      wait: 'accepted',
    };
    await cmd.confirmation!(createArgs, { callId: 'rej-1', signal });
    clock += 10;
    expect(
      await cmd.execute(createArgs, {
        callId: 'rej-1',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'rejected', message: 'duplicate name' });

    mode = 'failed';
    await cmd.confirmation!(createArgs, { callId: 'fail-1', signal });
    clock += 10;
    expect(
      await cmd.execute(createArgs, {
        callId: 'fail-1',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'failed', message: 'Boom' });
  });
});

describe('a command that failed or was rejected past its own commit (#10464)', () => {
  const own = { context: 'crm', name: 'customer', id: 'cust-1' };
  const invoice = { context: 'billing', name: 'invoice', id: 'inv-9' };
  const refOf = ({ context, name, id }: typeof own) => ({
    type: { context, name },
    tenantId: 't1',
    id,
  });

  /** What the tool answers a command that the service answered with `result`. */
  async function answered(status: number, result: Record<string, unknown>) {
    const { code } = result.error as { code: string };
    const { requests } = stubFetch(
      () =>
        new Response(
          JSON.stringify({
            status,
            code,
            detail: 'Said by the service',
            result: okCommandResult(result),
          }),
          {
            status,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        ),
    );
    const tool = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.UpdateCustomer'],
      },
    }).find(({ name }) => name === 'wow_command_execute')!;
    const args = {
      command: 'crm.customer.UpdateCustomer',
      aggregateId: 'cust-1',
      body: { name: 'Acme' },
    };
    const ctx = { callId: 'c', signal: new AbortController().signal };
    await tool.confirmation!(args, ctx);
    const told = (await tool.execute(args, {
      ...ctx,
      confirmedAt: Date.now() + 1,
    })) as ToolJsonObject;
    return { told, sent: requests[0].headers.get('Wow-Request-Id') };
  }

  it.each<[string, number, Record<string, unknown>, typeof own, number | null]>(
    [
      [
        'a subscription that parked after the commit',
        500,
        {
          status: 'failed',
          hop: { stage: 'handled', subscription: 'wow.snapshot' },
          version: 7,
          error: { code: 'wow.subscription.parked', message: 'parked' },
        },
        own,
        7,
      ],
      [
        'a command the intake holds back',
        500,
        {
          status: 'failed',
          hop: { stage: 'committed' },
          version: null,
          error: { code: 'wow.subscription.parked', message: 'held' },
        },
        own,
        null,
      ],
      [
        'a handler that rejected the commit',
        422,
        {
          status: 'rejected',
          hop: { stage: 'handled', subscription: 'Billing.onUpdated' },
          version: 7,
          error: { code: 'billing.no-account', message: 'No account' },
        },
        own,
        7,
      ],
      [
        'a command a saga derived, refused',
        409,
        {
          status: 'rejected',
          commandId: 'cmd-2',
          ref: refOf(invoice),
          version: 3,
          error: { code: 'wow.aggregate.exists', message: 'Exists' },
        },
        invoice,
        3,
      ],
    ],
  )(
    'tells %s as failed, with where to look and no advice to send it again',
    async (_what, status, result, aggregate, version) => {
      const { told, sent } = await answered(status, result);

      expect(told).toMatchObject({
        ok: false,
        code: 'failed',
        requestId: sent,
        details: {
          errorCode: (result.error as { code: string }).code,
          hop: result.hop ?? { stage: 'committed' },
          aggregate,
          ...(version === null ? {} : { version }),
        },
      });
      const { id, ...model } = aggregate;
      expect(told.hints).toEqual([
        expect.stringContaining('Do not send it again. Check first with '),
      ]);
      const [hint] = told.hints as string[];
      expect(hint).toContain(
        version === null
          ? 'a state that does not show it proves nothing yet'
          : `context: "${model.context}", name: "${model.name}" }, mode: "state", aggregateId: "${id}", stateOptions: { minVersion: ${version} }`,
      );
    },
  );

  it.each<[string, number, Record<string, unknown>, string]>([
    [
      'rejected at the door',
      400,
      {
        status: 'rejected',
        hop: { stage: 'accepted' },
        error: { code: 'wow.command.invalid', message: 'Invalid' },
      },
      'rejected',
    ],
    [
      'rejected by its aggregate',
      422,
      {
        status: 'rejected',
        error: { code: 'crm.name-taken', message: 'Name taken' },
      },
      'rejected',
    ],
    [
      'failed by its aggregate',
      500,
      {
        status: 'failed',
        error: { code: 'wow.command.failed', message: 'Boom' },
      },
      'failed',
    ],
  ])(
    'still tells a command %s as decided',
    async (_what, status, result, code) => {
      const { told } = await answered(status, result);
      expect(told).toMatchObject({ ok: false, code });
      expect(JSON.stringify(told)).not.toContain('may have been carried out');
    },
  );
});

describe('wow_service_route', () => {
  it('enforces whitelist, allowWriteMethods, required params, static confirmation, Anti-TOCTOU, ServiceRouteOptions, redaction, errors, and budget cap', async () => {
    let clock = 2_000;
    const { requests } = stubFetch(req => {
      if (req.url.includes('/crm/summaries/fail')) {
        return new Response(null, { status: 500 });
      }
      if (req.url.includes('/crm/summaries/2026-12-16')) {
        return jsonResponse({ total: 42, secretToken: 'hide-me' });
      }
      if (req.url.includes('/crm/webhooks/sync')) {
        return new Response(null, { status: 204 });
      }
      if (req.url.includes('/crm/notes/export')) {
        return jsonResponse({ payload: 'x'.repeat(2000) });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: {
        crm: {
          fetcher: testFetcher(),
          manifest: TEST_MANIFEST,
          routesBasePath: '/custom',
          routeNumbers: { 'crm.summary': { response: { total: true } } },
        },
      },
      defaultService: 'crm',
      maxOutputBytes: 400,
      now: () => clock,
      routePolicy: {
        enabled: true,
        allowedRoutes: [
          'crm:summary',
          'crm:syncWebhook',
          'crm:exportNotes',
          'crm:notInManifest',
        ],
        allowWriteMethods: false,
      },
    });
    const routeTool = tools.find(t => t.name === 'wow_service_route')!;
    expect(routeTool.confirm).toBe('user');
    const signal = new AbortController().signal;

    // Input & policy checks
    expect(
      await routeTool.precheck!({ context: '', route: 'summary' }),
    ).toMatchObject({
      allowed: false,
    });
    expect(
      await routeTool.precheck!({ context: 'crm', route: '' }),
    ).toMatchObject({
      allowed: false,
    });
    expect(
      await routeTool.precheck!({ context: 'crm', route: 'clearCache' }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({
        context: 'crm',
        route: 'summary',
        pathParams: 'bad',
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({
        context: 'crm',
        route: 'summary',
        pathParams: { day: { nested: true } },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({
        context: 'crm',
        route: 'summary',
        pathParams: { day: '2026-12-16' },
        query: 'bad',
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({
        context: 'crm',
        route: 'summary',
        pathParams: { day: '2026-12-16' },
        body: 'bad',
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({
        service: 'missing',
        context: 'crm',
        route: 'summary',
        pathParams: { day: '2026-12-16' },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({ context: 'crm', route: 'notInManifest' }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({ context: 'crm', route: 'syncWebhook' }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({ context: 'crm', route: 'summary' }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({ context: 'crm', route: 'exportNotes' }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.precheck!({
        context: 'crm',
        route: 'summary',
        pathParams: { day: '2026-12-16' },
        headers: { 'X-Bad': '1' },
      }),
    ).toMatchObject({ allowed: false });

    // Confirmation on invalid args returns danger prompt
    expect(
      await routeTool.confirmation!(
        { context: 'crm', route: 'notInManifest' },
        { signal },
      ),
    ).toMatchObject({ tone: 'danger' });

    // Valid GET route with confirmation + execute
    const getArgs = {
      context: 'crm',
      route: 'summary',
      pathParams: { day: '2026-12-16' },
      query: { region: 'cn' },
      summary: 'Read daily CRM summary',
    };
    expect(await routeTool.precheck!(getArgs)).toEqual({ allowed: true });
    expect(
      await routeTool.execute(
        { ...getArgs, targetTenant: 't2' },
        { signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden_argument' });
    expect(await routeTool.execute(getArgs, { signal })).toMatchObject({
      ok: false,
      code: 'confirmation_required',
    });
    expect(
      await routeTool.execute(
        { context: 'crm', route: 'notInManifest' },
        { signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'not_found' });
    expect(
      await routeTool.execute(getArgs, {
        callId: 'missing',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });

    const prompt = await routeTool.confirmation!(getArgs, {
      callId: 'r-1',
      signal,
    });
    expect(prompt.title).toContain('crm:summary');

    // Tampered args after confirmation rejected
    clock += 10;
    expect(
      await routeTool.execute(
        { ...getArgs, query: { region: 'us' } },
        { callId: 'r-1', signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });

    // Execute without callId fallback key
    await routeTool.confirmation!(getArgs, { signal });
    clock += 10;
    const res = await routeTool.execute(getArgs, {
      signal,
      confirmedAt: clock,
    });
    expect(res).toMatchObject({
      ok: true,
      service: 'crm',
      context: 'crm',
      route: 'summary',
      method: 'GET',
      data: { total: '42', secretToken: REDACTED_VALUE },
      outputTruncated: false,
    });
    expect(requests[0].url).toContain(
      '/custom/crm/summaries/2026-12-16?region=cn',
    );
    expect(requests[0].headers.get(WowHeaders.REQUEST_ID)).toBeTruthy();

    // Server error during route call caught cleanly
    const failArgs = {
      context: 'crm',
      route: 'summary',
      pathParams: { day: 'fail' },
    };
    await routeTool.confirmation!(failArgs, { callId: 'r-err', signal });
    clock += 10;
    expect(
      await routeTool.execute(failArgs, {
        callId: 'r-err',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'failed' });

    // Budget truncation on large response
    const exportArgs = {
      context: 'crm',
      route: 'exportNotes',
      query: { format: 'csv' },
    };
    await routeTool.confirmation!(exportArgs, { callId: 'r-big', signal });
    clock += 10;
    expect(
      await routeTool.execute(exportArgs, {
        callId: 'r-big',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, outputTruncated: true });

    // POST write route allowed when allowWriteMethods=true + 204 returns data: null
    const writeTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      now: () => clock,
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:syncWebhook', 'crm:clearCache'],
        allowWriteMethods: true,
      },
    });
    const writeRoute = writeTools.find(t => t.name === 'wow_service_route')!;
    const postArgs = {
      context: 'crm',
      route: 'syncWebhook',
      body: { target: 'crm', secretToken: 'top-secret' },
    };
    const postPrompt = await writeRoute.confirmation!(postArgs, {
      callId: 'r-post',
      signal,
    });
    expect(postPrompt.lines.some(l => l.value.includes('top-secret'))).toBe(
      true,
    );
    clock += 10;
    expect(
      await writeRoute.execute(postArgs, {
        callId: 'r-post',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({
      ok: true,
      method: 'POST',
      data: null,
      outputTruncated: false,
    });

    const delPrompt = await writeRoute.confirmation!(
      { context: 'crm', route: 'clearCache' },
      { callId: 'r-del', signal },
    );
    expect(delPrompt.tone).toBe('danger');

    // Precheck handles manifest fetch failure cleanly
    stubFetch(() => new Response(null, { status: 500 }));
    const failingTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary'],
      },
    });
    expect(
      await failingTools.find(t => t.name === 'wow_service_route')!.precheck!({
        context: 'crm',
        route: 'summary',
        pathParams: { day: '2026-12-16' },
      }),
    ).toMatchObject({ allowed: false });
  });

  it('isolates confirmation snapshots by ${turnId}#${callId}, enforces canAccess, and respects allowManifestFetch: false', async () => {
    let clock = 50_000;
    const { requests } = stubFetch(req => {
      if (req.method === 'POST' && req.url.endsWith('/crm/customer')) {
        return jsonResponse(
          okCommandResult({
            requestId: req.headers.get(WowHeaders.REQUEST_ID) ?? 'req',
          }),
        );
      }
      if (req.url.includes('/crm/summaries/')) {
        return jsonResponse({ total: 7 });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      now: () => clock,
      canAccess: subject => {
        if (subject.kind === 'command') {
          return subject.name !== 'crm.customer.UpdateCustomer';
        }
        if (subject.kind === 'route') {
          return subject.name !== 'exportNotes';
        }
        return true;
      },
      commandPolicy: {
        enabled: true,
        allowedCommands: [
          'crm.customer.CreateCustomer',
          'crm.customer.UpdateCustomer',
        ],
      },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary', 'crm:exportNotes'],
      },
    });
    const cmd = tools.find(t => t.name === 'wow_command_execute')!;
    const routeTool = tools.find(t => t.name === 'wow_service_route')!;
    const signal = new AbortController().signal;

    // Cross-turn same callId isolation on wow_command_execute
    const argsTurn1 = {
      command: 'crm.customer.CreateCustomer',
      body: { name: 'Alpha', tier: 'pro' },
    };
    const argsTurn2 = {
      command: 'crm.customer.CreateCustomer',
      body: { name: 'Beta', tier: 'enterprise' },
    };
    await cmd.confirmation!(argsTurn1, {
      turnId: 'turn-1',
      callId: 'shared-call',
      signal,
    });
    await cmd.confirmation!(argsTurn2, {
      turnId: 'turn-2',
      callId: 'shared-call',
      signal,
    });
    clock += 10;
    expect(
      await cmd.execute(argsTurn1, {
        turnId: 'turn-1',
        callId: 'shared-call',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, mode: 'executed' });
    expect(
      await cmd.execute(argsTurn2, {
        turnId: 'turn-2',
        callId: 'shared-call',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, mode: 'executed' });

    // Cross-turn same callId isolation on wow_service_route
    const routeTurn1 = {
      context: 'crm',
      route: 'summary',
      pathParams: { day: '2026-12-15' },
    };
    const routeTurn2 = {
      context: 'crm',
      route: 'summary',
      pathParams: { day: '2026-12-16' },
    };
    await routeTool.confirmation!(routeTurn1, {
      turnId: 'turn-1',
      callId: 'shared-route-call',
      signal,
    });
    await routeTool.confirmation!(routeTurn2, {
      turnId: 'turn-2',
      callId: 'shared-route-call',
      signal,
    });
    clock += 10;
    expect(
      await routeTool.execute(routeTurn1, {
        turnId: 'turn-1',
        callId: 'shared-route-call',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, route: 'summary' });
    expect(
      await routeTool.execute(routeTurn2, {
        turnId: 'turn-2',
        callId: 'shared-route-call',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, route: 'summary' });

    // canAccess denies unauthorized command and route in precheck & execute with zero HTTP calls
    const countBeforeDenied = requests.length;
    expect(
      await cmd.precheck!({
        command: 'crm.customer.UpdateCustomer',
        aggregateId: 'cust-1',
        body: { name: 'Blocked' },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await cmd.execute(
        {
          command: 'crm.customer.UpdateCustomer',
          aggregateId: 'cust-1',
          body: { name: 'Blocked' },
        },
        { signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(
      await routeTool.precheck!({
        context: 'crm',
        route: 'exportNotes',
        query: { format: 'csv' },
      }),
    ).toMatchObject({ allowed: false });
    expect(
      await routeTool.execute(
        {
          context: 'crm',
          route: 'exportNotes',
          query: { format: 'csv' },
        },
        { signal, confirmedAt: clock },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(requests.length).toBe(countBeforeDenied);

    // allowManifestFetch: false without static manifest returns disabled with zero HTTP calls
    const disabledTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), allowManifestFetch: false } },
      defaultService: 'crm',
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.CreateCustomer'],
      },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary'],
      },
    });
    const disabledCmd = disabledTools.find(
      t => t.name === 'wow_command_execute',
    )!;
    const disabledRoute = disabledTools.find(
      t => t.name === 'wow_service_route',
    )!;
    expect(
      await disabledCmd.execute(argsTurn1, { signal, confirmedAt: clock }),
    ).toMatchObject({ ok: false, code: 'disabled' });
    expect(
      await disabledRoute.execute(routeTurn1, { signal, confirmedAt: clock }),
    ).toMatchObject({ ok: false, code: 'disabled' });
    expect(requests.length).toBe(countBeforeDenied);
  });
});
