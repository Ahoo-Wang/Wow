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

import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { WowProblemError } from '@ahoo-wang/wow-client';
import {
  QueryErrorCodes,
  FilterOperator,
  QueryConstraintTypes,
  AggregationFunction,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FilterTree,
  type Issue,
  type RecordViewRuntime,
  type ViewErrorEvent,
  type ViewSource,
} from '../src/index.js';
import {
  isForbiddenQuery,
  queryFailureIssue,
} from '../src/runtime/failure/queryFailure.js';
import { sourceFailure } from '../src/runtime/failure/sourceReason.js';
import { useFilterEditor } from '../src/react/index.js';
import { FilterPanel, formatIssue, zhCN } from '../src/ui/index.js';
import { en } from '../src/ui/messages/en.js';
import {
  mine,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';

afterEach(cleanup);

/** A Wow rejection as fetcher's `ExchangeError` carries it. */
function rejected(
  code: string | undefined,
  name: string,
  detail: string,
  errorCode = 'wow.query.invalid',
) {
  const body = {
    type: `urn:wow:error:${errorCode}`,
    title: 'Invalid query',
    status: 400,
    code: errorCode,
    detail,
    ...(code === undefined
      ? {}
      : { violations: [{ path: name, message: detail, code }] }),
  };
  const extractResult = vi.fn(() => Promise.resolve(body));
  return Object.assign(new Error('Request failed with status code 400'), {
    exchange: { response: { status: 400 }, extractResult },
  });
}

/** The orders, with an `items` array whose entries declare what they hold. */
function withItems(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'items',
        label: 'Items',
        kind: 'elementMatch',
        elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
      },
    ],
  };
}

