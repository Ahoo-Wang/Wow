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
import type { ToolJsonObject } from '../../src/core/contract.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

const signal = new AbortController().signal;

function makeTools() {
  const tools = createWowClientTools({
    services: {
      crm: {
        fetcher: testFetcher(),
        manifest: TEST_MANIFEST,
      },
    },
  });
  return {
    query: tools.find(t => t.name === 'wow_query')!,
    aggregate: tools.find(t => t.name === 'wow_aggregate')!,
  };
}

function stubFreshnessServer(freshness: string | undefined) {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...(freshness === undefined ? {} : { 'Wow-Freshness': freshness }),
  };
  stubFetch(req => {
    if (req.url.endsWith('/wow/dataset')) {
      return jsonResponse(TEST_DATASETS);
    }
    if (req.method === 'GET' && req.url.endsWith('/query')) {
      return jsonResponse(TEST_DESCRIPTOR);
    }
    if (req.method === 'GET' && req.url.includes('/state/trace')) {
      return new Response(
        JSON.stringify({
          ref: {
            type: { context: 'crm', name: 'customer' },
            tenantId: 't1',
            id: 'c1',
          },
          next: null,
          commits: [],
        }),
        {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        },
      );
    }
    if (req.method === 'GET' && req.url.includes('/state')) {
      return new Response(
        JSON.stringify({ state: { name: 'Alice' }, version: 1 }),
        {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        },
      );
    }
    if (req.method === 'POST' && req.url.endsWith('/query')) {
      const body = req.body as { kind: string; filter?: { value?: string } };
      if (body.kind === 'single' && body.filter?.value === 'missing') {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.query.not-found',
            title: 'Not Found',
            status: 404,
            code: 'wow.query.not-found',
          }),
          {
            status: 404,
            headers: {
              'Content-Type': 'application/problem+json',
              ...(freshness === undefined
                ? {}
                : { 'Wow-Freshness': freshness }),
            },
          },
        );
      }
      if (body.kind === 'single') {
        return new Response(
          JSON.stringify({ aggregateId: 'c1', state: { name: 'Alice' } }),
          { status: 200, headers },
        );
      }
      if (body.kind === 'count') {
        return new Response(JSON.stringify({ count: 3, exact: true }), {
          status: 200,
          headers,
        });
      }
      if (body.kind === 'paged') {
        return new Response(
          JSON.stringify({
            total: 1,
            exact: true,
            list: [{ aggregateId: 'c1', state: { name: 'Alice' } }],
          }),
          { status: 200, headers },
        );
      }
      if (body.kind === 'cursor') {
        return new Response(
          JSON.stringify({
            nextCursor: null,
            list: [{ aggregateId: 'c1', state: { name: 'Alice' } }],
          }),
          { status: 200, headers },
        );
      }
      if (body.kind === 'list') {
        return new Response(
          JSON.stringify({
            list: [{ aggregateId: 'c1', state: { name: 'Alice' } }],
            limited: false,
          }),
          { status: 200, headers },
        );
      }
      if (body.kind === 'aggregate') {
        return new Response(JSON.stringify({ rows: [{ total: 3 }] }), {
          status: 200,
          headers,
        });
      }
    }
    return new Response(null, { status: 404 });
  });
}

