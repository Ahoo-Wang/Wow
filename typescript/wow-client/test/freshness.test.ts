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
import { aggregation, filter } from '../src/dsl.js';
import {
  DatasetClient,
  EventQueryClient,
  FrameworkErrorCodes,
  parseReadFreshness,
  readAllPages,
  type ReadFreshness,
  SnapshotQueryClient,
  WowHeaders,
  WowProblemError,
} from '../src/index.js';
import { readAll, stubFetch } from './fixtures/fetchStub';
import { client, PRODUCT } from './fixtures/clients';

afterEach(() => vi.unstubAllGlobals());

function jsonWithFreshness(
  body: unknown,
  freshness?: string,
  status = 200,
): Response {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
  };
  if (freshness !== undefined) {
    headers[WowHeaders.FRESHNESS] = freshness;
  }
  return new Response(JSON.stringify(body), { status, headers });
}

const ALL = { filter: filter.matchAll() };

const DESCRIPTOR = {
  model: 'catalog.product',
  kind: 'snapshot',
  fields: [
    {
      path: 'state.name',
      types: ['string'],
      filterable: true,
      sortable: true,
      aggregatable: true,
    },
  ],
};

describe('parseReadFreshness', () => {
  it('parses the four wire values (trimmed) and fails closed to unknown for anything else', () => {
    expect(parseReadFreshness('current')).toBe('current');
    expect(parseReadFreshness('rebuilding')).toBe('rebuilding');
    expect(parseReadFreshness('behind')).toBe('behind');
    expect(parseReadFreshness('unknown')).toBe('unknown');
    expect(parseReadFreshness('  behind  ')).toBe('behind');

    expect(parseReadFreshness(null)).toBe('unknown');
    expect(parseReadFreshness(undefined)).toBe('unknown');
    expect(parseReadFreshness('')).toBe('unknown');
    expect(parseReadFreshness('   ')).toBe('unknown');
    expect(parseReadFreshness('CURRENT')).toBe('unknown');
    expect(parseReadFreshness('stale')).toBe('unknown');
  });
});

