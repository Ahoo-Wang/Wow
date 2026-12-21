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

import { describe, expect, expectTypeOf, it, vi } from 'vitest';
import {
  buildAggregateEventLogQuery,
  createAggregateEventLogQuery,
  EventQueryClient,
  flattenEventStreams,
  type AggregateEventLogEntry,
  type AggregateEventLogPage,
  type CommittedEvent,
  type EventStream,
} from '../src/index.js';

type OrderEvent =
  | CommittedEvent<'shop.order.OrderCreated', { amount: string }>
  | CommittedEvent<'shop.order.OrderPaid', { paidAt: number }>;

interface OrderAccess {
  readonly region: string;
}

function makeStream(
  overrides: Partial<EventStream<OrderEvent, OrderAccess>> = {},
): EventStream<OrderEvent, OrderAccess> {
  return {
    aggregateId: 'ord-1',
    tenantId: 't-1',
    version: 2,
    commitTime: 1_700_000_000_000,
    commandId: 'cmd-1',
    requestId: 'req-1',
    commandType: 'shop.order.PayOrder',
    operator: { id: 'u-1', tenantId: 't-1', actedElsewhere: false },
    access: { region: 'east', owner: 'u-1', space: 's-1' },
    events: [
      { name: 'shop.order.OrderCreated', revision: 1, body: { amount: '100' } },
      { name: 'shop.order.OrderPaid', revision: 1, body: { paidAt: 123 } },
    ],
    ...overrides,
  };
}

