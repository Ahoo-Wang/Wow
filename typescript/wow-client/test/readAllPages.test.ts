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

import { describe, expect, it, vi } from 'vitest';
import {
  iterateAll,
  readAllPages,
  type PagedClient,
  type RequestOptions,
} from '../src/index.js';
import {
  asc,
  desc,
  filter,
  type PagedList,
  type PagedQuery,
} from '../src/dsl.js';

type Row = { aggregateId: string; name: string };
type Fields = 'aggregateId' | 'name' | 'createdAt';

function makeRows(count: number): Row[] {
  return Array.from({ length: count }, (_, i) => ({
    aggregateId: `id-${i + 1}`,
    name: `row-${i + 1}`,
  }));
}

function pagedMock(rows: readonly Row[]) {
  const calls: Array<{
    query: PagedQuery<Fields>;
    options: RequestOptions | undefined;
  }> = [];
  const paged = vi.fn(
    async (
      query: PagedQuery<Fields>,
      options?: RequestOptions,
    ): Promise<PagedList<Row>> => {
      calls.push({ query, options });
      const index = query.pagination?.index ?? 1;
      const size = query.pagination?.size ?? 10;
      const start = (index - 1) * size;
      return {
        total: null,
        exact: false,
        list: rows.slice(start, start + size),
      };
    },
  );
  const client: PagedClient<Row, Fields> = { paged };
  return { client, paged, calls };
}

