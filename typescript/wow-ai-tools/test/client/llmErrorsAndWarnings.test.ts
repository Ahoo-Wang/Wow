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
import {
  FilterOperator,
  SensitivityLevel,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { createWowClientTools } from '../../src/client.js';
import {
  buildFilterValidationFeedback,
  sampleFilterableFields,
  sampleProjectableFields,
  sampleSortableFields,
} from '../../src/client/descriptorValidation.js';
import {
  buildQueryWarnings,
  containsRedactedMarker,
  enrichClientError,
  formatAllowedOperators,
  formatBoundedList,
  suggestClosestNames,
} from '../../src/client/errorHints.js';
import { REDACTED_VALUE } from '../../src/client/redact.js';
import { toolError } from '../../src/client/serviceRegistry.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

function problemJson(status: number, code: string, detail: string): Response {
  return new Response(
    JSON.stringify({
      type: `https://wow.ahoo.me/errors/${code}`,
      title: code,
      status,
      code,
      detail,
    }),
    {
      status,
      headers: { 'content-type': 'application/problem+json' },
    },
  );
}

describe('wow-client tools LLM error hints & structured warnings', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('suggestClosestNames ranks exact, leaf, substring, edit-distance, and fallback matches', () => {
    expect(suggestClosestNames('status', [])).toEqual([]);
    expect(suggestClosestNames('status', ['a'], 0)).toEqual([]);
    expect(suggestClosestNames('---', ['a', 'b', 'c'], 2)).toEqual(['a', 'b']);

    const ranked = suggestClosestNames(
      'state.statu',
      [
        'aggregateId',
        'state.createdAt',
        'state.status',
        'state.statusCode',
        'state.name',
      ],
      3,
    );
    expect(ranked).toContain('state.status');
    expect(ranked).toContain('state.statusCode');
    const editMatch = suggestClosestNames(
      'state.statuz',
      ['aggregateId', 'state.createdAt', 'state.status', 'state.name'],
      2,
    );
    expect(editMatch[0]).toBe('state.status');

    const exactLeaf = suggestClosestNames(
      'name',
      ['state.amount', 'state.name', 'state.fullName'],
      3,
    );
    expect(exactLeaf[0]).toBe('state.name');
    expect(exactLeaf[1]).toBe('state.fullName');

    expect(formatBoundedList(['a', 'b', 'c'], 2)).toBe('a, b (+1 more)');
    expect(formatBoundedList(['a', 'b'], 2)).toBe('a, b');

    const manyOps = Array.from({ length: 25 }, (_, i) => `op-${i}`);
    expect(formatAllowedOperators(manyOps)).toContain('(+5 more)');
  });

  it('enrichClientError produces 1-step self-correction hints for HTTP 404/400/401/403/409/rejected', () => {
    // Aborted errors stay untouched
    const aborted = toolError('aborted', 'The operation was cancelled.');
    expect(enrichClientError(aborted)).toBe(aborted);

    // 404 / No route
    const notFound = enrichClientError(
      toolError('not_found', 'No route for GET /crm/customers', {
        details: { status: 404 },
      }),
    );
    expect(notFound.hints?.[0]).toContain('catalog_discover(action: "list")');

    // Local target check (availableTargets in details) skips generic 404 hint
    const localMissing = enrichClientError(
      toolError('not_found', 'Missing local model', {
        details: { status: 404, availableTargets: [] },
      }),
    );
    expect(localMissing.hints).toBeUndefined();

    // 400 Unknown logical field with and without descriptor
    const unknownFieldWithDesc = enrichClientError(
      toolError('validation_failed', 'Unknown logical field [state.statuz]', {
        details: { status: 400 },
      }),
      { descriptor: TEST_DESCRIPTOR },
    );
    expect(unknownFieldWithDesc.hints?.[0]).toContain('model_descriptor');
    expect(unknownFieldWithDesc.hints?.[0]).toContain('state.status');

    const unknownFieldNoDesc = enrichClientError(
      toolError('validation_failed', 'Unknown logical field [foo.bar]', {
        details: { status: 400 },
      }),
    );
    expect(unknownFieldNoDesc.hints?.[0]).toContain('Field "foo.bar"');

    // 400 Unknown property (bracket and quoted) with and without command
    const unknownPropBracket = enrichClientError(
      toolError('validation_failed', 'Unknown property [aggregations]', {
        details: { status: 400 },
      }),
    );
    expect(unknownPropBracket.hints?.[0]).toContain('"aggregations"');

    const unknownPropQuoted = enrichClientError(
      toolError('validation_failed', 'Unknown property "extraKey"', {
        details: { status: 400 },
      }),
      { command: 'crm.customer.CreateCustomer' },
    );
    expect(unknownPropQuoted.hints?.[0]).toContain('command_schema');
    expect(unknownPropQuoted.hints?.[0]).toContain(
      'crm.customer.CreateCustomer',
    );

    // 401 / 403 / forbidden
    const unauth = enrichClientError(
      toolError('failed', 'Unauthorized', { details: { status: 401 } }),
    );
    expect(unauth.hints?.[0]).toContain('Do not retry');

    const forbidden = enrichClientError(
      toolError('forbidden', 'Forbidden', { details: { status: 403 } }),
    );
    expect(forbidden.hints?.[0]).toContain('lacks permission');

    // 409 / version conflict
    const conflict = enrichClientError(
      toolError('conflict', 'Version conflict on aggregate', {
        details: { status: 409 },
      }),
    );
    expect(conflict.hints?.[0]).toContain('wow_query(mode: "state")');

    // Command rejected
    const rejected = enrichClientError(
      toolError('rejected', 'Order already cancelled'),
    );
    expect(rejected.hints?.[0]).toContain('domain aggregate rejected');

    // Generic 400 validation_failed
    const generic400 = enrichClientError(
      toolError('validation_failed', 'Invalid date format', {
        details: { status: 400 },
      }),
    );
    expect(generic400.hints?.[0]).toContain('catalog_discover');

    // Deduplicates existing hints and leaves generic 500 without extra hints
    const dedup = enrichClientError(
      toolError('conflict', 'Version conflict', {
        hints: [
          'Aggregate version or state conflict detected. Re-read the latest aggregate state/version with wow_query(mode: "state") before retrying.',
        ],
      }),
    );
    expect(dedup.hints).toHaveLength(1);

    const generic500 = enrichClientError(
      toolError('failed', 'Internal failure', { details: { status: 500 } }),
    );
    expect(generic500.hints).toBeUndefined();
  });

  it('buildQueryWarnings & containsRedactedMarker cover all caveat combinations', () => {
    expect(buildQueryWarnings({ outputTruncated: false })).toEqual([]);
    const all = buildQueryWarnings({
      outputTruncated: true,
      exact: false,
      limited: true,
      limit: 20,
      traceOmittedState: true,
      redacted: true,
    });
    expect(all).toHaveLength(5);
    expect(all[0]).toContain('truncated');
    expect(all[1]).toContain('exact: false');
    expect(all[2]).toContain('limit (20)');
    expect(all[3]).toContain('includeState: true');
    expect(all[4]).toContain('[REDACTED]');

    expect(
      buildQueryWarnings({ outputTruncated: false, limited: true })[0],
    ).toContain('default');

    expect(containsRedactedMarker(REDACTED_VALUE, REDACTED_VALUE)).toBe(true);
    expect(
      containsRedactedMarker({ a: [{ b: REDACTED_VALUE }] }, REDACTED_VALUE),
    ).toBe(true);
    expect(containsRedactedMarker({ a: [1, 'ok', null] }, REDACTED_VALUE)).toBe(
      false,
    );
  });

  it('descriptorValidation sample fields and feedback filter out confidential fields', () => {
    const customDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.confidential',
          types: ['string'],
          kind: 'scalar',
          nullable: false,
          project: true,
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregatable: false,
          },
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: true, cursor: true },
          aliases: [],
        },
      ],
    };

    expect(sampleFilterableFields(customDescriptor)).not.toContain(
      'state.confidential',
    );
    expect(sampleSortableFields(customDescriptor, false)).toContain(
      'state.name',
    );
    expect(sampleSortableFields(customDescriptor, true)).toContain(
      'aggregateId',
    );
    expect(sampleProjectableFields(customDescriptor)).not.toContain(
      'state.confidential',
    );

    const feedback = buildFilterValidationFeedback(customDescriptor);
    expect(feedback.sampleFilterableFields).not.toContain('state.confidential');
    expect(feedback.hints[0]).toContain('model_descriptor');

    const emptyDesc: QueryModelDescriptor = { ...TEST_DESCRIPTOR, fields: [] };
    const fallback = buildFilterValidationFeedback(emptyDesc);
    expect(fallback.hints[0]).toContain('model_descriptor');
    expect(fallback.sampleFilterableFields).toBeUndefined();
  });

  it('wow_query returns 1-step hints for backend errors, validation failures, and structured warnings for partial outputs', async () => {
    let modeBehavior:
      | 'ok_paged_approx'
      | 'ok_list_limited'
      | 'ok_trace'
      | 'err_unknown_field'
      | 'err_404'
      | 'err_403' = 'ok_paged_approx';

    stubFetch(req => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (url.pathname.endsWith('/snapshot/query') && req.method === 'POST') {
        const body = req.body as Record<string, unknown>;
        if (body.kind === 'paged') {
          if (modeBehavior === 'err_unknown_field') {
            return problemJson(
              400,
              'wow.query.unknown-field',
              'Unknown logical field [state.statuz]',
            );
          }
          if (modeBehavior === 'err_404') {
            return problemJson(404, 'wow.not-found', 'No route for query');
          }
          if (modeBehavior === 'err_403') {
            return problemJson(403, 'wow.forbidden', 'Access denied');
          }
          return jsonResponse({
            total: 500,
            exact: false,
            list: [
              {
                aggregateId: 'c1',
                state: { name: 'Alice', ssn: '123-45-6789' },
              },
            ],
          });
        }
        if (body.kind === 'list') {
          return jsonResponse({
            limited: true,
            list: [{ aggregateId: 'c1', state: { name: 'Alice' } }],
          });
        }
      }
      if (url.pathname.includes('/state/trace')) {
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'c1',
          },
          next: null,
          commits: [
            {
              version: 1,
              state: { name: 'Alice', ssn: '123' },
              events: [{ name: 'CustomerCreated', body: { name: 'Alice' } }],
            },
          ],
        });
      }
      return new Response(null, { status: 404 });
    });

    const query = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 1. Paged approximate total + redacted confidential field warnings
    const approx = (await query.execute(
      { target, mode: 'paged' },
      { signal },
    )) as Record<string, unknown>;
    expect(approx.ok).toBe(true);
    expect(approx.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('exact: false'),
        expect.stringContaining('[REDACTED]'),
      ]),
    );

    // 2. List limited warning (no redaction)
    const limited = (await query.execute(
      { target, mode: 'list', pagination: { size: 1 } },
      { signal },
    )) as Record<string, unknown>;
    expect(limited.ok).toBe(true);
    expect(limited.warnings).toEqual([
      expect.stringContaining('query limit (1)'),
    ]);

    // 3. Trace with default includeState: false warns that state was omitted
    const trace = (await query.execute(
      { target, mode: 'trace', aggregateId: 'c1' },
      { signal },
    )) as Record<string, unknown>;
    expect(trace.ok).toBe(true);
    expect(trace.warnings).toEqual([
      expect.stringContaining('includeState: true'),
    ]);

    // 4. Confidential filter & sort preflight errors include sample fields & hints
    const badFilter = (await query.execute(
      {
        target,
        mode: 'list',
        filter: { op: FilterOperator.EQ, field: 'state.ssn', value: '123' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badFilter).toMatchObject({
      ok: false,
      code: 'validation_failed',
    });
    expect((badFilter.hints as string[])[0]).toContain('state.status');

    const badSort = (await query.execute(
      {
        target,
        mode: 'cursor',
        sort: [{ field: 'state.ssn', direction: 'asc' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badSort.ok).toBe(false);
    expect((badSort.hints as string[])[0]).toContain('aggregateId');

    const badProj = (await query.execute(
      { target, mode: 'list', projection: { include: ['state.ssn'] } },
      { signal },
    )) as Record<string, unknown>;
    expect(badProj.ok).toBe(false);
    expect((badProj.hints as string[])[0]).toContain('state.name');

    // 6. Backend 400 Unknown logical field suggests closest declared field from cached descriptor
    modeBehavior = 'err_unknown_field';
    const unknownField = (await query.execute(
      { target, mode: 'paged' },
      { signal },
    )) as Record<string, unknown>;
    expect(unknownField.ok).toBe(false);
    expect((unknownField.hints as string[])[0]).toContain('state.status');

    // 7. Backend 404 & 403 carry actionable hints
    modeBehavior = 'err_404';
    const http404 = (await query.execute(
      { target, mode: 'paged' },
      { signal },
    )) as Record<string, unknown>;
    expect((http404.hints as string[])[0]).toContain('catalog_discover');

    modeBehavior = 'err_403';
    const http403 = (await query.execute(
      { target, mode: 'paged' },
      { signal },
    )) as Record<string, unknown>;
    expect((http403.hints as string[])[0]).toContain('Do not retry');
  });

  it('wow_command_execute & catalog_discover emit 1-step hints, closest command names, and warnings', async () => {
    let commandStatus: 'duplicate_redacted' | 'conflict' = 'duplicate_redacted';
    stubFetch(req => {
      const url = new URL(req.url);
      if (url.pathname === '/crm/customer' && req.method === 'POST') {
        if (commandStatus === 'conflict') {
          return problemJson(409, 'wow.version-conflict', 'Version conflict');
        }
        return jsonResponse({
          format: 1,
          commandId: 'cmd-1',
          requestId: req.headers.get('Wow-Request-Id') ?? 'req-1',
          correlationId: 'corr-1',
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'c1',
          },
          hop: { stage: 'committed' },
          function: {
            kind: 'command',
            context: 'crm',
            processor: 'customer',
            name: 'CreateCustomer',
          },
          status: 'succeeded',
          version: 2,
          duplicate: true,
          results: { token: 'secret-tok', ok: true },
          derived: [],
          signalTime: 1000,
        });
      }
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (url.pathname.endsWith('/wow/datasets')) {
        return jsonResponse({ datasets: [] });
      }
      return new Response(null, { status: 404 });
    });

    let clock = 1000;
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      includeCatalogTool: true,
      maxOutputBytes: 420,
      now: () => clock,
      commandPolicy: {
        enabled: true,
        allowedCommands: [
          'crm.customer.CreateCustomer',
          'crm.customer.UpdateCustomer',
        ],
      },
    });
    const cmd = tools.find(t => t.name === 'wow_command_execute')!;
    const catalog = tools.find(t => t.name === 'catalog_discover')!;
    const signal = new AbortController().signal;

    // 1. Unknown command suggests closest allowlisted command
    const missingCmd = (await cmd.execute(
      { command: 'crm.customer.CreateCustomr' },
      { signal, confirmedAt: clock },
    )) as Record<string, unknown>;
    expect(missingCmd.ok).toBe(false);
    expect(missingCmd.code).toBe('not_found');
    expect((missingCmd.hints as string[])[0]).toContain(
      'crm.customer.CreateCustomer',
    );

    // 2. Unknown property in command body lists allowed properties & schema hint
    const badBody = (await cmd.execute(
      {
        command: 'crm.customer.CreateCustomer',
        body: { name: 'Alice', creditLimit: '100', bogusField: 1 },
      },
      { signal, confirmedAt: clock },
    )) as Record<string, unknown>;
    expect(badBody.ok).toBe(false);
    expect(badBody.code).toBe('validation_failed');
    expect(String(badBody.message)).toContain('Allowed properties:');
    expect((badBody.hints as string[])[0]).toContain('command_schema');

    // 3. Not-allowed command lists allowedCommands in hint
    const notAllowed = (await cmd.execute(
      { command: 'crm.customer.PurgeCustomer', aggregateId: 'c1' },
      { signal, confirmedAt: clock },
    )) as Record<string, unknown>;
    expect(notAllowed.ok).toBe(false);
    expect(notAllowed.code).toBe('not_allowed');
    expect((notAllowed.hints as string[])[0]).toContain(
      'crm.customer.CreateCustomer',
    );

    // 4. Executed command with duplicate: true & redacted result emits both warnings
    const validArgs = {
      command: 'crm.customer.CreateCustomer',
      body: { name: 'Alice', tier: 'pro', creditLimit: '100' },
      preferForm: false,
    };
    await cmd.confirmation!(validArgs, { signal, callId: 'c1' });
    clock += 10;
    const execRes = (await cmd.execute(validArgs, {
      signal,
      callId: 'c1',
      confirmedAt: clock,
    })) as Record<string, unknown>;
    expect(execRes.ok).toBe(true);
    expect(execRes.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('duplicate: true'),
        expect.stringContaining('[REDACTED]'),
      ]),
    );

    // 5. Command HTTP 409 version conflict carries state re-read hint
    commandStatus = 'conflict';
    await cmd.confirmation!(validArgs, { signal, callId: 'c2' });
    clock += 10;
    const conflictRes = (await cmd.execute(validArgs, {
      signal,
      callId: 'c2',
      confirmedAt: clock,
    })) as Record<string, unknown>;
    expect(conflictRes.ok).toBe(false);
    expect(conflictRes.code).toBe('conflict');
    expect((conflictRes.hints as string[])[0]).toContain(
      'wow_query(mode: "state")',
    );

    // 6. catalog_discover unknown command suggests closest visible command
    const missingCatalogCmd = (await catalog.execute(
      { action: 'command_schema', command: 'CreateCustomr' },
      { signal },
    )) as Record<string, unknown>;
    expect(missingCatalogCmd.ok).toBe(false);
    expect((missingCatalogCmd.hints as string[])[0]).toContain(
      'crm.customer.CreateCustomer',
    );

    // 7. catalog_discover invalid action / model / command carry 1-step hints
    const badAction = (await catalog.execute(
      { action: 'bogus' },
      { signal },
    )) as Record<string, unknown>;
    expect((badAction.hints as string[])[0]).toContain('model_descriptor');

    const badModel = (await catalog.execute(
      { action: 'model_descriptor' },
      { signal },
    )) as Record<string, unknown>;
    expect((badModel.hints as string[])[0]).toContain('snapshot');

    const badCmdArg = (await catalog.execute(
      { action: 'command_schema', command: '' },
      { signal },
    )) as Record<string, unknown>;
    expect((badCmdArg.hints as string[])[0]).toContain('scope: "commands"');

    // 8. Truncated catalog outputs (list, model_descriptor, command_schema, routes) emit warnings
    const truncList = (await catalog.execute(
      { action: 'list' },
      { signal },
    )) as Record<string, unknown>;
    expect(truncList.outputTruncated).toBe(true);
    expect(truncList.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('truncated')]),
    );

    const truncModel = (await catalog.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(truncModel.outputTruncated).toBe(true);
    expect(truncModel.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('truncated')]),
    );

    const truncSchema = (await catalog.execute(
      { action: 'command_schema', command: 'crm.customer.CreateCustomer' },
      { signal },
    )) as Record<string, unknown>;
    expect(truncSchema.outputTruncated).toBe(true);
    expect(truncSchema.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('truncated')]),
    );

    const truncRoutes = (await catalog.execute(
      { action: 'routes' },
      { signal },
    )) as Record<string, unknown>;
    expect(truncRoutes.outputTruncated).toBe(true);
    expect(truncRoutes.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('truncated')]),
    );
  });

  it('suggestClosestNames boosts same parent-prefix siblings and longest matching dot-prefixes', () => {
    // Prajna real-world scenario: state.items.quantity on a large order aggregate
    const orderFields = [
      'access',
      'access.contactId',
      'access.customerOwnerId',
      'access.draftCreatorId',
      'access.salesOwnerId',
      'aggregateId',
      'deleted',
      'state',
      'state.items',
      'state.status',
      'state.items.skuId.brandName',
      'state.items.totalRealPrice',
      'state.items.effectiveQty',
      'state.items.qty',
      'state.items.commercialInfo.unit',
    ];
    const suggestions = suggestClosestNames(
      'state.items.quantity',
      orderFields,
      6,
    );
    // All state.items.* fields rank ahead of unrelated access.* / state / aggregateId / deleted
    expect(suggestions.slice(0, 5)).toEqual([
      'state.items.commercialInfo.unit',
      'state.items.qty',
      'state.items.effectiveQty',
      'state.items.totalRealPrice',
      'state.items.skuId.brandName',
    ]);
    expect(suggestions.slice(0, 5)).not.toContain('access.contactId');
    expect(suggestions.slice(0, 5)).not.toContain('state');

    // Nested prefix fallback (longest matching dot-prefix wins)
    const nested = suggestClosestNames(
      'state.items.commercial.unitPrice',
      [
        'access.contactId',
        'access.price',
        'state.status',
        'state.items.qty',
        'state.items.commercialInfo.unit',
        'state.items.commercialInfo.unitPrice',
      ],
      6,
    );
    expect(nested[0]).toBe('state.items.commercialInfo.unitPrice');
    expect(nested[1]).toBe('state.items.commercialInfo.unit');
    expect(nested.indexOf('state.items.qty')).toBeLessThan(
      nested.indexOf('state.status'),
    );
    expect(nested.indexOf('state.status')).toBeLessThan(
      nested.indexOf('access.contactId'),
    );

    // Exact full match, exact leaf under parent, exact leaf with partial/no shared parent
    const exactAndLeaf = suggestClosestNames(
      'state.items.qty',
      ['other.qty', 'state.qty', 'state.items.nested.qty', 'state.items.QTY'],
      4,
    );
    expect(exactAndLeaf).toEqual([
      'state.items.QTY',
      'state.items.nested.qty',
      'state.qty',
      'other.qty',
    ]);
  });

  it('enrichClientError provides actionable 1-step hints for element-scope-required violations and messages', async () => {
    const elemDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      elements: [
        { path: 'state.items', filter: true, aggregate: true },
        { path: 'state.order', filter: true, aggregate: false },
        { path: 'state.order.lines', filter: true, aggregate: true },
      ],
    };

    // 1. Violation code element-scope-required with descriptor match
    const fromViolation = enrichClientError(
      toolError(
        'validation_failed',
        "Field [state.items.skuId.brandName] requires its declared element scope: reach it through ELEMENT_MATCH in a filter, or expand it with the aggregation's elements.",
        {
          details: {
            status: 400,
            violations: [
              null,
              {
                path: 'state.items.skuId.brandName',
                code: 'element-scope-required',
                message:
                  'Field [state.items.skuId.brandName] requires its declared element scope.',
              },
            ],
          },
        },
      ),
      { descriptor: elemDescriptor },
    );
    expect(fromViolation.hints?.[0]).toBe(
      'Add elements: [{ "path": "state.items" }] to wow_aggregate and use relative field names (e.g. "skuId.brandName") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).',
    );

    // 2. Longest matching nested element wins
    const nestedElem = enrichClientError(
      toolError('validation_failed', 'element-scope-required', {
        details: {
          status: 400,
          violations: [
            {
              path: 'state.order.lines.sku',
              code: 'element-scope-required',
              message: 'element-scope-required',
            },
          ],
        },
      }),
      { descriptor: elemDescriptor },
    );
    expect(nestedElem.hints?.[0]).toBe(
      'Add elements: [{ "path": "state.order.lines" }] to wow_aggregate and use relative field names (e.g. "sku") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).',
    );

    // 3. Heuristic derivation without descriptor: state.<array>.<rest> and <root>.<rest>
    const heuristicState = enrichClientError(
      toolError(
        'validation_failed',
        "Field [state.items.skuId.brandName] requires its declared element scope: reach it through ELEMENT_MATCH in a filter, or expand it with the aggregation's elements.",
        { details: { status: 400 } },
      ),
    );
    expect(heuristicState.hints?.[0]).toBe(
      'Add elements: [{ "path": "state.items" }] to wow_aggregate and use relative field names (e.g. "skuId.brandName") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).',
    );

    const heuristicEvents = enrichClientError(
      toolError(
        'validation_failed',
        "Field [events.name] requires its declared element scope: reach it through ELEMENT_MATCH in a filter, or expand it with the aggregation's elements.",
        { details: { status: 400 } },
      ),
    );
    expect(heuristicEvents.hints?.[0]).toBe(
      'Add elements: [{ "path": "events" }] to wow_aggregate and use relative field names (e.g. "name") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).',
    );

    // 4. Fallback when violation path is blank or single-segment, or message mentions element-scope-required without path
    const blankViolationPath = enrichClientError(
      toolError('validation_failed', 'element-scope-required', {
        details: {
          status: 400,
          violations: [
            {
              path: '   ',
              code: 'element-scope-required',
              message: 'element-scope-required',
            },
          ],
        },
      }),
      {
        descriptor: {
          ...TEST_DESCRIPTOR,
          elements: [{ path: 'state.lines', filter: true, aggregate: false }],
        },
      },
    );
    expect(blankViolationPath.hints?.[0]).toBe(
      'Add elements: [{ "path": "state.lines" }] to wow_aggregate and use relative field names (e.g. "skuId.brandName") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).',
    );

    const noDescNoField = enrichClientError(
      toolError(
        'validation_failed',
        'Validation failed: element-scope-required',
        {
          details: {
            status: 400,
            violations: [
              {
                path: 'items',
                code: 'element-scope-required',
                message: 'element-scope-required',
              },
            ],
          },
        },
      ),
    );
    expect(noDescNoField.hints?.[0]).toBe(
      'Add elements: [{ "path": "<arrayPath>" }] to wow_aggregate and use relative field names (e.g. "skuId.brandName") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).',
    );

    // 5. End-to-end wow_aggregate receiving 400 problem+json with element-scope-required violation
    stubFetch(req => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(elemDescriptor);
      }
      return new Response(
        JSON.stringify({
          type: 'urn:wow:error:wow.query.invalid',
          title: 'Invalid query',
          status: 400,
          code: 'wow.query.invalid',
          detail: 'Query validation failed',
          violations: [
            {
              path: 'state.items.skuId.brandName',
              code: 'element-scope-required',
              message:
                "Field [state.items.skuId.brandName] requires its declared element scope: reach it through ELEMENT_MATCH in a filter, or expand it with the aggregation's elements.",
            },
          ],
        }),
        {
          status: 400,
          headers: { 'content-type': 'application/problem+json' },
        },
      );
    });
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const aggTool = tools.find(t => t.name === 'wow_aggregate')!;
    const aggRes = (await aggTool.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        groupBy: [
          {
            type: 'terms',
            field: 'state.items.skuId.brandName',
            alias: 'brand',
          },
        ],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(aggRes.ok).toBe(false);
    expect(aggRes.code).toBe('validation_failed');
    expect((aggRes.hints as string[])[0]).toBe(
      'Add elements: [{ "path": "state.items" }] to wow_aggregate and use relative field names (e.g. "skuId.brandName") inside groupBy/metrics/elements[].filter (or use scope: "root" on groupBy for root fields).',
    );
  });

  it('enrichClientError covers backend .time, .predicate, metric scope, numeric, and sort-alias 400s', () => {
    const timeErr = enrichClientError(
      toolError(
        'validation_failed',
        'Invalid field [filter.time] for BEFORE_TODAY filter',
        { details: { status: 400 } },
      ),
    );
    expect(timeErr.hints?.join(' ')).toContain('before-today');

    const predErr = enrichClientError(
      toolError(
        'validation_failed',
        'Missing [filter.predicate] on element-match',
        { details: { status: 400 } },
      ),
    );
    expect(predErr.hints?.join(' ')).toContain('element-match');

    const metricScopeErr = enrichClientError(
      toolError('validation_failed', 'Unknown property "scope" at metrics[0]', {
        details: { status: 400 },
      }),
    );
    expect(metricScopeErr.hints?.join(' ')).toContain(
      'only supported on groupBy',
    );

    const numErr = enrichClientError(
      toolError(
        'validation_failed',
        'Field does not support numeric aggregation (AGGREGATE_NUMERIC)',
        { details: { status: 400 } },
      ),
    );
    expect(numErr.hints?.join(' ')).toContain('first"/"last');

    const sortAliasErr = enrichClientError(
      toolError(
        'validation_failed',
        'sort fields must reference aggregation aliases',
        { details: { status: 400 } },
      ),
    );
    expect(sortAliasErr.hints?.join(' ')).toContain(
      'declared groupBy or metric alias',
    );

    const prevUnshiftable = enrichClientError(
      toolError('validation_failed', 'previous window cannot shift', {
        details: {
          status: 400,
          violations: [
            {
              path: 'metrics[0]',
              code: 'previous-unshiftable',
              message: 'Cannot shift previous window on element date.',
            },
          ],
        },
      }),
    );
    expect(prevUnshiftable.hints?.join(' ')).toContain(
      'drop the date filter or remove the previous comparison',
    );
  });
});