describe('aggregate event-log helpers', () => {
  it('buildAggregateEventLogQuery produces sensible defaults when called with no params', () => {
    expect(buildAggregateEventLogQuery()).toEqual({
      filter: { op: 'match-all' },
      sort: [
        { field: 'commitTime', direction: 'desc' },
        { field: 'version', direction: 'desc' },
      ],
      pagination: { index: 1, size: 20 },
    });
  });

  it('buildAggregateEventLogQuery builds single and combined filters for aggregateId, eventNames, operatorIds, time bounds, and extraFilter', () => {
    // Single aggregateId omits AND wrapper.
    expect(
      buildAggregateEventLogQuery({ aggregateId: '  ord-1  ' }).filter,
    ).toEqual({
      op: 'aggregate-id',
      value: 'ord-1',
    });

    // Combined filters with single operatorId + between time range.
    const combined = buildAggregateEventLogQuery({
      aggregateId: 'ord-1',
      eventNames: ['OrderCreated', '  ', 'OrderCreated', 'OrderPaid'],
      operatorIds: 'u-1',
      fromTime: 1000,
      toTime: 2000,
      extraFilter: { op: 'eq', field: 'commandType', value: 'PayOrder' },
      page: 2,
      size: 50,
      total: 'exact',
      direction: 'asc',
    });
    expect(combined).toEqual({
      filter: {
        op: 'and',
        operands: [
          { op: 'aggregate-id', value: 'ord-1' },
          {
            op: 'element-match',
            field: 'events',
            predicate: {
              op: 'in',
              field: 'name',
              values: ['OrderCreated', 'OrderPaid'],
            },
          },
          { op: 'eq', field: 'operator.id', value: 'u-1' },
          {
            op: 'between',
            field: 'commitTime',
            lowerBound: 1000,
            upperBound: 2000,
          },
          { op: 'eq', field: 'commandType', value: 'PayOrder' },
        ],
      },
      sort: [
        { field: 'commitTime', direction: 'asc' },
        { field: 'version', direction: 'asc' },
      ],
      pagination: { index: 2, size: 50 },
      total: 'exact',
    });

    // Multiple operatorIds + single-sided time bounds + non-finite ignored.
    expect(
      buildAggregateEventLogQuery({
        operatorIds: ['u-1', 'u-2', 'u-1'],
        fromTime: 500,
        toTime: Number.NaN,
      }).filter,
    ).toEqual({
      op: 'and',
      operands: [
        { op: 'in', field: 'operator.id', values: ['u-1', 'u-2'] },
        { op: 'gte', field: 'commitTime', value: 500 },
      ],
    });
    expect(
      buildAggregateEventLogQuery({
        fromTime: Number.POSITIVE_INFINITY,
        toTime: 900,
      }).filter,
    ).toEqual({
      op: 'lte',
      field: 'commitTime',
      value: 900,
    });
  });

  it('flattenEventStreams flattens multi-event commits and filters by eventNames', () => {
    const streamWithOperator = makeStream();
    const anonymousStream = makeStream({
      version: 1,
      operator: undefined,
      events: [
        {
          name: 'shop.order.OrderCreated',
          revision: 1,
          body: { amount: '50' },
        },
      ],
    });

    const all = flattenEventStreams([streamWithOperator, anonymousStream]);
    expect(all).toHaveLength(3);
    expect(all[0]).toEqual({
      key: 'ord-1:2:0',
      aggregateId: 'ord-1',
      tenantId: 't-1',
      version: 2,
      commitTime: 1_700_000_000_000,
      commandId: 'cmd-1',
      requestId: 'req-1',
      commandType: 'shop.order.PayOrder',
      operator: { id: 'u-1', tenantId: 't-1', actedElsewhere: false },
      eventIndex: 0,
      name: 'shop.order.OrderCreated',
      revision: 1,
      body: { amount: '100' },
      event: streamWithOperator.events[0],
    });
    expect(all[2]!.operator).toBeNull();
    expect(all[2]!.key).toBe('ord-1:1:0');
    expectTypeOf(all).toEqualTypeOf<AggregateEventLogEntry<OrderEvent>[]>();

    const paidOnly = flattenEventStreams(
      [streamWithOperator, anonymousStream],
      ['shop.order.OrderPaid'],
    );
    expect(paidOnly.map(entry => entry.key)).toEqual(['ord-1:2:1']);
  });

  it('createAggregateEventLogQuery merges defaults, forwards RequestOptions, and accepts EventQueryClient directly', async () => {
    const stream = makeStream();
    const paged = vi.fn(async () => ({
      total: 1,
      exact: true,
      list: [stream],
    }));
    const controller = new AbortController();
    const queryHandle = createAggregateEventLogQuery<OrderEvent, OrderAccess>(
      { paged },
      { aggregateId: 'ord-1', size: 10 },
    );

    expect(queryHandle.build({ page: 3 })).toEqual(
      buildAggregateEventLogQuery({ aggregateId: 'ord-1', size: 10, page: 3 }),
    );

    const page = await queryHandle.load(
      { eventNames: ['shop.order.OrderPaid'] },
      { signal: controller.signal },
    );
    expect(paged).toHaveBeenCalledWith(
      buildAggregateEventLogQuery({
        aggregateId: 'ord-1',
        size: 10,
        eventNames: ['shop.order.OrderPaid'],
      }),
      { signal: controller.signal },
    );
    expect(page.total).toBe(1);
    expect(page.exact).toBe(true);
    expect(page.streams).toEqual([stream]);
    expect(page.entries.map(entry => entry.name)).toEqual([
      'shop.order.OrderPaid',
    ]);
    expectTypeOf(page).toEqualTypeOf<
      AggregateEventLogPage<OrderEvent, OrderAccess>
    >();

    // Type-level check: concrete EventQueryClient with custom Access interface is directly assignable.
    const typedClient = new EventQueryClient<OrderEvent, OrderAccess>({
      context: 'shop',
      name: 'order',
    });
    const bound = createAggregateEventLogQuery(typedClient, {
      aggregateId: 'ord-1',
    });
    expectTypeOf(bound.load).returns.toEqualTypeOf<
      Promise<AggregateEventLogPage<OrderEvent, OrderAccess>>
    >();
  });

  it('keeps default parameters when an override passes undefined (#9897)', () => {
    const typedClient = new EventQueryClient<OrderEvent, OrderAccess>({
      context: 'shop',
      name: 'order',
    });
    const bound = createAggregateEventLogQuery(typedClient, {
      aggregateId: 'ord-1',
      size: 25,
    });
    const query = bound.build({ aggregateId: undefined, page: 2 });
    expect(query.pagination).toEqual({ index: 2, size: 25 });
    expect(JSON.stringify(query.filter)).toContain('ord-1');
    expect(bound.build().pagination).toEqual({ index: 1, size: 25 });
  });
});
