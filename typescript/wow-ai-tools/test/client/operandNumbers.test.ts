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
  type FieldDescriptor,
  FilterOperator,
  type QueryModelDescriptor,
  QueryValueKind,
  type QueryValueType,
  QueryValueTypes,
} from '@ahoo-wang/wow-client/dsl';
import { createWowClientTools } from '../../src/client.js';
import { WOW_AGGREGATE_PARAMETERS } from '../../src/client/aggregateSchema.js';
import { WOW_QUERY_PARAMETERS } from '../../src/client/querySchema.js';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { jsonResponse, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';
import { serve } from './toolServer.js';

const { INTEGER, DECIMAL, STRING } = QueryValueTypes;

/** A comparable field of `types`, at the root or in `state.items`. */
function field(
  path: string,
  types: readonly QueryValueType[],
  more: Partial<FieldDescriptor> = {},
): FieldDescriptor {
  return {
    path,
    types: [...types],
    kind: types.length === 1 ? QueryValueKind.SCALAR : QueryValueKind.UNION,
    nullable: false,
    project: true,
    filter: {
      operators: [
        FilterOperator.EQ,
        FilterOperator.GT,
        FilterOperator.IN,
        FilterOperator.BETWEEN,
      ],
    },
    sort: { paged: true, cursor: false },
    aggregate: {
      groups: ['terms', 'histogram'],
      missingKey: false,
      functions: ['sum', 'avg'],
      distinctCount: false,
      percentile: false,
      any: false,
      firstLast: false,
      expressionInput: true,
      inMetricFilter: true,
    },
    aliases: [],
    ...more,
  };
}

const EXACT_DESCRIPTOR: QueryModelDescriptor = {
  ...TEST_DESCRIPTOR,
  fields: [
    ...TEST_DESCRIPTOR.fields,
    field('state.orderNo', [INTEGER], { exactNumber: true }),
    field('state.price', [DECIMAL], { exactNumber: true }),
    // Its types alone tell, where a service says nothing of `exactNumber`.
    field('state.fee', [DECIMAL]),
    field('state.count', [INTEGER]),
    field('state.score', [DECIMAL], { exactNumber: false }),
    field('state.code', [STRING]),
    field('state.mixed', [STRING, INTEGER]),
    field('state.items.unitPrice', [DECIMAL], {
      scope: 'state.items',
      exactNumber: true,
    }),
  ],
  dynamic: [
    {
      pattern: 'state.meta.{key}',
      types: [DECIMAL],
      kind: QueryValueKind.SCALAR,
      nullable: false,
      filter: { operators: [FilterOperator.EQ, FilterOperator.GT] },
      sort: { paged: false, cursor: false },
    },
  ],
};

const TARGET = { kind: 'snapshot', context: 'crm', name: 'customer' };
const STRING_ADVICE = /digits as a string/;

function setupTools() {
  const { requests } = serve({ describe: jsonResponse(EXACT_DESCRIPTOR) });
  const tools = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    profile: 'readonly',
  });
  const run = async (name: string, args: ToolJsonObject) =>
    (await tools
      .find(tool => tool.name === name)!
      .execute(
        { target: TARGET, ...args },
        { signal: new AbortController().signal },
      )) as ToolJsonObject;
  return {
    query: (filter: ToolJsonObject) =>
      run('wow_query', { mode: 'list', filter }),
    aggregate: (args: ToolJsonObject) =>
      run('wow_aggregate', {
        metrics: [{ type: 'count', alias: 'cnt' }],
        ...args,
      }),
    /** The bodies sent, as text: a parsed one would have lost the digits. */
    sent: () =>
      requests.flatMap(({ method, text }) =>
        method === 'POST' && text !== undefined ? [text] : [],
      ),
  };
}

/** Everything a refusal tells the model. */
const told = ({ message, details, hints }: ToolJsonObject) =>
  JSON.stringify([message, details, hints]);

afterEach(() => {
  vi.unstubAllGlobals();
});

const WIDE = 9007199254740992;

