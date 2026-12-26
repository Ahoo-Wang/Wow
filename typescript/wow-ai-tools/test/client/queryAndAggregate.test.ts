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
import { createWowClientTools } from '../../src/client.js';
import { REDACTED_VALUE } from '../../src/client/redact.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

describe('wow_query', () => {
  it('executes single, list, paged, count, cursor, events, state, own_state, and trace with V10 wire shapes, exact numbers, deletion folding, and redaction', async () => {
    const { requests } = stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        const body = req.body as Record<string, unknown>;
        if (body.kind === 'single') {
          if ((body.filter as Record<string, unknown>)?.value === 'missing') {
            return new Response(
              JSON.stringify({
                type: 'urn:wow:error:wow.query.not-found',
                title: 'Not Found',
                status: 404,
                code: 'wow.query.not-found',
              }),
              {
                status: 404,
                headers: { 'content-type': 'application/problem+json' },
              },
            );
          }
          return new Response(
            '{"aggregateId":"c1","state":{"name":"Alice","amount":1234567890123456789.25,"ssn":"123-45-6789","apiKey":"secret-k"}}',
            { status: 200, headers: { 'content-type': 'application/json' } },
          );
        }
        if (body.kind === 'list') {
          return jsonResponse({
            list: [
              {
                aggregateId: 'c1',
                state: { name: 'Alice', ssn: '999', password: 'pw' },
              },
            ],
            limited: false,
          });
        }
        if (body.kind === 'paged') {
          return jsonResponse({
            total: 1,
            exact: true,
            list: [{ aggregateId: 'c1', state: { name: 'Alice', ssn: '999' } }],
          });
        }
        if (body.kind === 'cursor') {
          return jsonResponse({
            nextCursor: 'cur-2',
            list: [{ aggregateId: 'c1', state: { name: 'Alice' } }],
          });
        }
        if (body.kind === 'count') {
          return jsonResponse({ count: 7, exact: true });
        }
      }
      if (
        req.method === 'GET' &&
        req.url.includes('/crm/customer/c1/state/trace')
      ) {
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
              commandId: 'cmd1',
              requestId: 'req1',
              commandType: 'crm.customer.CreateCustomer',
              ownerId: 'u1',
              spaceId: null,
              operator: null,
              access: {},
              deleted: false,
              state: { name: 'Alice', ssn: '111', secret: 'shh' },
              events: [],
            },
          ],
        });
      }
      if (
        req.method === 'GET' &&
        req.url.includes('/crm/customer/missing/state')
      ) {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.aggregate.not-found',
            title: 'Not Found',
            status: 404,
            code: 'wow.aggregate.not-found',
          }),
          {
            status: 404,
            headers: { 'content-type': 'application/problem+json' },
          },
        );
      }
      if (req.method === 'GET' && req.url.includes('/crm/customer/c1/state')) {
        return jsonResponse({
          tenantId: 't1',
          aggregateId: 'c1',
          version: 2,
          ownerId: 'u1',
          spaceId: null,
          deleted: false,
          access: {},
          firstEventTime: 1000,
          lastEventTime: 2000,
          operator: null,
          firstOperator: null,
          schedules: {},
          state: { name: 'Alice', ssn: '111', token: 'tok' },
        });
      }
      if (req.method === 'GET' && req.url.includes('/crm/profile/state')) {
        if (req.url.includes('version=99')) {
          return new Response(
            JSON.stringify({
              type: 'urn:wow:error:wow.aggregate.not-found',
              title: 'Not Found',
              status: 404,
              code: 'wow.aggregate.not-found',
            }),
            {
              status: 404,
              headers: { 'content-type': 'application/problem+json' },
            },
          );
        }
        return jsonResponse({
          tenantId: 't1',
          aggregateId: 'u1',
          version: 1,
          ownerId: 'u1',
          spaceId: null,
          deleted: false,
          access: {},
          firstEventTime: 1000,
          lastEventTime: 1000,
          operator: null,
          firstOperator: null,
          schedules: {},
          state: { nickname: 'Bob', password: 'pw' },
        });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const query = tools.find(t => t.name === 'wow_query')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    const singleRes = (await query.execute(
      {
        target,
        mode: 'single',
        filter: { op: 'eq', field: 'state.status', value: 'active' },
        sort: [{ field: 'state.name', direction: 'asc' }],
        deletion: 'active',
        projection: { include: ['state.name', 'state.amount', 'state.ssn'] },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(singleRes.ok).toBe(true);
    const singleData = singleRes.data as Record<
      string,
      Record<string, unknown>
    >;
    expect(singleData.state.amount).toBe('1234567890123456789.25');
    expect(singleData.state.ssn).toBe(REDACTED_VALUE);
    expect(singleData.state.apiKey).toBe(REDACTED_VALUE);

    const singlePost = requests.find(
      r =>
        r.method === 'POST' &&
        (r.body as Record<string, unknown>).kind === 'single',
    )!;
    expect(singlePost.body).toMatchObject({
      kind: 'single',
      filter: {
        op: 'and',
        operands: [
          { op: 'eq', field: 'state.status', value: 'active' },
          { op: 'deletion', state: 'active' },
        ],
      },
      projection: { include: ['state.name', 'state.amount'] },
    });

    // single returning undefined -> data: null
    expect(
      await query.execute(
        {
          target,
          mode: 'single',
          filter: { op: 'eq', field: 'state.status', value: 'missing' },
        },
        { signal },
      ),
    ).toMatchObject({ ok: true, data: null });

    // list
    const listRes = (await query.execute(
      {
        target,
        mode: 'list',
        deletion: 'all',
        sort: [{ field: 'state.name', direction: 'asc' }],
        pagination: { size: 999 },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(listRes.ok).toBe(true);
    expect((listRes.data as Record<string, unknown>).limit).toBe(50);

    // paged (explicit & default pagination)
    const pagedRes = (await query.execute(
      {
        target,
        mode: 'paged',
        sort: [{ field: 'state.name', direction: 'asc' }],
        pagination: { index: 2, size: 10, totalMode: 'exact' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(pagedRes.ok).toBe(true);
    expect(pagedRes.data).toMatchObject({ index: 2, size: 10, total: 1 });
    expect(
      await query.execute({ target, mode: 'paged' }, { signal }),
    ).toMatchObject({ ok: true });

    // cursor (with and without cursor/sort)
    const cursorRes = (await query.execute(
      {
        target,
        mode: 'cursor',
        sort: [{ field: 'aggregateId', direction: 'asc' }],
        pagination: { size: 10, cursor: 'cur-1' },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(cursorRes.ok).toBe(true);
    expect((cursorRes.data as Record<string, unknown>).nextCursor).toBe(
      'cur-2',
    );
    expect(
      await query.execute({ target, mode: 'cursor' }, { signal }),
    ).toMatchObject({ ok: true });

    // count (with and without size)
    expect(
      await query.execute(
        { target, mode: 'count', pagination: { size: 100 } },
        { signal },
      ),
    ).toMatchObject({ ok: true, data: { count: 7, exact: true } });
    expect(
      await query.execute({ target, mode: 'count' }, { signal }),
    ).toMatchObject({ ok: true });

    // events mode routes to /events/query
    const eventsRes = (await query.execute(
      { target, mode: 'events' },
      { signal },
    )) as Record<string, unknown>;
    expect(eventsRes.ok).toBe(true);
    expect(
      requests.some(r => r.url.endsWith('/crm/customer/events/query')),
    ).toBe(true);

    // state (minVersion, at, empty stateOptions, missing aggregate -> null)
    const stateRes = (await query.execute(
      {
        target,
        mode: 'state',
        aggregateId: 'c1',
        stateOptions: { minVersion: 2 },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(stateRes.ok).toBe(true);
    expect(
      (stateRes.data as Record<string, Record<string, unknown>>).state,
    ).toEqual({
      name: 'Alice',
      ssn: REDACTED_VALUE,
      token: REDACTED_VALUE,
    });
    expect(
      await query.execute(
        {
          target,
          mode: 'state',
          aggregateId: 'c1',
          stateOptions: { at: '2026-01-01T00:00:00Z' },
        },
        { signal },
      ),
    ).toMatchObject({ ok: true });
    expect(
      await query.execute(
        { target, mode: 'state', aggregateId: 'c1', stateOptions: {} },
        { signal },
      ),
    ).toMatchObject({ ok: true });
    expect(
      await query.execute(
        { target, mode: 'state', aggregateId: 'missing' },
        { signal },
      ),
    ).toMatchObject({ ok: true, data: null });

    // own_state (version & empty)
    const ownRes = (await query.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'profile' },
        mode: 'own_state',
        stateOptions: { version: 1 },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(ownRes.ok).toBe(true);
    expect(
      (ownRes.data as Record<string, Record<string, unknown>>).state.password,
    ).toBe(REDACTED_VALUE);
    expect(
      await query.execute(
        {
          target: { kind: 'snapshot', context: 'crm', name: 'profile' },
          mode: 'own_state',
        },
        { signal },
      ),
    ).toMatchObject({ ok: true });

    expect(
      await query.execute(
        {
          target: { kind: 'snapshot', context: 'crm', name: 'profile' },
          mode: 'own_state',
          stateOptions: { version: 99 },
        },
        { signal },
      ),
    ).toMatchObject({ ok: true, data: null });

    // trace (with and without explicit bounds)
    expect(
      await query.execute(
        { target, mode: 'trace', aggregateId: 'c1' },
        { signal },
      ),
    ).toMatchObject({ ok: true });
    const traceRes = (await query.execute(
      {
        target,
        mode: 'trace',
        aggregateId: 'c1',
        includeState: true,
        stateOptions: { fromVersion: 1, toVersion: 5, limit: 10 },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(traceRes.ok).toBe(true);
    const commits = (traceRes.data as Record<string, unknown>).commits as Array<
      Record<string, Record<string, unknown>>
    >;
    expect(commits[0].state.ssn).toBe(REDACTED_VALUE);
    expect(commits[0].state.secret).toBe(REDACTED_VALUE);
  });

  it('redacts descriptor confidential fields on cold-cache state, own_state, and trace calls and enforces maxOutputBytes on single/state/own_state', async () => {
    let serveDescriptor = true;
    stubFetch(req => {
      if (req.signal?.aborted) {
        throw new DOMException('Aborted', 'AbortError');
      }
      if (req.method === 'GET' && req.url.endsWith('/snapshot/query')) {
        if (!serveDescriptor) {
          return new Response(null, { status: 404 });
        }
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (req.method === 'POST' && req.url.endsWith('/snapshot/query')) {
        return jsonResponse({
          aggregateId: 'c1',
          state: { name: 'A'.repeat(1200), ssn: '123', taxId: 'T-1' },
        });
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
              commandId: 'cmd1',
              requestId: 'req1',
              commandType: 'crm.customer.CreateCustomer',
              ownerId: 'u1',
              spaceId: null,
              operator: null,
              access: {},
              deleted: false,
              state: { name: 'Alice', ssn: 'cold-ssn', taxId: 'cold-tax' },
              events: [],
            },
          ],
        });
      }
      if (req.method === 'GET' && req.url.includes('/crm/profile/state')) {
        return jsonResponse({
          tenantId: 't1',
          aggregateId: 'u1',
          version: 1,
          ownerId: 'u1',
          spaceId: null,
          deleted: false,
          access: {},
          firstEventTime: 1000,
          lastEventTime: 1000,
          operator: null,
          firstOperator: null,
          schedules: {},
          state: {
            nickname: 'B'.repeat(1000),
            ssn: 'cold-own-ssn',
            taxId: 'cold-own-tax',
          },
        });
      }
      if (req.method === 'GET' && req.url.includes('/crm/customer/c1/state')) {
        return jsonResponse({
          tenantId: 't1',
          aggregateId: 'c1',
          version: 1,
          ownerId: 'u1',
          spaceId: null,
          deleted: false,
          access: {},
          firstEventTime: 1000,
          lastEventTime: 1000,
          operator: null,
          firstOperator: null,
          schedules: {},
          state: { name: 'Alice', ssn: 'cold-ssn', taxId: 'cold-tax' },
        });
      }
      return new Response(null, { status: 404 });
    });

    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 1. Cold-cache state redacts descriptor confidential/masked fields immediately
    const coldStateTool = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const coldState = (await coldStateTool.execute(
      { target, mode: 'state', aggregateId: 'c1' },
      { signal },
    )) as Record<string, unknown>;
    expect(coldState.ok).toBe(true);
    expect(
      (coldState.data as Record<string, Record<string, unknown>>).state,
    ).toEqual({
      name: 'Alice',
      ssn: REDACTED_VALUE,
      taxId: REDACTED_VALUE,
    });

    // 2. Cold-cache trace redacts descriptor confidential/masked fields immediately
    const coldTraceTool = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const coldTrace = (await coldTraceTool.execute(
      { target, mode: 'trace', aggregateId: 'c1', includeState: true },
      { signal },
    )) as Record<string, unknown>;
    expect(coldTrace.ok).toBe(true);
    const traceCommits = (coldTrace.data as Record<string, unknown>)
      .commits as Array<Record<string, Record<string, unknown>>>;
    expect(traceCommits[0].state).toEqual({
      name: 'Alice',
      ssn: REDACTED_VALUE,
      taxId: REDACTED_VALUE,
    });

    // 3. Cold-cache own_state + budget cap on own_state, state, and single
    const tightQuery = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      maxOutputBytes: 400,
    }).find(t => t.name === 'wow_query')!;

    const coldOwn = (await tightQuery.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'profile' },
        mode: 'own_state',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(coldOwn).toMatchObject({ ok: true, outputTruncated: true });
    expect(String(coldOwn.data)).not.toContain('cold-own-ssn');
    expect(String(coldOwn.data)).not.toContain('cold-own-tax');

    const cappedSingle = await tightQuery.execute(
      { target, mode: 'single' },
      { signal },
    );
    expect(cappedSingle).toMatchObject({ ok: true, outputTruncated: true });

    const cappedState = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      maxOutputBytes: 200,
    }).find(t => t.name === 'wow_query')!;
    expect(
      await cappedState.execute(
        { target, mode: 'state', aggregateId: 'c1' },
        { signal },
      ),
    ).toMatchObject({ ok: true, outputTruncated: true });

    // 4. Cold-cache falls back gracefully when snapshot descriptor is unavailable (404),
    //    and re-throws when aborted.
    serveDescriptor = false;
    const fallbackTool = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    expect(
      await fallbackTool.execute(
        { target, mode: 'state', aggregateId: 'c1' },
        { signal },
      ),
    ).toMatchObject({ ok: true });

    const aborted = new AbortController();
    aborted.abort();
    expect(
      await fallbackTool.execute(
        { target, mode: 'state', aggregateId: 'c1' },
        { signal: aborted.signal },
      ),
    ).toMatchObject({ ok: false, code: 'aborted' });
  });

  it('validates descriptor restrictions, argument errors, forbidden overrides, dataset paths, errors, and budget truncation', async () => {
    const restrictedDescriptor = {
      ...TEST_DESCRIPTOR,
      record: { ...TEST_DESCRIPTOR.record, paging: ['list'] },
    };
    const { requests } = stubFetch(req => {
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse(TEST_DATASETS);
      }
      if (req.url.includes('/crm/profile/')) {
        return new Response(null, { status: 500 });
      }
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(restrictedDescriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        return jsonResponse({
          list: Array.from({ length: 15 }, (_, i) => ({
            id: `r-${i}`,
            text: 'a'.repeat(80),
          })),
          limited: false,
        });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      includeCatalogTool: true,
      maxOutputBytes: 400,
    });
    const discover = tools.find(t => t.name === 'catalog_discover')!;
    const query = tools.find(t => t.name === 'wow_query')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // Argument & service validation
    expect(await query.execute({ mode: 'list' }, { signal })).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
    });
    expect(
      await query.execute({ target, mode: 'invalid' }, { signal }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(
      await query.execute(
        { target, mode: 'list', service: 'nope' },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'not_found' });
    expect(
      await query.execute({ target, mode: 'state' }, { signal }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(
      await query.execute(
        {
          target,
          mode: 'own_state',
          stateOptions: { version: 1, minVersion: 2 },
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Server error catch on a manifest-declared aggregate
    expect(
      await query.execute(
        {
          target: { kind: 'snapshot', context: 'crm', name: 'profile' },
          mode: 'list',
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'failed' });

    // Forbidden overrides rejected
    expect(
      await query.execute(
        { target, mode: 'list', targetTenant: 't2', space: 's2' },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden_argument' });

    // Confidential & non-comparable filter rejected
    expect(
      await query.execute(
        {
          target,
          mode: 'list',
          filter: { op: 'eq', field: 'state.ssn', value: '123' },
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    expect(
      await query.execute(
        {
          target,
          mode: 'list',
          filter: { op: 'search', value: '123', fields: ['state.phone'] },
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Expression filter referencing confidential field rejected
    expect(
      await query.execute(
        {
          target,
          mode: 'list',
          filter: {
            op: 'expression',
            expression: {
              type: 'binary',
              operator: 'add',
              left: { type: 'field', field: 'state.ssn' },
              right: { type: 'constant', value: 1 },
            },
            operator: 'gt',
            value: 0,
          },
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Invalid deletion, confidential sort, unsupported paging
    expect(
      await query.execute(
        { target, mode: 'list', deletion: 'ACTIVE' },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    expect(
      await query.execute(
        {
          target,
          mode: 'list',
          sort: [{ field: 'state.ssn', direction: 'asc' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    expect(
      await query.execute(
        {
          target,
          mode: 'list',
          projection: { include: ['state.ssn'] },
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    expect(
      await query.execute({ target, mode: 'paged' }, { signal }),
    ).toMatchObject({ ok: false, code: 'unsupported' });
    expect(
      await query.execute({ target, mode: 'cursor' }, { signal }),
    ).toMatchObject({ ok: false, code: 'unsupported' });

    expect(
      await query.execute(
        {
          target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
          mode: 'state',
          aggregateId: '1',
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(
      await query.execute(
        {
          target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
          mode: 'events',
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(
      await query.execute(
        {
          target,
          mode: 'state',
          aggregateId: 'c1',
          stateOptions: { version: 1, at: '2026-01-01T00:00:00Z' },
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Discover dataset first so BFF path is cached, then query dataset with budget truncation
    await discover.execute({ action: 'list', scope: 'datasets' }, { signal });
    const dsRes = (await query.execute(
      {
        target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
        mode: 'list',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(dsRes.ok).toBe(true);
    expect(dsRes.outputTruncated).toBe(true);
    expect(
      requests.some(r =>
        r.url.includes('/bff/crm/wow/dataset/crm/orders_wide/query'),
      ),
    ).toBe(true);
  });
});

describe('wow_aggregate', () => {
  it('executes V10 aggregations with exact numbers, chart suggestions, elements, and full descriptor/admit validation', async () => {
    const customDescriptor = TEST_DESCRIPTOR;
    stubFetch(req => {
      if (req.url.includes('/crm/profile/')) {
        return new Response(null, { status: 500 });
      }
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(customDescriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        return new Response(
          '{"rows":[{"status":"active","totalAmount":9007199254740995,"cnt":4}]}',
          { status: 200, headers: { 'content-type': 'application/json' } },
        );
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      resolveDefinitionId: t => `${t.context}.${t.name}`,
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 1. Terms + numeric + having -> pie suggestion
    const pieRes = (await agg.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            expression: { type: 'field', field: 'state.amount' },
            alias: 'totalAmount',
          },
        ],
        having: {
          type: 'condition',
          metric: 'totalAmount',
          operator: 'gt',
          value: 0,
        },
        sort: [{ field: 'totalAmount', direction: 'desc' }],
        deletion: 'active',
        limit: 20,
      },
      { signal },
    )) as Record<string, unknown>;
    expect(pieRes.ok).toBe(true);
    expect((pieRes.rows as Array<Record<string, unknown>>)[0].totalAmount).toBe(
      '9007199254740995',
    );
    expect(pieRes.visualSuggestion).toMatchObject({
      definitionId: 'crm.customer',
      recommendedChartType: 'pie',
      suggestedAnalysisConfig: {
        kind: 'analysis',
        sort: [{ alias: 'totalAmount', direction: 'desc' }],
        layout: 'chart',
        chart: { type: 'pie' },
      },
    });

    // 2. No groupBy -> metric chart suggestion
    expect(
      (
        (await agg.execute(
          { target, metrics: [{ type: 'count', alias: 'cnt' }] },
          { signal },
        )) as Record<string, unknown>
      ).visualSuggestion,
    ).toMatchObject({ recommendedChartType: 'metric' });

    // 3. Date histogram -> line chart suggestion with binary derived window
    expect(
      (
        (await agg.execute(
          {
            target,
            groupBy: [
              {
                type: 'date-histogram',
                field: 'state.createdAt',
                unit: 'month',
                alias: 'month',
              },
            ],
            metrics: [
              { type: 'count', alias: 'cnt' },
              {
                type: 'derived',
                alias: 'share',
                expression: {
                  type: 'binary',
                  operator: 'divide',
                  left: { type: 'metric-ref', metric: 'cnt' },
                  right: {
                    type: 'running',
                    metric: 'cnt',
                    order: { field: 'month', direction: 'asc' },
                  },
                },
              },
            ],
          },
          { signal },
        )) as Record<string, unknown>
      ).visualSuggestion,
    ).toMatchObject({ recommendedChartType: 'line' });

    // 4. Two groups + 1 metric -> heatmap; 1 group + 2 metrics -> bar
    expect(
      (
        (await agg.execute(
          {
            target,
            groupBy: [
              { type: 'terms', field: 'state.status', alias: 'status' },
              { type: 'terms', field: 'state.name', alias: 'name' },
            ],
            metrics: [{ type: 'count', alias: 'cnt' }],
          },
          { signal },
        )) as Record<string, unknown>
      ).visualSuggestion,
    ).toMatchObject({ recommendedChartType: 'heatmap' });

    expect(
      (
        (await agg.execute(
          {
            target,
            groupBy: [
              { type: 'terms', field: 'state.status', alias: 'status' },
            ],
            metrics: [
              { type: 'count', alias: 'c1' },
              {
                type: 'distinct-count',
                expression: { type: 'field', field: 'state.name' },
                alias: 'c2',
              },
            ],
          },
          { signal },
        )) as Record<string, unknown>
      ).visualSuggestion,
    ).toMatchObject({ recommendedChartType: 'bar' });

    // 5. Elements expansion + root scope group + constant expr + metric filter + visualSuggestion without resolveDefinitionId
    const noResolverTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const noResolverAgg = noResolverTools.find(
      t => t.name === 'wow_aggregate',
    )!;
    const elemWithChart = (await noResolverAgg.execute(
      {
        target,
        elements: [{ path: 'state.items' }],
        groupBy: [
          {
            type: 'terms',
            field: 'state.status',
            scope: 'root',
            alias: 'status',
          },
          { type: 'terms', field: 'sku', alias: 'sku' },
        ],
        metrics: [
          {
            type: 'count',
            alias: 'cnt',
            filter: { op: 'eq', field: 'sku', value: 'A1' },
          },
          { type: 'any', field: 'sku', alias: 'sampleSku' },
          {
            type: 'numeric',
            function: 'sum',
            expression: { type: 'constant', value: 1 },
            alias: 'ones',
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(elemWithChart).toMatchObject({
      ok: true,
      visualSuggestion: { definitionId: null, recommendedChartType: 'bar' },
    });

    // Undeclared dynamic group field
    const dynRes = (await agg.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.dynamicKey', alias: 'dyn' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
        suggestChart: false,
      },
      { signal },
    )) as Record<string, unknown>;
    expect(dynRes.ok).toBe(true);
    expect(dynRes.visualSuggestion).toBeUndefined();

    // 6. Argument / service / deletion / filter / descriptor / admit validation errors
    expect(
      await agg.execute(
        { metrics: [{ type: 'count', alias: 'c' }] },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(
      await agg.execute({ target, metrics: [] }, { signal }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(
      await agg.execute(
        { target, service: 'nope', metrics: [{ type: 'count', alias: 'c' }] },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'not_found' });
    expect(
      await agg.execute(
        { target, deletion: 'BAD', metrics: [{ type: 'count', alias: 'c' }] },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(
      await agg.execute(
        {
          target,
          filter: { op: 'eq', field: 'state.ssn', value: '1' },
          metrics: [{ type: 'count', alias: 'c' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Confidential field in group, any metric, date-diff, binary expression
    expect(
      await agg.execute(
        {
          target,
          groupBy: [{ type: 'terms', field: 'state.ssn', alias: 'ssn' }],
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(
      await agg.execute(
        {
          target,
          metrics: [{ type: 'any', field: 'state.ssn', alias: 's' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(
      await agg.execute(
        {
          target,
          metrics: [
            {
              type: 'numeric',
              function: 'avg',
              expression: {
                type: 'date-diff',
                from: 'state.ssn',
                to: 'state.createdAt',
                unit: 'hour',
              },
              alias: 'd',
            },
          ],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(
      await agg.execute(
        {
          target,
          metrics: [
            {
              type: 'numeric',
              function: 'sum',
              expression: {
                type: 'binary',
                operator: 'add',
                left: { type: 'field', field: 'state.amount' },
                right: { type: 'field', field: 'state.ssn' },
              },
              alias: 'b',
            },
          ],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Duplicate alias caught by aggregation.query()
    expect(
      await agg.execute(
        {
          target,
          groupBy: [{ type: 'terms', field: 'state.status', alias: 'dup' }],
          metrics: [{ type: 'count', alias: 'dup' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Expression-based terms/histogram group (using `expression`, not `field`)
    expect(
      await agg.execute(
        {
          target,
          groupBy: [
            {
              type: 'histogram',
              expression: {
                type: 'binary',
                operator: 'multiply',
                left: { type: 'field', field: 'state.amount' },
                right: { type: 'constant', value: 100 },
              },
              interval: 100,
              alias: 'centsBucket',
            },
          ],
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: true });

    // Protected field inside group.expression rejected
    expect(
      await agg.execute(
        {
          target,
          groupBy: [
            {
              type: 'histogram',
              expression: { type: 'field', field: 'state.ssn' },
              interval: 10,
              alias: 'badExprGroup',
            },
          ],
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Protected field inside elements[].filter rejected
    expect(
      await agg.execute(
        {
          target,
          elements: [
            {
              path: 'state.items',
              filter: { op: 'eq', field: 'secretCost', value: 10 },
            },
          ],
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Protected field in first/last metric.orderBy rejected
    expect(
      await agg.execute(
        {
          target,
          metrics: [
            {
              type: 'first',
              field: 'state.name',
              orderBy: 'state.ssn',
              alias: 'firstName',
            },
          ],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    // Network error on a manifest-declared aggregate & forbidden override
    expect(
      await agg.execute(
        {
          target: { kind: 'snapshot', context: 'crm', name: 'profile' },
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'failed' });
    expect(
      await agg.execute(
        {
          target,
          metrics: [{ type: 'count', alias: 'cnt' }],
          targetScope: { tenantId: 'other' },
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden_argument' });

    // canAccess guards wow_query and wow_aggregate with zero HTTP calls
    const { requests: guardedRequests } = stubFetch(() =>
      jsonResponse(TEST_DESCRIPTOR),
    );
    const guardedTools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      canAccess: subject =>
        !(subject.kind === 'aggregate' && subject.name === 'customer') &&
        !(subject.kind === 'dataset' && subject.name === 'orders_wide'),
    });
    const guardedQuery = guardedTools.find(t => t.name === 'wow_query')!;
    const guardedAgg = guardedTools.find(t => t.name === 'wow_aggregate')!;
    expect(
      await guardedQuery.execute({ target, mode: 'list' }, { signal }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(
      await guardedQuery.execute(
        {
          target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
          mode: 'list',
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(
      await guardedAgg.execute(
        { target, metrics: [{ type: 'count', alias: 'cnt' }] },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(
      await guardedAgg.execute(
        {
          target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal },
      ),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(guardedRequests).toHaveLength(0);
  });

  it('writes active queryLimits.maxSize and maxTraceCommits as schema maximums (#10567)', async () => {
    const defaultQuery = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const defaultProps = defaultQuery.parameters.properties as Record<
      string,
      { properties?: Record<string, { maximum?: number }> }
    >;
    expect(defaultProps.pagination.properties?.size.maximum).toBe(100);
    expect(defaultProps.stateOptions.properties?.limit.maximum).toBe(50);

    const raisedDescriptor = {
      ...TEST_DESCRIPTOR,
      limits: {
        ...TEST_DESCRIPTOR.limits,
        maxListSize: 500,
        maxPageSize: 500,
      },
    };
    let sentLimit: unknown;
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(raisedDescriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        const body = req.body as Record<string, unknown>;
        sentLimit = body.limit;
        return jsonResponse({ list: [], limited: false });
      }
      return jsonResponse({});
    });

    const raisedQuery = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      queryLimits: { maxSize: 500, maxTraceCommits: 120 },
    }).find(t => t.name === 'wow_query')!;
    const raisedProps = raisedQuery.parameters.properties as Record<
      string,
      { properties?: Record<string, { maximum?: number }> }
    >;
    expect(raisedProps.pagination.properties?.size.maximum).toBe(500);
    expect(raisedProps.stateOptions.properties?.limit.maximum).toBe(120);

    const answer = await raisedQuery.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        mode: 'list',
        pagination: { size: 500 },
      },
      { signal: new AbortController().signal },
    );
    expect(answer).toMatchObject({ ok: true });
    expect(sentLimit).toBe(500);
  });

  it('omits nextCursor when a cursor page exceeds the byte budget and keeps it when the page fits (#10460)', async () => {
    const bigText = 'x'.repeat(900);
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        const body = req.body as Record<string, unknown>;
        if (body.kind === 'cursor') {
          const size = Number(body.size ?? 20);
          return jsonResponse({
            nextCursor: 'cur-page-2',
            list: Array.from({ length: size }, (_, i) => ({
              aggregateId: `c${i + 1}`,
              state: { name: `Row ${i + 1} ${bigText}` },
            })),
          });
        }
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      maxOutputBytes: 2_500,
    });
    const query = tools.find(t => t.name === 'wow_query')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 5 large rows exceed 2,500 B -> rows cut, nextCursor omitted, warning tells to re-run from same cursor
    const cut = (await query.execute(
      { target, mode: 'cursor', pagination: { size: 5 } },
      { signal },
    )) as Record<string, unknown>;
    expect(cut.ok).toBe(true);
    expect(cut.outputTruncated).toBe(true);
    const cutData = cut.data as Record<string, unknown>;
    expect('nextCursor' in cutData).toBe(false);
    expect((cutData.list as unknown[]).length).toBeLessThan(5);
    expect(
      (cut.warnings as string[]).some(
        w => w.includes('same cursor') && w.includes('nextCursor'),
      ),
    ).toBe(true);

    // 1 row fits cleanly -> nextCursor preserved
    const fits = (await query.execute(
      { target, mode: 'cursor', pagination: { size: 1 } },
      { signal },
    )) as Record<string, unknown>;
    expect(fits.ok).toBe(true);
    expect(fits.outputTruncated).toBe(false);
    expect((fits.data as Record<string, unknown>).nextCursor).toBe(
      'cur-page-2',
    );
  });

  it('advances trace next to the first omitted commit and passes over a single commit larger than the budget (#10460)', async () => {
    const makeCommit = (version: number, payloadSize: number) => ({
      aggregateId: 'c1',
      tenantId: 't1',
      version,
      commitTime: 1000 * version,
      commandId: `cmd-${version}`,
      requestId: `req-${version}`,
      commandType: 'crm.customer.UpdateCustomer',
      ownerId: 'u1',
      spaceId: null,
      operator: null,
      access: {},
      deleted: false,
      events: [{ name: 'Updated', body: { note: 'a'.repeat(payloadSize) } }],
    });
    const allCommits = [1, 2, 3, 4].map(v => makeCommit(v, 500));

    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(TEST_DESCRIPTOR);
      }
      if (
        req.method === 'GET' &&
        req.url.includes('/crm/customer/c1/state/trace')
      ) {
        const url = new URL(req.url);
        const from = Number(url.searchParams.get('from') ?? 1);
        const slice = allCommits.filter(c => c.version >= from);
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'c1',
          },
          next: null,
          commits: slice,
        });
      }
      if (
        req.method === 'GET' &&
        req.url.includes('/crm/customer/huge/state/trace')
      ) {
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'huge',
          },
          next: 9,
          commits: [makeCommit(5, 4_000), makeCommit(6, 50)],
        });
      }
      if (
        req.method === 'GET' &&
        req.url.includes('/crm/customer/huge-only/state/trace')
      ) {
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'huge-only',
          },
          next: 12,
          commits: [makeCommit(11, 4_000)],
        });
      }
      if (
        req.method === 'GET' &&
        req.url.includes('/crm/customer/huge-last/state/trace')
      ) {
        return jsonResponse({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'huge-last',
          },
          next: null,
          commits: [makeCommit(20, 4_000)],
        });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      maxOutputBytes: 2_300,
    });
    const query = tools.find(t => t.name === 'wow_query')!;
    const signal = new AbortController().signal;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // Walk all 4 commits by following data.next -> every version delivered once
    const seen: number[] = [];
    let fromVersion: number | null = 1;
    let steps = 0;
    while (fromVersion !== null && steps < 5) {
      steps += 1;
      const res = (await query.execute(
        {
          target,
          mode: 'trace',
          aggregateId: 'c1',
          stateOptions: { fromVersion },
        },
        { signal },
      )) as Record<string, unknown>;
      expect(res.ok).toBe(true);
      const data = res.data as {
        next: number | null;
        commits: Array<{ version: number }>;
      };
      for (const c of data.commits) seen.push(c.version);
      fromVersion = data.next;
    }
    expect(steps).toBeGreaterThan(1);
    expect(seen).toEqual([1, 2, 3, 4]);

    // First commit alone exceeds budget (default includeState: false), followed by commit 6 -> next is 6,
    // warning names version 5, says continue from data.next, and does not advise retrying with includeState: false
    const skippedWithNext = (await query.execute(
      { target, mode: 'trace', aggregateId: 'huge' },
      { signal },
    )) as Record<string, unknown>;
    expect(skippedWithNext.ok).toBe(true);
    expect(skippedWithNext.outputTruncated).toBe(true);
    expect(skippedWithNext.data).toMatchObject({
      next: 6,
      returnedCount: 0,
      commits: [],
    });
    const skippedWithNextWarning = (skippedWithNext.warnings as string[]).join(
      ' ',
    );
    expect(skippedWithNextWarning).toContain('version 5');
    expect(skippedWithNextWarning).toContain('even with includeState: false');
    expect(skippedWithNextWarning).toContain('continue from data.next');
    expect(skippedWithNextWarning).not.toContain('inspect version 5');

    // Only commit on page exceeds budget -> next falls back to service's trace.next (12) and warning names 11
    const skippedOnly = (await query.execute(
      { target, mode: 'trace', aggregateId: 'huge-only' },
      { signal },
    )) as Record<string, unknown>;
    expect(skippedOnly.ok).toBe(true);
    expect(skippedOnly.outputTruncated).toBe(true);
    expect(skippedOnly.data).toMatchObject({
      next: 12,
      returnedCount: 0,
      commits: [],
    });
    expect(
      (skippedOnly.warnings as string[]).some(w => w.includes('version 11')),
    ).toBe(true);

    // Oversized final commit (next: null) with includeState: true advises includeState: false and does not claim data.next
    const skippedLastWithState = (await query.execute(
      {
        target,
        mode: 'trace',
        aggregateId: 'huge-last',
        includeState: true,
      },
      { signal },
    )) as Record<string, unknown>;
    expect(skippedLastWithState.ok).toBe(true);
    expect(skippedLastWithState.outputTruncated).toBe(true);
    expect(skippedLastWithState.data).toMatchObject({
      next: null,
      returnedCount: 0,
      commits: [],
    });
    const skippedLastWarning = (skippedLastWithState.warnings as string[]).join(
      ' ',
    );
    expect(skippedLastWarning).toContain('version 20');
    expect(skippedLastWarning).toContain(
      'inspect version 20 with includeState: false',
    );
    expect(skippedLastWarning).toContain('no later commits remain');
    expect(skippedLastWarning).not.toContain('continue from data.next');
  });
});
