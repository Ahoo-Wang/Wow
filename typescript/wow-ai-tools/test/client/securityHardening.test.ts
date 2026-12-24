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
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { SensitivityLevel } from '@ahoo-wang/wow-client/dsl';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { WowHeaders } from '@ahoo-wang/wow-client';
import type { Manifest } from '@ahoo-wang/wow-client';
import {
  createWowCatalogProvider,
  createWowClientTools,
} from '../../src/client.js';
import { createCatalogDiscoverTool } from '../../src/client/catalog.js';
import {
  buildFieldLookup,
  checkAggregatableField,
  validateFilterExpression,
  validateProjection,
} from '../../src/client/descriptorValidation.js';
import { REDACTED_VALUE } from '../../src/client/redact.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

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
    results: { created: true },
    derived: [],
    signalTime: 1000,
    ...overrides,
  };
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('wow_command_execute policy.canExecute enforcement (#9663 #1)', () => {
  it('enforces policy.canExecute in confirmation() and execute(), preventing TOCTOU and direct execute bypasses', async () => {
    let clock = 1_000;
    const { requests } = stubFetch(req =>
      jsonResponse(
        okCommandResult({
          requestId: req.headers.get(WowHeaders.REQUEST_ID) ?? 'req',
        }),
      ),
    );

    let mode:
      | 'allow_obj'
      | 'allow_bool'
      | 'deny_reason'
      | 'deny_default'
      | 'deny_bool'
      | 'throw'
      | 'abort' = 'deny_reason';

    const canExecute = vi.fn(async () => {
      if (mode === 'allow_obj') return { allowed: true };
      if (mode === 'allow_bool') return true;
      if (mode === 'deny_reason') {
        return { allowed: false, reason: 'Quota exhausted' };
      }
      if (mode === 'deny_default') return { allowed: false };
      if (mode === 'deny_bool') return false;
      if (mode === 'abort') throw new DOMException('Aborted', 'AbortError');
      throw new Error('Policy service unreachable');
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      now: () => clock,
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.CreateCustomer'],
        canExecute,
      },
    });
    const cmd = tools.find(t => t.name === 'wow_command_execute')!;
    const signal = new AbortController().signal;
    const args = {
      command: 'crm.customer.CreateCustomer',
      body: { name: 'Alice', tier: 'pro' },
    };

    // 1. confirmation() fails closed when canExecute denies with reason, default, bool false, or throws
    mode = 'deny_reason';
    const deniedPrompt = await cmd.confirmation!(args, {
      callId: 'c-deny-1',
      signal,
    });
    expect(deniedPrompt.tone).toBe('danger');
    expect(deniedPrompt.lines[0].value).toBe('Quota exhausted');

    mode = 'deny_default';
    const defaultDenyPrompt = await cmd.confirmation!(args, {
      callId: 'c-deny-2',
      signal,
    });
    expect(defaultDenyPrompt.tone).toBe('danger');
    expect(defaultDenyPrompt.lines[0].value).toContain('forbidden by policy');

    mode = 'deny_bool';
    const boolDenyPrompt = await cmd.confirmation!(args, {
      callId: 'c-deny-3',
      signal,
    });
    expect(boolDenyPrompt.tone).toBe('danger');

    mode = 'throw';
    const throwPrompt = await cmd.confirmation!(args, {
      callId: 'c-deny-4',
      signal,
    });
    expect(throwPrompt.tone).toBe('danger');
    expect(throwPrompt.lines[0].value).toContain('Policy service unreachable');

    // No snapshot was stored by denied confirmation() calls
    mode = 'allow_bool';
    expect(
      await cmd.execute(args, {
        callId: 'c-deny-1',
        signal,
        confirmedAt: clock + 10,
      }),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });
    expect(requests).toHaveLength(0);

    // 2. Direct execute() bypass without precheck/confirmation still fails closed with forbidden
    mode = 'deny_reason';
    expect(
      await cmd.execute(args, {
        callId: 'c-direct-1',
        signal,
        confirmedAt: clock + 10,
      }),
    ).toMatchObject({
      ok: false,
      code: 'forbidden',
      message: 'Quota exhausted',
    });

    mode = 'deny_default';
    expect(
      await cmd.execute(args, {
        callId: 'c-direct-2',
        signal,
        confirmedAt: clock + 10,
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });

    mode = 'throw';
    expect(
      await cmd.execute(args, {
        callId: 'c-direct-3',
        signal,
        confirmedAt: clock + 10,
      }),
    ).toMatchObject({
      ok: false,
      code: 'forbidden',
      message: 'Policy service unreachable',
    });

    const abortController = new AbortController();
    abortController.abort();
    mode = 'abort';
    expect(
      await cmd.execute(args, {
        callId: 'c-direct-abort',
        signal: abortController.signal,
        confirmedAt: clock + 10,
      }),
    ).toMatchObject({ ok: false, code: 'aborted' });

    // 3. TOCTOU revocation between confirmation() and execute()
    mode = 'allow_obj';
    const okPrompt = await cmd.confirmation!(args, {
      callId: 'c-toctou',
      signal,
    });
    expect(okPrompt.allowLabel).toBe('Execute');

    // Permission revoked before execute()
    mode = 'deny_bool';
    clock += 10;
    expect(
      await cmd.execute(args, {
        callId: 'c-toctou',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(requests).toHaveLength(0);

    // Snapshot was consumed on revocation, so later replay cannot succeed
    mode = 'allow_bool';
    expect(
      await cmd.execute(args, {
        callId: 'c-toctou',
        signal,
        confirmedAt: clock + 5,
      }),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });
    expect(requests).toHaveLength(0);

    // 4. Full happy path with boolean true decision
    expect(await cmd.precheck!(args)).toEqual({ allowed: true });
    await cmd.confirmation!(args, { callId: 'c-ok', signal });
    clock += 10;
    expect(
      await cmd.execute(args, {
        callId: 'c-ok',
        signal,
        confirmedAt: clock,
      }),
    ).toMatchObject({ ok: true, mode: 'executed' });
    expect(requests).toHaveLength(1);
  });
});

describe('descriptorValidation security fixes (#9663 #3 & #4)', () => {
  it('blocks maskedColumns in checkAggregatableField and wow_aggregate (canonical, alias, and scoped)', async () => {
    const descriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.bankAccount',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          filter: { operators: ['eq'] },
          sort: { paged: false, cursor: false },
          aggregate: {
            groups: ['terms'],
            missingKey: false,
            functions: [],
            distinctCount: true,
            percentile: false,
            any: true,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
          aliases: ['bankAccount'],
        },
        {
          path: 'state.iban',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          filter: { operators: ['eq'] },
          sort: { paged: false, cursor: false },
          aliases: ['ibanAlias'],
        },
      ],
      access: {
        scoped: true,
        maskedColumns: [
          'state.taxId',
          'state.bankAccount',
          'ibanAlias',
          'state.items.secretTax',
        ],
      },
    };
    const lookup = buildFieldLookup(descriptor);

    // Undeclared masked column
    expect(checkAggregatableField('state.taxId', lookup)).toContain('masked');
    // Declared masked column via canonical path and alias
    expect(checkAggregatableField('state.bankAccount', lookup)).toContain(
      'masked',
    );
    expect(checkAggregatableField('bankAccount', lookup)).toContain('masked');
    // Masked via alias, accessed via canonical path
    expect(checkAggregatableField('state.iban', lookup)).toContain('masked');
    // Scoped element masked column
    expect(
      checkAggregatableField('secretTax', lookup, 'state.items'),
    ).toContain('masked');
    // Unmasked field still allowed (also cover descriptor with undefined access)
    expect(checkAggregatableField('state.status', lookup)).toBeUndefined();
    const noAccessLookup = buildFieldLookup({
      ...TEST_DESCRIPTOR,
      access: undefined,
    });
    expect(
      checkAggregatableField('state.status', noAccessLookup),
    ).toBeUndefined();

    // End-to-end wow_aggregate rejects aliased aggregation on masked column
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/snapshot/query')) {
        return jsonResponse(descriptor);
      }
      return new Response(null, { status: 404 });
    });
    const agg = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_aggregate')!;
    const res = await agg.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        groupBy: [{ type: 'terms', field: 'state.taxId', alias: 'g0' }],
        metrics: [{ type: 'count', alias: 'total' }],
      },
      { signal: new AbortController().signal },
    );
    expect(res).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(String((res as Record<string, unknown>).message)).toContain(
      'masked',
    );
  });

  it('rejects all operators on non-filterable fields (operators: []), confidential SEARCH fields, and empty-after-strip projections', () => {
    const descriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.blob',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          filter: { operators: [] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
        {
          path: 'state.confidentialComparable',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: true,
            aggregatable: false,
          },
          filter: { operators: ['eq'] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
      ],
    };
    const lookup = buildFieldLookup(descriptor);

    // 1. Empty operators: [] rejects filtering
    const emptyOpIssues = validateFilterExpression(
      { op: FilterOperator.EQ, field: 'state.blob', value: 'x' },
      descriptor,
      lookup,
    );
    expect(emptyOpIssues).toHaveLength(1);
    expect(emptyOpIssues[0]).toContain('does not support filtering');

    // 2. SEARCH rejects CONFIDENTIAL even when comparable: true
    const searchIssues = validateFilterExpression(
      {
        op: FilterOperator.SEARCH,
        query: 'alice',
        fields: ['state.confidentialComparable'],
      },
      descriptor,
      lookup,
    );
    expect(searchIssues).toHaveLength(1);
    expect(searchIssues[0]).toContain('cannot be searched');

    // 3. validateProjection rejects when stripping confidential fields leaves include empty
    const onlyConf = validateProjection({ include: ['state.ssn'] }, lookup);
    expect(onlyConf.ok).toBe(false);

    const onlyConfWithExclude = validateProjection(
      { include: ['state.ssn'], exclude: ['state.name'] },
      lookup,
    );
    expect(onlyConfWithExclude.ok).toBe(false);

    // Mixed confidential + public still strips confidential and keeps public
    expect(
      validateProjection({ include: ['state.name', 'state.ssn'] }, lookup),
    ).toEqual({
      ok: true,
      projection: { include: ['state.name'] },
    });

    // Explicitly empty include (no confidential fields stripped) stays valid
    expect(validateProjection({ include: [] }, lookup)).toEqual({
      ok: true,
      projection: undefined,
    });
  });
});

