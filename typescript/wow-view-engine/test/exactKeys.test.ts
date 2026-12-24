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

import { Fetcher } from '@ahoo-wang/fetcher';
import { DatasetClient, QueryModelClient } from '@ahoo-wang/wow-client';
import {
  AggregationFunction,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { drillConditions } from './fixtures/drill.js';
import { measure, UNMEASURED } from '../src/analysis/chartRows.js';
import { compileSummaries } from '../src/record/compile.js';
import { pageSummaries, projectSummaries } from '../src/record/summaries.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
  type DataViewDefinition,
  DEFAULT_RUNTIME_LIMITS,
  type FilterNode,
  projectAnalysis,
  type RecordRow,
} from '../src/index.js';
import { FilterOperators } from '../src/model/index.js';
import { dataViewRuntime } from '../src/runtime/recordRuntime.js';
import type { RecordDataViewRuntime } from '../src/runtime/recordRuntime.js';
import { RequestRunner } from '../src/runtime/requestRunner.js';
import { recordSource, type ViewSource } from '../src/runtime/source.js';
import { formatMessage } from '../src/ui/kit/messages.js';
import { cellText } from '../src/ui/kit/display.js';
import { en } from '../src/ui/messages/en.js';
import type { MessageFormatters } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testLabels,
} from './fixtures.js';

/**
 * A row key, or a group, past 2^53 goes back to the source as the number
 * the server compares its field with (#7320). wow-client reads an int64
 * field as its exact text (`'9007199254740993'`), and the engine hands that
 * text back in an `EQ`: a record read or a drill on such a key was sent a
 * JSON string, which the server refuses for an integer field (`400
 * wow.query.value-mismatch`). The source is wow-client's own query client,
 * marked as a generated one is.
 */

const KEY = '9007199254740993';

afterEach(() => vi.unstubAllGlobals());

/** wow-client's query client over a stubbed fetch, `id` an int64; the bodies it sent. */
function exactSource() {
  const bodies: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (_: RequestInfo | URL, init?: RequestInit) => {
      bodies.push(String(init?.body));
      return new Response(`{"total":1,"list":[{"id":${KEY},"amount":1}]}`, {
        headers: { 'Content-Type': 'application/json' },
      });
    }),
  );
  const source = new QueryModelClient<Record<string, unknown>>(
    '/shop/order/snapshot/query',
    { fetcher: new Fetcher({ baseURL: 'http://shop.test', headers: {} }) },
    { id: true },
  );
  return { source, bodies };
}

/**
 * A dataset's client, no marks given, over a stubbed fetch: its descriptor
 * declares `id` and `quantity` integers (#8975) and `amount` an `amountType`.
 * A page holds ids on both sides of 2^53; an aggregation answers `aggregate`.
 * The bodies it posted.
 */
function datasetSource(aggregate = '{"rows":[]}', amountType = 'decimal') {
  const bodies: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (_: RequestInfo | URL, init?: RequestInit) => {
      const json = (text: string) =>
        new Response(text, {
          headers: { 'Content-Type': 'application/json' },
        });
      if ((init?.method ?? 'GET') === 'GET') {
        return json(
          JSON.stringify({
            model: 'dataset',
            fields: [
              ['id', 'integer'],
              ['quantity', 'integer'],
              ['amount', amountType],
            ].map(([path, type]) => ({
              path,
              types: [type],
              kind: 'scalar',
              aliases: [],
            })),
            elements: [],
            dynamic: [],
          }),
        );
      }
      const body = String(init?.body);
      bodies.push(body);
      return json(
        body.includes('"kind":"aggregate"')
          ? aggregate
          : `{"total":3,"list":[{"id":${KEY},"quantity":12345},` +
              `{"id":12345,"quantity":2},{"id":9007199254740995,"quantity":3}]}`,
      );
    }),
  );
  const source = new DatasetClient({
    fetcher: new Fetcher({ baseURL: 'http://shop.test', headers: {} }),
  }).dataset('shop', 'orders');
  return { source, bodies };
}

function runtimeOver(source: ViewSource): RecordDataViewRuntime {
  return dataViewRuntime({
    id: 'runtime-1',
    definition: ordersDefinition(),
    config: recordConfig(),
    title: 'Mine',
    scope: 'personal',
    saved: null,
    kinds: builtinFieldKindRegistry,
    limits: DEFAULT_RUNTIME_LIMITS,
    environment: testEnvironment().environment,
    source: recordSource(source),
    runner: new RequestRunner(),
    labels: testLabels(),
  }) as RecordDataViewRuntime;
}