describe('readAllPages and iterateAll', () => {
  it('collects all pages with total: none, default pageSize 100, and aggregateId asc tie-breaker', async () => {
    const rows = makeRows(235);
    const { client, calls } = pagedMock(rows);
    const inputSort = [desc<Fields>('createdAt')];
    const query = {
      filter: filter.eq<Fields>('name', 'row-1'),
      sort: inputSort,
    };

    const result = await readAllPages(client, query);

    expect(result).toEqual(rows);
    expect(calls).toHaveLength(3);
    expect(calls.map(c => c.query.pagination)).toEqual([
      { index: 1, size: 100 },
      { index: 2, size: 100 },
      { index: 3, size: 100 },
    ]);
    for (const call of calls) {
      expect(call.query.total).toBe('none');
      expect(call.query.sort).toEqual([
        { field: 'createdAt', direction: 'desc' },
        { field: 'aggregateId', direction: 'asc' },
      ]);
      expect(call.options).toBeUndefined();
    }
    // Caller's sort array is not mutated.
    expect(inputSort).toEqual([{ field: 'createdAt', direction: 'desc' }]);
  });

  it('works with an executor function and empty result set', async () => {
    const { paged, calls } = pagedMock([]);
    const result = await readAllPages(paged);

    expect(result).toEqual([]);
    expect(calls).toHaveLength(1);
    expect(calls[0]?.query).toEqual({
      filter: { op: 'match-all' },
      sort: [{ field: 'aggregateId', direction: 'asc' }],
      total: 'none',
      pagination: { index: 1, size: 100 },
    });
  });

  it('does not duplicate tie-breaker when aggregateId is already sorted', async () => {
    const { client, calls } = pagedMock(makeRows(2));
    await readAllPages(client, {
      sort: [desc<Fields>('aggregateId')],
    });

    expect(calls[0]?.query.sort).toEqual([
      { field: 'aggregateId', direction: 'desc' },
    ]);
  });

  it('supports custom tieBreaker and disabling tieBreaker with false', async () => {
    const { client, calls } = pagedMock(makeRows(1));
    await readAllPages(client, {}, { tieBreaker: 'createdAt' });
    await readAllPages(client, {}, { tieBreaker: false });
    await readAllPages(
      client,
      { sort: [asc<Fields>('name')] },
      { tieBreaker: false },
    );

    expect(calls[0]?.query.sort).toEqual([
      { field: 'createdAt', direction: 'asc' },
    ]);
    expect(calls[1]?.query.sort).toBeUndefined();
    expect(calls[2]?.query.sort).toEqual([{ field: 'name', direction: 'asc' }]);
  });

  it('handles exact pageSize multiples by reading one trailing empty page', async () => {
    const rows = makeRows(10);
    const { client, calls } = pagedMock(rows);
    const result = await readAllPages(client, {}, { pageSize: 5, maxPages: 3 });

    expect(result).toEqual(rows);
    expect(calls).toHaveLength(3);
    expect(calls[2]?.query.pagination).toEqual({ index: 3, size: 5 });
  });

  it('throws RangeError when maxPages is exceeded instead of truncating', async () => {
    const rows = makeRows(25);
    const { client, calls } = pagedMock(rows);

    await expect(
      readAllPages(client, {}, { pageSize: 10, maxPages: 2 }),
    ).rejects.toThrow(RangeError);
    expect(calls).toHaveLength(2);
  });

  it('reads up to maxPages * pageSize - 1 rows and fails at exactly maxPages * pageSize (#9123)', async () => {
    const below = pagedMock(makeRows(9_999));
    await expect(readAllPages(below.client, {})).resolves.toHaveLength(9_999);
    expect(below.calls).toHaveLength(100);

    const exact = pagedMock(makeRows(10_000));
    await expect(readAllPages(exact.client, {})).rejects.toThrow(
      'readAllPages exceeded maxPages (100)',
    );
    expect(exact.calls).toHaveLength(100);

    const confirmed = pagedMock(makeRows(10_000));
    await expect(
      readAllPages(confirmed.client, {}, { maxPages: 101 }),
    ).resolves.toHaveLength(10_000);
    expect(confirmed.calls).toHaveLength(101);
  });

  it('enforces maxItems cleanly on exact and exceeded counts', async () => {
    const exact = pagedMock(makeRows(10));
    await expect(
      readAllPages(exact.client, {}, { pageSize: 4, maxItems: 10 }),
    ).resolves.toHaveLength(10);

    const exceeded = pagedMock(makeRows(11));
    await expect(
      readAllPages(exceeded.client, {}, { pageSize: 4, maxItems: 10 }),
    ).rejects.toThrow(RangeError);
  });

  it('validates positive integer bounds for pageSize, maxPages, and maxItems', async () => {
    const { client } = pagedMock([]);
    await expect(readAllPages(client, {}, { pageSize: 0 })).rejects.toThrow(
      RangeError,
    );
    await expect(readAllPages(client, {}, { maxPages: -1 })).rejects.toThrow(
      RangeError,
    );
    await expect(readAllPages(client, {}, { maxItems: 1.5 })).rejects.toThrow(
      RangeError,
    );
  });

  it('throws TypeError when paged result list is not an array', async () => {
    const badClient = {
      paged: async () =>
        ({ list: null }) as unknown as Pick<PagedList<Row>, 'list'>,
    };
    await expect(readAllPages(badClient)).rejects.toThrow(TypeError);
  });

  it('forwards RequestOptions and honors AbortSignal before and between pages', async () => {
    const aborted = new AbortController();
    aborted.abort(new Error('already cancelled'));
    const preAborted = pagedMock(makeRows(5));
    await expect(
      readAllPages(preAborted.client, {}, { signal: aborted.signal }),
    ).rejects.toThrow('already cancelled');
    expect(preAborted.calls).toHaveLength(0);

    const midController = new AbortController();
    const mid = pagedMock(makeRows(10));
    const seen: Row[] = [];
    await expect(
      (async () => {
        for await (const row of iterateAll(
          mid.client,
          {},
          {
            pageSize: 3,
            signal: midController.signal,
            headers: { 'X-Trace': '1' },
          },
        )) {
          seen.push(row);
          if (seen.length === 3) {
            midController.abort(new Error('stopped mid-stream'));
          }
        }
      })(),
    ).rejects.toThrow('stopped mid-stream');
    expect(seen).toHaveLength(3);
    expect(mid.calls).toHaveLength(1);
    expect(mid.calls[0]?.options).toEqual({
      signal: midController.signal,
      headers: { 'X-Trace': '1' },
    });
  });

  it('stops requesting further pages when iterateAll consumer breaks early', async () => {
    const { client, calls } = pagedMock(makeRows(30));
    const taken: Row[] = [];
    for await (const row of iterateAll(client, {}, { pageSize: 10 })) {
      taken.push(row);
      if (taken.length === 4) break;
    }
    expect(taken).toHaveLength(4);
    expect(calls).toHaveLength(1);
  });
});