const FILTER: FilterTree = {
  op: 'and',
  children: [
    { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
    {
      op: 'or',
      children: [{ field: 'status', operator: FilterOperator.EQ, value: 'x' }],
    },
    {
      field: 'items',
      operator: FilterOperator.ELEMENT_MATCH,
      value: {
        op: 'and',
        children: [
          { field: 'items.sku', operator: FilterOperator.EQ, value: 'A-1' },
        ],
      },
    },
  ],
};

async function issueFor(
  code: string | undefined,
  name: string,
  errorMsg = `Rule broken at [${name}].`,
): Promise<Issue> {
  return queryFailureIssue(
    await sourceFailure(rejected(code, name, errorMsg)),
    withItems(),
    FILTER,
  );
}

describe('sourceFailure', () => {
  it('reads the violation of a rejected query off the body, once', async () => {
    const error = rejected(
      QueryErrorCodes.UNKNOWN_FIELD,
      'state.missing',
      'Unknown.',
    );
    const [first, second] = await Promise.all([
      sourceFailure(error),
      sourceFailure(error),
    ]);

    expect(first).toEqual({
      reason: 'Unknown.',
      violation: {
        code: QueryErrorCodes.UNKNOWN_FIELD,
        path: 'state.missing',
        message: 'Unknown.',
      },
      code: 'wow.query.invalid',
      status: 400,
    });
    expect(second).toBe(first);
    expect(error.exchange.extractResult).toHaveBeenCalledOnce();
  });

  it('reads a WowProblemError a stream ended with the same way', async () => {
    const error = new WowProblemError({
      type: 'urn:wow:error:wow.query.malformed',
      title: 'Malformed query',
      status: 400,
      code: 'wow.query.malformed',
      detail: 'Unknown type [NOPE] at [filter].',
      violations: [
        {
          path: 'filter',
          message: 'Unknown type [NOPE] at [filter].',
          code: QueryErrorCodes.UNKNOWN_TYPE,
        },
      ],
    });

    await expect(sourceFailure(error)).resolves.toEqual({
      reason: 'Unknown type [NOPE] at [filter].',
      violation: {
        code: QueryErrorCodes.UNKNOWN_TYPE,
        path: 'filter',
        message: 'Unknown type [NOPE] at [filter].',
      },
      code: 'wow.query.malformed',
      status: 400,
    });
  });

  it('never shows the message of an exchange that got no response, which names its URL (#9903)', async () => {
    const timedOut = Object.assign(
      new Error(
        'Request timeout of 30000ms exceeded for POST https://example.test/orders/query?tenant=t-1',
      ),
      { exchange: { response: undefined, extractResult: vi.fn() } },
    );

    const failure = await sourceFailure(timedOut);

    expect(failure.reason).not.toContain('example.test');
    expect(failure.unreachable).toBe(true);
    expect(queryFailureIssue(failure, withItems(), FILTER).code).toBe(
      'runtime.query.unreachable',
    );
  });

  it('has no violation where the service named no rule', async () => {
    // A budget rejection: text only. So is a binding error without a code.
    const budget = rejected(
      undefined,
      '',
      'HTTP list query limit[1001] must be between 1 and 1000.',
      'wow.query.malformed',
    );
    await expect(sourceFailure(budget)).resolves.toEqual({
      reason: 'HTTP list query limit[1001] must be between 1 and 1000.',
      code: 'wow.query.malformed',
      status: 400,
    });
    const uncoded = rejected(undefined, '', 'x');
    Object.assign(uncoded.exchange, {
      extractResult: () =>
        Promise.resolve({
          code: 'wow.command.invalid',
          detail: 'x',
          violations: [{ path: 'a', message: 'b' }, 'junk', null],
        }),
    });
    await expect(sourceFailure(uncoded)).resolves.toEqual({
      reason: 'x',
      code: 'wow.command.invalid',
      status: 400,
    });
    await expect(sourceFailure('down')).resolves.toEqual({ reason: 'down' });
  });

  it('falls back to the reason and an empty path for a partial entry', async () => {
    const error = rejected(undefined, '', 'Model search is unsupported.');
    Object.assign(error.exchange, {
      extractResult: () =>
        Promise.resolve({
          code: 'wow.query.invalid',
          detail: 'Model search is unsupported.',
          violations: [
            { code: QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED, message: ' ' },
          ],
        }),
    });

    await expect(sourceFailure(error)).resolves.toMatchObject({
      violation: {
        code: QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED,
        path: '',
        message: 'Model search is unsupported.',
      },
    });
  });
});

describe('queryFailureIssue', () => {
  it('names the rule, the field by its label, and the condition on it', async () => {
    const found = await issueFor(QueryErrorCodes.UNKNOWN_FIELD, 'status');

    expect(found).toEqual({
      code: 'runtime.query.failed.unknown-field',
      severity: 'error',
      path: ['children', 1, 'children', 0],
      params: {
        reason: 'Rule broken at [status].',
        code: QueryErrorCodes.UNKNOWN_FIELD,
        path: 'status',
        field: 'Status',
        name: 'status',
      },
    });
    expect(formatIssue(en, found)).toBe(
      'The service does not know the field Status. The view may be ahead of the data; remove the condition, column or group on it.',
    );
    expect(formatIssue(zhCN, found)).toBe(
      '服务端不认识字段「Status」。视图可能比数据新；去掉用到它的条件、列或维度。',
    );
  });

  it("keeps the service's reason for a 409 whose code is not a dataset updating (#9901)", async () => {
    const unsettled = (code: string | undefined) =>
      new WowProblemError({
        // A type of Wow's names a code of itself: none here.
        type: code ? `urn:wow:error:${code}` : 'about:blank',
        title: 'Conflict',
        status: 409,
        ...(code ? { code } : {}),
        detail: 'Planned index [orders_by_status] does not stand.',
      });
    const issueOf = async (code: string | undefined) =>
      queryFailureIssue(
        await sourceFailure(unsettled(code)),
        withItems(),
        FILTER,
      );

    expect(await issueOf('wow.query.indexes-unsettled')).toMatchObject({
      code: 'runtime.query.failed',
      params: { reason: 'Planned index [orders_by_status] does not stand.' },
    });
    expect((await issueOf('wow.query.dataset-unavailable')).code).toBe(
      'runtime.dataset.unavailable',
    );
    // A 409 with no code of Wow's is still taken for a dataset updating.
    expect((await issueOf(undefined)).code).toBe('runtime.dataset.unavailable');
  });

  it('points an element field at the element-match on its array', async () => {
    const found = await issueFor(
      QueryErrorCodes.ELEMENT_SCOPE_REQUIRED,
      'items.sku',
    );

    expect(found.path).toEqual(['children', 2]);
    expect(found.params).toMatchObject({
      field: 'Items · SKU',
      name: 'items.sku',
    });
    expect(formatIssue(zhCN, found)).toBe(
      '「Items · SKU」只能在它所属的列表里，按列表元素的条件筛选。',
    );
  });

  it('names a field no condition holds, and marks no row', async () => {
    // A column or a group on it: the strip says it, no pill carries it.
    const found = await issueFor(
      QueryErrorCodes.UNSUPPORTED_CAPABILITY,
      'amount',
      'Field [amount] does not support [SORT].',
    );

    expect(found.path).toEqual([]);
    expect(formatIssue(en, found)).toBe(
      'Amount cannot be used this way on this data: Field [amount] does not support [SORT].',
    );
  });

  it('keeps the path when the definition declares no field there', async () => {
    const found = await issueFor(
      QueryErrorCodes.PROTECTED_AGGREGATION,
      'state.secret',
    );

    expect(found.path).toEqual([]);
    expect(found.params).not.toHaveProperty('name');
    expect(formatIssue(en, found)).toBe(
      'state.secret is protected and cannot be summarised.',
    );
  });

  it('words a comparison on a protected field in both languages', async () => {
    const found = await issueFor(
      QueryErrorCodes.PROTECTED_COMPARISON,
      'state.secret',
    );

    expect(formatIssue(en, found)).toBe(
      'state.secret is protected and cannot be used to filter, sort or search.',
    );
    expect(formatIssue(zhCN, found)).toBe(
      '「state.secret」受保护，不能用来筛选、排序或搜索。',
    );
  });

  it('words a sort by two independent lists in both languages', async () => {
    const found = await issueFor(
      QueryConstraintTypes.PARALLEL_ARRAY_SORT,
      'state.tags',
    );

    expect(formatIssue(en, found)).toBe(
      'state.tags and another list field in the sort cannot be sorted by together; keep one of them.',
    );
    expect(formatIssue(zhCN, found)).toBe(
      '「state.tags」与排序里的另一个列表字段不能同时排序，只保留其中一个。',
    );
  });

  it('words an equality against a whole list in both languages', async () => {
    const found = await issueFor(
      QueryConstraintTypes.ARRAY_EQUALITY,
      'state.tags',
    );

    expect(formatIssue(en, found)).toBe(
      'state.tags cannot be compared with a whole list here; match its items instead.',
    );
    expect(formatIssue(zhCN, found)).toBe(
      '这里不能拿「state.tags」和整个列表比较，请改为匹配其中的元素。',
    );
  });

  it('words the FIRST and LAST rejections in both languages', async () => {
    const single = await issueFor(
      QueryErrorCodes.FIRST_LAST_REQUIRES_SINGLE_VALUE,
      'state.tags',
    );
    expect(formatIssue(en, single)).toBe(
      '“Opening value” and “Closing value” need a field that holds a single value; state.tags may hold several.',
    );
    expect(formatIssue(zhCN, single)).toBe(
      '「期初值」「期末值」只能用于单值字段，「state.tags」可能有多个值。',
    );
    const orderBy = await issueFor(
      QueryErrorCodes.FIRST_LAST_REQUIRES_ORDER_BY,
      'price',
    );
    expect(formatIssue(en, orderBy)).toBe(
      '“Opening value” and “Closing value” of price need a field to order by here: this data has no event time in that place.',
    );
    expect(formatIssue(zhCN, orderBy)).toBe(
      '「price」的「期初值」「期末值」在这里要指定排序字段：这个位置没有事件时间可排。',
    );
  });

  it('words the budget and gate codes with the service’s words', async () => {
    const found = await issueFor(
      QueryErrorCodes.SIZE_OUT_OF_RANGE,
      'limit',
      'HTTP list query limit[2000] must be between 1 and 1000.',
    );
    expect(found.path).toEqual([]);
    expect(formatIssue(en, found)).toBe(
      'The service limits how many rows one request may read: HTTP list query limit[2000] must be between 1 and 1000.',
    );
    expect(formatIssue(zhCN, found)).toBe(
      '服务端限制了一次能读多少行：HTTP list query limit[2000] must be between 1 and 1000.',
    );
    const counting = await issueFor(
      QueryConstraintTypes.COUNT_REQUIRES_FILTER,
      'filter',
      'HTTP counting query must not match all documents.',
    );
    expect(formatIssue(zhCN, counting)).toBe(
      '先添加一个条件：服务端不会统计全部记录。',
    );
  });

  it('words a date group on a field that keeps no instant', async () => {
    const found = await issueFor(
      QueryErrorCodes.TEMPORAL_AGGREGATION_UNSUPPORTED,
      'state.placedOn',
    );
    expect(formatIssue(en, found)).toBe(
      'state.placedOn does not store its time as a date or a timestamp, so it cannot be grouped or measured by time.',
    );
  });

  it('reads a server fault (HTTP 500) as a plain failure to retry', async () => {
    const body = {
      code: 'wow.query.failed',
      detail: 'Elasticsearch search timed out.',
    };
    const failure = await sourceFailure(
      Object.assign(new Error('Request failed with status code 500'), {
        exchange: {
          response: { status: 500 },
          extractResult: () => Promise.resolve(body),
        },
      }),
    );
    expect(failure).toEqual({
      reason: 'Elasticsearch search timed out.',
      code: 'wow.query.failed',
      status: 500,
    });
    const found = queryFailureIssue(failure, withItems(), FILTER);
    expect(found.code).toBe('runtime.query.failed');
    expect(found.path).toEqual([]);
    // Not the reader's to fix, and not a permission: the retry stays.
    expect(isForbiddenQuery(found)).toBe(false);
  });

  it('says a server it could not reach in the reader’s words, not the browser’s (#3593)', async () => {
    // Bare, as a source that calls fetch itself rejects, and as fetcher's
    // `ExchangeError` carries it: an exchange with no response, the
    // TypeError its cause.
    const bare = new TypeError('Failed to fetch');
    const exchanged = Object.assign(new Error('Failed to fetch'), {
      cause: new TypeError('Failed to fetch'),
      exchange: {
        response: undefined,
        extractResult: () => Promise.reject(new Error('no response')),
      },
    });
    for (const error of [bare, exchanged]) {
      const failure = await sourceFailure(error);
      expect(failure).toEqual({ reason: 'Failed to fetch', unreachable: true });
      const found = queryFailureIssue(failure, withItems(), FILTER);

      expect(found.code).toBe('runtime.query.unreachable');
      expect(found.path).toEqual([]);
      // The browser's words stay for the host, out of the sentence.
      expect(found.params).toEqual({ reason: 'Failed to fetch' });
      expect(formatIssue(zhCN, found)).toBe('没能加载数据：无法连接服务端。');
      expect(formatIssue(zhCN, found)).not.toMatch(/[A-Za-z]/);
      expect(formatIssue(en, found)).toBe(
        'Could not load the data: the server could not be reached.',
      );
      // Asking again may well reach it: the retry stays.
      expect(isForbiddenQuery(found)).toBe(false);
    }
  });

  it('keeps any other failure with no answer in the source’s own words', async () => {
    const found = queryFailureIssue(
      await sourceFailure(new Error('gateway down')),
      withItems(),
      FILTER,
    );
    expect(found.code).toBe('runtime.query.failed');
    expect(formatIssue(zhCN, found)).toBe('没能加载数据：gateway down');
  });

  it('words a model-level rule without a field', async () => {
    const found = await issueFor(QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED, '');

    expect(found.path).toEqual([]);
    expect(formatIssue(en, found)).toBe('This data does not support search.');
    expect(formatIssue(zhCN, found)).toBe('这份数据不支持搜索。');
  });

  it('words a decoding rule with the service’s words, and marks no row', async () => {
    const found = await issueFor(
      QueryErrorCodes.UNKNOWN_TYPE,
      'filter',
      'Unknown type [NOPE] at [filter].',
    );

    expect(found.path).toEqual([]);
    expect(formatIssue(zhCN, found)).toBe(
      '服务端不认识这个视图用到的运算或指标，可能版本比视图引擎旧：Unknown type [NOPE] at [filter].',
    );
  });

  it('falls back to the service’s words for a code it has no wording for', async () => {
    const found = await issueFor('some-future-rule', 'status', 'New rule.');

    expect(found.code).toBe('runtime.query.failed.some-future-rule');
    expect(formatIssue(en, found)).toBe('Could not load the data: New rule.');
    expect(formatIssue(zhCN, found)).toBe('没能加载数据：New rule.');
  });

  it('is the plain failure without a violation', async () => {
    const found = await issueFor(undefined, '', 'HTTP page size[101] …');

    expect(found).toEqual({
      code: 'runtime.query.failed',
      severity: 'error',
      path: [],
      params: { reason: 'HTTP page size[101] …' },
    });
  });

  it('words every code wow-client knows, in both languages', () => {
    for (const code of Object.values(QueryErrorCodes)) {
      const key = `runtime.query.failed.${code}`;
      expect(en, key).toHaveProperty([key]);
      expect(zhCN, key).toHaveProperty([key]);
    }
  });
});

describe('a rejected query in the view', () => {
  function watched(source: ViewSource) {
    const events: ViewErrorEvent[] = [];
    const engine = new ViewEngine({
      resources: resourcesOf([withItems()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            ...mine,
            config: recordConfig({ filter: FILTER, filterMode: 'advanced' }),
          },
        ],
      }),
      environment: {
        ...testEnvironment().environment,
        onError: event => events.push(event),
      },
    });
    return { engine, events };
  }

  it('tells the host once, after the body is read, with the violation', async () => {
    const error = rejected(
      QueryErrorCodes.VALUE_MISMATCH,
      'status',
      'Filter value does not match [status].',
    );
    const { engine, events } = watched(
      testSource({ paged: vi.fn(() => Promise.reject(error)) }),
    );

    const runtime = (await engine.open('orders-1')) as RecordViewRuntime;
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('error'),
    );

    expect(events).toEqual([
      {
        kind: 'query',
        error,
        context: {
          operation: 'query',
          definitionId: 'orders',
          instanceId: 'orders-1',
          runtimeId: runtime.id,
          code: 'wow.query.invalid',
          violation: {
            code: QueryErrorCodes.VALUE_MISMATCH,
            path: 'status',
            message: 'Filter value does not match [status].',
          },
        },
      },
    ]);
    expect(error.exchange.extractResult).toHaveBeenCalledOnce();
    expect(runtime.getSnapshot().query.error).toMatchObject({
      code: 'runtime.query.failed.value-mismatch',
      path: ['children', 1, 'children', 0],
    });
  });

  it('carries the violation of a summary query it fell back from', async () => {
    const error = rejected(
      QueryErrorCodes.PROTECTED_AGGREGATION,
      'amount',
      'Protected.',
    );
    const events: ViewErrorEvent[] = [];
    const engine = new ViewEngine({
      resources: resourcesOf([withItems()], () =>
        testSource({ aggregate: vi.fn(() => Promise.reject(error)) }),
      ),
      store: new MemoryViewStore({
        instances: [
          {
            ...mine,
            config: recordConfig({
              summaries: [
                { field: 'amount', function: AggregationFunction.SUM },
              ],
            }),
          },
        ],
      }),
      environment: {
        ...testEnvironment().environment,
        onError: event => events.push(event),
      },
    });

    const runtime = (await engine.open('orders-1')) as RecordViewRuntime;
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );

    expect(events).toHaveLength(1);
    expect(events[0].context).toMatchObject({
      operation: 'summaries',
      violation: {
        code: QueryErrorCodes.PROTECTED_AGGREGATION,
        path: 'amount',
      },
    });
  });

  it('marks the refused condition in the editor, and blocks nothing', async () => {
    const error = rejected(
      QueryErrorCodes.UNSUPPORTED_CAPABILITY,
      'warehouse',
      'No.',
    );
    const { engine } = watched(
      testSource({ paged: vi.fn(() => Promise.reject(error)) }),
    );
    const runtime = (await engine.open('orders-1')) as RecordViewRuntime;
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('error'),
    );
    let blocked = -1;
    function Probe() {
      const filter = useFilterEditor(runtime);
      blocked = filter.blocked;
      return <FilterPanel filter={filter} />;
    }
    render(<Probe />);

    const pill = await screen.findByRole('group', {
      name: 'Warehouse condition',
    });
    expect(pill.hasAttribute('data-invalid')).toBe(true);
    expect(
      screen
        .getByRole('group', { name: 'Status condition' })
        .hasAttribute('data-invalid'),
    ).toBe(false);
    expect(blocked).toBe(0);
  });

  it('lets go of the row once the draft no longer holds that condition there', async () => {
    const error = rejected(
      QueryErrorCodes.UNSUPPORTED_CAPABILITY,
      'warehouse',
      'No.',
    );
    const { engine } = watched(
      testSource({ paged: vi.fn(() => Promise.reject(error)) }),
    );
    const runtime = (await engine.open('orders-1')) as RecordViewRuntime;
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('error'),
    );
    function Probe() {
      return <FilterPanel filter={useFilterEditor(runtime)} />;
    }
    render(<Probe />);
    await screen.findByRole('group', { name: 'Warehouse condition' });

    // The condition at that place is now on another field.
    runtime.edit({
      filter: {
        op: 'and',
        children: [{ field: 'id', operator: FilterOperator.EQ, value: '1' }],
      },
    });

    await waitFor(() =>
      expect(
        screen
          .getByRole('group', { name: 'Order condition' })
          .hasAttribute('data-invalid'),
      ).toBe(false),
    );
  });
});
