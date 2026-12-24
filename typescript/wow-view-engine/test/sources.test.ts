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

import { aggregation, filter } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import { scopedSource, snapshotSource, type ViewSource } from '../src/index.js';

const ALL = filter.matchAll();

function stubSource(): {
  source: ViewSource;
  paged: ReturnType<typeof vi.fn>;
  cursor: ReturnType<typeof vi.fn>;
  aggregate: ReturnType<typeof vi.fn>;
  describe: ReturnType<typeof vi.fn>;
} {
  const paged = vi.fn(async () => ({
    total: 1,
    exact: true,
    list: [{ id: '1' }],
  }));
  const cursor = vi.fn(async () => ({
    list: [{ id: '1' }],
    nextCursor: null,
  }));
  const aggregate = vi.fn(async () => ({ rows: [{ count: 1 }] }));
  const describeFn = vi.fn(async () => ({
    notModified: true as const,
    version: 'v1',
  }));
  return {
    source: {
      paged,
      cursor,
      aggregate,
      describe: describeFn,
    },
    paged,
    cursor,
    aggregate,
    describe: describeFn,
  };
}

describe('scopedSource', () => {
  it('merges a static mandatory filter into paged, cursor, and aggregate calls', async () => {
    const { source, paged, cursor, aggregate, describe: desc } = stubSource();
    const scope = filter.eq('state.warehouseId', 'wh-1');
    const scoped = scopedSource(source, scope);

    const own = filter.eq('state.status', 'OPEN');
    const countMetric = aggregation.count('c');
    await scoped.paged({ filter: own });
    await scoped.cursor({ filter: ALL });
    await scoped.aggregate({ filter: own, metrics: [countMetric] });
    await scoped.describe?.('v1');

    expect(paged).toHaveBeenCalledWith(
      { filter: filter.and([scope, own]) },
      undefined,
    );
    expect(cursor).toHaveBeenCalledWith(
      { filter: filter.and([scope, ALL]) },
      undefined,
    );
    expect(aggregate).toHaveBeenCalledWith(
      { filter: filter.and([scope, own]), metrics: [countMetric] },
      undefined,
    );
    expect(desc).toHaveBeenCalledWith('v1');
  });

  it('evaluates dynamic scope per call, passes through when undefined, and rejects when scope throws', async () => {
    const { source, paged } = stubSource();
    let current: string | undefined = 'wh-1';
    const scoped = scopedSource(source, () =>
      current ? filter.eq('state.warehouseId', current) : undefined,
    );

    await scoped.paged({ filter: ALL });
    expect(paged).toHaveBeenLastCalledWith(
      { filter: filter.and([filter.eq('state.warehouseId', 'wh-1'), ALL]) },
      undefined,
    );

    current = undefined;
    const own = filter.eq('state.status', 'PAID');
    await scoped.paged({ filter: own });
    expect(paged).toHaveBeenLastCalledWith({ filter: own }, undefined);

    const failing = scopedSource(source, () => {
      throw new Error('warehouse not selected');
    });
    await expect(failing.paged({ filter: ALL })).rejects.toThrow(
      'warehouse not selected',
    );
    expect(paged).toHaveBeenCalledTimes(2);
  });

  it('omits describe when the wrapped source has none', () => {
    const base: ViewSource = {
      paged: async () => ({ total: 0, exact: true, list: [] }),
      cursor: async () => ({ list: [], nextCursor: null }),
      aggregate: async () => ({ rows: [] }),
    };
    expect(
      scopedSource(base, filter.eq('state.x', 1)).describe,
    ).toBeUndefined();
  });
});

describe('snapshotSource', () => {
  it('strips projection when fullRecords is true and applies normalizeRecord', async () => {
    const { source, paged, cursor, aggregate, describe: desc } = stubSource();
    const wrapped = snapshotSource<{ id: string; normalized?: boolean }>(
      source,
      {
        fullRecords: true,
        normalizeRecord: rec => ({ ...rec, normalized: true }),
      },
    );

    const page = await wrapped.paged({
      filter: ALL,
      projection: { include: ['id'] },
      pagination: { index: 1, size: 10 },
    });
    expect(paged).toHaveBeenCalledWith(
      { filter: ALL, pagination: { index: 1, size: 10 } },
      undefined,
    );
    expect(page.list).toEqual([{ id: '1', normalized: true }]);

    const cur = await wrapped.cursor({
      filter: ALL,
      projection: { include: ['id'] },
      size: 5,
    });
    expect(cursor).toHaveBeenCalledWith({ filter: ALL, size: 5 }, undefined);
    expect(cur.list).toEqual([{ id: '1', normalized: true }]);

    await wrapped.aggregate({ metrics: [aggregation.count('c')] });
    await wrapped.describe?.('v1');
    expect(aggregate).toHaveBeenCalledTimes(1);
    expect(desc).toHaveBeenCalledWith('v1');
  });

  it('merges unique extraFields into projection.include without mutating caller input', async () => {
    const { source, paged } = stubSource();
    const wrapped = snapshotSource(source, {
      extraFields: ['state.status', 'state.permissions'],
    });
    const include = ['aggregateId', 'state.status'];
    await wrapped.paged({ filter: ALL, projection: { include } });

    expect(include).toEqual(['aggregateId', 'state.status']);
    expect(paged).toHaveBeenCalledWith(
      {
        filter: ALL,
        projection: {
          include: ['aggregateId', 'state.status', 'state.permissions'],
        },
      },
      undefined,
    );
  });
});
