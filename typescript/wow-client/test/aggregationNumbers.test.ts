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

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  type AggregateType,
  FrameworkErrorCodes,
  SnapshotQueryClient,
} from '../src/index.js';
import {
  aggregation,
  type AggregationQuery,
  AggregationGroupScope,
  filter,
} from '../src/dsl.js';
import { problemResponse } from './fixtures/clients';
import { stubFetch, testFetcher } from './fixtures/fetchStub';

/**
 * An aggregation's exact numbers in every place one can stand (#7499): each
 * metric's and element's filter, a terms key under an element, and the
 * metrics that answer a stored value. The marks were applied at the query's
 * root only (#7045, #7320), so a key past 2^53 went into a metric's or an
 * element's filter as a string the server refuses for an integer field
 * (`400 wow.query.value-mismatch`), and a key or an `any`, `first` or `last`
 * value under an element came back rounded: two keys read as one.
 */

const KEY = '9007199254740993';

/** How a {@link KEY} the client wrote unquoted, as a number, reads in {@link sent}. */
const NUMBER = '<number>';

/**
 * A type whose `id` and `customerId`, each line's `sku` and each part's
 * `serial` are int64, as the generator marks them; a line's `id` is not.
 */
const ORDER: AggregateType = {
  context: 'shop',
  name: 'order',
  textNumbers: {
    state: {
      id: true,
      customerId: true,
      lines: { '*': { sku: true, parts: { '*': { serial: true } } } },
    },
  },
};

afterEach(() => vi.unstubAllGlobals());

/** The snapshot client of {@link ORDER} on the stubbed fetch. */
function orders(): SnapshotQueryClient<unknown, string> {
  return new SnapshotQueryClient(ORDER, { fetcher: testFetcher() });
}

/**
 * The body one aggregation sends, each {@link KEY} written as a number read
 * as {@link NUMBER}, and one written as a string as itself.
 */