describe('wow_query(mode: "trace") event-payload redaction & includeState (#9663 #5, #9667 #3)', () => {
  it('redacts events[].body and body[].body confidential fields and defaults to concise timelines (includeState: false)', async () => {
    const eventsDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      model: 'events',
      fields: [
        {
          path: 'events.body.iban',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregatable: false,
          },
          filter: { operators: [] },
          sort: { paged: false, cursor: false },
          aliases: ['wirePin'],
        },
        {
          path: 'body.body.cardNumber',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregatable: false,
          },
          filter: { operators: [] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
      ],
      access: { scoped: true, maskedColumns: [] },
    };

    const commits = Array.from({ length: 20 }, (_, i) => ({
      aggregateId: 'c1',
      tenantId: 't1',
      version: i + 1,
      commitTime: 1_700_000_000_000 + i * 1000,
      commandId: `cmd-${i + 1}`,
      requestId: `req-${i + 1}`,
      commandType: 'crm.customer.UpdateCustomer',
      ownerId: 'u1',
      spaceId: null,
      operator: null,
      access: {},
      deleted: false,
      state: {
        name: `Alice-${i + 1}`,
        ssn: `ssn-${i + 1}`,
        taxId: `tax-${i + 1}`,
        notes: 'X'.repeat(2_000),
      },
      events: [
        {
          name: 'CustomerUpdated',
          revision: 1,
          body: {
            name: `Alice-${i + 1}`,
            ssn: `ev-ssn-${i + 1}`,
            taxId: `ev-tax-${i + 1}`,
            iban: `ev-iban-${i + 1}`,
            wirePin: `ev-pin-${i + 1}`,
            cardNumber: `ev-card-${i + 1}`,
          },
        },
      ],
      body: [
        {
          name: 'CustomerUpdated',
          body: {
            name: `Alice-${i + 1}`,
            ssn: `legacy-ssn-${i + 1}`,
            iban: `legacy-iban-${i + 1}`,
            cardNumber: `legacy-card-${i + 1}`,
          },
        },
      ],
    }));

    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/snapshot/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (req.method === 'GET' && req.url.endsWith('/events/query')) {
        return jsonResponse(eventsDescriptor);
      }
      if (req.method === 'GET' && req.url.includes('/state/trace')) {
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'c1',
          },
          next: null,
          commits,
        });
      }
      return new Response(null, { status: 404 });
    });

    const query = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };
    const signal = new AbortController().signal;

    // 1. Default trace omits state -> all 20 commits fit cleanly within 24 KB budget
    const concise = (await query.execute(
      { target, mode: 'trace', aggregateId: 'c1' },
      { signal },
    )) as Record<string, unknown>;
    expect(concise.ok).toBe(true);
    expect(concise.outputTruncated).toBe(false);
    const conciseData = concise.data as {
      includeState: boolean;
      commitCount: number;
      commits: Array<Record<string, unknown>>;
    };
    expect(conciseData.includeState).toBe(false);
    expect(conciseData.commits).toHaveLength(20);
    expect(conciseData.commits[0]).not.toHaveProperty('state');
    expect(conciseData.commits[0].version).toBe(1);
    expect(conciseData.commits[0].commandType).toBe(
      'crm.customer.UpdateCustomer',
    );
    expect(conciseData.commits[0].commitTime).toBe(1_700_000_000_000);

    // Event bodies (both events[].body and body[].body) are fully redacted!
    const evBody = (
      conciseData.commits[0].events as Array<Record<string, unknown>>
    )[0].body as Record<string, unknown>;
    expect(evBody).toEqual({
      name: 'Alice-1',
      ssn: REDACTED_VALUE,
      taxId: REDACTED_VALUE,
      iban: REDACTED_VALUE,
      wirePin: REDACTED_VALUE,
      cardNumber: REDACTED_VALUE,
    });
    const legacyBody = (
      conciseData.commits[0].body as Array<Record<string, unknown>>
    )[0].body as Record<string, unknown>;
    expect(legacyBody).toEqual({
      name: 'Alice-1',
      ssn: REDACTED_VALUE,
      iban: REDACTED_VALUE,
      cardNumber: REDACTED_VALUE,
    });

    // 2. top-level includeState: true includes redacted state and triggers budget truncation on 20 huge commits
    const withState = (await query.execute(
      {
        target,
        mode: 'trace',
        aggregateId: 'c1',
        includeState: true,
      },
      { signal },
    )) as Record<string, unknown>;
    expect(withState.ok).toBe(true);
    expect(withState.outputTruncated).toBe(true);
    const fullData = withState.data as {
      includeState: boolean;
      commits: Array<Record<string, Record<string, unknown>>>;
    };
    expect(fullData.includeState).toBe(true);
    expect(fullData.commits.length).toBeLessThan(20);
    expect(fullData.commits[0].state.ssn).toBe(REDACTED_VALUE);
    expect(fullData.commits[0].state.taxId).toBe(REDACTED_VALUE);
  });

  it('handles trace when neither descriptor declares confidential fields and non-object commit entries gracefully', async () => {
    const cleanDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: TEST_DESCRIPTOR.fields.filter(f => f.sensitivity === undefined),
      access: { scoped: false, maskedColumns: [] },
    };
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/snapshot/query')) {
        return jsonResponse(cleanDescriptor);
      }
      if (req.method === 'GET' && req.url.endsWith('/events/query')) {
        return new Response(null, { status: 404 });
      }
      if (req.method === 'GET' && req.url.includes('/state/trace')) {
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'c1',
          },
          next: null,
          commits: ['raw-entry'],
        });
      }
      return new Response(null, { status: 404 });
    });

    const query = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const res = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        mode: 'trace',
        aggregateId: 'c1',
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(res.ok).toBe(true);
    expect((res.data as Record<string, unknown>).commits).toEqual([
      'raw-entry',
    ]);

    // Snapshot descriptor 404 while events descriptor declares confidential field
    const eventsOnlyDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      model: 'events',
      fields: [
        {
          path: 'events.body.iban',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregatable: false,
          },
          filter: { operators: [] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
      ],
      access: undefined,
    };
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/snapshot/query')) {
        return new Response(null, { status: 404 });
      }
      if (req.method === 'GET' && req.url.endsWith('/events/query')) {
        return jsonResponse(eventsOnlyDescriptor);
      }
      if (req.method === 'GET' && req.url.includes('/state/trace')) {
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'c1',
          },
          next: null,
          commits: [
            {
              aggregateId: 'c1',
              tenantId: 't1',
              version: 1,
              commitTime: 1000,
              commandId: 'cmd-1',
              requestId: 'req-1',
              commandType: 'crm.customer.Create',
              ownerId: null,
              spaceId: null,
              operator: null,
              access: {},
              deleted: false,
              state: {},
              events: [
                {
                  name: 'Created',
                  revision: 1,
                  body: { iban: 'DE89-SECRET', note: 'ok' },
                },
              ],
            },
          ],
        });
      }
      return new Response(null, { status: 404 });
    });
    const eventsOnlyQuery = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const eventsOnlyRes = (await eventsOnlyQuery.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        mode: 'trace',
        aggregateId: 'c1',
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(eventsOnlyRes.ok).toBe(true);
    const evOnlyCommits = (eventsOnlyRes.data as Record<string, unknown>)
      .commits as Array<{ events: Array<{ body: Record<string, unknown> }> }>;
    expect(evOnlyCommits[0].events[0].body).toEqual({
      iban: REDACTED_VALUE,
      note: 'ok',
    });
  });
});

