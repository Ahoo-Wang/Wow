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
  type AggregateType,
  SnapshotQueryClient,
  type TextNumbers,
} from '../src/index.js';
import { filter, FilterOperator, type FilterExpression } from '../src/dsl.js';
import {
  BETWEEN,
  ELEMENT_MATCH,
  filterNumbers,
  LOGICAL,
  ONE_OPERAND,
  OPERAND_LIST,
} from '../src/filterNumbers.js';
import { jsonResponse, stubFetch, testFetcher } from './fixtures/fetchStub';

/**
 * A query's filter operand on a field the records hold as exact text goes
 * on the wire as the number it spells (#7320). A key past 2^53, read from a
 * record as `'9007199254740993'`, was sent back as a JSON string, which the
 * server refuses for an integer field (`400 wow.query.value-mismatch`,
 * `QueryValueDomains.accepts`): a drill or a record read on it failed.
 */

const KEY = '9007199254740993';

/** A type whose `id` and each line's `qty` are int64, as the generator marks them. */
const ORDER: AggregateType = {
  context: 'shop',
  name: 'order',
  textNumbers: { state: { id: true, lines: { '*': { qty: true } } } },
};

afterEach(() => vi.unstubAllGlobals());

/** The body text one `list` of `expression` sends. */
async function sent(
  expression: FilterExpression<`state.${string}`>,
  type: AggregateType = ORDER,
): Promise<string> {
  const { requests } = stubFetch(() =>
    jsonResponse({ list: [], limited: false }),
  );
  await new SnapshotQueryClient(type, { fetcher: testFetcher() }).list({
    filter: expression,
  });
  return requests[0]!.text!;
}

describe('a filter operand on a field read as exact text', () => {
  it('goes as the number it spells, for every operator that takes one', async () => {
    for (const expression of [
      filter.eq('state.id', KEY),
      filter.ne('state.id', KEY),
      filter.gt('state.id', KEY),
      filter.gte('state.id', KEY),
      filter.lt('state.id', KEY),
      filter.lte('state.id', KEY),
    ])
      expect(await sent(expression), expression.op).toContain(`"value":${KEY}`);
    expect(await sent(filter.isIn('state.id', [KEY, '7', 8]))).toContain(
      `"values":[${KEY},7,8]`,
    );
    expect(await sent(filter.notIn('state.id', [KEY]))).toContain(
      `"values":[${KEY}]`,
    );
    expect(await sent(filter.containsAll('state.id', [KEY]))).toContain(
      `"values":[${KEY}]`,
    );
    expect(await sent(filter.between('state.id', '1', KEY))).toContain(
      `"lowerBound":1,"upperBound":${KEY}`,
    );
  });

  it('goes as a number inside and, or, nor and an element match', async () => {
    const body = await sent(
      filter.and([
        filter.or([filter.eq('state.id', KEY), filter.eq('state.id', '1')]),
        filter.nor([filter.eq('state.id', '2')]),
        filter.elementMatch('state.lines', filter.gte('qty', KEY)),
      ]),
    );
    expect(body).toContain(`"op":"eq","field":"state.id","value":${KEY}`);
    expect(body).toContain(`"op":"eq","field":"state.id","value":1`);
    expect(body).toContain(`"op":"eq","field":"state.id","value":2`);
    expect(body).toContain(`"op":"gte","field":"qty","value":${KEY}`);
  });

  it('stays a string when it is no JSON number, whatever it holds', async () => {
    // Text that would close the number and open a member of its own.
    const hostile = '1,"x":1';
    for (const expression of [
      filter.eq('state.id', hostile),
      filter.isIn('state.id', [hostile, KEY]),
      filter.between('state.id', hostile, KEY),
    ]) {
      const body = await sent(expression);
      expect(body, expression.op).toContain(JSON.stringify(hostile));
      expect(body, expression.op).not.toContain('"x":1');
    }
    expect(
      JSON.parse(await sent(filter.eq('state.id', hostile))),
    ).toMatchObject({ filter: { value: hostile } });
  });

  it('is left as given on a field not read as exact text, or a number already', async () => {
    expect(await sent(filter.eq('state.name', KEY))).toContain(
      `"value":"${KEY}"`,
    );
    expect(await sent(filter.eq('state.id', 7))).toContain('"value":7');
    expect(
      await sent(filter.eq('state.id', KEY), {
        context: 'shop',
        name: 'order',
      }),
    ).toContain(`"value":"${KEY}"`);
  });
});