describe('QueryModelClient onFreshness', () => {
  it('reports Wow-Freshness once per successful answer across all query methods including single 404 and describe 304', async () => {
    const seen: ReadFreshness[] = [];
    const onFreshness = (value: ReadFreshness) => {
      seen.push(value);
    };

    let postCount = 0;
    let getCount = 0;
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        getCount += 1;
        if (getCount === 1) {
          return new Response(JSON.stringify(DESCRIPTOR), {
            status: 200,
            headers: {
              'Content-Type': 'application/json',
              ETag: '"v1"',
              [WowHeaders.FRESHNESS]: 'current',
            },
          });
        }
        return new Response(null, {
          status: 304,
          headers: {
            ETag: '"v1"',
            [WowHeaders.FRESHNESS]: 'behind',
          },
        });
      }
      postCount += 1;
      const body = req.body as { kind: string };
      if (
        body.kind === 'list' &&
        req.headers.get('accept') === 'text/event-stream'
      ) {
        if (req.headers.get('last-event-id') === 'p-1') {
          return new Response(
            'event: row\nid: p-2\ndata: {"aggregateId":"p2","state":{"name":"B"}}\n\n' +
              'event: end\ndata: {"reason":"complete","resumable":false}\n\n',
            {
              status: 200,
              headers: {
                'Content-Type': 'text/event-stream',
                [WowHeaders.FRESHNESS]: 'current',
              },
            },
          );
        }
        return new Response(
          'event: row\nid: p-1\ndata: {"aggregateId":"p1","state":{"name":"A"}}\n\n' +
            'event: end\ndata: {"reason":"hold-expired","resumable":true}\n\n',
          {
            status: 200,
            headers: {
              'Content-Type': 'text/event-stream',
              [WowHeaders.FRESHNESS]: 'rebuilding',
            },
          },
        );
      }
      if (body.kind === 'list') {
        return jsonWithFreshness({ list: [], limited: false }, 'current');
      }
      if (body.kind === 'paged') {
        return jsonWithFreshness({ list: [], total: 0, exact: true }, 'behind');
      }
      if (body.kind === 'cursor') {
        return jsonWithFreshness({ list: [], nextCursor: null }, 'unknown');
      }
      if (body.kind === 'single') {
        if (postCount === 4) {
          return jsonWithFreshness(
            { aggregateId: 'p1', state: { name: 'A' } },
            'current',
          );
        }
        return new Response(
          JSON.stringify({
            type: `urn:wow:error:${FrameworkErrorCodes.QUERY_NOT_FOUND}`,
            title: 'Not Found',
            status: 404,
            code: FrameworkErrorCodes.QUERY_NOT_FOUND,
          }),
          {
            status: 404,
            headers: {
              'Content-Type': 'application/problem+json',
              [WowHeaders.FRESHNESS]: 'rebuilding',
            },
          },
        );
      }
      if (body.kind === 'count') {
        return jsonWithFreshness({ count: 4, exact: true }, 'behind');
      }
      if (body.kind === 'aggregate') {
        return jsonWithFreshness({ rows: [{ n: 4 }] }, undefined);
      }
      return new Response(null, { status: 404 });
    });

    const queries = new SnapshotQueryClient<{ name: string }, 'state.name'>(
      PRODUCT,
      client(),
    );

    await queries.list(ALL, { onFreshness });
    await queries.paged(ALL, { onFreshness });
    await queries.cursor(ALL, { onFreshness });
    expect(await queries.single(ALL, { onFreshness })).toBeDefined();
    expect(await queries.single(ALL, { onFreshness })).toBeUndefined();
    await queries.count(ALL, { onFreshness });
    await queries.aggregate(
      { metrics: [aggregation.count('n')] },
      { onFreshness },
    );

    // Resumed stream invokes onFreshness exactly once on the opening response before rows are consumed.
    const events: string[] = [];
    const stream = await queries.streamRows(ALL, {
      onFreshness: f => {
        events.push(`freshness:${f}`);
      },
    });
    for (const item of await readAll(stream)) {
      events.push(`row:${item.position}`);
    }
    expect(events).toEqual(['freshness:rebuilding', 'row:p-1', 'row:p-2']);

    // describe() reports on both 200 and 304 Not Modified.
    await queries.describe(undefined, { onFreshness });
    await queries.describe('"v1"', { onFreshness });

    expect(seen).toEqual([
      'current',
      'behind',
      'unknown',
      'current',
      'rebuilding',
      'behind',
      'unknown', // aggregate had absent header -> fail closed to unknown
      'current', // describe 200
      'behind', // describe 304
    ]);
  });

  it('does not double-fire onFreshness when a DescribedQueryClient prefetches its descriptor', async () => {
    const seen: ReadFreshness[] = [];
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonWithFreshness(DESCRIPTOR, 'current');
      }
      return jsonWithFreshness({ count: 2, exact: true }, 'behind');
    });

    const datasetClient = new DatasetClient(client()).dataset(
      'catalog',
      'sales',
    );
    const result = await datasetClient.count(ALL, {
      onFreshness: f => seen.push(f),
    });
    expect(result.count).toBe(2);
    expect(seen).toEqual(['behind']);
  });

  it('reports freshness on EventQueryClient and forwards QueryOptions through readAllPages', async () => {
    const seen: ReadFreshness[] = [];
    let page = 0;
    stubFetch(() => {
      page += 1;
      if (page === 1) {
        return jsonWithFreshness(
          {
            list: [{ aggregateId: 'p1' }, { aggregateId: 'p2' }],
            total: null,
            exact: false,
          },
          'behind',
        );
      }
      return jsonWithFreshness(
        { list: [{ aggregateId: 'p3' }], total: null, exact: false },
        'current',
      );
    });

    const eventsClient = new EventQueryClient(PRODUCT, client());
    const all = await readAllPages(
      eventsClient,
      { filter: filter.matchAll() },
      { pageSize: 2, onFreshness: f => seen.push(f) },
    );
    expect(all).toHaveLength(3);
    expect(seen).toEqual(['behind', 'current']);
  });

  it('does not invoke onFreshness when a query fails (400, 500, non-query-not-found 404, or malformed body)', async () => {
    const onFreshness = vi.fn();
    let step = 0;
    stubFetch(() => {
      step += 1;
      if (step === 1) {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.dataset.not-found',
            title: 'Not Found',
            status: 404,
            code: 'wow.dataset.not-found',
          }),
          {
            status: 404,
            headers: {
              'Content-Type': 'application/problem+json',
              [WowHeaders.FRESHNESS]: 'current',
            },
          },
        );
      }
      if (step === 2) {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.query.invalid',
            title: 'Bad Request',
            status: 400,
            code: 'wow.query.invalid',
          }),
          {
            status: 400,
            headers: {
              'Content-Type': 'application/problem+json',
              [WowHeaders.FRESHNESS]: 'current',
            },
          },
        );
      }
      return new Response('{bad json', {
        status: 200,
        headers: {
          'Content-Type': 'application/json',
          [WowHeaders.FRESHNESS]: 'current',
        },
      });
    });

    const queries = new SnapshotQueryClient<{ name: string }, 'state.name'>(
      PRODUCT,
      client(),
    );
    await expect(queries.single(ALL, { onFreshness })).rejects.toThrow(
      WowProblemError,
    );
    await expect(queries.count(ALL, { onFreshness })).rejects.toThrow(
      WowProblemError,
    );
    await expect(queries.list(ALL, { onFreshness })).rejects.toThrow(
      WowProblemError,
    );
    expect(onFreshness).not.toHaveBeenCalled();
  });

  it('cancels the opened stream when onFreshness throws in streamRows', async () => {
    let cancelled = false;
    stubFetch(
      () =>
        new Response(
          new ReadableStream<Uint8Array>({
            cancel() {
              cancelled = true;
            },
          }),
          {
            status: 200,
            headers: {
              'Content-Type': 'text/event-stream',
              [WowHeaders.FRESHNESS]: 'current',
            },
          },
        ),
    );

    const queries = new SnapshotQueryClient<{ name: string }, 'state.name'>(
      PRODUCT,
      client(),
    );
    await expect(
      queries.streamRows(ALL, {
        onFreshness: () => {
          throw new Error('observer boom');
        },
      }),
    ).rejects.toThrow('observer boom');
    await Promise.resolve();
    expect(cancelled).toBe(true);
  });

  it('does not invoke onFreshness when DatasetClient.describe rejects a descriptor missing fields', async () => {
    const onFreshness = vi.fn();
    stubFetch(() =>
      jsonWithFreshness({ model: 'catalog.sales', kind: 'dataset' }, 'current'),
    );

    const datasetClient = new DatasetClient(client()).dataset(
      'catalog',
      'sales',
    );
    await expect(
      datasetClient.describe(undefined, { onFreshness }),
    ).rejects.toThrow(WowProblemError);
    expect(onFreshness).not.toHaveBeenCalled();
  });
});