describe('wow-client catalog.ts schema traversal, describeCommand budget & routes alias (#9664 #5)', () => {
  it('traverses items, tuple items, and oneOf/anyOf/allOf unions in exactNumberPathsFromSchema and budgets describeCommand', async () => {
    const richManifest: Manifest = {
      ...TEST_MANIFEST,
      contexts: [
        {
          ...TEST_MANIFEST.contexts[0],
          aggregates: [
            {
              ...TEST_MANIFEST.contexts[0].aggregates[0],
              commands: [
                {
                  name: 'SubmitOrder',
                  aliases: [],
                  schema: '#/$defs/SubmitOrder',
                  creation: 'create',
                  routes: [{ method: 'POST', path: '/crm/order' }],
                  description: 'Submit complex order with arrays and unions',
                },
                {
                  name: 'BatchAmounts',
                  aliases: [],
                  schema: '#/$defs/RootArraySchema',
                  creation: 'create',
                  routes: [{ method: 'POST', path: '/crm/order/batch' }],
                },
              ],
            },
          ],
        },
      ],
      $defs: {
        ...TEST_MANIFEST.$defs,
        RootArraySchema: {
          type: 'array',
          items: { type: 'number', format: 'decimal' },
        },
        SubmitOrder: {
          type: 'object',
          properties: {
            lines: {
              type: 'array',
              items: {
                type: 'object',
                properties: {
                  sku: { type: 'string' },
                  unitPrice: { type: 'number', format: 'decimal' },
                },
              },
            },
            amounts: {
              type: 'array',
              items: { type: 'integer', format: 'int64' },
            },
            pair: {
              type: 'array',
              prefixItems: [
                { type: 'string' },
                { type: 'integer', format: 'bigint' },
              ],
            },
            discount: {
              oneOf: [{ type: 'number', format: 'decimal' }, { type: 'null' }],
            },
            payment: {
              anyOf: [
                {
                  type: 'object',
                  properties: {
                    total: { type: 'number', format: 'decimal' },
                  },
                },
                {
                  type: 'object',
                  properties: {
                    total: { type: 'number', format: 'decimal' },
                    fee: { type: 'integer', format: 'int64' },
                  },
                },
              ],
            },
            extra: {
              allOf: [
                {
                  type: 'object',
                  properties: {
                    auditSeq: { type: 'integer', format: 'int64' },
                  },
                },
              ],
            },
            largeNote: {
              type: 'string',
              description: 'D'.repeat(2_000),
            },
          },
        },
      },
    };

    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: richManifest } },
      defaultService: 'crm',
    });

    const desc = await provider.describeCommand({
      command: 'crm.customer.SubmitOrder',
    });
    expect(desc.ok).toBe(true);
    expect(desc.outputTruncated).toBe(false);
    expect(desc.exactNumberFields).toEqual([
      'lines[].unitPrice',
      'amounts[]',
      'pair[1]',
      'discount',
      'payment.total',
      'payment.fee',
      'extra.auditSeq',
    ]);

    const batchDesc = await provider.describeCommand({
      command: 'crm.customer.BatchAmounts',
    });
    expect(batchDesc.ok).toBe(true);
    expect(batchDesc.exactNumberFields).toEqual(['[]']);

    // Tight maxOutputBytes truncates describeCommand schema safely
    const tightProvider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher(), manifest: richManifest } },
      defaultService: 'crm',
      maxOutputBytes: 900,
    });
    const truncated = await tightProvider.describeCommand({
      command: 'crm.customer.SubmitOrder',
    });
    expect(truncated.ok).toBe(true);
    expect(truncated.outputTruncated).toBe(true);
    expect(typeof truncated.schema).toBe('string');
    expect(String(truncated.schema).endsWith('...')).toBe(true);
    expect(truncated.exactNumberFields).toEqual(desc.exactNumberFields);

    // catalog_discover accepts "routes" and rejects removed "list_routes"
    const discover = createCatalogDiscoverTool(provider);
    const signal = new AbortController().signal;
    const byRoutes = await discover.execute(
      { action: 'routes', context: 'crm' },
      { signal },
    );
    expect(byRoutes).toMatchObject({ ok: true });
    const byListRoutes = await discover.execute(
      { action: 'list_routes', context: 'crm' },
      { signal },
    );
    expect(byListRoutes).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
    });
  });
});