const TOTAL = {
  groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
  metrics: [
    {
      type: 'numeric',
      function: 'sum',
      expression: { type: 'field', field: 'state.price' },
      alias: 'total',
    },
  ],
};

const scorePlus = (value: number): ToolJsonObject => ({
  type: 'binary',
  operator: 'add',
  left: { type: 'field', field: 'state.score' },
  right: { type: 'constant', value },
});

const scoreCondition = (constant: number, value: number): ToolJsonObject => ({
  op: 'expression',
  expression: scorePlus(constant),
  comparison: 'gt',
  value,
});

const scoreSum = (constant: number): ToolJsonObject => ({
  type: 'numeric',
  function: 'sum',
  alias: 'total',
  expression: scorePlus(constant),
});

/** The conditions that are refused, and the field each refusal names. */
const REFUSED: readonly (readonly [string, ToolJsonObject, string])[] = [
  [
    'a wide whole number under eq',
    { op: 'eq', field: 'state.orderNo', value: WIDE },
    'state.orderNo',
  ],
  [
    'a fraction on a decimal under eq',
    { op: 'eq', field: 'state.price', value: 19.95 },
    'state.price',
  ],
  [
    'a fraction on a decimal without exactNumber',
    { op: 'gt', field: 'state.fee', value: 0.1 },
    'state.fee',
  ],
  [
    'one of the values of in, under or',
    {
      op: 'or',
      operands: [{ op: 'in', field: 'state.orderNo', values: [1, WIDE] }],
    },
    'state.orderNo',
  ],
  [
    'the upper bound of between, under or',
    {
      op: 'or',
      operands: [
        {
          op: 'between',
          field: 'state.price',
          lowerBound: 10,
          upperBound: 19.95,
        },
      ],
    },
    'state.price',
  ],
  [
    'the lower bound of between, under not',
    {
      op: 'not',
      operand: {
        op: 'between',
        field: 'state.price',
        lowerBound: 9.95,
        upperBound: 20,
      },
    },
    'state.price',
  ],
  [
    'a condition under nor',
    { op: 'nor', operands: [{ op: 'eq', field: 'state.price', value: 0.1 }] },
    'state.price',
  ],
  [
    'a condition on an element',
    {
      op: 'element-match',
      field: 'state.items',
      predicate: { op: 'gt', field: 'unitPrice', value: 12.34 },
    },
    'unitPrice',
  ],
  [
    'a condition on a key of a map',
    { op: 'eq', field: 'state.meta.fee', value: 0.1 },
    'state.meta.fee',
  ],
  [
    'a wide number on a text',
    { op: 'eq', field: 'state.code', value: WIDE },
    'state.code',
  ],
  [
    'a comparison with operands of none beside it',
    { op: 'eq', field: 'state.price', value: 19.95, operands: [] },
    'state.price',
  ],
];

/** Each number that JSON has no way to write, under a name for the test. */
const NOT_FINITE = [NaN, Infinity, -Infinity].map(
  value => [String(value), value] as const,
);

