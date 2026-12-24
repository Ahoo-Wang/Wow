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
 * Each mode of `wow_query` with each argument of another: what the mode does
 * not read is refused by its name before anything is asked, and what it reads,
 * or answers for anyway, is taken as before (#10461).
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import { createWowClientTools } from '../../src/client.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

const STATE = {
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
  state: { name: 'Alice' },
};

const ANSWERS: Readonly<Record<string, unknown>> = {
  single: STATE,
  list: { list: [], limited: false },
  paged: { total: 0, exact: true, list: [] },
  cursor: { nextCursor: null, list: [] },
  count: { count: 7, exact: true },
  aggregate: { rows: [], limited: false },
};

const CUSTOMER = { kind: 'snapshot', context: 'crm', name: 'customer' };

async function call(name: string, args: Record<string, unknown>) {
  const { requests } = stubFetch(req => {
    if (req.method === 'POST')
      return jsonResponse(ANSWERS[(req.body as { kind: string }).kind]);
    if (req.url.endsWith('/query')) return jsonResponse(TEST_DESCRIPTOR);
    return req.url.includes('/trace')
      ? jsonResponse({
          ref: { type: { context: 'crm', name: 'customer' }, id: 'c1' },
          next: null,
          commits: [],
        })
      : jsonResponse(STATE);
  });
  const tool = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    defaultService: 'crm',
  }).find(each => each.name === name)!;
  const out = (await tool.execute(
    {
      target: CUSTOMER,
      ...args,
    } as never,
    { signal: new AbortController().signal },
  )) as Record<string, unknown>;
  return {
    out,
    asked: requests
      .filter(req => req.method === 'POST' || req.url.includes('/state'))
      .map(({ url, body }) => ({ url, body })),
    requests,
  };
}

/** One value that says something, for each argument a mode may read. */
const GIVEN: Readonly<Record<string, Record<string, unknown>>> = {
  filter: { filter: { op: 'eq', field: 'state.status', value: 'active' } },
  sort: { sort: [{ field: 'state.name', direction: 'asc' }] },
  projection: { projection: { include: ['state.name'] } },
  deletion: { deletion: 'active' },
  aggregateId: { aggregateId: 'c1' },
  includeState: { includeState: true },
  index: { pagination: { index: 2 } },
  size: { pagination: { size: 5 } },
  cursor: { pagination: { cursor: 'c' } },
  totalMode: { pagination: { totalMode: 'exact' } },
  version: { stateOptions: { version: 1 } },
  at: { stateOptions: { at: '2026-09-17T00:00:00Z' } },
  minVersion: { stateOptions: { minVersion: 1 } },
  fromVersion: { stateOptions: { fromVersion: 1 } },
  toVersion: { stateOptions: { toVersion: 5 } },
  limit: { stateOptions: { limit: 5 } },
  traceId: { traceId: 'x' },
};

const ROWS = ['filter', 'sort', 'projection', 'deletion'];
const STATE_AT = ['version', 'at', 'minVersion'];

/** What each mode reads of them, or answers for anyway. */
const READ: Readonly<Record<string, readonly string[]>> = {
  single: [...ROWS, 'includeState'],
  list: [...ROWS, 'includeState', 'size'],
  events: [...ROWS, 'size'],
  paged: [...ROWS, 'includeState', 'index', 'size', 'totalMode'],
  cursor: [...ROWS, 'includeState', 'size', 'cursor'],
  count: [...ROWS, 'includeState', 'size', 'totalMode'],
  state: [
    'aggregateId',
    'includeState',
    ...STATE_AT,
    'size',
    'totalMode',
    'limit',
  ],
  own_state: ['includeState', ...STATE_AT, 'size', 'totalMode', 'limit'],
  trace: ['aggregateId', 'includeState', 'fromVersion', 'toVersion', 'limit'],
};
const BASE = (mode: string) =>
  mode === 'state' || mode === 'trace' ? { aggregateId: 'c1' } : {};

describe.each(Object.entries(READ))('wow_query, mode %s', (mode, read) => {
  it.each(Object.keys(GIVEN))('%s', async argument => {
    const { out, requests } = await call('wow_query', {
      mode,
      ...BASE(mode),
      ...GIVEN[argument],
    });
    if (read.includes(argument)) {
      expect(out.ok, JSON.stringify(out)).toBe(true);
      return;
    }
    expect(out).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: expect.stringContaining(`"${argument}"`),
    });
    expect(requests).toEqual([]);
  });
});