describe('filterNumbers, the marks it gives a filter', () => {
  const records: TextNumbers = { state: { id: true } };

  it('marks nothing without marks, without a filter or an operator, or without an operand on a marked field', () => {
    expect(filterNumbers(filter.eq('state.id', KEY), undefined)).toBe(
      undefined,
    );
    expect(filterNumbers(undefined, records)).toBe(undefined);
    expect(filterNumbers({ field: 'state.id', value: KEY }, records)).toBe(
      undefined,
    );
    // A system identifier names no field of the records.
    expect(filterNumbers({ op: 'aggregate-id', value: KEY }, records)).toBe(
      undefined,
    );
    // Operators whose operands are no numbers, or that take none.
    expect(filterNumbers(filter.contains('state.id', KEY), records)).toBe(
      undefined,
    );
    expect(filterNumbers(filter.isNull('state.id'), records)).toBe(undefined);
    // A malformed list or logical operator is passed on as it came.
    expect(filterNumbers({ op: 'in', field: 'state.id' }, records)).toBe(
      undefined,
    );
    expect(filterNumbers({ op: 'and' }, records)).toBe(undefined);
  });

  it('marks only the operands that are exact text, and none of a group or element that has none', () => {
    expect(
      filterNumbers(filter.isIn('state.id', ['x', 7]), records),
    ).toBeUndefined();
    expect(
      filterNumbers(filter.between('state.id', 'x', 7), records),
    ).toBeUndefined();
    expect(
      filterNumbers(filter.between('state.id', 'x', KEY), records),
    ).toEqual({ upperBound: true });
    expect(
      filterNumbers(filter.and([filter.eq('state.id', 'x')]), records),
    ).toBeUndefined();
    expect(
      filterNumbers(
        filter.elementMatch('state.lines', filter.eq('qty', KEY)),
        records,
      ),
    ).toBeUndefined();
  });
});

describe('the operators whose operands filterNumbers marks', () => {
  /**
   * Every other operator, with why it takes no operand that is a field's
   * exact number. An operator added to `FilterOperator` is in neither list
   * until someone says which it is.
   */
  const UNMARKED: Readonly<Record<string, string>> = {
    'match-all': 'no operand',
    'match-none': 'no operand',
    id: 'a record id, text',
    ids: 'record ids, text',
    'aggregate-id': 'an aggregate id, text',
    'aggregate-ids': 'aggregate ids, text',
    'tenant-id': 'a tenant id, text',
    'owner-id': 'an owner id, text',
    'space-id': 'a space id, text',
    // A substring test on text: the server's `ContainsFilter`,
    // `StartsWithFilter` and `EndsWithFilter` take a `String`
    // (api/query-api `StringFilters.kt`), never an element of an array.
    contains: 'a substring of text',
    'starts-with': 'a prefix of text',
    'ends-with': 'a suffix of text',
    'is-empty': 'no operand',
    'is-empty-string': 'no operand',
    'is-not-empty-string': 'no operand',
    'is-null': 'no operand',
    'is-not-null': 'no operand',
    exists: 'no operand',
    'not-exists': 'no operand',
    deletion: 'a deletion state',
    search: 'a search text',
    today: 'a calendar period, no operand',
    'before-today': 'a time of day',
    tomorrow: 'a calendar period, no operand',
    'this-week': 'a calendar period, no operand',
    'next-week': 'a calendar period, no operand',
    'last-week': 'a calendar period, no operand',
    'this-month': 'a calendar period, no operand',
    'last-month': 'a calendar period, no operand',
    yesterday: 'a calendar period, no operand',
    'next-month': 'a calendar period, no operand',
    'last-year': 'a calendar period, no operand',
    'this-year': 'a calendar period, no operand',
    'next-year': 'a calendar period, no operand',
    'recent-days': 'a count of days',
    'earlier-days': 'a count of days',
    'before-now': 'no operand',
    'after-now': 'no operand',
    expression:
      "a number a computed expression is compared with, not a field's",
  };

  it('classifies every operator of FilterOperator exactly once', () => {
    const marked = [
      ...ONE_OPERAND,
      ...OPERAND_LIST,
      ...LOGICAL,
      ELEMENT_MATCH,
      BETWEEN,
    ];
    const classified = [...marked, ...Object.keys(UNMARKED)];
    expect(new Set(classified).size).toBe(classified.length);
    expect([...classified].sort()).toEqual(
      [...Object.values(FilterOperator)].sort(),
    );
  });
});
