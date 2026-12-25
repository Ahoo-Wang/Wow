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
import { QueryModelClient } from '@ahoo-wang/wow-client';
import {
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { drillConditions } from './fixtures/drill.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
  validateFilter,
  type FieldDefinition,
  type FilterNode,
  type FilterTree,
} from '../src/index.js';
import { describeFilter } from '../src/filter/describe.js';
import { analysisConfig } from './fixtures.js';

/**
 * A number typed into a filter on a field the source reads as its exact
 * text (#9015): an `int64` or `decimal` of a snapshot model, marked as a
 * generated client marks it. The value keeps the digits typed from the
 * condition to the wire, where wow-client writes it as the number it spells.
 */

const PAST_SAFE = '9007199254740993';
const LONG_DECIMAL = '12345678901234567.125';

afterEach(() => vi.unstubAllGlobals());

/** wow-client's query client, `amount` read exactly; the bodies it sent. */
function exactSource() {
  const bodies: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (_: RequestInfo | URL, init?: RequestInit) => {
      bodies.push(String(init?.body));
      return new Response('{"total":0,"list":[]}', {
        headers: { 'Content-Type': 'application/json' },
      });
    }),
  );
  const source = new QueryModelClient<Record<string, unknown>>(
    '/shop/order/snapshot/query',
    { fetcher: new Fetcher({ baseURL: 'http://shop.test', headers: {} }) },
    { amount: true },
  );
  return { source, bodies };
}

/** The `amount` field as the engine reads it over that source. */
const amount: FieldDefinition = {
  name: 'amount',
  label: 'Amount',
  kind: 'number',
  exactNumbers: 'decimal',
};

/** The same field over a source that reads it as doubles. */
const plain: FieldDefinition = {
  name: 'amount',
  label: 'Amount',
  kind: 'number',
};

function tree(operator: string, value: unknown): FilterTree {
  return {
    op: 'and',
    children: [{ field: 'amount', operator, value }],
  } as FilterTree;
}

function issuesOf(filter: FilterTree, field = amount) {
  return validateFilter([field], filter, builtinFieldKindRegistry).map(
    found => found.code,
  );
}

function compiled(filter: FilterTree, field = amount) {
  return compileFilter([field], filter, builtinFieldKindRegistry, {
    now: new Date(0),
    timeZone: 'UTC',
  });
}

describe('a number typed past what a double holds, on a field read exactly', () => {
  it.each([
    [FilterOperator.EQ, PAST_SAFE, `"value":${PAST_SAFE}`],
    [FilterOperator.EQ, LONG_DECIMAL, `"value":${LONG_DECIMAL}`],
    [
      FilterOperator.BETWEEN,
      ['1', PAST_SAFE],
      `"lowerBound":1,"upperBound":${PAST_SAFE}`,
    ],
    [FilterOperator.IN, [PAST_SAFE, 7], `"values":[${PAST_SAFE},7]`],
  ])(
    '%s %j reaches the source as the number typed',
    async (op, value, wire) => {
      const filter = tree(op, value);
      expect(issuesOf(filter)).toEqual([]);
      const { source, bodies } = exactSource();

      await source.paged({ filter: compiled(filter) } as never);

      expect(bodies[0]).toContain(wire);
    },
  );

  it('says the value in force as typed, every digit kept', () => {
    const [eq] = describeFilter(
      [amount],
      tree(FilterOperator.EQ, PAST_SAFE),
      builtinFieldKindRegistry,
    );
    expect(eq).toMatchObject({
      text: `Amount is ${PAST_SAFE}`,
      value: { kind: 'text', value: PAST_SAFE },
    });
    const [range] = describeFilter(
      [amount],
      tree(FilterOperator.BETWEEN, ['1', LONG_DECIMAL]),
      builtinFieldKindRegistry,
    );
    expect(range).toMatchObject({
      value: { kind: 'range', from: 1, to: LONG_DECIMAL },
    });
  });

  it('reads a list it cannot read out as it holds it', () => {
    const [list] = describeFilter(
      [amount],
      tree(FilterOperator.IN, [PAST_SAFE, 'x']),
      builtinFieldKindRegistry,
    );
    expect(list).toMatchObject({
      value: { kind: 'list', values: [PAST_SAFE, 'x'] },
    });
  });

  it('orders two bounds a double reads as one by their digits', () => {
    const below = '9007199254740992';
    expect(issuesOf(tree(FilterOperator.BETWEEN, [below, PAST_SAFE]))).toEqual(
      [],
    );
    expect(issuesOf(tree(FilterOperator.BETWEEN, [PAST_SAFE, below]))).toEqual([
      'filter.value.inverted-range',
    ]);
    expect(
      issuesOf(tree(FilterOperator.BETWEEN, ['0.10000000000000000001', '0.1'])),
    ).toEqual(['filter.value.inverted-range']);
  });

  it('keeps a small integer and an ordinary decimal the numbers they are', () => {
    expect(compiled(tree(FilterOperator.EQ, 42))).toEqual({
      op: FilterOperator.EQ,
      field: 'amount',
      value: 42,
    });
    expect(compiled(tree(FilterOperator.EQ, 12.5))).toEqual({
      op: FilterOperator.EQ,
      field: 'amount',
      value: 12.5,
    });
  });
});