describe('an int64 key read as exact text', () => {
  it('is sent back as a number when a record is read whole by it', async () => {
    const { source, bodies } = exactSource();
    const runtime = runtimeOver(source);

    await expect(runtime.fetchRecord(KEY)).resolves.toMatchObject({
      id: KEY,
    });
    expect(bodies[bodies.length - 1]).toContain(`"field":"id","value":${KEY}`);
  });

  it('is sent back as a number when its group is drilled', async () => {
    const { source, bodies } = exactSource();
    const definition = ordersDefinition();
    const conditions = drillConditions(
      analysisConfig({
        groups: [
          { alias: 'order', field: 'id', type: AggregationGroupType.TERMS },
        ],
      }),
      definition.fields,
      builtinFieldKindRegistry,
      { order: KEY },
      { timeZone: 'UTC' },
    ) as FilterNode[];
    const compiled = compileFilter(
      definition.fields,
      { op: 'and', children: conditions },
      builtinFieldKindRegistry,
      { now: new Date(0), timeZone: 'UTC' },
    );
    expect(compiled).toEqual({
      op: FilterOperator.EQ,
      field: 'id',
      value: KEY,
    });

    await source.paged({ filter: compiled });

    expect(bodies[bodies.length - 1]).toContain(`"value":${KEY}`);
  });
});

describe("a dataset's integers, a safe one a number and one past 2^53 its digits (#8975)", () => {
  const words: MessageFormatters = {
    label: key => formatMessage(en, key),
    say: value => value,
    issue: () => '',
    issues: () => '',
  };
  const text = (value: unknown) =>
    cellText(value, { kind: 'number' }, words, {
      locale: 'en-GB',
      timeZone: 'UTC',
    });

  it('shows each in its cell, keeps the order the source answered, and sums the page over both', async () => {
    const { source, bodies } = datasetSource();
    const page = await recordSource(source).paged({
      filter: { op: FilterOperator.MATCH_ALL },
      sort: [{ field: 'id', direction: 'DESC' }],
    } as never);
    // The source sorts; the page keeps its order, one column holding both.
    expect(page.list.map(row => row.id)).toEqual([
      KEY,
      12345,
      '9007199254740995',
    ]);
    expect(bodies[0]).toContain('"sort":[{"field":"id","direction":"DESC"}]');
    // Both safe integers and exact int64 text past 2^53 are grouped alike on a
    // numeric column (#9970), with every digit past 2^53 kept intact (#8975).
    expect(page.list.map(row => text(row.id))).toEqual([
      '9,007,199,254,740,993',
      '12,345',
      '9,007,199,254,740,995',
    ]);
    const rows = page.list.map(
      (data, index) => ({ key: String(index), data }) as RecordRow,
    );
    const summary = pageSummaries(
      [
        {
          field: 'id',
          label: 'Id',
          function: AggregationFunction.MAX,
          value: null,
        },
        {
          field: 'id',
          label: 'Id',
          function: AggregationFunction.MIN,
          value: null,
        },
        {
          field: 'quantity',
          label: 'Quantity',
          function: AggregationFunction.SUM,
          value: null,
        },
      ],
      rows,
    );
    // The most and the least as the rows hold them: two ids past 2^53 that
    // no double tells apart would tie, so these two do not.
    expect(summary.cells.map(cell => cell.value)).toEqual([
      '9007199254740995',
      12345,
      12350,
    ]);
  });

  it('goes back as the number it spells when a record is read by it', async () => {
    const { source, bodies } = datasetSource();
    await expect(runtimeOver(source).fetchRecord(KEY)).resolves.toMatchObject({
      id: KEY,
    });
    expect(bodies[bodies.length - 1]).toContain(`"field":"id","value":${KEY}`);
  });

  it('charts a stored value of a safe integer, and a board filter takes its group key', async () => {
    const { source } = datasetSource(
      '{"rows":[{"q":42,"last":5},{"q":9007199254740993,"last":9007199254740993}]}',
    );
    const result = await recordSource(source).aggregate({
      groupBy: [
        { type: AggregationGroupType.TERMS, field: 'quantity', alias: 'q' },
      ],
      metrics: [{ type: 'last', field: 'quantity', alias: 'last' }],
    } as never);
    const [small, large] = result.rows;
    // Measured, as on `main`: a safe integer stays a number.
    expect(measure(small!, 'last')).toBe(5);
    // Past 2^53 its digits, which no chart draws rather than draw another value.
    expect(large).toEqual({ q: KEY, last: KEY });
    expect(measure(large!, 'last')).toBe(UNMEASURED);
    // A press on the group sends its key to a number filter, as on `main`.
    const numbers = builtinFieldKindRegistry.get('number')!;
    expect(
      numbers.validate({
        value: [small!.q],
        operator: FilterOperators.IN,
        field: { name: 'quantity', label: 'Quantity', kind: 'number' },
        kinds: builtinFieldKindRegistry,
        path: [],
      }),
    ).toEqual([]);
  });
});