describe('wow_query and wow_aggregate freshness reporting', () => {
  const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

  it('emits freshness beside data without warning when Wow-Freshness is current', async () => {
    stubFreshnessServer('current');
    const { query, aggregate } = makeTools();

    for (const mode of [
      'count',
      'single',
      'list',
      'paged',
      'cursor',
    ] as const) {
      const out = (await query.execute(
        { target, mode },
        { signal },
      )) as ToolJsonObject;
      expect(out.ok, mode).toBe(true);
      expect(out.freshness, mode).toBe('current');
      expect(out.warnings, mode).toBeUndefined();
    }

    const eventsOut = (await query.execute(
      {
        target: { kind: 'events', context: 'crm', name: 'customer' },
        mode: 'list',
      },
      { signal },
    )) as ToolJsonObject;
    expect(eventsOut.ok).toBe(true);
    expect(eventsOut.freshness).toBe('current');
    expect(eventsOut.warnings).toBeUndefined();

    const aggOut = (await aggregate.execute(
      {
        target,
        metrics: [{ type: 'count', alias: 'total' }],
        suggestChart: false,
      },
      { signal },
    )) as ToolJsonObject;
    expect(aggOut.ok).toBe(true);
    expect(aggOut.freshness).toBe('current');
    expect(aggOut.warnings).toBeUndefined();
  });

  it.each([
    ['rebuilding', 'rebuilding', /rebuilding/i],
    ['behind', 'behind', /lagging|behind/i],
    ['unknown', 'unknown', /could not be verified/i],
    [undefined, 'unknown', /could not be verified/i],
  ] as const)(
    'reports freshness=%s as %s with a warning across wow_query modes and wow_aggregate',
    async (headerValue, expectedFreshness, expectedPattern) => {
      stubFreshnessServer(headerValue);
      const { query, aggregate } = makeTools();

      for (const mode of [
        'count',
        'single',
        'list',
        'paged',
        'cursor',
      ] as const) {
        const out = (await query.execute(
          { target, mode },
          { signal },
        )) as ToolJsonObject;
        expect(out.ok, mode).toBe(true);
        expect(out.freshness, mode).toBe(expectedFreshness);
        expect(out.warnings, mode).toEqual(
          expect.arrayContaining([expect.stringMatching(expectedPattern)]),
        );
      }

      const eventsOut = (await query.execute(
        {
          target: { kind: 'events', context: 'crm', name: 'customer' },
          mode: 'list',
        },
        { signal },
      )) as ToolJsonObject;
      expect(eventsOut.ok).toBe(true);
      expect(eventsOut.freshness).toBe(expectedFreshness);
      expect(eventsOut.warnings).toEqual(
        expect.arrayContaining([expect.stringMatching(expectedPattern)]),
      );

      const datasetOut = (await query.execute(
        {
          target: { kind: 'dataset', context: 'crm', name: 'orders_wide' },
          mode: 'list',
        },
        { signal },
      )) as ToolJsonObject;
      expect(datasetOut.ok).toBe(true);
      expect(datasetOut.freshness).toBe(expectedFreshness);
      expect(datasetOut.warnings).toEqual(
        expect.arrayContaining([expect.stringMatching(expectedPattern)]),
      );

      const aggOut = (await aggregate.execute(
        {
          target,
          metrics: [{ type: 'count', alias: 'total' }],
          suggestChart: false,
        },
        { signal },
      )) as ToolJsonObject;
      expect(aggOut.ok).toBe(true);
      expect(aggOut.freshness).toBe(expectedFreshness);
      expect(aggOut.warnings).toEqual(
        expect.arrayContaining([expect.stringMatching(expectedPattern)]),
      );
    },
  );

  it('preserves Wow-Freshness on single 404 no-match and omits freshness on committed state reads', async () => {
    stubFreshnessServer('rebuilding');
    const { query } = makeTools();

    const missing = (await query.execute(
      {
        target,
        mode: 'single',
        filter: { op: 'eq', field: 'state.name', value: 'missing' },
      },
      { signal },
    )) as ToolJsonObject;
    expect(missing.ok).toBe(true);
    expect(missing.data).toBeNull();
    expect(missing.freshness).toBe('rebuilding');
    expect(missing.warnings).toEqual(
      expect.arrayContaining([expect.stringMatching(/rebuilding/i)]),
    );

    for (const mode of ['state', 'own_state', 'trace'] as const) {
      const stateOut = (await query.execute(
        {
          target,
          mode,
          ...(mode === 'own_state' ? {} : { aggregateId: 'c1' }),
        },
        { signal },
      )) as ToolJsonObject;
      expect(stateOut.ok, mode).toBe(true);
      expect(stateOut, mode).not.toHaveProperty('freshness');
      expect(stateOut.warnings, mode).toBeUndefined();
    }
  });
});
