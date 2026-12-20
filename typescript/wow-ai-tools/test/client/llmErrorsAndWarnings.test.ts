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
  QuerySemanticTypes,
  SensitivityLevel,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { createWowClientTools } from '../../src/client.js';
import {
  buildFieldLookup,
  buildFilterValidationFeedback,
  sampleFilterableFields,
  sampleProjectableFields,
  sampleSortableFields,
  validateFilterExpression,
} from '../../src/client/descriptorValidation.js';
import { validateAggregationInputs } from '../../src/client/aggregateValidation.js';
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

  it('descriptorValidation feedback reports bounded allowedOperators and sample fields', () => {
    const customDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      elements: [
        { path: 'state.lockedItems', filter: false, aggregate: false },
      ],
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.unfilterable',
          types: ['string'],
          kind: 'scalar',
          nullable: false,
          project: true,
          filter: { operators: [] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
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
    const lookup = buildFieldLookup(customDescriptor);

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

    // Operator rejected inside logical AND
    const opFeedback = buildFilterValidationFeedback(
      {
        op: FilterOperator.AND,
        operands: [{ op: FilterOperator.GT, field: 'state.status', value: 1 }],
      },
      customDescriptor,
      lookup,
    );
    expect(opFeedback.allowedOperators?.['state.status']).toEqual([
      FilterOperator.EQ,
      FilterOperator.NE,
      FilterOperator.IN,
    ]);
    expect(opFeedback.hints[0]).toContain('eq, ne, in');

    // Unfilterable field
    const unfilterableFeedback = buildFilterValidationFeedback(
      { op: FilterOperator.EQ, field: 'state.unfilterable', value: 'x' },
      customDescriptor,
      lookup,
    );
    expect(unfilterableFeedback.hints[0]).toContain('Sample filterable fields');

    // Element-match disallowed with no allowed elements
    const elemNone = buildFilterValidationFeedback(
      {
        op: FilterOperator.ELEMENT_MATCH,
        field: 'state.lockedItems',
        predicate: { op: FilterOperator.GT, field: 'sku', value: '1' },
      },
      customDescriptor,
      lookup,
    );
    expect(elemNone.hints[0]).toContain('does not support element-match');

    // Element-match disallowed with another allowed element
    const withAllowedElem: QueryModelDescriptor = {
      ...customDescriptor,
      elements: [
        { path: 'state.items', filter: true, aggregate: false },
        { path: 'state.lockedItems', filter: false, aggregate: false },
      ],
    };
    const elemSome = buildFilterValidationFeedback(
      { op: FilterOperator.ELEMENT_MATCH, field: 'state.lockedItems' },
      withAllowedElem,
      buildFieldLookup(withAllowedElem),
    );
    expect(elemSome.hints[0]).toContain('state.items');

    // Non-object / empty descriptor fallback
    const emptyDesc: QueryModelDescriptor = { ...TEST_DESCRIPTOR, fields: [] };
    const fallback = buildFilterValidationFeedback(
      'bad',
      emptyDesc,
      buildFieldLookup(emptyDesc),
    );
    expect(fallback.hints[0]).toContain('model_descriptor');
    expect(
      buildFilterValidationFeedback({ op: 123 }, customDescriptor, lookup)
        .hints[0],
    ).toContain('Sample filterable fields');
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

    // 4. Filter validation error includes allowedOperators & hints
    const badOp = (await query.execute(
      {
        target,
        mode: 'list',
        filter: { op: FilterOperator.GT, field: 'state.status', value: 'A' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badOp).toMatchObject({
      ok: false,
      code: 'validation_failed',
      details: {
        allowedOperators: { 'state.status': ['eq', 'ne', 'in'] },
      },
    });
    expect((badOp.hints as string[])[0]).toContain('eq, ne, in');

    // 5. Sort & projection validation errors include sample fields & hints
    const badSort = (await query.execute(
      {
        target,
        mode: 'cursor',
        sort: [{ field: 'state.name', direction: 'asc' }],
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

  it('validates FilterExpression structural shapes (operands vs children, in/not-in values, between, recent-days, scalar value, field)', () => {
    const lookup = buildFieldLookup(TEST_DESCRIPTOR);

    // Logical op with view_query's "children" instead of "operands"
    const childrenIssues = validateFilterExpression(
      {
        op: 'and',
        children: [{ op: 'eq', field: 'state.status', value: 'A' }],
      },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(childrenIssues[0]).toContain('"operands" (not "children")');
    const childrenFb = buildFilterValidationFeedback(
      { op: 'and', children: [] },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(childrenFb.hints[0]).toContain('"operands"');

    // Logical op with missing operands (no children)
    const emptyOpsFb = buildFilterValidationFeedback(
      { op: 'or', operands: [] },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(emptyOpsFb.hints[0]).toContain('operands');

    // "in" / "not-in" with "value" instead of "values" or empty values array
    const inWithValue = validateFilterExpression(
      { op: 'in', field: 'state.status', value: ['A'] },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(inWithValue[0]).toContain('"values": [...]');
    const inEmpty = validateFilterExpression(
      { op: 'not-in', field: 'state.status', values: [] },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(inEmpty[0]).toContain('non-empty "values" array');
    const inFb = buildFilterValidationFeedback(
      { op: 'in', field: 'state.status', value: ['A'] },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(inFb.hints[0]).toContain('"values"');
    const inNoFieldFb = buildFilterValidationFeedback(
      { op: 'in', values: [] },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(inNoFieldFb.hints[0]).toContain('"values"');

    // Missing field on field-requiring operators (list, scalar, between, field-only)
    expect(
      validateFilterExpression(
        { op: 'in', values: ['A'] },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('non-empty string "field"');
    expect(
      validateFilterExpression(
        { op: 'eq', value: 'A' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('"value"');
    expect(
      validateFilterExpression(
        { op: 'between', lowerBound: 0, upperBound: 10 },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('"lowerBound": 0, "upperBound": 100');
    expect(
      validateFilterExpression({ op: 'is-null' }, TEST_DESCRIPTOR, lookup)[0],
    ).toContain('non-empty string "field"');

    // Missing scalar value, between bounds, invalid recent-days
    expect(
      validateFilterExpression(
        { op: 'eq', field: 'state.status' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('requires a "value"');
    expect(
      validateFilterExpression(
        { op: 'between', field: 'state.amount', value: [1, 10] },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('lowerBound');
    const betweenFb = buildFilterValidationFeedback(
      { op: 'between', field: 'state.amount' },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(betweenFb.hints[0]).toContain('lowerBound');
    const betweenNoFieldFb = buildFilterValidationFeedback(
      { op: 'between' },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(betweenNoFieldFb.hints[0]).toContain('lowerBound');
    // Empty descriptor fallback for "in" and "between" without field + between missing upperBound
    const emptyDesc: QueryModelDescriptor = { ...TEST_DESCRIPTOR, fields: [] };
    expect(
      buildFilterValidationFeedback(
        { op: 'in', values: [] },
        emptyDesc,
        buildFieldLookup(emptyDesc),
      ).hints[0],
    ).toContain('state.status');
    expect(
      buildFilterValidationFeedback(
        { op: 'between', lowerBound: 1 },
        emptyDesc,
        buildFieldLookup(emptyDesc),
      ).hints[0],
    ).toContain('state.amount');
    expect(
      validateFilterExpression(
        { op: 'between', field: 'state.amount', lowerBound: 1 },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('upperBound');
    // "between" passing "value" alongside bounds or null bounds is rejected with 1-step hint
    const betweenWithValueAndBounds = validateFilterExpression(
      {
        op: 'between',
        field: 'state.amount',
        lowerBound: 1,
        upperBound: 10,
        value: [1, 10],
      },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(betweenWithValueAndBounds[0]).toContain(
      '{ "op": "between", "field": "state.amount", "lowerBound": 0, "upperBound": 100 }',
    );
    const betweenWithValueFb = buildFilterValidationFeedback(
      {
        op: 'between',
        field: 'state.amount',
        lowerBound: 1,
        upperBound: 10,
        value: [1, 10],
      },
      TEST_DESCRIPTOR,
      lookup,
    );
    expect(betweenWithValueFb.hints[0]).toContain(
      '{ "op": "between", "field": "state.amount", "lowerBound": 0, "upperBound": 100 }',
    );
    expect(
      validateFilterExpression(
        {
          op: 'between',
          field: 'state.amount',
          lowerBound: null,
          upperBound: 10,
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('lowerBound');
    expect(
      validateFilterExpression(
        {
          op: 'between',
          field: 'state.amount',
          lowerBound: 1,
          upperBound: null,
        },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('upperBound');
    expect(
      buildFilterValidationFeedback(
        {
          op: 'between',
          field: 'state.amount',
          lowerBound: null,
          upperBound: 10,
        },
        TEST_DESCRIPTOR,
        lookup,
      ).hints[0],
    ).toContain('(not "value")');
    expect(
      buildFilterValidationFeedback(
        {
          op: 'between',
          field: 'state.amount',
          lowerBound: 1,
          upperBound: null,
        },
        TEST_DESCRIPTOR,
        lookup,
      ).hints[0],
    ).toContain('upperBound');
    expect(
      validateFilterExpression(
        { op: 'recent-days', field: 'firstEventTime', days: 0 },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('positive number "days"');
    expect(
      validateFilterExpression(
        { op: 'recent-days', field: 'firstEventTime', days: 7 },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
  });

  it('validates wow_aggregate inputs structurally (metrics, groupBy, expressions, having, sort aliases) with zero TypeErrors', () => {
    // 1. numeric metric with top-level "field" (without "expression") auto-normalizes; conflicting "field" + "expression" still rejects
    const numericFieldNormalized = validateAggregationInputs(
      undefined,
      undefined,
      [
        {
          type: 'numeric',
          function: 'sum',
          field: 'state.amount',
          alias: 'tot',
        },
      ],
    );
    expect(numericFieldNormalized.ok).toBe(true);
    if (numericFieldNormalized.ok) {
      expect(numericFieldNormalized.metrics).toEqual([
        {
          type: 'numeric',
          function: 'sum',
          expression: { type: 'field', field: 'state.amount' },
          alias: 'tot',
        },
      ]);
      expect(numericFieldNormalized.warnings[0]).toContain('metrics[0]');
      expect(numericFieldNormalized.warnings[0]).toContain('state.amount');
    }

    const numericFieldConflict = validateAggregationInputs(
      undefined,
      undefined,
      [
        {
          type: 'numeric',
          function: 'sum',
          field: 'state.amount',
          expression: { type: 'field', field: 'state.amount' },
          alias: 'tot',
        },
      ],
    );
    expect(numericFieldConflict.ok).toBe(false);
    if (!numericFieldConflict.ok) {
      expect(numericFieldConflict.hints.join(' ')).toContain('"expression"');
      expect(numericFieldConflict.hints.join(' ')).toContain('state.amount');
    }

    // 2. numeric metric with bad function, missing alias, malformed expressions (field/constant/date-diff/binary/unknown/deep)
    const deepBinary = {
      type: 'binary',
      operator: 'add',
      left: {
        type: 'binary',
        operator: 'add',
        left: {
          type: 'binary',
          operator: 'add',
          left: {
            type: 'binary',
            operator: 'add',
            left: {
              type: 'binary',
              operator: 'add',
              left: {
                type: 'binary',
                operator: 'add',
                left: {
                  type: 'binary',
                  operator: 'add',
                  left: {
                    type: 'binary',
                    operator: 'add',
                    left: { type: 'constant', value: 1 },
                    right: { type: 'constant', value: 1 },
                  },
                  right: { type: 'constant', value: 1 },
                },
                right: { type: 'constant', value: 1 },
              },
              right: { type: 'constant', value: 1 },
            },
            right: { type: 'constant', value: 1 },
          },
          right: { type: 'constant', value: 1 },
        },
        right: { type: 'constant', value: 1 },
      },
      right: { type: 'constant', value: 1 },
    };
    const badMetrics = validateAggregationInputs(undefined, undefined, [
      { type: 'numeric', function: 'median', expression: 'bad', alias: '' },
      {
        type: 'numeric',
        function: 'sum',
        expression: { type: 'field', field: '' },
        alias: 'm1',
      },
      {
        type: 'numeric',
        function: 'sum',
        expression: { type: 'constant', value: Number.NaN },
        alias: 'm2',
      },
      {
        type: 'numeric',
        function: 'sum',
        expression: { type: 'date-diff', from: 'a', to: 'b', unit: 'century' },
        alias: 'm3',
      },
      {
        type: 'numeric',
        function: 'sum',
        expression: {
          type: 'binary',
          operator: 'pow',
          left: { type: 'bogus' },
          right: deepBinary,
        },
        alias: 'm4',
      },
      { type: 'distinct-count', field: 'state.id', alias: 'dcField' },
      {
        type: 'percentile',
        field: 'state.amount',
        expression: { type: 'field', field: 'state.amount' },
        percentile: 95,
        alias: 'p95',
      },
      { type: 'distinct-count', alias: 'dc' },
      {
        type: 'percentile',
        expression: { type: 'field', field: 'state.amount' },
        percentile: 100,
        alias: 'p100',
      },
      { type: 'any', alias: 'a1' },
      { type: 'first', alias: 'f1' },
      { type: 'last', alias: 'l1' },
      { type: 'derived', expression: 'bad', alias: 'd0' },
      {
        type: 'derived',
        expression: { type: 'metric-ref', metric: '' },
        alias: 'd1',
      },
      {
        type: 'derived',
        expression: { type: 'constant', value: Number.POSITIVE_INFINITY },
        alias: 'd2',
      },
      {
        type: 'derived',
        expression: {
          type: 'binary',
          operator: 'mod',
          left: { type: 'unknown-derived' },
          right: { type: 'total', metric: '' },
        },
        alias: 'd3',
      },
    ]);
    expect(badMetrics.ok).toBe(false);
    if (!badMetrics.ok) {
      expect(badMetrics.issues.length).toBeGreaterThanOrEqual(12);
    }

    // 3. groupBy structural validation (terms, histogram, date-histogram, date-part, missing alias)
    const badGroups = validateAggregationInputs(
      undefined,
      [
        { type: 'terms', field: 'state.status', size: 10, alias: 'gSize' },
        { type: 'terms', alias: '' },
        { type: 'terms', field: '', alias: 'g1' },
        {
          type: 'terms',
          expression: { type: 'field', field: '' },
          alias: 'g2',
        },
        { type: 'histogram', alias: 'h0', interval: 0 },
        {
          type: 'histogram',
          field: 'state.amount',
          expression: { type: 'field', field: 'state.amount' },
          interval: -5,
          alias: 'h1',
        },
        { type: 'date-histogram', alias: 'dh1' },
        { type: 'date-part', alias: 'dp1' },
      ],
      [{ type: 'count', alias: 'cnt' }],
    );
    expect(badGroups.ok).toBe(false);

    // 4. having & sort structural + alias validation
    const badHavingAndSort = validateAggregationInputs(
      undefined,
      [{ type: 'terms', field: 'state.status', alias: 'status' }],
      [{ type: 'count', alias: 'cnt' }],
      { type: 'and', operands: [] },
      'not-an-array',
    );
    expect(badHavingAndSort.ok).toBe(false);

    const badSortAlias = validateAggregationInputs(
      undefined,
      [{ type: 'terms', field: 'state.status', alias: 'status' }],
      [{ type: 'count', alias: 'cnt' }],
      { type: 'and', operands: [{ type: 'unknown' }] },
      [
        { field: '', direction: 'sideways' },
        { field: 'state.status', direction: 'desc' },
      ],
    );
    expect(badSortAlias.ok).toBe(false);
    if (!badSortAlias.ok) {
      expect(badSortAlias.issues.join(' ')).toContain(
        'Available aliases: status, cnt',
      );
      expect(badSortAlias.hints.join(' ')).toContain('status, cnt');
    }

    // 5. elements[] active -> fields prefixed with element path are rejected with relative-path hint
    const prefixedElem = validateAggregationInputs(
      [
        {
          path: 'state.items',
          filter: {
            op: 'and',
            operands: [
              { op: 'eq', field: 'state.items.skuId', value: 'A1' },
              {
                op: 'element-match',
                field: 'state.items.tags',
                predicate: { op: 'eq', field: 'state.items.code', value: 'x' },
              },
            ],
          },
        },
      ],
      [
        {
          type: 'terms',
          field: 'state.items.brandName',
          alias: 'brand',
        },
        {
          type: 'terms',
          expression: { type: 'field', field: 'state.items.cat' },
          alias: 'cat',
        },
      ],
      [
        {
          type: 'numeric',
          function: 'sum',
          expression: { type: 'field', field: 'state.items.qty' },
          alias: 'totalQty',
          filter: { op: 'gt', field: 'state.items.price', value: 0 },
        },
        {
          type: 'first',
          field: 'state.items.name',
          orderBy: 'state.items.seq',
          alias: 'firstName',
        },
      ],
    );
    expect(prefixedElem.ok).toBe(false);
    if (!prefixedElem.ok) {
      expect(prefixedElem.issues.join(' ')).toContain(
        'must be relative to active elements path "state.items"',
      );
      expect(prefixedElem.hints.join(' ')).toContain('scope: "root"');
    }

    // Backend Unknown logical field with repeated element prefix -> element-relative hint
    const dupElemErr = enrichClientError(
      toolError(
        'validation_failed',
        'Unknown logical field [state.items.state.items.skuId.brandName]',
        { details: { status: 400 } },
      ),
      { descriptor: TEST_DESCRIPTOR },
    );
    expect(dupElemErr.hints?.join(' ')).toContain('elements: [{ path }]');
    expect(dupElemErr.hints?.join(' ')).toContain('scope: "root"');

    // Deep derived & deep having depth guard + valid derived binary/having
    const deepDerived = {
      type: 'binary',
      operator: 'add',
      left: {
        type: 'binary',
        operator: 'add',
        left: {
          type: 'binary',
          operator: 'add',
          left: {
            type: 'binary',
            operator: 'add',
            left: {
              type: 'binary',
              operator: 'add',
              left: {
                type: 'binary',
                operator: 'add',
                left: {
                  type: 'binary',
                  operator: 'add',
                  left: {
                    type: 'binary',
                    operator: 'add',
                    left: { type: 'constant', value: 1 },
                    right: { type: 'constant', value: 1 },
                  },
                  right: { type: 'constant', value: 1 },
                },
                right: { type: 'constant', value: 1 },
              },
              right: { type: 'constant', value: 1 },
            },
            right: { type: 'constant', value: 1 },
          },
          right: { type: 'constant', value: 1 },
        },
        right: { type: 'constant', value: 1 },
      },
      right: { type: 'constant', value: 1 },
    };
    const deepHaving = {
      type: 'and',
      operands: [
        {
          type: 'or',
          operands: [
            {
              type: 'and',
              operands: [
                {
                  type: 'or',
                  operands: [
                    {
                      type: 'and',
                      operands: [
                        {
                          type: 'or',
                          operands: [
                            {
                              type: 'and',
                              operands: [
                                {
                                  type: 'or',
                                  operands: [
                                    {
                                      type: 'condition',
                                      metric: 'cnt',
                                      operator: 'gt',
                                      value: 0,
                                    },
                                  ],
                                },
                              ],
                            },
                          ],
                        },
                      ],
                    },
                  ],
                },
              ],
            },
          ],
        },
      ],
    };
    expect(
      validateAggregationInputs(
        undefined,
        [{ type: 'terms', field: 'state.status', alias: 'status' }],
        [
          { type: 'count', alias: 'cnt' },
          { type: 'derived', expression: deepDerived, alias: 'dDeep' },
        ],
        deepHaving,
        [{ field: 'cnt', direction: 'desc' }],
      ).ok,
    ).toBe(true);
  });

  it('wow_aggregate enforces filter/numeric/alias hints, enriches backend errors, and emits warnings for limit/budget/redaction', async () => {
    let aggMode: 'ok_limit' | 'ok_redacted' | 'err_numeric' | 'err_sort' =
      'ok_limit';
    const richDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.orderDate',
          types: ['integer'],
          kind: 'scalar',
          nullable: false,
          exactNumber: false,
          project: true,
          semantic: {
            type: QuerySemanticTypes.TEMPORAL_EPOCH,
            timeUnit: 'milliseconds',
          },
          filter: { operators: [FilterOperator.GTE, FilterOperator.LTE] },
          sort: { paged: true, cursor: false },
          aggregate: {
            groups: ['date-histogram'],
            missingKey: false,
            functions: [],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: true,
            expressionInput: false,
            inMetricFilter: false,
          },
          aliases: [],
        },
        {
          path: 'state.tag',
          types: ['string'],
          kind: 'scalar',
          nullable: false,
          exactNumber: false,
          project: true,
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: false, cursor: false },
          aggregate: {
            groups: ['terms'],
            missingKey: false,
            functions: [],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: false,
          },
          aliases: [],
        },
        {
          path: 'state.score',
          types: ['number'],
          kind: 'scalar',
          nullable: false,
          exactNumber: false,
          project: true,
          filter: { operators: [FilterOperator.GTE] },
          sort: { paged: true, cursor: false },
          aggregate: {
            groups: ['histogram'],
            missingKey: false,
            functions: ['sum', 'avg'],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: false,
          },
          aliases: [],
        },
      ],
    };

    stubFetch(req => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(richDescriptor);
      }
      if (url.pathname.endsWith('/query') && req.method === 'POST') {
        if (aggMode === 'err_numeric') {
          return problemJson(
            400,
            'wow.query.invalid',
            'AGGREGATE_NUMERIC is not supported on field [state.orderDate]',
          );
        }
        if (aggMode === 'err_sort') {
          return problemJson(
            400,
            'wow.query.invalid',
            'sort fields must reference aggregation aliases',
          );
        }
        if (aggMode === 'ok_redacted') {
          return jsonResponse({
            rows: [{ status: 'PAID', apiKey: 2 }],
          });
        }
        return jsonResponse({
          rows: [
            { status: 'PAID', cnt: 5 },
            { status: 'OPEN', cnt: 3 },
          ],
        });
      }
      return jsonResponse({});
    });

    const tools = createWowClientTools({
      services: {
        crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
      },
      canAccess: subject =>
        !(subject.kind === 'aggregate' && subject.aggregate === 'profile'),
      maxOutputBytes: 4000,
    });
    const queryTool = tools.find(t => t.name === 'wow_query')!;
    const aggTool = tools.find(t => t.name === 'wow_aggregate')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // Schema descriptions include operands, values, between (lowerBound/upperBound), and derived binary/metric-ref examples
    const queryFilterDesc = (
      queryTool.parameters.properties as Record<string, Record<string, unknown>>
    ).filter.description as string;
    expect(queryFilterDesc).toContain('operands');
    expect(queryFilterDesc).toContain('"op": "between"');
    expect(queryFilterDesc).toContain('"lowerBound"');
    expect(queryFilterDesc).toContain('"upperBound"');

    const aggProps = aggTool.parameters.properties as Record<
      string,
      Record<string, unknown>
    >;
    const aggFilterDesc = aggProps.filter.description as string;
    expect(aggFilterDesc).toContain('values');
    expect(aggFilterDesc).toContain('"op": "between"');
    expect(aggFilterDesc).toContain('"lowerBound"');
    expect(aggFilterDesc).toContain('"upperBound"');

    const aggMetricsDesc = aggProps.metrics.description as string;
    expect(aggMetricsDesc).toContain('type: "derived"');
    expect(aggMetricsDesc).toContain('type: "binary"');
    expect(aggMetricsDesc).toContain('operator: "divide"');
    expect(aggMetricsDesc).toContain('type: "metric-ref"');

    // End-to-end wow_query and wow_aggregate reject "between" with "value" client-side with 1-step hint
    const queryBadBetween = (await queryTool.execute(
      {
        target,
        mode: 'list',
        filter: { op: 'between', field: 'state.amount', value: [10, 50] },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(queryBadBetween.ok).toBe(false);
    expect(queryBadBetween.code).toBe('validation_failed');
    expect((queryBadBetween.hints as string[])[0]).toContain(
      '{ "op": "between", "field": "state.amount", "lowerBound": 0, "upperBound": 100 }',
    );

    const aggBadBetween = (await aggTool.execute(
      {
        target,
        filter: {
          op: 'and',
          operands: [{ op: 'between', field: 'state.amount', value: [10, 50] }],
        },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(aggBadBetween.ok).toBe(false);
    expect(aggBadBetween.code).toBe('validation_failed');
    expect((aggBadBetween.hints as string[])[0]).toContain(
      '{ "op": "between", "field": "state.amount", "lowerBound": 0, "upperBound": 100 }',
    );

    // End-to-end wow_aggregate rejects derived binary missing operator / op alias / missing metric-ref.metric with 1-step hint and zero TypeErrors
    const derivedMissingOp = (await aggTool.execute(
      {
        target,
        metrics: [
          { type: 'count', alias: 'paid' },
          { type: 'count', alias: 'total' },
          {
            type: 'derived',
            alias: 'rate',
            expression: {
              type: 'binary',
              op: 'divide',
              left: { type: 'metric-ref' },
              right: { type: 'metric-ref', metric: 'total' },
            },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(derivedMissingOp.ok).toBe(false);
    expect(derivedMissingOp.code).toBe('validation_failed');
    expect(String(derivedMissingOp.message)).toContain(
      '(use "operator", not "op")',
    );
    expect(String(derivedMissingOp.message)).toContain(
      'requires a non-empty string "metric"',
    );
    const derivedHints = (derivedMissingOp.hints as string[]).join(' ');
    expect(derivedHints).toContain('"type": "derived"');
    expect(derivedHints).toContain('"operator": "divide"');
    expect(derivedHints).toContain('"type": "metric-ref"');
    expect(derivedHints).toContain('"metric": "paid"');

    const derivedNoOpNoRight = (await aggTool.execute(
      {
        target,
        metrics: [
          { type: 'count', alias: 'paid' },
          {
            type: 'derived',
            alias: 'rate',
            expression: {
              type: 'binary',
              left: { type: 'metric-ref', metric: 'paid' },
            },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(derivedNoOpNoRight.ok).toBe(false);
    expect(derivedNoOpNoRight.code).toBe('validation_failed');
    expect(String(derivedNoOpNoRight.message)).toContain(
      'requires "operator" in ["add", "subtract", "multiply", "divide"].',
    );
    expect(String(derivedNoOpNoRight.message)).toContain(
      'metrics[1].expression.right must be a DerivedExpression',
    );
    expect((derivedNoOpNoRight.hints as string[]).join(' ')).toContain(
      '"operator": "divide"',
    );

    // Invalid target, empty metrics, forbidden, invalid deletion all have hints
    const badTarget = (await aggTool.execute(
      { target: 'bad', metrics: [{ type: 'count', alias: 'cnt' }] },
      { signal },
    )) as Record<string, unknown>;
    expect((badTarget.hints as string[])[0]).toContain('catalog_discover');

    const emptyMetrics = (await aggTool.execute(
      { target, metrics: [] },
      { signal },
    )) as Record<string, unknown>;
    expect((emptyMetrics.hints as string[])[0]).toContain('state.amount');

    const forbidden = (await aggTool.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'profile' },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect((forbidden.hints as string[])[0]).toContain('do not retry');

    const badDel = (await aggTool.execute(
      { target, deletion: 'NOPE', metrics: [{ type: 'count', alias: 'cnt' }] },
      { signal },
    )) as Record<string, unknown>;
    expect((badDel.hints as string[])[0]).toContain('active');

    // Top-level filter and metric filter validation return structured hints before HTTP
    const badFilter = (await aggTool.execute(
      {
        target,
        filter: { op: 'in', field: 'state.status', value: ['PAID'] },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badFilter.code).toBe('validation_failed');
    expect((badFilter.hints as string[])[0]).toContain('"values"');

    const badMetricFilter = (await aggTool.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'cnt',
            filter: { op: 'gt', field: 'state.status', value: 1 },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badMetricFilter.code).toBe('validation_failed');
    expect(
      (badMetricFilter.details as Record<string, unknown>).allowedOperators,
    ).toBeDefined();

    // Temporal / non-numeric / unsupported numeric function checked client-side
    const temporalSum = (await aggTool.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            expression: { type: 'field', field: 'state.orderDate' },
            alias: 'badSum',
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(temporalSum.code).toBe('validation_failed');
    expect(temporalSum.message).toContain('first"/"last');
    expect(temporalSum.message).toContain('date-histogram');

    const nonNumericSum = (await aggTool.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            expression: { type: 'field', field: 'state.tag' },
            alias: 'badTag',
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(nonNumericSum.code).toBe('validation_failed');
    expect(nonNumericSum.message).toContain('does not support numeric');

    const unsupportedFn = (await aggTool.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'stddev',
            expression: { type: 'field', field: 'state.score' },
            alias: 'badStd',
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(unsupportedFn.code).toBe('validation_failed');
    expect(unsupportedFn.message).toContain('Allowed functions: sum, avg');

    // Limit-hit warning
    aggMode = 'ok_limit';
    const limitRes = (await aggTool.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
        limit: 2,
      },
      { signal },
    )) as Record<string, unknown>;
    expect(limitRes).toMatchObject({ ok: true });
    expect(limitRes.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('reached limit (2)')]),
    );

    // Redacted warning
    aggMode = 'ok_redacted';
    const redactedRes = (await aggTool.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'apiKey' }],
        limit: 10,
      },
      { signal },
    )) as Record<string, unknown>;
    expect(redactedRes).toMatchObject({
      ok: true,
      warnings: expect.arrayContaining([expect.stringContaining('[REDACTED]')]),
    });

    // Output budget truncation warning
    const tightAgg = createWowClientTools({
      services: {
        crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
      },
      maxOutputBytes: 180,
    }).find(t => t.name === 'wow_aggregate')!;
    aggMode = 'ok_limit';
    const truncAgg = (await tightAgg.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
        suggestChart: false,
      },
      { signal },
    )) as Record<string, unknown>;
    expect(truncAgg.outputTruncated).toBe(true);
    expect(truncAgg.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('byte budget')]),
    );

    // Backend AGGREGATE_NUMERIC and sort alias error enrichment
    aggMode = 'err_numeric';
    const numericBackendErr = (await aggTool.execute(
      {
        target,
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect((numericBackendErr.hints as string[]).join(' ')).toContain(
      'date-histogram',
    );

    aggMode = 'err_sort';
    const sortBackendErr = (await aggTool.execute(
      {
        target,
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect((sortBackendErr.hints as string[]).join(' ')).toContain(
      'declared groupBy or metric alias',
    );

    // Top-level filter with allowedOperators populated and metric filter with missing operands
    const badOpTopFilter = (await aggTool.execute(
      {
        target,
        filter: { op: 'gt', field: 'state.status', value: 1 },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(
      (badOpTopFilter.details as Record<string, unknown>).allowedOperators,
    ).toBeDefined();

    const badMetricMissingOps = (await aggTool.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'cnt',
            filter: { op: 'and', children: [] },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badMetricMissingOps.code).toBe('validation_failed');
    expect(
      (badMetricMissingOps.details as Record<string, unknown>).allowedOperators,
    ).toBeUndefined();

    // Descriptor with no aggregatable fields -> generic descriptor hint fallback
    const noAggDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [],
      analysis: { ...TEST_DESCRIPTOR.analysis, metrics: ['count'] },
    };
    stubFetch(req => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(noAggDesc);
      }
      return jsonResponse({ rows: [] });
    });
    const noAggTool = createWowClientTools({
      services: {
        crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
      },
    }).find(t => t.name === 'wow_aggregate')!;
    const noAggErr = (await noAggTool.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            expression: { type: 'field', field: 'state.amount' },
            alias: 'tot',
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect((noAggErr.hints as string[])[0]).toContain(
      'allowed group types, metric types, and aggregatable fields',
    );
  });

  it('validates before-today (time) & earlier-days (days) client-side, enriches backend .time 400s, and documents schema hints', async () => {
    const timeDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.dueAt',
          types: ['integer'],
          kind: 'scalar',
          nullable: false,
          exactNumber: false,
          project: true,
          semantic: {
            type: QuerySemanticTypes.TEMPORAL_EPOCH,
            timeUnit: 'milliseconds',
          },
          filter: {
            operators: [
              FilterOperator.BEFORE_TODAY,
              FilterOperator.BEFORE_NOW,
              FilterOperator.EARLIER_DAYS,
              FilterOperator.RECENT_DAYS,
            ],
          },
          sort: { paged: true, cursor: false },
          aliases: [],
        },
      ],
    };
    const lookup = buildFieldLookup(timeDescriptor);

    // 1. Missing field on before-today & earlier-days
    expect(
      validateFilterExpression(
        { op: FilterOperator.BEFORE_TODAY, time: '00:00' },
        timeDescriptor,
        lookup,
      )[0],
    ).toContain('"time": "00:00"');
    expect(
      validateFilterExpression(
        { op: FilterOperator.EARLIER_DAYS, days: 7 },
        timeDescriptor,
        lookup,
      )[0],
    ).toContain('"days": 7');

    // 2. Missing / invalid time on before-today rejected client-side
    for (const badTime of [
      undefined,
      '',
      '24:00',
      '9:00',
      '12:60',
      '2026-12-16',
      123,
    ]) {
      const issues = validateFilterExpression(
        {
          op: FilterOperator.BEFORE_TODAY,
          field: 'state.dueAt',
          ...(badTime === undefined ? {} : { time: badTime }),
        },
        timeDescriptor,
        lookup,
      );
      expect(issues).toHaveLength(1);
      expect(issues[0]).toContain(
        '{ "op": "before-today", "field": "state.dueAt", "time": "00:00" }',
      );
      expect(issues[0]).toContain(
        '{ "op": "before-now", "field": "state.dueAt" }',
      );
    }

    // Valid 24-hour HH:mm, HH:mm:ss, HH:mm:ss.SSS accepted
    for (const goodTime of ['00:00', '23:59', '08:30:15', '18:00:00.123']) {
      expect(
        validateFilterExpression(
          {
            op: FilterOperator.BEFORE_TODAY,
            field: 'state.dueAt',
            time: goodTime,
          },
          timeDescriptor,
          lookup,
        ),
      ).toEqual([]);
    }

    // 3. Missing / invalid days on earlier-days & recent-days rejected client-side
    for (const badDays of [
      undefined,
      0,
      -5,
      1.5,
      Number.NaN,
      Number.POSITIVE_INFINITY,
      '7',
      2_147_483_648,
    ]) {
      const issues = validateFilterExpression(
        {
          op: FilterOperator.EARLIER_DAYS,
          field: 'state.dueAt',
          ...(badDays === undefined ? {} : { days: badDays }),
        },
        timeDescriptor,
        lookup,
      );
      expect(issues).toHaveLength(1);
      expect(issues[0]).toContain('positive number "days"');
      expect(issues[0]).toContain('"op": "earlier-days"');
    }
    expect(
      validateFilterExpression(
        { op: FilterOperator.EARLIER_DAYS, field: 'state.dueAt', days: 7 },
        timeDescriptor,
        lookup,
      ),
    ).toEqual([]);

    // 4. buildFilterValidationFeedback crisp 1-step hints (with field, without field, empty descriptor)
    const beforeTodayFb = buildFilterValidationFeedback(
      { op: FilterOperator.BEFORE_TODAY, field: 'state.dueAt' },
      timeDescriptor,
      lookup,
    );
    expect(beforeTodayFb.hints[0]).toBe(
      'Use { "op": "before-today", "field": "state.dueAt", "time": "00:00" } (24-hour HH:mm or HH:mm:ss), or use { "op": "before-now", "field": "state.dueAt" } for anything before the current instant.',
    );
    const earlierDaysFb = buildFilterValidationFeedback(
      { op: FilterOperator.EARLIER_DAYS, field: 'state.dueAt', days: 0 },
      timeDescriptor,
      lookup,
    );
    expect(earlierDaysFb.hints[0]).toBe(
      'Use { "op": "earlier-days", "field": "state.dueAt", "days": 7 } with a positive number of days.',
    );
    const emptyDesc: QueryModelDescriptor = { ...timeDescriptor, fields: [] };
    expect(
      buildFilterValidationFeedback(
        { op: FilterOperator.BEFORE_TODAY },
        emptyDesc,
        buildFieldLookup(emptyDesc),
      ).hints[0],
    ).toContain('"field": "firstEventTime", "time": "00:00"');
    expect(
      buildFilterValidationFeedback(
        { op: FilterOperator.EARLIER_DAYS },
        emptyDesc,
        buildFieldLookup(emptyDesc),
      ).hints[0],
    ).toContain('"field": "firstEventTime", "days": 7');

    // 5. enrichClientError handles backend 400 malformed .time path & BEFORE_TODAY message
    const backendTime400 = enrichClientError(
      toolError(
        'validation_failed',
        'Invalid or missing value at [filter.operands[3].time].',
        { details: { status: 400 } },
      ),
    );
    expect(backendTime400.hints?.[0]).toBe(
      'Use { "op": "before-today", "field": "<field>", "time": "00:00" } (24-hour HH:mm or HH:mm:ss), or use { "op": "before-now", "field": "<field>" } for anything before the current instant.',
    );

    const backendBeforeTodayMsg = enrichClientError(
      toolError(
        'validation_failed',
        'BEFORE_TODAY time must be a time such as 18:00 or 18:00:30.',
        { details: { status: 400 } },
      ),
    );
    expect(backendBeforeTodayMsg.hints?.[0]).toContain('"op": "before-today"');

    // Unknown logical field ending in .time must NOT emit before-today hint
    const unknownTimeField = enrichClientError(
      toolError('validation_failed', 'Unknown logical field [state.time]', {
        details: { status: 400 },
      }),
      { descriptor: timeDescriptor },
    );
    expect(unknownTimeField.hints?.join(' ')).not.toContain('before-today');

    // 6. End-to-end wow_query & wow_aggregate schema notes and client-side rejection
    let postCalls = 0;
    stubFetch(req => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(timeDescriptor);
      }
      postCalls += 1;
      return jsonResponse({ list: [], rows: [] });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const queryTool = tools.find(t => t.name === 'wow_query')!;
    const aggTool = tools.find(t => t.name === 'wow_aggregate')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    const qFilterDesc = (
      queryTool.parameters.properties as Record<string, Record<string, unknown>>
    ).filter.description as string;
    expect(qFilterDesc).toContain('"before-today" requires "time": "00:00"');
    expect(qFilterDesc).toContain('"before-now"');

    const aProps = aggTool.parameters.properties as Record<
      string,
      Record<string, unknown>
    >;
    expect(aProps.filter.description as string).toContain(
      '"before-today" requires "time": "00:00"',
    );
    expect(aProps.elements.description as string).toContain(
      'Element fields in groupBy/metrics are relative to path (do not repeat path prefix); root fields in groupBy require scope: "root".',
    );

    const queryBadBeforeToday = (await queryTool.execute(
      {
        target,
        mode: 'list',
        filter: {
          op: FilterOperator.AND,
          operands: [{ op: FilterOperator.BEFORE_TODAY, field: 'state.dueAt' }],
        },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(queryBadBeforeToday.ok).toBe(false);
    expect(queryBadBeforeToday.code).toBe('validation_failed');
    expect((queryBadBeforeToday.hints as string[])[0]).toContain(
      '{ "op": "before-today", "field": "state.dueAt", "time": "00:00" }',
    );

    const aggBadEarlierDays = (await aggTool.execute(
      {
        target,
        filter: {
          op: FilterOperator.EARLIER_DAYS,
          field: 'state.dueAt',
          days: -1,
        },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(aggBadEarlierDays.ok).toBe(false);
    expect(aggBadEarlierDays.code).toBe('validation_failed');
    expect((aggBadEarlierDays.hints as string[])[0]).toBe(
      'Use { "op": "earlier-days", "field": "state.dueAt", "days": 7 } with a positive number of days.',
    );
    expect(postCalls).toBe(0);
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

  it('validates element-match predicate client-side and enriches backend .predicate 400s', async () => {
    const elemDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      elements: [
        { path: 'state.items', filter: true, aggregate: true },
        { path: 'state.locked', filter: false, aggregate: false },
      ],
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.items.sku',
          types: ['string'],
          kind: 'scalar',
          nullable: false,
          project: true,
          filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
      ],
    };
    const lookup = buildFieldLookup(elemDescriptor);
    const noElemDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      elements: [],
    };
    const noElemLookup = buildFieldLookup(noElemDescriptor);

    // 1. Missing or blank field on element-match
    for (const badField of [undefined, '', '   ', 42]) {
      const issues = validateFilterExpression(
        {
          op: FilterOperator.ELEMENT_MATCH,
          ...(badField === undefined ? {} : { field: badField }),
          predicate: { op: FilterOperator.EQ, field: 'sku', value: 'A1' },
        },
        elemDescriptor,
        lookup,
      );
      expect(issues).toHaveLength(1);
      expect(issues[0]).toContain('"op": "element-match"');
      expect(issues[0]).toContain('"predicate"');
    }

    // 2. Missing or non-object predicate on element-match rejected client-side
    for (const badPredicate of [undefined, null, 'eq', 123, []]) {
      const issues = validateFilterExpression(
        {
          op: FilterOperator.ELEMENT_MATCH,
          field: 'state.items',
          ...(badPredicate === undefined ? {} : { predicate: badPredicate }),
        },
        elemDescriptor,
        lookup,
      );
      expect(issues).toHaveLength(1);
      expect(issues[0]).toContain(
        'Use { "op": "element-match", "field": "state.items", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
      );
    }

    // Plain object predicate missing op is rejected via recursion
    expect(
      validateFilterExpression(
        {
          op: FilterOperator.ELEMENT_MATCH,
          field: 'state.items',
          predicate: {},
        },
        elemDescriptor,
        lookup,
      )[0],
    ).toContain('missing a valid string "op"');

    // Valid element-match passes
    expect(
      validateFilterExpression(
        {
          op: FilterOperator.ELEMENT_MATCH,
          field: 'state.items',
          predicate: { op: FilterOperator.EQ, field: 'sku', value: 'A1' },
        },
        elemDescriptor,
        lookup,
      ),
    ).toEqual([]);

    // 3. buildFilterValidationFeedback hints for missing field, missing/malformed predicate, and inner operator errors
    expect(
      buildFilterValidationFeedback(
        { op: FilterOperator.ELEMENT_MATCH },
        elemDescriptor,
        lookup,
      ).hints[0],
    ).toBe(
      'Use { "op": "element-match", "field": "state.items", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
    expect(
      buildFilterValidationFeedback(
        { op: FilterOperator.ELEMENT_MATCH, field: '   ' },
        noElemDescriptor,
        noElemLookup,
      ).hints[0],
    ).toBe(
      'Use { "op": "element-match", "field": "<arrayField>", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
    expect(
      buildFilterValidationFeedback(
        { op: FilterOperator.ELEMENT_MATCH, field: 'state.items' },
        elemDescriptor,
        lookup,
      ).hints[0],
    ).toBe(
      'Use { "op": "element-match", "field": "state.items", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
    expect(
      buildFilterValidationFeedback(
        {
          op: FilterOperator.ELEMENT_MATCH,
          field: 'state.items',
          predicate: { op: '  ' },
        },
        elemDescriptor,
        lookup,
      ).hints[0],
    ).toBe(
      'Use { "op": "element-match", "field": "state.items", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
    const innerOpFb = buildFilterValidationFeedback(
      {
        op: FilterOperator.ELEMENT_MATCH,
        field: 'state.items',
        predicate: { op: FilterOperator.GT, field: 'sku', value: 'A' },
      },
      elemDescriptor,
      lookup,
    );
    expect(innerOpFb.allowedOperators?.sku).toEqual(['eq', 'in']);

    // 4. enrichClientError fallback for backend .predicate 400s
    const backendPred400 = enrichClientError(
      toolError(
        'validation_failed',
        'Invalid or missing value at [filter.operands[2].predicate].',
        { details: { status: 400 } },
      ),
    );
    expect(backendPred400.hints?.[0]).toBe(
      'Use { "op": "element-match", "field": "<arrayField>", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
    const backendElemMatchMsg = enrichClientError(
      toolError(
        'validation_failed',
        'ELEMENT_MATCH predicate cannot contain root filters.',
        { details: { status: 400 } },
      ),
    );
    expect(backendElemMatchMsg.hints?.[0]).toBe(
      'Use { "op": "element-match", "field": "<arrayField>", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
    // Unknown logical field ending in .predicate must NOT emit element-match hint
    const unknownPredField = enrichClientError(
      toolError(
        'validation_failed',
        'Unknown logical field [state.predicate]',
        { details: { status: 400 } },
      ),
      { descriptor: elemDescriptor },
    );
    expect(unknownPredField.hints?.join(' ')).not.toContain('element-match');

    // 5. End-to-end wow_query rejects missing predicate before sending POST
    let postCalls = 0;
    stubFetch(req => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(elemDescriptor);
      }
      postCalls += 1;
      return jsonResponse({ list: [] });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const queryTool = tools.find(t => t.name === 'wow_query')!;
    const signal = new AbortController().signal;
    const res = (await queryTool.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        mode: 'list',
        filter: {
          op: FilterOperator.AND,
          operands: [
            { op: FilterOperator.EQ, field: 'state.status', value: 'active' },
            { op: FilterOperator.ELEMENT_MATCH, field: 'state.items' },
          ],
        },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(res.ok).toBe(false);
    expect(res.code).toBe('validation_failed');
    expect((res.hints as string[])[0]).toBe(
      'Use { "op": "element-match", "field": "state.items", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.',
    );
    expect(postCalls).toBe(0);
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

  it('rejects extraneous scope on metrics[] and nested metrics[].expression client-side and enriches backend 400s', async () => {
    const expectedScopeHint =
      '"scope" is only supported on groupBy items (e.g. { "type": "terms", "field": "...", "scope": "root", "alias": "..." }), not on metrics or metrics[].expression. Remove "scope" from metrics.';

    // 1. scope directly on metrics[]
    const metricTopScope = validateAggregationInputs(
      [{ path: 'state.items' }],
      [
        {
          type: 'terms',
          field: 'state.status',
          scope: 'root',
          alias: 'status',
        },
      ],
      [
        {
          type: 'numeric',
          function: 'sum',
          expression: { type: 'field', field: 'totalRealPrice' },
          alias: 'gmv',
          scope: 'root',
        },
      ],
    );
    expect(metricTopScope.ok).toBe(false);
    if (!metricTopScope.ok) {
      expect(metricTopScope.hints).toEqual([expectedScopeHint]);
    }

    // scope combined with conflicting top-level field + expression or another unknown key
    const metricScopeAndField = validateAggregationInputs(
      undefined,
      undefined,
      [
        {
          type: 'numeric',
          function: 'sum',
          field: 'state.amount',
          expression: { type: 'field', field: 'state.amount' },
          scope: 'root',
          alias: 'gmv',
        },
      ],
    );
    expect(metricScopeAndField.ok).toBe(false);
    if (!metricScopeAndField.ok) {
      expect(metricScopeAndField.hints).toContain(expectedScopeHint);
      expect(
        metricScopeAndField.hints.some(h =>
          h.includes('does not take a top-level "field"'),
        ),
      ).toBe(true);
    }

    const metricScopeAndExtra = validateAggregationInputs(
      undefined,
      undefined,
      [{ type: 'count', alias: 'cnt', scope: 'root', foo: 1 }],
    );
    expect(metricScopeAndExtra.ok).toBe(false);
    if (!metricScopeAndExtra.ok) {
      expect(metricScopeAndExtra.hints).toContain(expectedScopeHint);
      expect(
        metricScopeAndExtra.hints.some(h => h.includes('allowed keys')),
      ).toBe(true);
    }

    // 2. scope on metrics[].expression (field, missing-type, binary, unary, case)
    const fieldExprScope = validateAggregationInputs(undefined, undefined, [
      {
        type: 'numeric',
        function: 'sum',
        expression: { type: 'field', field: 'state.amount', scope: 'root' },
        alias: 'gmv',
      },
    ]);
    expect(fieldExprScope.ok).toBe(false);
    if (!fieldExprScope.ok) {
      expect(fieldExprScope.issues[0]).toContain(
        'metrics[0].expression does not support property "scope"',
      );
      expect(fieldExprScope.hints).toContain(expectedScopeHint);
    }

    const missingTypeExprScope = validateAggregationInputs(
      undefined,
      undefined,
      [
        {
          type: 'numeric',
          function: 'sum',
          expression: { field: 'state.amount', scope: 'root' },
          alias: 'gmv',
        },
      ],
    );
    expect(missingTypeExprScope.ok).toBe(false);
    if (!missingTypeExprScope.ok) {
      expect(missingTypeExprScope.hints).toContain(expectedScopeHint);
    }

    const binaryNestedScope = validateAggregationInputs(undefined, undefined, [
      {
        type: 'numeric',
        function: 'sum',
        expression: {
          type: 'binary',
          operator: 'multiply',
          left: { type: 'field', field: 'qty' },
          right: { type: 'field', field: 'unitPrice', scope: 'root' },
        },
        alias: 'revenue',
      },
    ]);
    expect(binaryNestedScope.ok).toBe(false);
    if (!binaryNestedScope.ok) {
      expect(binaryNestedScope.issues[0]).toContain(
        'metrics[0].expression.right does not support property "scope"',
      );
      expect(binaryNestedScope.hints).toContain(expectedScopeHint);
    }

    // Recursive scan across unsupported unary & case expressions (including arrays & depth guard)
    const unaryAndCaseScope = validateAggregationInputs(undefined, undefined, [
      {
        type: 'numeric',
        function: 'sum',
        expression: {
          type: 'unary',
          operand: { type: 'field', field: 'qty', scope: 'root' },
        },
        alias: 'u',
      },
      {
        type: 'numeric',
        function: 'sum',
        expression: {
          type: 'case',
          when: [
            null,
            {
              condition: { op: 'eq', field: 'status', value: 'PAID' },
              then: { type: 'field', field: 'amount', scope: 'root' },
            },
          ],
          else: {
            deep: {
              a: { b: { c: { d: { e: { f: { g: { scope: 'root' } } } } } } },
            },
          },
        },
        alias: 'c',
      },
    ]);
    expect(unaryAndCaseScope.ok).toBe(false);
    if (!unaryAndCaseScope.ok) {
      expect(
        unaryAndCaseScope.issues.some(i =>
          i.includes(
            'metrics[0].expression.operand does not support property "scope"',
          ),
        ),
      ).toBe(true);
      expect(
        unaryAndCaseScope.issues.some(i =>
          i.includes(
            'metrics[1].expression.when[1].then does not support property "scope"',
          ),
        ),
      ).toBe(true);
      expect(unaryAndCaseScope.hints).toContain(expectedScopeHint);
    }

    // 3. scope on derived metrics expression (metric-ref, missing-type, binary, unsupported nested)
    const derivedScope = validateAggregationInputs(undefined, undefined, [
      {
        type: 'derived',
        alias: 'r1',
        expression: {
          type: 'binary',
          operator: 'divide',
          left: { type: 'metric-ref', metric: 'paid', scope: 'root' },
          right: { type: 'metric-ref', metric: 'total' },
        },
      },
      {
        type: 'derived',
        alias: 'r2',
        expression: { metric: 'paid', scope: 'root' },
      },
      {
        type: 'derived',
        alias: 'r3',
        expression: {
          type: 'unary',
          operand: { type: 'metric-ref', metric: 'paid', scope: 'root' },
        },
      },
    ]);
    expect(derivedScope.ok).toBe(false);
    if (!derivedScope.ok) {
      expect(
        derivedScope.issues.some(i =>
          i.includes(
            'metrics[0].expression.left does not support property "scope"',
          ),
        ),
      ).toBe(true);
      expect(
        derivedScope.issues.some(i =>
          i.includes('metrics[1].expression does not support property "scope"'),
        ),
      ).toBe(true);
      expect(
        derivedScope.issues.some(i =>
          i.includes(
            'metrics[2].expression.operand does not support property "scope"',
          ),
        ),
      ).toBe(true);
      expect(derivedScope.hints).toContain(expectedScopeHint);
    }

    // 4. enrichClientError fallback for backend Unknown property [scope] at metrics[...]
    const backendMetricScopeMsg = enrichClientError(
      toolError(
        'validation_failed',
        'Unknown property [scope] at [metrics[0].expression.scope].',
        { details: { status: 400 } },
      ),
    );
    expect(backendMetricScopeMsg.hints?.[0]).toBe(expectedScopeHint);

    const backendMetricScopeViolation = enrichClientError(
      toolError('validation_failed', 'Unknown property [scope].', {
        details: {
          status: 400,
          violations: [
            {
              path: 'metrics[1].scope',
              code: 'unknown-property',
              message: 'Unknown property [scope].',
            },
          ],
        },
      }),
    );
    expect(backendMetricScopeViolation.hints?.[0]).toBe(expectedScopeHint);

    // Unknown property [scope] outside metrics[] keeps generic hint
    const backendNonMetricScope = enrichClientError(
      toolError(
        'validation_failed',
        'Unknown property [scope] at [body.scope].',
        {
          details: { status: 400 },
        },
      ),
      { command: 'crm.customer.CreateCustomer' },
    );
    expect(backendNonMetricScope.hints?.[0]).toContain(
      'Remove undocumented property "scope"',
    );
    expect(backendNonMetricScope.hints?.[0]).toContain('command_schema');

    // 5. End-to-end wow_aggregate rejects metrics[].expression scope client-side (0 POST calls)
    let postCalls = 0;
    stubFetch(req => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      postCalls += 1;
      return jsonResponse({ rows: [] });
    });
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const aggTool = tools.find(t => t.name === 'wow_aggregate')!;
    const aggRes = (await aggTool.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            expression: { type: 'field', field: 'state.amount', scope: 'root' },
            alias: 'total',
          },
        ],
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(aggRes.ok).toBe(false);
    expect(aggRes.code).toBe('validation_failed');
    expect((aggRes.hints as string[])[0]).toBe(expectedScopeHint);
    expect(postCalls).toBe(0);
  });
});