async function sent(query: AggregationQuery<string, string>): Promise<unknown> {
  const { requests } = stubFetch(
    () =>
      new Response('{"rows":[]}', {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
  );
  await orders().aggregate(query);
  return JSON.parse(
    requests[0]!.text!.replace(
      new RegExp(`(?<=[:,[])${KEY}(?=[,\\]}])`, 'g'),
      `"${NUMBER}"`,
    ),
  );
}

/** The rows one aggregation reads from a body whose every value is {@link KEY}, unquoted. */
async function rows(
  query: AggregationQuery<string, string>,
): Promise<readonly Record<string, unknown>[]> {
  const aliases = [
    ...(query.groupBy ?? []).map(group => group.alias),
    ...query.metrics.map(metric => metric.alias),
  ];
  stubFetch(
    () =>
      new Response(
        `{"rows":[{${aliases.map(alias => `"${alias}":${KEY}`).join(',')}}]}`,
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
  );
  return (await orders().aggregate(query)).rows;
}

describe("an aggregation's exact numbers", () => {
  it("writes a metric's filter operand on an exact field as the number it spells", async () => {
    const body = await sent(
      aggregation.query({
        metrics: [
          aggregation.count('n', {
            filter: filter.eq('state.customerId', KEY),
          }),
          aggregation.sum(aggregation.field('state.id'), 'total', {
            filter: filter.and([
              filter.isIn('state.customerId', [KEY]),
              filter.between('state.id', KEY, KEY),
            ]),
          }),
        ],
      }),
    );
    expect(body).toMatchObject({
      metrics: [
        { filter: { value: NUMBER } },
        {
          filter: {
            operands: [
              { values: [NUMBER] },
              { lowerBound: NUMBER, upperBound: NUMBER },
            ],
          },
        },
      ],
    });
  });

  it("reads a metric's filter field at the innermost element, as the server does", async () => {
    const body = await sent(
      aggregation.query({
        elements: [aggregation.element('state.lines')],
        metrics: [
          aggregation.count('n', { filter: filter.eq('sku', KEY) }),
          aggregation.count('o', {
            filter: filter.or([filter.isIn('sku', [KEY])]),
          }),
          // A line's `id` is not exact, though the record's `state.id` is.
          aggregation.count('m', { filter: filter.eq('id', KEY) }),
        ],
      }),
    );
    expect(body).toMatchObject({
      metrics: [
        { filter: { value: NUMBER } },
        { filter: { operands: [{ values: [NUMBER] }] } },
        { filter: { value: KEY } },
      ],
    });
    // Under two elements, at the innermost: a part's `serial`, not a line's.
    expect(
      await sent(
        aggregation.query({
          elements: [
            aggregation.element('state.lines'),
            aggregation.element('parts'),
          ],
          metrics: [
            aggregation.count('n', { filter: filter.eq('serial', KEY) }),
          ],
        }),
      ),
    ).toMatchObject({ metrics: [{ filter: { value: NUMBER } }] });
  });

  it("writes an element's filter operand on an exact field as the number it spells, the paths of the elements up to it its prefix", async () => {
    const body = await sent(
      aggregation.query({
        elements: [
          aggregation.element(
            'state.lines',
            filter.and([
              filter.eq('sku', KEY),
              filter.eq('id', KEY),
              filter.elementMatch('parts', filter.eq('serial', KEY)),
            ]),
          ),
          aggregation.element('parts', filter.between('serial', KEY, KEY)),
        ],
        metrics: [aggregation.count('n')],
      }),
    );
    expect(body).toMatchObject({
      elements: [
        {
          filter: {
            operands: [
              { value: NUMBER },
              // A line's `id` is not exact, though the record's `state.id` is.
              { value: KEY },
              { predicate: { value: NUMBER } },
            ],
          },
        },
        { filter: { lowerBound: NUMBER, upperBound: NUMBER } },
      ],
    });
  });

  it("reads a terms key under an element against the element, and a ROOT group's against the record", async () => {
    const [row] = await rows(
      aggregation.query({
        elements: [
          aggregation.element('state.lines'),
          aggregation.element('parts'),
        ],
        groupBy: [
          aggregation.terms('state.customerId', 'customer', {
            scope: AggregationGroupScope.ROOT,
          }),
          aggregation.terms('serial', 'serial'),
        ],
        metrics: [aggregation.count('n')],
      }),
    );
    expect(row).toEqual({ customer: KEY, serial: KEY, n: Number(KEY) });
    const [line] = await rows(
      aggregation.query({
        elements: [aggregation.element('state.lines')],
        // A line's `id` is not exact, though the record's `state.id` is.
        groupBy: [
          aggregation.terms('sku', 'sku'),
          aggregation.terms('id', 'line'),
        ],
        metrics: [aggregation.count('n')],
      }),
    );
    expect(line).toEqual({ sku: KEY, line: Number(KEY), n: Number(KEY) });
  });

  it('reads an any, first or last metric over an exact field as its text, and a computed one as a number', async () => {
    const [row] = await rows(
      aggregation.query({
        metrics: [
          aggregation.any('state.customerId', 'any'),
          aggregation.first('state.customerId', 'first'),
          aggregation.last('state.customerId', 'last'),
          // A plain field's maximum is its digits past 2^53 (#9021).
          aggregation.max(aggregation.field('state.customerId'), 'max'),
          // Computed: an average is a number, as the page says.
          aggregation.avg(aggregation.field('state.customerId'), 'avg'),
        ],
      }),
    );
    expect(row).toEqual({
      any: KEY,
      first: KEY,
      last: KEY,
      max: KEY,
      avg: Number(KEY),
    });
    const [line] = await rows(
      aggregation.query({
        elements: [aggregation.element('state.lines')],
        metrics: [
          aggregation.any('sku', 'sku'),
          // A line's `id` is not exact, though the record's `state.id` is.
          aggregation.last('id', 'line'),
        ],
      }),
    );
    expect(line).toEqual({ sku: KEY, line: Number(KEY) });
  });

  it('sends an aggregation without metrics, as a caller without types may write it, and rejects with the problem the service answers', async () => {
    const { requests } = stubFetch(() =>
      problemResponse(400, FrameworkErrorCodes.QUERY_MALFORMED),
    );
    await expect(
      orders().aggregate({
        groupBy: [aggregation.terms('state.customerId', 'customer')],
      } as unknown as AggregationQuery<string, string>),
    ).rejects.toMatchObject({
      status: 400,
      code: FrameworkErrorCodes.QUERY_MALFORMED,
    });
    expect(requests).toHaveLength(1);
  });

  it('is what json-values.md says the client reads exactly and what it rounds', () => {
    const page = (language: string) =>
      readFileSync(
        fileURLToPath(
          new URL(
            `../../../documentation/docs/${language}/reference/json-values.md`,
            import.meta.url,
          ),
        ),
        'utf8',
      );
    expect(page('en')).toContain(
      "An aggregation's computed metric values (an average, a percentile, a metric of an expression) are read as a `number`, rounded where it does not hold them; its `terms` key over a field read exactly, and the value of an `any`, `first` or `last` metric over one, are read as their text.",
    );
    expect(page('zh')).toContain(
      '聚合查询中计算得出的指标值（平均值、百分位数、表达式上的指标）读作 `number`，装不下时被取整；以精确读取的字段分组的 `terms` 键，以及对这类字段取 `any`、`first` 或 `last` 的指标值，按文本读取。',
    );
  });
});
