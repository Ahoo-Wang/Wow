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
import { type AggregateType, EventQueryClient } from '../src/index.js';
import { aggregation, filter } from '../src/dsl.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub';

/**
 * An event body path in an events query (#7615). An event's body is marked
 * by its case, the event's name, which only a value names, and a query's
 * paths have no value: `events.body.<path>` was never marked, so a key read
 * from a record went into a filter quoted and a terms key or stored value
 * under `events` came back rounded. A body path is exact when any event case
 * that declares it marks it (decided on the issue): the server reads the
 * path in the events that declare it, their types merged into one field.
 */

const KEY = '9007199254740993';

/** How a {@link KEY} the client wrote unquoted, as a number, reads in {@link sent}. */
const NUMBER = '<number>';

/**
 * `OrderPaid`, whose `amount` and each line's `qty` are int64 and whose `fee`
 * is an object of an int64 `cents`; `OrderRefunded`, whose `refundId` is
 * int64 and whose `amount` is a double, so unmarked; `OrderAdjusted`, whose
 * `fee` is int64. `note` is exact in no event.
 */
const ORDER: AggregateType = {
  context: 'shop',
  name: 'order',
  textNumbers: {
    events: {
      'shop.order.OrderPaid': {
        amount: true,
        lines: { '*': { qty: true } },
        fee: { cents: true },
      },
      'shop.order.OrderRefunded': { refundId: true },
      'shop.order.OrderAdjusted': { fee: true },
    },
  },
};

afterEach(() => vi.unstubAllGlobals());

/** The events query client of {@link ORDER} on the stubbed fetch. */
function events(): EventQueryClient {
  return new EventQueryClient(ORDER, { fetcher: testFetcher() });
}

/** The body a request sends, each {@link KEY} written as a number read as {@link NUMBER}. */
function wire(text: string): unknown {
  return JSON.parse(
    text.replace(new RegExp(`(?<=[:,[])${KEY}(?=[,\\]}])`, 'g'), `"${NUMBER}"`),
  );
}

/** The body one aggregation sends. */
async function sent(
  query: Parameters<EventQueryClient['aggregate']>[0],
): Promise<unknown> {
  const { requests } = stubFetch(
    () =>
      new Response('{"rows":[]}', {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
  );
  await events().aggregate(query);
  return wire(requests[0]!.text!);
}

describe('an event body path in an events query', () => {
  it("writes a root elementMatch's operand on a path an event marks as the number it spells", async () => {
    const { requests } = stubFetch(
      () =>
        new Response('{"list":[],"limited":false}', {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    await events().list({
      filter: filter.elementMatch(
        'events',
        filter.and([
          filter.eq('body.amount', KEY),
          // Exact in no event.
          filter.eq('body.note', KEY),
        ]),
      ),
    });
    expect(wire(requests[0]!.text!)).toMatchObject({
      filter: {
        predicate: { operands: [{ value: NUMBER }, { value: KEY }] },
      },
    });
  });

  it("writes an element's filter operand on a body path an event marks as the number it spells, at any depth", async () => {
    expect(
      await sent(
        aggregation.query({
          elements: [
            aggregation.element('events', filter.eq('body.amount', KEY)),
            aggregation.element('body.lines', filter.eq('qty', KEY)),
          ],
          metrics: [aggregation.count('n')],
        }),
      ),
    ).toMatchObject({
      elements: [{ filter: { value: NUMBER } }, { filter: { value: NUMBER } }],
    });
  });

  it('reads a terms key and an any value under events as their text where an event marks the path, whichever event declares it otherwise', async () => {
    stubFetch(
      () =>
        new Response(
          `{"rows":[{"amount":${KEY},"refund":${KEY},"note":${KEY}}]}`,
          {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          },
        ),
    );
    const {
      rows: [row],
    } = await events().aggregate(
      aggregation.query({
        elements: [aggregation.element('events')],
        groupBy: [
          // OrderPaid marks it; OrderRefunded holds it as a double.
          aggregation.terms('body.amount', 'amount'),
          aggregation.terms('body.note', 'note'),
        ],
        metrics: [aggregation.any('body.refundId', 'refund')],
      }),
    );
    expect(row).toEqual({ amount: KEY, refund: KEY, note: Number(KEY) });
  });

  it('reads a path one event marks as a number and another holds as an object of exact members as exact: any case marks it', async () => {
    // OrderAdjusted marks body.fee; OrderPaid holds an object there.
    const { requests } = stubFetch(
      () =>
        new Response(`{"rows":[{"fee":${KEY},"n":1}]}`, {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    const {
      rows: [row],
    } = await events().aggregate(
      aggregation.query({
        elements: [aggregation.element('events', filter.eq('body.fee', KEY))],
        groupBy: [aggregation.terms('body.fee', 'fee')],
        metrics: [aggregation.count('n')],
      }),
    );
    expect(wire(requests[0]!.text!)).toMatchObject({
      elements: [{ filter: { value: NUMBER } }],
    });
    expect(row).toEqual({ fee: KEY, n: 1 });
  });
});
