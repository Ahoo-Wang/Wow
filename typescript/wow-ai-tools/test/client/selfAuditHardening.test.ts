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
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonValue } from '../../src/core/contract.js';
import { WOW_AGGREGATE_PARAMETERS } from '../../src/client/aggregateSchema.js';
import { validateAggregationInputs } from '../../src/client/aggregateValidation.js';
import {
  buildFieldLookup,
  buildFilterValidationFeedback,
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from '../../src/client/descriptorValidation.js';
import { enrichClientError } from '../../src/client/errorHints.js';
import { WOW_QUERY_PARAMETERS } from '../../src/client/querySchema.js';
import { validateToolArgs } from '../../src/client/schemaIssues.js';
import { createWowClientTools } from '../../src/client/index.js';
import {
  rejectForbiddenArgs,
  ServiceRegistry,
  toolError,
} from '../../src/client/serviceRegistry.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

function problemResponse(
  status: number,
  problem: Record<string, unknown>,
): Response {
  return new Response(
    JSON.stringify({
      type: `urn:wow:error:${String(problem.code ?? 'error')}`,
      title: 'Problem',
      status,
      ...problem,
    }),
    {
      status,
      headers: { 'content-type': 'application/problem+json' },
    },
  );
}

describe('wow-client tools self-audit hardening', () => {
  const lookup = buildFieldLookup(TEST_DESCRIPTOR);

  it('enforces essential JSON shape, node caps, and confidential/masked field preflight', () => {
    // Filter shape, logical operands, not, element-match, search, expression, confidential/masked
    expect(
      validateFilterExpression(
        { op: 'not', operand: { op: 'eq', field: 'state.status', value: 'A' } },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        { op: 'not', operand: 'bad' },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toHaveLength(1);
    expect(
      validateFilterExpression(
        { op: FilterOperator.AND, operands: 'bad' },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toHaveLength(1);
    expect(
      validateFilterExpression(
        {
          op: FilterOperator.ELEMENT_MATCH,
          field: 'state.items',
          predicate: 'bad',
        },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toHaveLength(1);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, fields: 'not-array' },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toHaveLength(1);
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.taxId', value: 'x' },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('masked');
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'x', fields: ['state.taxId'] },
        TEST_DESCRIPTOR,
        lookup,
      )[0],
    ).toContain('masked');
    expect(
      buildFilterValidationFeedback(TEST_DESCRIPTOR).sampleFilterableFields
        ?.length,
    ).toBeGreaterThan(0);

    // Sort shape & masked/confidential blocking
    expect(
      validateSortList(
        [{ field: 'state.taxId', direction: 'asc' }],
        TEST_DESCRIPTOR,
        lookup,
      ).ok,
    ).toBe(false);
    expect(
      validateSortList(
        [{ field: 'state.ssn', direction: 'asc' }],
        TEST_DESCRIPTOR,
        lookup,
      ).ok,
    ).toBe(false);

    // Projection unknown key & masked/confidential stripping
    const baseQuery = {
      target: { kind: 'snapshot', context: 'crm', name: 'customer' },
      mode: 'list',
    };
    expect(
      validateToolArgs(
        { ...baseQuery, projection: { fields: ['state.name'] } },
        WOW_QUERY_PARAMETERS,
      ),
    ).toBeDefined();
    expect(validateProjection({ include: ['state.taxId'] }, lookup).ok).toBe(
      false,
    );

    // Aggregation container shape & numeric normalization
    const baseAgg = {
      target: { kind: 'snapshot', context: 'crm', name: 'customer' },
      metrics: [{ type: 'count', alias: 'c' }],
    };
    expect(
      validateToolArgs(
        { ...baseAgg, elements: 'bad' },
        WOW_AGGREGATE_PARAMETERS,
      ),
    ).toBeDefined();
    expect(
      validateToolArgs(
        { ...baseAgg, elements: [{ path: 'state.items', filter: 'bad' }] },
        WOW_AGGREGATE_PARAMETERS,
      ),
    ).toBeDefined();
    expect(
      validateToolArgs(
        { ...baseAgg, groupBy: 'bad' },
        WOW_AGGREGATE_PARAMETERS,
      ),
    ).toBeDefined();
    expect(
      validateToolArgs({ ...baseAgg, metrics: [] }, WOW_AGGREGATE_PARAMETERS),
    ).toBeDefined();
    expect(
      validateToolArgs(
        { ...baseAgg, having: 'bad-having' },
        WOW_AGGREGATE_PARAMETERS,
      ),
    ).toBeDefined();
    expect(
      validateToolArgs(
        { ...baseAgg, sort: 'bad-sort' },
        WOW_AGGREGATE_PARAMETERS,
      ),
    ).toBeDefined();
    expect(
      validateAggregationInputs(
        undefined,
        undefined,
        [{ type: 'count', alias: 'c' }],
        undefined,
        [{ field: '' }],
      ).ok,
    ).toBe(false);
  });

  it('enriches all high-frequency backend QueryErrorCodes, wow.* problem codes, and HTTP statuses', () => {
    // Violation code unknown-field without English regex message
    const unknownField = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [{ code: 'unknown-field', path: 'state.amnt' }],
        },
      }),
      { descriptor: TEST_DESCRIPTOR },
    );
    expect(unknownField.hints?.join(' ')).toContain('state.amount');

    // unsupported-capability with descriptor field (has operators + groups + functions)
    const unsupWithCaps = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'unsupported-capability', path: 'state.amount' },
          ],
        },
      }),
      { descriptor: TEST_DESCRIPTOR },
    );
    expect(unsupWithCaps.hints?.join(' ')).toContain('filter:');
    expect(unsupWithCaps.hints?.join(' ')).toContain('groups:');
    expect(unsupWithCaps.hints?.join(' ')).toContain('functions:');

    // unsupported-capability with field having no capabilities, and with unknown field
    const emptyCapDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        {
          ...TEST_DESCRIPTOR.fields[0],
          path: 'state.opaque',
          filter: { operators: [] },
          aggregate: undefined,
        },
      ],
    };
    const unsupEmpty = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'unsupported-capability', path: 'state.opaque' },
            { code: 'unsupported-capability', path: 'state.missing' },
          ],
        },
      }),
      { descriptor: emptyCapDesc },
    );
    expect(unsupEmpty.hints?.length).toBeGreaterThanOrEqual(2);

    // unsupported-capability without descriptor context
    const unsupNoDesc = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'unsupported-capability', path: 'state.amount' },
          ],
        },
      }),
    );
    expect(unsupNoDesc.hints?.[0]).toContain('model_descriptor');

    // value-mismatch with enum field, non-enum field, and unknown field
    const enumDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        {
          ...TEST_DESCRIPTOR.fields[0],
          path: 'state.status',
          enum: [{ value: 'PAID' }, { value: 'CANCELLED' }],
        },
        {
          ...TEST_DESCRIPTOR.fields[0],
          path: 'state.amount',
          enum: undefined,
        },
      ],
    };
    const valMismatch = enrichClientError(
      toolError('validation_failed', 'Rejected', {
        details: {
          status: 400,
          violations: [
            { code: 'value-mismatch', path: 'state.status' },
            { code: 'value-mismatch', path: 'state.amount' },
            { code: 'value-mismatch', path: 'state.unknown' },
          ],
        },
      }),
      { descriptor: enumDesc },
    );
    expect(valMismatch.hints?.join(' ')).toContain('PAID, CANCELLED');
    expect(valMismatch.hints?.join(' ')).toContain('state.amount');
    expect(valMismatch.hints?.join(' ')).toContain('outside the field type');

    // VIOLATION_HINTS coverage
    for (const code of [
      'unknown-type',
      'count-requires-filter',
      'too-many-groups',
      'invalid-cursor',
      'metric-filter-search',
      'replay-too-long',
      'storage-unsupported',
    ]) {
      const res = enrichClientError(
        toolError('validation_failed', 'Bad query', {
          details: { status: 400, violations: [{ code, path: 'filter' }] },
        }),
      );
      expect(res.hints?.length).toBeGreaterThan(0);
    }

    // PROBLEM_CODE_HINTS via problemCode and errorCode
    const deleted = enrichClientError(
      toolError('failed', 'Deleted', {
        details: { status: 410, problemCode: 'wow.aggregate.deleted' },
      }),
    );
    expect(deleted.hints?.[0]).toContain('RestoreAggregate');

    const cmdUnhandled = enrichClientError(
      toolError('failed', 'Unhandled', {
        details: { errorCode: 'wow.command.unhandled' },
      }),
    );
    expect(cmdUnhandled.hints?.[0]).toContain('catalog_discover');

    // Status 409/429 with known problemCode should not duplicate fallback hint
    const exists409 = enrichClientError(
      toolError('conflict', 'Exists', {
        details: { status: 409, problemCode: 'wow.aggregate.exists' },
      }),
    );
    expect(exists409.hints).toHaveLength(1);
    const rate429 = enrichClientError(
      toolError('failed', 'Rate limited', {
        details: { status: 429, problemCode: 'wow.request.rate-limited' },
      }),
    );
    expect(rate429.hints).toHaveLength(1);

    // HTTP status fallbacks without problemCode (410, 412, 422, 429, 503, 504)
    for (const [status, expected] of [
      [410, 'RestoreAggregate'],
      [412, 'wow_query(mode: "state")'],
      [422, 'rejected'],
      [429, 'rate-limited'],
      [503, 'temporarily unavailable'],
      [504, 'timed out'],
    ] as const) {
      const res = enrichClientError(
        toolError('failed', 'HTTP error', { details: { status } }),
      );
      expect(res.hints?.join(' ')).toContain(expected);
    }

    // Non-string violation code safely ignored
    const badViolation = enrichClientError(
      toolError('validation_failed', 'Bad', {
        details: {
          status: 400,
          violations: [{ code: 123 as unknown as string }],
        },
      }),
    );
    expect(badViolation.hints?.length).toBeGreaterThan(0);
  });

  it('enforces hints on wow_query pagination/stateOptions/aggregateId, wow_aggregate limits/elements, command, catalog, route, and ServiceRegistry', async () => {
    const signal = new AbortController().signal;
    let routeFailMode = false;
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (routeFailMode) {
        return problemResponse(503, {
          code: 'wow.storage.unavailable',
          detail: 'Storage offline',
        });
      }
      return jsonResponse({ list: [], total: 0, exact: true, rows: [] });
    });
    const fetcher = testFetcher();

    // ServiceRegistry & rejectForbiddenArgs hints
    const forbidden = rejectForbiddenArgs({ headers: {} });
    expect(forbidden?.hints?.length).toBeGreaterThan(0);

    const emptyReg = new ServiceRegistry({});
    const emptyRes = emptyReg.resolve();
    expect(emptyRes.ok).toBe(false);
    if (!emptyRes.ok) expect(emptyRes.error.hints?.length).toBeGreaterThan(0);
    const unknownOnEmpty = emptyReg.resolve('crm');
    expect(unknownOnEmpty.ok).toBe(false);
    if (!unknownOnEmpty.ok) {
      expect(unknownOnEmpty.error.hints?.[0]).toContain('No Wow services');
    }

    const multiReg = new ServiceRegistry({
      a: { fetcher, manifest: TEST_MANIFEST },
      b: { fetcher, manifest: TEST_MANIFEST },
    });
    const ambRes = multiReg.resolve();
    expect(ambRes.ok).toBe(false);
    if (!ambRes.ok)
      expect(ambRes.error.hints?.[0]).toContain('Specify "service"');
    const unkRes = multiReg.resolve('c');
    expect(unkRes.ok).toBe(false);
    if (!unkRes.ok) expect(unkRes.error.hints?.[0]).toContain('a, b');

    const tools = createWowClientTools({
      services: { crm: { fetcher, manifest: TEST_MANIFEST } },
      includeCatalogTool: true,
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.UpdateCustomer'],
      },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary', 'crm:exportNotes', 'crm:syncWebhook'],
        allowWriteMethods: false,
      },
    });
    const byName = Object.fromEntries(tools.map(t => [t.name, t]));
    const query = byName.wow_query;
    const aggregate = byName.wow_aggregate;
    const command = byName.wow_command_execute;
    const route = byName.wow_service_route;
    const catalog = byName.catalog_discover;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // wow_query: pagination & stateOptions & path-unsafe aggregateId
    const badPaginations: ToolJsonValue[] = [
      'bad',
      { page: 1 },
      { index: 0 },
      { size: 0 },
      { totalMode: 'EXACT' },
      { cursor: 123 },
    ];
    for (const badPagination of badPaginations) {
      const res = (await query.execute(
        { target, mode: 'paged', pagination: badPagination },
        { signal },
      )) as Record<string, unknown>;
      expect(res.ok).toBe(false);
      expect((res.hints as string[])?.length).toBeGreaterThan(0);
    }

    const badStateOptsList: ToolJsonValue[] = [
      'bad',
      { from: 1 },
      { version: 0 },
      { at: '  ' },
      { includeState: 'yes' },
      { fromVersion: 5, toVersion: 2 },
    ];
    for (const badStateOpts of badStateOptsList) {
      const res = (await query.execute(
        {
          target,
          mode: 'trace',
          aggregateId: 'c-1',
          stateOptions: badStateOpts,
        },
        { signal },
      )) as Record<string, unknown>;
      expect(res.ok).toBe(false);
      expect((res.hints as string[])?.length).toBeGreaterThan(0);
    }

    const dotId = (await query.execute(
      { target, mode: 'state', aggregateId: '..' },
      { signal },
    )) as Record<string, unknown>;
    expect(dotId.ok).toBe(false);
    expect(dotId.message).toContain('cannot be "." or ".."');

    // wow_aggregate: aggregations typo, invalid limit, invalid elements[].filter
    const aggTypo = (await aggregate.execute(
      { target, aggregations: [{ type: 'count', alias: 'c' }] },
      { signal },
    )) as Record<string, unknown>;
    expect(aggTypo.ok).toBe(false);
    expect((aggTypo.hints as string[])[0]).toContain(
      'Rename "aggregations" to "metrics"',
    );

    const badLimit = (await aggregate.execute(
      { target, metrics: [{ type: 'count', alias: 'c' }], limit: 0 },
      { signal },
    )) as Record<string, unknown>;
    expect(badLimit.ok).toBe(false);
    expect(badLimit.message).toMatch(/limit.*>= 1/i);

    const badElemFilter = (await aggregate.execute(
      {
        target,
        elements: [
          {
            path: 'state.items',
            filter: { op: 'eq', field: 'secretCost', value: 10 },
          },
        ],
        metrics: [{ type: 'count', alias: 'c' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badElemFilter.ok).toBe(false);
    expect(badElemFilter.message).toContain('elements[0].filter');
    expect((badElemFilter.hints as string[])?.length).toBeGreaterThan(0);

    // wow_command_execute: waitStage typo & invalid aggregateId
    const waitStageErr = (await command.execute(
      { command: 'crm.customer.UpdateCustomer', waitStage: 'committed' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(waitStageErr.ok).toBe(false);
    expect(waitStageErr.message).toContain('not "waitStage"');

    const badCmdAggId = (await command.execute(
      { command: 'crm.customer.UpdateCustomer', aggregateId: '..' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(badCmdAggId.ok).toBe(false);
    expect(badCmdAggId.message).toContain('cannot be "." or ".."');

    // catalog_discover: invalid scope, target instead of model, invalid model, context command suggestion
    const badScope = (await catalog.execute(
      { action: 'list', scope: 'tables' },
      { signal },
    )) as Record<string, unknown>;
    expect(badScope.ok).toBe(false);
    expect((badScope.hints as string[])[0]).toContain('Set scope to one of');

    const targetTypo = (await catalog.execute(
      { action: 'model_descriptor', target },
      { signal },
    )) as Record<string, unknown>;
    expect(targetTypo.ok).toBe(false);
    expect((targetTypo.hints as string[])[0]).toContain(
      'Rename "target" to "model"',
    );

    const badModelKind = (await catalog.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'table', context: 'crm', name: 'customer' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badModelKind.ok).toBe(false);
    expect((badModelKind.hints as string[])?.length).toBeGreaterThan(0);

    const ctxCmdSuggest = (await catalog.execute(
      { action: 'command_schema', command: 'RunSync' },
      { signal },
    )) as Record<string, unknown>;
    expect(ctxCmdSuggest.ok).toBe(false);
    expect((ctxCmdSuggest.hints as string[])[0]).toContain('wow.job.RunSync');

    // wow_service_route: every toolError path has hints & backend error enrichment
    const unconfirmed = (await route.execute(
      { context: 'crm', route: 'summary' },
      { signal },
    )) as Record<string, unknown>;
    expect(unconfirmed.ok).toBe(false);
    expect((unconfirmed.hints as string[])?.length).toBeGreaterThan(0);

    const routeNotAllowed = (await route.execute(
      { context: 'crm', route: 'unknownRoute' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeNotAllowed.ok).toBe(false);
    expect((routeNotAllowed.hints as string[])[0]).toContain('Allowed routes');

    const noAllowlistTools = createWowClientTools({
      services: {
        crm: { fetcher, allowManifestFetch: false },
      },
      routePolicy: { enabled: true, allowedRoutes: [] },
    });
    const noAllowRoute = noAllowlistTools.find(
      t => t.name === 'wow_service_route',
    )!;
    const emptyAllowRes = (await noAllowRoute.execute(
      { context: 'crm', route: 'any' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(emptyAllowRes.ok).toBe(false);
    expect((emptyAllowRes.hints as string[])[0]).toContain('routePolicy');

    const routeBadCtx = (await route.execute(
      { context: '', route: 'summary' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadCtx.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadName = (await route.execute(
      { context: 'crm', route: '' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadName.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadPath = (await route.execute(
      { context: 'crm', route: 'summary', pathParams: 'bad' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadPath.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadQuery = (await route.execute(
      { context: 'crm', route: 'summary', query: { a: {} } },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadQuery.hints as string[])?.length).toBeGreaterThan(0);

    const routeBadBody = (await route.execute(
      { context: 'crm', route: 'summary', body: 'bad' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect((routeBadBody.hints as string[])?.length).toBeGreaterThan(0);

    const routeWriteBlocked = (await route.execute(
      { context: 'crm', route: 'syncWebhook' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeWriteBlocked.code).toBe('forbidden');
    expect((routeWriteBlocked.hints as string[])?.length).toBeGreaterThan(0);

    const routeMissingPathParam = (await route.execute(
      { context: 'crm', route: 'summary' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeMissingPathParam.code).toBe('validation_failed');
    expect((routeMissingPathParam.hints as string[])?.length).toBeGreaterThan(
      0,
    );

    const routeMissingQueryParam = (await route.execute(
      { context: 'crm', route: 'exportNotes' },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeMissingQueryParam.code).toBe('validation_failed');
    expect((routeMissingQueryParam.hints as string[])?.length).toBeGreaterThan(
      0,
    );

    const routeStale = (await route.execute(
      {
        context: 'crm',
        route: 'summary',
        pathParams: { day: '2026-01-01' },
      },
      { signal, confirmedAt: Date.now() },
    )) as Record<string, unknown>;
    expect(routeStale.code).toBe('stale_confirmation');
    expect((routeStale.hints as string[])?.length).toBeGreaterThan(0);

    // Backend error enrichment on wow_service_route
    routeFailMode = true;
    const failRouteTool = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      routePolicy: {
        enabled: true,
        allowedRoutes: ['crm:summary'],
      },
    }).find(t => t.name === 'wow_service_route')!;
    const routeArgs = {
      context: 'crm',
      route: 'summary',
      pathParams: { day: '2026-01-01' },
    };
    await failRouteTool.confirmation!(routeArgs, { signal, callId: 'r-1' });
    const routeErr = (await failRouteTool.execute(routeArgs, {
      signal,
      callId: 'r-1',
      confirmedAt: Date.now(),
    })) as Record<string, unknown>;
    expect(routeErr.ok).toBe(false);
    expect((routeErr.hints as string[])?.[0]).toContain(
      'temporarily unavailable',
    );
  });
});