describe('wow_query says what to write instead', () => {
  it.each([
    ['events', 'aggregateId', '{ "op": "aggregate-id", "value": "<id>" }'],
    ['own_state', 'aggregateId', 'mode "state"'],
    ['list', 'index', 'mode "paged"'],
    ['cursor', 'index', 'nextCursor'],
    ['state', 'toVersion', 'as version'],
    ['trace', 'version', 'fromVersion and toVersion'],
    ['trace', 'size', 'stateOptions.limit'],
    ['trace', 'cursor', 'stateOptions.fromVersion'],
    ['single', 'size', 'mode "list"'],
  ])('mode %s with %s: %s', async (mode, argument, instead) => {
    const { out } = await call('wow_query', {
      mode,
      ...BASE(mode),
      ...GIVEN[argument],
    });
    expect(out.message).toContain(instead);
  });

  it.each([
    ['trace', { limit: 5 }, 'stateOptions.limit'],
    ['trace', { cursor: 'c' }, 'stateOptions.fromVersion'],
    ['list', { limit: 5 }, 'pagination.size'],
    ['state', { limit: 5 }, 'leave it out'],
    ['state', { deletion: 'active' }, 'leave it out'],
    ['state', GIVEN.filter, 'in place of aggregateId'],
    ['list', { target: { ...CUSTOMER, service: 'crm' } }, 'of the call itself'],
  ])('mode %s with %j: %s', async (mode, extra, instead) => {
    const { out } = await call('wow_query', { mode, ...BASE(mode), ...extra });
    expect(out.message).toContain(instead);
  });

  it('names no mode of states for a dataset', async () => {
    const { out } = await call('wow_query', {
      target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
      mode: 'list',
      stateOptions: { version: 1 },
      includeState: true,
    });
    expect(out.message).toContain('a dataset has no states');
    expect(out.message).not.toContain('use mode');
  });

  it('for a dataset, which has no aggregate id', async () => {
    const { out } = await call('wow_query', {
      target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
      mode: 'list',
      aggregateId: 'c1',
    });
    expect(out.message).toContain('filter by a field of the dataset');
  });

  it('names every argument at once, and what the mode reads', async () => {
    const { out } = await call('wow_query', {
      mode: 'events',
      aggregateId: 'c1',
      pagination: { index: 2, page: 3 },
      target: { kind: 'events', context: 'crm', name: 'customer', id: 'c1' },
    });
    for (const name of ['aggregateId', 'index', 'page', 'id'])
      expect(out.message).toContain(`"${name}"`);
    expect(JSON.stringify(out.hints)).toContain('of pagination: size');
  });
});

describe('an argument that changes nothing is passed over', () => {
  it.each<[string, Record<string, unknown>]>([
    ['list', { pagination: { index: 1, cursor: null, totalMode: 'none' } }],
    ['list', { aggregateId: '', includeState: false, stateOptions: {} }],
    ['single', { pagination: { index: 1, size: 1 } }],
    ['state', { deletion: 'all', filter: { op: 'match-all' }, sort: [] }],
    ['own_state', { pagination: { totalMode: 'exact' }, filter: {} }],
    ['list', { includeState: true }],
    ['state', { pagination: { index: 1, size: 20 } }],
    ['trace', { includeState: false, pagination: { index: 1 } }],
    ['count', { sort: [{ field: 'state.name', direction: 'asc' }] }],
    ['paged', { stateOptions: { limit: null }, aggregateId: null }],
  ])('mode %s with %j asks as without it', async (mode, extra) => {
    const plain = await call('wow_query', { mode, ...BASE(mode) });
    const given = await call('wow_query', { mode, ...BASE(mode), ...extra });
    expect(given.out).toEqual(plain.out);
    expect(given.asked).toEqual(plain.asked);
    expect(plain.asked).toHaveLength(1);
  });

  it.each(['trace', 'list'] as const)(
    'refuses removed stateOptions.includeState in mode %s',
    async mode => {
      const { out, requests } = await call('wow_query', {
        mode,
        ...BASE(mode),
        stateOptions: { includeState: true },
      });
      expect(out).toMatchObject({ ok: false, code: 'invalid_arguments' });
      expect(requests).toEqual([]);
    },
  );
});

describe('wow_aggregate', () => {
  const metrics = [{ type: 'count', alias: 'count' }];

  it('refuses an argument it has not, by its name', async () => {
    const { out, requests } = await call('wow_aggregate', {
      metrics,
      groups: [{ type: 'terms', field: 'state.status', alias: 's' }],
    });
    expect(out).toMatchObject({
      code: 'invalid_arguments',
      message: expect.stringContaining('"groups"'),
    });
    expect(JSON.stringify(out.hints)).toContain('groupBy');
    expect(requests).toEqual([]);
  });

  it('takes each argument of its schema, and one that asks nothing', async () => {
    const { out } = await call('wow_aggregate', {
      metrics,
      limit: 5,
      suggestChart: false,
      deletion: 'active',
      groups: null,
    });
    expect(out.ok, JSON.stringify(out)).toBe(true);
  });
});