/**
 * A `MIN`, `MAX` or `SUM` of an integer column is computed exactly by the
 * server and read past 2^53 as its digits (#9021): a total summary shows
 * them, as a page summary shows an id past 2^53, and a chart leaves such a
 * metric unmeasured rather than draw another value, as it does a `LAST`.
 */
describe('a metric of an integer column past 2^53', () => {
  const integers: DataViewDefinition = {
    id: 'orders',
    title: 'Orders',
    kind: 'data',
    source: 'orders',
    fields: [
      { name: 'id', label: 'Id', kind: 'number' },
      { name: 'quantity', label: 'Quantity', kind: 'number' },
    ],
    record: { rowKey: 'id', paging: 'paged', layouts: ['table'] },
  };
  const summaries = recordConfig({
    summaries: [
      { field: 'id', function: AggregationFunction.MAX },
      { field: 'id', function: AggregationFunction.MIN },
      { field: 'quantity', function: AggregationFunction.SUM },
    ],
  });

  it('shows its digits in a total summary, and a safe one as the number it is', async () => {
    const { source } = datasetSource(
      `{"rows":[{"id_max":${KEY},"id_min":12345,"quantity_sum":9007199254740995}]}`,
    );
    const query = compileSummaries(
      integers,
      summaries,
      builtinFieldKindRegistry,
      { now: new Date(0), timeZone: 'UTC' },
    )!;
    const answer = await recordSource(source).aggregate(query);
    const row = projectSummaries(integers, summaries, {
      scope: 'total',
      result: answer.rows,
    });
    expect(row.cells.map(cell => cell.value)).toEqual([
      KEY,
      12345,
      '9007199254740995',
    ]);
  });

  it('charts a safe MAX, and leaves one past 2^53 unmeasured', async () => {
    const { source } = datasetSource(
      `{"rows":[{"q":1,"max":42},{"q":2,"max":${KEY}}]}`,
    );
    const result = await recordSource(source).aggregate({
      groupBy: [
        { type: AggregationGroupType.TERMS, field: 'quantity', alias: 'q' },
      ],
      metrics: [
        {
          type: 'numeric',
          function: AggregationFunction.MAX,
          expression: { type: 'field', field: 'id' },
          alias: 'max',
        },
      ],
    } as never);
    const [small, large] = result.rows;
    expect(measure(small!, 'max')).toBe(42);
    expect(large!.max).toBe(KEY);
    expect(measure(large!, 'max')).toBe(UNMEASURED);
  });
});

describe('a sum past what a double holds', () => {
  it.each([
    ['decimal', '123456789012345678.9012'],
    ['integer', KEY],
  ])(
    'of a %s column is its digits in the table, and a point at its double on the chart (#10330)',
    async (type, wide) => {
      const { source } = datasetSource(
        `{"rows":[{"warehouse":"A","total":42},{"warehouse":"B","total":${wide}}]}`,
        type,
      );
      const total = {
        type: 'numeric',
        function: AggregationFunction.SUM,
        expression: { type: 'field', field: 'amount' },
        alias: 'total',
      } as const;
      const { rows } = await recordSource(source).aggregate({
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'warehouse',
            alias: 'warehouse',
          },
        ],
        metrics: [total],
      } as never);
      const view = projectAnalysis(
        ordersDefinition(),
        analysisConfig({
          metrics: [total],
          layout: 'chart',
          chart: {
            type: 'bar',
            cartesian: { x: 'warehouse', series: [{ metric: 'total' }] },
          },
        }),
        rows,
      );
      expect(view.rows.map(row => row.total)).toEqual([42, wide]);
      expect(view.chart).toMatchObject({
        type: 'cartesian',
        points: [
          { values: { total: 42 } },
          { values: { total: Number(wide) } },
        ],
      });
    },
  );
});
