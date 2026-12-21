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

import {
  AggregationGroupType,
  DeletionState,
  SortDirection,
  StringComparison,
  aggregation,
  filter,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  defaultAnalysisConfig,
  localSource,
  scopedSource,
  snapshotSource,
  type RecordData,
  type ViewSource,
} from '../src/index.js';
import { deferred, ordersDefinition } from './fixtures.js';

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

describe('localSource', () => {
  const rows: RecordData[] = [
    {
      aggregateId: 'r-1',
      tenantId: 't-1',
      ownerId: 'u-1',
      spaceId: 's-1',
      deleted: false,
      firstEventTime: 1_000,
      state: {
        name: 'Admin',
        type: 'SYSTEM',
        members: 5,
        tags: ['core', 'ops'],
        items: [{ sku: 'A', qty: 2 }],
      },
    },
    {
      aggregateId: 'r-2',
      tenantId: 't-1',
      ownerId: 'u-2',
      spaceId: 's-1',
      deleted: false,
      firstEventTime: 2_000,
      state: {
        name: 'Buyer',
        type: 'CUSTOM',
        members: 12,
        tags: ['procurement'],
        items: [{ sku: 'B', qty: 1 }],
      },
    },
    {
      aggregateId: 'r-3',
      tenantId: 't-1',
      ownerId: 'u-1',
      spaceId: 's-1',
      deleted: true,
      firstEventTime: 3_000,
      state: {
        name: 'Archived',
        type: 'CUSTOM',
        members: 0,
        tags: [],
      },
    },
  ];

  it('filters, sorts, paginates, and respects deletion defaults', async () => {
    const source = localSource(rows, { now: () => new Date(1_500) });

    // Deleted rows excluded by default.
    const active = await source.paged({
      filter: ALL,
      sort: [{ field: 'state.members', direction: SortDirection.DESC }],
      pagination: { index: 1, size: 1 },
    });
    expect(active.total).toBe(2);
    expect(active.exact).toBe(true);
    expect(active.list.map(r => (r as RecordData).aggregateId)).toEqual([
      'r-2',
    ]);

    // total: 'none' omits total.
    const noTotal = await source.paged({ filter: ALL, total: 'none' });
    expect(noTotal.total).toBeNull();
    expect(noTotal.exact).toBe(false);
    expect(noTotal.list).toHaveLength(2);

    // Explicit DELETION filter surfaces deleted rows.
    const deleted = await source.paged({
      filter: filter.deletion(DeletionState.DELETED),
    });
    expect(deleted.list.map(r => (r as RecordData).aggregateId)).toEqual([
      'r-3',
    ]);

    // String, array, range, elementMatch, and beforeNow filters.
    const matched = await source.paged({
      filter: filter.and([
        filter.contains('state.name', 'adm', StringComparison.CASE_INSENSITIVE),
        filter.containsAll('state.tags', ['core', 'ops']),
        filter.between('state.members', 1, 10),
        filter.elementMatch('state.items', filter.eq('sku', 'A')),
        filter.beforeNow('firstEventTime'),
      ]),
    });
    expect(matched.list.map(r => (r as RecordData).aggregateId)).toEqual([
      'r-1',
    ]);

    // Cursor pagination.
    const first = await source.cursor({ filter: ALL, size: 1 });
    expect(first.list).toHaveLength(1);
    expect(first.nextCursor).toBe('1');
    const second = await source.cursor({
      filter: ALL,
      cursor: first.nextCursor!,
      size: 2,
    });
    expect(second.list).toHaveLength(1);
    expect(second.nextCursor).toBeNull();
  });

  it('computes un-grouped summaries (including empty set) and TERMS grouped aggregations', async () => {
    const source = localSource(rows);
    const membersField = aggregation.field('state.members');

    const summary = await source.aggregate({
      metrics: [
        aggregation.count('total'),
        aggregation.sum(membersField, 'members'),
        aggregation.avg(membersField, 'avg'),
        aggregation.min(membersField, 'min'),
        aggregation.max(membersField, 'max'),
      ],
    });
    expect(summary.rows).toEqual([
      { total: 2, members: 17, avg: 8.5, min: 5, max: 12 },
    ]);

    const empty = await source.aggregate({
      filter: filter.eq('state.type', 'NONE'),
      metrics: [
        aggregation.count('total'),
        aggregation.sum(membersField, 'members'),
        aggregation.avg(membersField, 'avg'),
      ],
    });
    expect(empty.rows).toEqual([{ total: 0, members: 0, avg: null }]);

    const grouped = await source.aggregate({
      groupBy: [
        {
          alias: 'type',
          type: AggregationGroupType.TERMS,
          field: 'state.type',
        },
      ],
      metrics: [aggregation.sum(membersField, 'members')],
      sort: [{ field: 'members', direction: SortDirection.DESC }],
    });
    expect(grouped.rows).toEqual([
      { type: 'CUSTOM', members: 12 },
      { type: 'SYSTEM', members: 5 },
    ]);
  });

  it.each([
    ['is-empty-string', filter.isEmptyString('name'), ['1']],
    ['is-not-empty-string', filter.isNotEmptyString('name'), ['2']],
  ])('tells a blank text from none: %s', async (_op, asked, ids) => {
    const source = localSource([
      { id: '1', name: '' },
      { id: '2', name: 'x' },
      { id: '3', name: null },
      { id: '4' },
    ]);
    const page = await source.paged({ filter: asked });
    expect(page.list.map(row => (row as RecordData).id)).toEqual(ids);
  });

  it('takes a first and a last value by the field that orders them', async () => {
    const source = localSource([
      { at: 2, stock: 20 },
      { at: 3, stock: 30 },
      { at: 1, stock: 10 },
      { stock: 99 },
    ]);
    const { rows } = await source.aggregate({
      metrics: [
        aggregation.first('stock', 'opening', { orderBy: 'at' }),
        aggregation.last('stock', 'closing', { orderBy: 'at' }),
      ],
    });
    expect(rows).toEqual([{ opening: 10, closing: 30 }]);
  });

  it('groups what has no value under the key the query gives it', async () => {
    const definition = ordersDefinition();
    const source = localSource([
      { id: '1', warehouse: 'CN' },
      { id: '2', warehouse: null },
      { id: '3' },
    ]);
    const { rows } = await source.aggregate({
      groupBy: [{ ...byName, field: 'warehouse', missingKey: '-' } as never],
      metrics: [count],
    });
    // In the server's order: each group ascending.
    expect(rows).toEqual([
      { name: '-', n: 2 },
      { name: 'CN', n: 1 },
    ]);
    // The engine's own first analysis asks so of every text field.
    const engine = new ViewEngine({
      resources: [{ definition, source }],
      store: new MemoryViewStore(),
    });
    const runtime = engine.create('orders', {
      title: 'By warehouse',
      audience: 'personal',
      config: defaultAnalysisConfig(definition, engine.limits),
    });
    runtime.apply();
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
  });

  it.each([
    ['below', filter.lt('a', 5), ['2']],
    ['at most', filter.lte('a', 5), ['2']],
    ['above', filter.gt('a', 5), ['3']],
    ['between', filter.between('a', 0, 5), ['2']],
  ])(
    'holds no value, and a number kept as text, to the range asked: %s',
    async (_what, asked, ids) => {
      const source = localSource([
        { id: '1', a: null },
        { id: '2', a: 4 },
        { id: '3', a: '12.50' },
        { id: '4' },
      ]);
      const page = await source.paged({ filter: asked });
      expect(page.list.map(row => (row as RecordData).id)).toEqual(ids);
    },
  );

  it('keeps text of digits text, and compares a number kept as text with a number', async () => {
    const source = localSource([
      { id: '1', code: '9', amount: '12.50' },
      { id: '2', code: '10', amount: 4 },
      { id: '3', code: '1a', amount: null },
    ]);
    const ids = async (query: object) =>
      (await source.paged({ filter: ALL, ...query })).list.map(
        row => (row as RecordData).id,
      );
    expect(await ids({ sort: [{ field: 'code', direction: 'asc' }] })).toEqual([
      '2',
      '3',
      '1',
    ]);
    expect(
      await ids({ filter: { op: 'gt', field: 'code', value: '5' } }),
    ).toEqual(['1']);
    expect(
      await ids({ filter: { op: 'eq', field: 'amount', value: 12.5 } }),
    ).toEqual(['1']);
    expect(
      await ids({ filter: { op: 'in', field: 'amount', values: [12.5, 4] } }),
    ).toEqual(['1', '2']);
    expect(
      await ids({ filter: { op: 'ne', field: 'amount', value: 12.5 } }),
    ).toEqual(['2', '3']);
  });

  it('reads a time before or after now by its offset', async () => {
    const now = Date.now();
    const source = localSource([{ id: '1', t: now - 10 * 60_000 }]);
    const ids = async (op: string, offset: string) =>
      (
        await source.paged({ filter: { op, field: 't', offset } as never })
      ).list.map(row => (row as RecordData).id);
    expect(await ids('before-now', 'PT0S')).toEqual(['1']);
    expect(await ids('before-now', '-PT30M')).toEqual([]);
    expect(await ids('after-now', '-PT30M')).toEqual(['1']);
    expect(await ids('after-now', 'P1DT2H')).toEqual([]);
    await expect(ids('before-now', 'P1M')).rejects.toThrow(
      'localSource does not answer',
    );
  });

  it('searches the fields it is given for one term or a phrase, and refuses the rest', async () => {
    const source = localSource([{ id: '1', name: 'Red apple pie' }]);
    const ids = async (search: object) =>
      (
        await source.paged({ filter: { op: 'search', ...search } as never })
      ).list.map(row => (row as RecordData).id);
    expect(await ids({ query: 'apple', fields: ['name'] })).toEqual(['1']);
    expect(
      await ids({ query: 'red apple', fields: ['name'], mode: 'phrase' }),
    ).toEqual(['1']);
    for (const search of [
      { query: 'apple' },
      { query: 'apple red', fields: ['name'] },
    ])
      await expect(ids(search)).rejects.toThrow('localSource does not answer');
  });

  it('answers a group of rows as the server does when the query names no limit or order', async () => {
    const source = localSource(
      Array.from({ length: 150 }, (_, i) => ({ k: 150 - i })),
    );
    const { rows } = await source.aggregate({
      groupBy: [{ type: AggregationGroupType.TERMS, field: 'k', alias: 'k' }],
      metrics: [aggregation.count('n')],
    } as never);
    expect(rows).toHaveLength(100);
    expect((rows as { k: number }[]).slice(0, 3).map(row => row.k)).toEqual([
      1, 2, 3,
    ]);
  });

  it('shares the next load though one let go ends during it', async () => {
    const gates = [deferred<RecordData[]>(), deferred<RecordData[]>()];
    const loader = vi.fn(() => gates[loader.mock.calls.length - 1]!.promise);
    const source = localSource(loader, { cache: true });
    const left = new AbortController();
    const first = source.paged({ filter: ALL }, { signal: left.signal });
    await Promise.resolve();
    left.abort();
    await expect(first).rejects.toThrow();
    const second = source.paged({ filter: ALL });
    await Promise.resolve();
    gates[0]!.resolve([{ id: 'old' }]);
    await new Promise(resolve => setTimeout(resolve));
    const third = source.paged({ filter: ALL });
    gates[1]!.resolve([{ id: 'new' }]);
    expect((await second).list).toEqual([{ id: 'new' }]);
    expect((await third).list).toEqual([{ id: 'new' }]);
    expect((await source.paged({ filter: ALL })).list).toEqual([{ id: 'new' }]);
    expect(loader).toHaveBeenCalledTimes(2);
  });

  const byDay = {
    type: AggregationGroupType.DATE_HISTOGRAM,
    field: 'at',
    alias: 'day',
    unit: 'DAY',
  };
  const count = aggregation.count('n');
  const byName = {
    type: AggregationGroupType.TERMS,
    field: 'name',
    alias: 'name',
  };
  const unknown = { op: 'NOT_YET_KNOWN', field: 'name' };
  it.each([
    ['an unknown operator', { filter: unknown, metrics: [count] }],
    [
      'one inside a nor',
      { filter: { op: 'NOR', operands: [unknown] }, metrics: [count] },
    ],
    [
      'one of a metric’s own filter',
      { metrics: [{ ...count, filter: unknown }] },
    ],
    ['an operator of no field', { filter: { op: 'X' }, metrics: [count] }],
    ['a date histogram', { groupBy: [byDay], metrics: [count] }],
    [
      'a group by a computed value',
      {
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            alias: 'x',
            expression: aggregation.field('name'),
          },
        ],
        metrics: [count],
      },
    ],
    [
      'a having',
      {
        groupBy: [byName],
        metrics: [count],
        having: aggregation.having.gt('n', 3),
      },
    ],
    ['elements', { elements: [{ path: 'lines' }], metrics: [count] }],
    [
      'a percentile',
      {
        metrics: [
          aggregation.percentile(aggregation.field('at'), 'p', {
            percentile: 95,
          }),
        ],
      },
    ],
    [
      'a standard deviation',
      { metrics: [aggregation.stddev(aggregation.field('at'), 's')] },
    ],
    [
      'a computed value',
      {
        metrics: [
          aggregation.sum(
            {
              type: 'CONSTANT',
              value: 1,
            } as never,
            's',
          ),
        ],
      },
    ],
  ])('refuses what it does not work out: %s', async (_what, query) => {
    const source = localSource([{ at: 1, name: 'x' }]);
    await expect(source.aggregate(query as never)).rejects.toThrow(
      'localSource does not answer',
    );
  });

  it('aggregates exact-text numbers in SUM, AVG, MIN and MAX (#9154)', async () => {
    const exactRows: RecordData[] = [
      { id: '1', amount: '12.50', big: '9007199254740993', tag: 'b' },
      { id: '2', amount: 7.5, big: 9007199254740992, tag: 'a' },
      { id: '3', amount: '2.5', big: '9007199254740995', tag: 'c' },
    ];
    const source = localSource(exactRows);
    const amount = aggregation.field('amount');
    const big = aggregation.field('big');
    const tag = aggregation.field('tag');

    const summary = await source.aggregate({
      metrics: [
        aggregation.sum(amount, 'amountSum'),
        aggregation.avg(amount, 'amountAvg'),
        aggregation.min(amount, 'amountMin'),
        aggregation.max(amount, 'amountMax'),
        aggregation.sum(big, 'bigSum'),
        aggregation.min(big, 'bigMin'),
        aggregation.max(big, 'bigMax'),
        aggregation.min(tag, 'tagMin'),
        aggregation.max(tag, 'tagMax'),
      ],
    });
    expect(summary.rows).toEqual([
      {
        amountSum: 22.5,
        amountAvg: 7.5,
        amountMin: '2.5',
        amountMax: '12.50',
        bigSum:
          Number('9007199254740993') +
          9007199254740992 +
          Number('9007199254740995'),
        bigMin: 9007199254740992,
        bigMax: '9007199254740995',
        tagMin: 'a',
        tagMax: 'c',
      },
    ]);
  });

  it('deduplicates concurrent in-flight loads, caches when enabled, and resets on invalidate()', async () => {
    const gate = deferred<RecordData[]>();
    let calls = 0;
    const source = localSource(
      async () => {
        calls += 1;
        return calls === 1 ? gate.promise : [rows[0]];
      },
      { cache: true },
    );

    const p1 = source.paged({ filter: ALL });
    const p2 = source.aggregate({
      metrics: [aggregation.count('c')],
    });
    gate.resolve(rows);
    const [page, agg] = await Promise.all([p1, p2]);
    expect(calls).toBe(1);
    expect(page.total).toBe(2);
    expect(agg.rows).toEqual([{ c: 2 }]);

    // Cached read does not reload.
    await source.paged({ filter: ALL });
    expect(calls).toBe(1);

    // invalidate() forces a fresh load.
    source.invalidate();
    const after = await source.paged({ filter: ALL });
    expect(calls).toBe(2);
    expect(after.total).toBe(1);
  });

  it('supports optional projection, descriptor with notModified, and AbortSignal', async () => {
    const descriptor = {
      version: 'v42',
      fields: [],
      elements: [],
      dynamicFields: [],
    } as unknown as QueryModelDescriptor;

    const source = localSource(rows, {
      fullRecords: false,
      descriptor,
    });

    const projected = await source.paged({
      filter: ALL,
      projection: { include: ['aggregateId', 'state.name'] },
    });
    expect(projected.list[0]).toEqual({
      aggregateId: 'r-1',
      state: { name: 'Admin' },
    });

    expect(await source.describe?.('v42')).toEqual({
      notModified: true,
      version: 'v42',
    });
    expect(await source.describe?.('v1')).toEqual({
      notModified: false,
      descriptor,
    });

    const controller = new AbortController();
    controller.abort(new Error('cancelled'));
    await expect(
      source.paged({ filter: ALL }, { signal: controller.signal }),
    ).rejects.toThrow('cancelled');

    const nonErrorAbort = new AbortController();
    nonErrorAbort.abort('stopped');
    await expect(
      source.describe?.('v1', { signal: nonErrorAbort.signal }),
    ).rejects.toThrow('aborted');
  });

  it('evaluates logical, metadata, comparison, string, null/empty, existence, and search filters', async () => {
    const rich: RecordData[] = [
      {
        aggregateId: 'a-1',
        tenantId: 't-1',
        ownerId: 'o-1',
        spaceId: 'sp-1',
        deleted: false,
        firstEventTime: 2_000,
        state: {
          code: 'Alpha',
          score: 10,
          note: '',
          tags: [],
          optional: null,
          extra: { deep: 'val' },
        },
      },
      {
        aggregateId: 'a-2',
        tenantId: 't-2',
        ownerId: 'o-2',
        spaceId: 'sp-2',
        deleted: false,
        firstEventTime: 500,
        state: {
          code: 'Beta',
          score: 20,
          note: 'hello world',
          tags: ['x'],
          optional: 'present',
        },
      },
      {
        aggregateId: 'a-3',
        tenantId: 't-1',
        ownerId: 'o-1',
        spaceId: 'sp-1',
        deleted: true,
        firstEventTime: 3_000,
        state: {
          code: 'Gamma',
          score: 30,
          note: 'archived',
        },
      },
    ];
    const source = localSource(rich, { now: () => new Date(1_500) });
    const ids = async (expr: Parameters<typeof source.paged>[0]['filter']) =>
      (await source.paged({ filter: expr })).list.map(
        r => (r as RecordData).aggregateId,
      );

    expect(await ids(filter.matchNone())).toEqual([]);
    expect(
      await ids(
        filter.or([
          filter.eq('state.code', 'Alpha'),
          filter.eq('state.score', 20),
        ]),
      ),
    ).toEqual(['a-1', 'a-2']);
    expect(await ids(filter.nor([filter.eq('state.code', 'Alpha')]))).toEqual([
      'a-2',
    ]);
    expect(await ids(filter.deletion(DeletionState.ACTIVE))).toEqual([
      'a-1',
      'a-2',
    ]);
    expect(await ids(filter.deletion(DeletionState.ALL))).toEqual([
      'a-1',
      'a-2',
      'a-3',
    ]);
    expect(await ids(filter.id('a-1'))).toEqual(['a-1']);
    expect(await ids(filter.ids(['a-1', 'a-2']))).toEqual(['a-1', 'a-2']);
    expect(await ids(filter.aggregateId('a-2'))).toEqual(['a-2']);
    expect(await ids(filter.aggregateIds(['a-2']))).toEqual(['a-2']);
    expect(await ids(filter.tenantId('t-2'))).toEqual(['a-2']);
    expect(await ids(filter.ownerId('o-1'))).toEqual(['a-1']);
    expect(await ids(filter.spaceId('sp-2'))).toEqual(['a-2']);
    expect(
      await ids(filter.search('world', { fields: ['state.note'] })),
    ).toEqual(['a-2']);

    expect(await ids(filter.ne('state.code', 'Alpha'))).toEqual(['a-2']);
    expect(await ids(filter.isIn('state.code', ['Alpha', 'Other']))).toEqual([
      'a-1',
    ]);
    expect(await ids(filter.notIn('state.code', ['Alpha']))).toEqual(['a-2']);
    expect(await ids(filter.gt('state.score', 10))).toEqual(['a-2']);
    expect(await ids(filter.gte('state.score', 10))).toEqual(['a-1', 'a-2']);
    expect(await ids(filter.lt('state.score', 20))).toEqual(['a-1']);
    expect(await ids(filter.lte('state.score', 20))).toEqual(['a-1', 'a-2']);
    expect(
      await ids(
        filter.startsWith('state.code', 'Al', StringComparison.CASE_SENSITIVE),
      ),
    ).toEqual(['a-1']);
    expect(
      await ids(
        filter.endsWith('state.code', 'ta', StringComparison.CASE_SENSITIVE),
      ),
    ).toEqual(['a-2']);
    expect(
      await ids(
        filter.contains('state.score', '10', StringComparison.CASE_SENSITIVE),
      ),
    ).toEqual([]);
    expect(await ids(filter.isNull('state.optional'))).toEqual(['a-1']);
    expect(await ids(filter.isNotNull('state.optional'))).toEqual(['a-2']);
    expect(await ids(filter.isEmpty('state.note'))).toEqual(['a-1']);
    expect(await ids(filter.isEmpty('state.tags'))).toEqual(['a-1']);
    expect(await ids(filter.exists('state.extra.deep'))).toEqual(['a-1']);
    expect(await ids(filter.notExists('state.extra.deep'))).toEqual(['a-2']);
    expect(await ids(filter.afterNow('firstEventTime'))).toEqual(['a-1']);
  });

  it('sorts with multi-field tie-breakers and nullish-last ordering, and projects nested paths on cursor', async () => {
    const items: RecordData[] = [
      {
        aggregateId: '1',
        state: { group: 'B', rank: undefined, nested: { a: 1 } },
      },
      { aggregateId: '2', state: { group: 'A', rank: 2, nested: { a: 2 } } },
      { aggregateId: '3', state: { group: 'A', rank: 1, nested: { a: 3 } } },
      {
        aggregateId: '4',
        state: { group: 'B', rank: undefined, nested: { a: 4 } },
      },
    ];
    const source = localSource(items, { fullRecords: false });
    const sorted = await source.paged({
      filter: ALL,
      sort: [
        { field: 'state.group', direction: SortDirection.ASC },
        { field: 'state.rank', direction: SortDirection.ASC },
      ],
    });
    expect(sorted.list.map(r => (r as RecordData).aggregateId)).toEqual([
      '3',
      '2',
      '1',
      '4',
    ]);

    const cur = await source.cursor({
      filter: ALL,
      projection: {
        include: ['aggregateId', 'state.nested.a', 'state.missing'],
      },
      size: 2,
    });
    expect(cur.list).toEqual([
      { aggregateId: '1', state: { nested: { a: 1 } } },
      { aggregateId: '2', state: { nested: { a: 2 } } },
    ]);
  });

  it('computes DISTINCT_COUNT, ANY, FIRST, LAST, filtered metrics, and grouped limit', async () => {
    const data: RecordData[] = [
      { aggregateId: '1', state: { group: 'A', label: 'x', amount: 10 } },
      { aggregateId: '2', state: { group: 'A', label: 'y', amount: 20 } },
      { aggregateId: '3', state: { group: 'B', label: 'x', amount: 30 } },
      { aggregateId: '4', state: { group: undefined, label: 'z', amount: 40 } },
    ];
    const source = localSource(data);

    const agg = await source.aggregate({
      metrics: [
        aggregation.distinctCount(
          aggregation.field('state.label'),
          'distinctLabels',
        ),
        aggregation.any('state.label', 'anyLabel'),
        aggregation.first('state.label', 'firstLabel'),
        aggregation.last('state.label', 'lastLabel'),
        aggregation.avg(aggregation.field('state.label'), 'nonNumericAvg'),
        aggregation.count('bigCount', {
          filter: filter.gt('state.amount', 15),
        }),
      ],
    });
    expect(agg.rows).toEqual([
      {
        distinctLabels: 3,
        anyLabel: 'x',
        firstLabel: 'x',
        lastLabel: 'z',
        nonNumericAvg: null,
        bigCount: 3,
      },
    ]);

    const empty = await source.aggregate({
      filter: filter.matchNone(),
      metrics: [
        aggregation.any('state.label', 'anyLabel'),
        aggregation.last('state.label', 'lastLabel'),
      ],
    });
    expect(empty.rows).toEqual([{ anyLabel: null, lastLabel: null }]);

    const limited = await source.aggregate({
      groupBy: [
        {
          alias: 'g',
          type: AggregationGroupType.TERMS,
          field: 'state.group',
        },
      ],
      metrics: [aggregation.count('c')],
      sort: [{ field: 'c', direction: SortDirection.DESC }],
      limit: 2,
    });
    expect(limited.rows).toHaveLength(2);
    expect(limited.rows[0]).toEqual({ g: 'A', c: 2 });
  });

  it('refuses prototype-pollution projection paths without mutating Object.prototype', async () => {
    const malicious = JSON.parse(
      '{"id":"1","__proto__":{"pollutedAdmin":true},"nested":{"safe":42}}',
    ) as RecordData;
    const source = localSource([malicious], { fullRecords: false });

    const page = await source.paged({
      filter: ALL,
      projection: {
        include: [
          'id',
          'nested.safe',
          '__proto__.pollutedAdmin',
          'constructor.prototype.pollutedCtor',
        ],
      },
      pagination: { index: 1, size: 10 },
    });

    expect(page.list).toEqual([{ id: '1', nested: { safe: 42 } }]);
    expect(
      (Object.prototype as Record<string, unknown>).pollutedAdmin,
    ).toBeUndefined();
    expect(
      (Object.prototype as Record<string, unknown>).pollutedCtor,
    ).toBeUndefined();
  });
});