describe('a field the source reads as doubles', () => {
  it('sends a number held as text as the number it reads as, as a typed one always was', () => {
    // A board's filter maps one value onto panels over several sources: the
    // panel whose field is not read exactly answers what `main` answered.
    const filter = tree(FilterOperator.IN, [PAST_SAFE, '42']);
    expect(issuesOf(filter, plain)).toEqual([]);
    expect(compiled(filter, plain)).toEqual({
      op: FilterOperator.IN,
      field: 'amount',
      values: [9007199254740992, 42],
    });
  });

  it('refuses a value that is no number, as before', () => {
    expect(issuesOf(tree(FilterOperator.EQ, '1,000'), plain)).toEqual([
      'filter.value.expected-number',
    ]);
    expect(issuesOf(tree(FilterOperator.EQ, '1e3'))).toEqual([
      'filter.value.expected-number',
    ]);
    expect(issuesOf(tree(FilterOperator.EQ, '9'.repeat(309)), plain)).toEqual([
      'filter.value.expected-number',
    ]);
  });
});

describe('a view saved before', () => {
  it.each([
    [
      '{"field":"amount","operator":"eq","value":42}',
      '{"op":"eq","field":"amount","value":42}',
    ],
    [
      '{"field":"amount","operator":"between","value":[1,2.5]}',
      '{"op":"between","field":"amount","lowerBound":1,"upperBound":2.5}',
    ],
    [
      '{"field":"amount","operator":"in","value":[9007199254740992,3]}',
      '{"op":"in","field":"amount","values":[9007199254740992,3]}',
    ],
  ])(
    'sends the same bytes for %s on a field now read exactly',
    async (leaf, wire) => {
      // A condition as `main` stored it: JSON numbers only.
      const stored = JSON.parse(
        `{"op":"and","children":[${leaf}]}`,
      ) as FilterTree;
      expect(issuesOf(stored)).toEqual([]);
      const { source, bodies } = exactSource();

      await source.paged({ filter: compiled(stored) } as never);

      expect(bodies[0]).toContain(`"filter":${wire}`);
    },
  );
});

describe('a board press on a group key the source read as its text', () => {
  const press = (key: string) =>
    drillConditions(
      analysisConfig({
        groups: [
          { alias: 'a', field: 'amount', type: AggregationGroupType.TERMS },
        ],
      }),
      [amount],
      builtinFieldKindRegistry,
      { a: key },
      { timeZone: 'UTC' },
    ) as FilterNode[];

  it('filters on a safe key as its number, and on one past 2^53 as its digits', () => {
    for (const [key, value] of [
      ['42', 42],
      [PAST_SAFE, PAST_SAFE],
    ] as const) {
      const filter: FilterTree = { op: 'and', children: press(key) };
      expect(issuesOf(filter)).toEqual([]);
      expect(compiled(filter)).toEqual({
        op: FilterOperator.EQ,
        field: 'amount',
        value,
      });
    }
  });
});