describe('the numbers a query compares with', () => {
  it.each(REFUSED)(
    'wow_query sends nothing for %s, and says to give the digits',
    async (_what, filter, name) => {
      const { query, sent } = setupTools();
      const out = await query(filter);
      expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
      expect(out.message).toContain(`Field "${name}"`);
      expect(told(out)).toMatch(STRING_ADVICE);
      expect(told(out)).not.toContain('accessible declared fields');
      expect(sent()).toEqual([]);
    },
  );

  it('does not repeat the number, which may be another than was written', async () => {
    const { query } = setupTools();
    const out = await query({ op: 'eq', field: 'state.orderNo', value: WIDE });
    expect(told(out)).not.toContain(String(WIDE));
  });

  it('refuses a wide number on a field that may hold a text, where digits would be one', async () => {
    const { query, sent } = setupTools();
    const out = await query({ op: 'eq', field: 'state.mixed', value: WIDE });
    expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(out.message).toContain('state.mixed');
    expect(told(out)).not.toMatch(/as a string/);
    expect(sent()).toEqual([]);
  });

  it.each(NOT_FINITE)(
    'refuses %s wherever a query compares, and advises no text for it',
    async (_name, value) => {
      const { query, aggregate, sent } = setupTools();
      const having = (condition: ToolJsonObject) =>
        aggregate({ ...TOTAL, having: { metric: 'total', ...condition } });
      const refused = [
        // exactNumber: false, true, not said, and a field nothing is known of.
        await query({ op: 'gt', field: 'state.score', value }),
        await query({ op: 'gt', field: 'state.price', value }),
        await query({ op: 'gt', field: 'state.fee', value }),
        await query({ op: 'in', field: 'state.orderNo', values: [1, value] }),
        await query({ op: 'eq', field: 'state.elsewhere', value }),
        await query(scoreCondition(1, value)),
        await query(scoreCondition(value, 1)),
        await aggregate({ metrics: [scoreSum(value)] }),
        await having({ type: 'condition', operator: 'gt', value }),
        await having({ type: 'between', lower: 1, upper: value }),
        await having({ type: 'in', values: [value] }),
      ];
      for (const out of refused) {
        expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
        expect(out.message).toContain('not a finite number');
        expect(told(out)).not.toMatch(/as a string|NaN|Infinity/);
      }
      expect(sent()).toEqual([]);
    },
  );

  it.each<[string, ToolJsonObject]>([
    ['exactNumber: true', { op: 'gt', field: 'state.orderNo', value: 1.5 }],
    ['its types alone', { op: 'gt', field: 'state.count', value: 1.5 }],
  ])(
    'says that a field of whole numbers, by %s, takes no fraction, and not to give its digits',
    async (_how, filter) => {
      const { query, sent } = setupTools();
      const out = await query(filter);
      expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
      expect(out.message).toContain(
        `Field "${String(filter.field)}" takes a whole number`,
      );
      expect(told(out)).not.toMatch(/as a string/);
      expect(sent()).toEqual([]);
    },
  );

  it('says a protected field is protected, whatever it is compared with', async () => {
    const { query, sent } = setupTools();
    const out = await query({ op: 'eq', field: 'state.ssn', value: WIDE });
    expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(told(out)).not.toMatch(STRING_ADVICE);
    expect(sent()).toEqual([]);
  });

  it.each<[string, ToolJsonObject, string]>([
    [
      'filter',
      { filter: { op: 'eq', field: 'state.price', value: 19.95 } },
      'state.price',
    ],
    [
      'elements[].filter',
      {
        elements: [
          {
            path: 'state.items',
            filter: { op: 'gt', field: 'unitPrice', value: 9.99 },
          },
        ],
      },
      'unitPrice',
    ],
    [
      'metrics[].filter',
      {
        metrics: [
          {
            type: 'count',
            alias: 'big',
            filter: { op: 'gt', field: 'state.orderNo', value: WIDE },
          },
        ],
      },
      'state.orderNo',
    ],
    [
      'a condition of having',
      {
        ...TOTAL,
        having: {
          type: 'condition',
          metric: 'total',
          operator: 'gt',
          value: 19.95,
        },
      },
      'having.value',
    ],
    [
      'a condition of having with operands of none beside it',
      {
        ...TOTAL,
        having: {
          type: 'condition',
          metric: 'total',
          operator: 'gt',
          value: 19.95,
          operands: [],
        },
      },
      'having.value',
    ],
    [
      'a range of having, under and',
      {
        ...TOTAL,
        having: {
          type: 'and',
          operands: [
            { type: 'between', metric: 'total', lower: 10, upper: WIDE },
          ],
        },
      },
      'having.operands[0].upper',
    ],
    [
      'a list of having, under and',
      {
        ...TOTAL,
        having: {
          type: 'and',
          operands: [
            { type: 'condition', metric: 'total', operator: 'gt', value: 1 },
            { type: 'in', metric: 'total', values: [1, 19.95] },
          ],
        },
      },
      'having.operands[1].values[1]',
    ],
  ])(
    'wow_aggregate sends nothing for a number in %s, and says to give the digits',
    async (_what, args, name) => {
      const { aggregate, sent } = setupTools();
      const out = await aggregate(args);
      expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
      expect(out.message).toContain(`Field "${name}"`);
      expect(told(out)).toMatch(STRING_ADVICE);
      expect(sent()).toEqual([]);
    },
  );

  it.each<[string, ToolJsonObject]>([
    ['the value of an expression filter', { filter: scoreCondition(1, WIDE) }],
    ['a constant of an expression filter', { filter: scoreCondition(WIDE, 1) }],
    [
      'a constant of a group',
      {
        groupBy: [
          {
            type: 'histogram',
            alias: 'band',
            interval: 10,
            expression: scorePlus(WIDE),
          },
        ],
      },
    ],
    ['a constant of a metric', { metrics: [scoreSum(-WIDE)] }],
  ])(
    'refuses %s that is too wide, and does not advise a text the service refuses',
    async (_what, args) => {
      const { aggregate, sent } = setupTools();
      const out = await aggregate(args);
      expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
      expect(out.message).toContain('double precision');
      expect(told(out)).not.toMatch(/string/);
      expect(sent()).toEqual([]);
    },
  );

  it('refuses a wide value of an expression filter in wow_query too', async () => {
    const { query, sent } = setupTools();
    const out = await query(scoreCondition(1, WIDE));
    expect(out).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(told(out)).not.toMatch(/string/);
    expect(sent()).toEqual([]);
  });

  it('sends a fraction on a double, and whole numbers a double holds', async () => {
    const { query, sent } = setupTools();
    const out = await query({
      op: 'and',
      operands: [
        { op: 'gt', field: 'state.score', value: 19.5 },
        { op: 'eq', field: 'state.orderNo', value: 9007199254740991 },
        { op: 'gt', field: 'state.price', value: 20 },
      ],
    });
    expect(out.ok).toBe(true);
    expect(sent()).toHaveLength(1);
    expect(sent()[0]).toContain('"value":19.5');
    expect(sent()[0]).toContain('"value":9007199254740991');
  });

  it('sends the fractions of an expression, which are doubles', async () => {
    const { aggregate, sent } = setupTools();
    const out = await aggregate({ metrics: [scoreSum(0.9)] });
    expect(out.ok).toBe(true);
    expect(sent()).toHaveLength(1);
    expect(sent()[0]).toContain('"value":0.9');
  });

  it('sends the digits given as a string as the number they spell', async () => {
    const { query, aggregate, sent } = setupTools();
    const asked = await query({
      op: 'and',
      operands: [
        { op: 'eq', field: 'state.orderNo', value: '9007199254740993' },
        {
          op: 'between',
          field: 'state.price',
          lowerBound: '19.90',
          upperBound: '20.10',
        },
      ],
    });
    const summed = await aggregate({
      ...TOTAL,
      having: {
        type: 'condition',
        metric: 'total',
        operator: 'gt',
        value: '9007199254740993.10',
      },
    });
    expect([asked.ok, summed.ok]).toEqual([true, true]);
    const [filtered, had] = sent();
    expect(filtered).toContain('"value":9007199254740993}');
    expect(filtered).toContain('"lowerBound":19.90');
    expect(filtered).toContain('"upperBound":20.10');
    expect(had).toContain('"value":9007199254740993.10');
  });

  it('tells in the schema, wherever a condition goes, to give digits as a string', () => {
    type Described = { readonly description?: string };
    type Holder = Described & {
      readonly items: { readonly properties: Record<string, Described> };
    };
    const query = WOW_QUERY_PARAMETERS.properties as Record<string, Described>;
    const aggregate = WOW_AGGREGATE_PARAMETERS.properties as Record<
      string,
      Holder
    >;
    for (const described of [
      query.filter,
      aggregate.filter,
      aggregate.having,
      aggregate.elements.items.properties.filter,
      aggregate.metrics.items.properties.filter,
    ]) {
      expect(described.description).toContain('digits as a string ("19.90")');
      expect(described.description).toContain('9007199254740991');
      expect(described.description).toContain('exactNumber: false');
    }
  });
});
