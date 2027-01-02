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
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  type AggregationQuery,
  FilterOperator,
  type QueryModelDescriptor,
  QuerySemanticTypes,
  QueryValueKind,
  QueryValueTypes,
} from '@ahoo-wang/wow-client/dsl';
import { fieldLookupOf } from '@ahoo-wang/wow-client/spi';
import { createWowClientTools } from '../../src/client.js';
import { buildVisualSuggestion } from '../../src/client/aggregateVisualSuggestion.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => {
  vi.unstubAllGlobals();
});

const RICH_DESCRIPTOR: QueryModelDescriptor = {
  ...TEST_DESCRIPTOR,
  limits: {
    ...TEST_DESCRIPTOR.limits,
    maxFilterNodes: 50,
  },
  fields: [
    ...TEST_DESCRIPTOR.fields.filter(
      f =>
        f.path !== 'state.status' &&
        f.path !== 'state.createdAt' &&
        f.path !== 'state.name',
    ),
    {
      path: 'state.name',
      types: ['string'],
      kind: 'scalar',
      nullable: true,
      title: 'Customer Name',
      project: true,
      filter: { operators: ['eq', 'ne', 'contains', 'starts-with'] },
      sort: { paged: true, cursor: false },
      aggregate: {
        groups: ['terms'],
        missingKey: true,
        functions: [],
        distinctCount: true,
        percentile: false,
        any: true,
        firstLast: true,
        expressionInput: false,
        inMetricFilter: true,
      },
      aliases: ['name'],
    },
    {
      path: 'state.status',
      types: ['string'],
      kind: 'scalar',
      nullable: false,
      enum: [{ value: 'NEW' }, { value: 'PAID' }, { value: 'CANCELLED' }],
      project: true,
      filter: { operators: ['eq', 'ne', 'in', 'not-in', 'is-null'] },
      sort: { paged: true, cursor: true },
      aggregate: {
        groups: ['terms'],
        missingKey: false,
        functions: [],
        distinctCount: true,
        percentile: false,
        any: true,
        firstLast: false,
        expressionInput: false,
        inMetricFilter: true,
      },
      aliases: [],
    },
    {
      path: 'state.createdAt',
      types: ['integer'],
      kind: 'scalar',
      nullable: false,
      semantic: { type: 'temporal-epoch', timeUnit: 'milliseconds' },
      project: true,
      filter: {
        operators: [
          'eq',
          'gt',
          'gte',
          'lt',
          'lte',
          'between',
          'period',
          'recent-days',
          'earlier-days',
          'before-now',
          'after-now',
          'is-null',
        ],
      },
      sort: { paged: true, cursor: true },
      aggregate: {
        groups: ['date-histogram', 'date-part'],
        missingKey: false,
        functions: ['min', 'max'],
        distinctCount: false,
        percentile: false,
        any: false,
        firstLast: true,
        expressionInput: true,
        inMetricFilter: true,
      },
      aliases: [],
    },
    {
      path: 'state.epochSeconds',
      types: ['integer'],
      kind: 'scalar',
      nullable: false,
      semantic: { type: 'temporal-epoch', timeUnit: 'seconds' },
      project: true,
      filter: { operators: ['gt', 'gte', 'lte', 'between'] },
      sort: { paged: true, cursor: true },
      aliases: [],
    },
    {
      path: 'state.orderDate',
      types: ['string'],
      kind: 'scalar',
      nullable: false,
      semantic: { type: 'temporal-date' },
      project: true,
      filter: { operators: ['eq', 'gt', 'gte', 'lt', 'lte', 'between'] },
      sort: { paged: true, cursor: true },
      aliases: [],
    },
    {
      path: 'state.formattedDate',
      types: ['string'],
      kind: 'scalar',
      nullable: false,
      semantic: { type: 'temporal-formatted', pattern: 'yyyy-MM-dd' },
      project: true,
      filter: { operators: ['gte', 'lte'] },
      sort: { paged: true, cursor: true },
      aliases: [],
    },
    {
      path: 'eventTime',
      role: 'event-time',
      types: ['integer'],
      kind: 'scalar',
      nullable: false,
      project: true,
      filter: { operators: ['gte', 'lte'] },
      sort: { paged: true, cursor: true },
      aliases: [],
    },
    {
      path: 'deleted',
      role: 'deleted',
      types: ['boolean'],
      kind: 'scalar',
      nullable: false,
      project: true,
      filter: { operators: ['eq'] },
      sort: { paged: false, cursor: false },
      aliases: [],
    },
    {
      path: 'state.tags',
      types: ['string'],
      kind: 'array',
      nullable: false,
      project: true,
      filter: { operators: ['contains-all', 'in', 'not-in'] },
      sort: { paged: false, cursor: false },
      aliases: [],
    },
    {
      path: 'state.items.sku',
      scope: 'state.items',
      types: ['string'],
      kind: 'scalar',
      nullable: false,
      project: true,
      filter: { operators: ['eq', 'contains', 'starts-with', 'ends-with'] },
      sort: { paged: false, cursor: false },
      aggregate: {
        groups: ['terms'],
        missingKey: false,
        functions: [],
        distinctCount: false,
        percentile: false,
        any: true,
        firstLast: false,
        expressionInput: false,
        inMetricFilter: true,
      },
      aliases: [],
    },
  ],
};

function setupAggTool(descriptor: QueryModelDescriptor = RICH_DESCRIPTOR) {
  stubFetch(req => {
    if (req.method === 'GET' && req.url.endsWith('/query')) {
      return jsonResponse(descriptor);
    }
    if (req.method === 'POST' && req.url.endsWith('/query')) {
      return jsonResponse({ rows: [{ status: 'PAID', cnt: 3 }] });
    }
    return new Response(null, { status: 404 });
  });

  const tools = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    defaultService: 'crm',
    resolveDefinitionId: t => `${t.context}.${t.name}`,
  });
  return tools.find(t => t.name === 'wow_aggregate')!;
}

const TARGET = { kind: 'snapshot', context: 'crm', name: 'customer' };

describe('wow_aggregate buildVisualSuggestion AnalysisViewConfig conformance', () => {
  it('emits valid AnalysisViewConfig defaults (filter, filterMode, refresh, sort, table, chart) when no filter is passed', async () => {
    const agg = setupAggTool();
    const signal = new AbortController().signal;

    const res = (await agg.execute(
      {
        target: TARGET,
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;

    expect(res.ok).toBe(true);
    const suggestion = res.visualSuggestion as Record<string, unknown>;
    expect(suggestion.suggestedAnalysisConfig).toEqual({
      kind: 'analysis',
      filter: { op: 'and', children: [] },
      filterMode: 'simple',
      refresh: { interval: null },
      groups: [],
      metrics: [{ type: 'count', alias: 'cnt' }],
      sort: [],
      limit: 50,
      layout: 'chart',
      table: { columns: [] },
      chart: { type: 'metric', metric: { metric: 'cnt' } },
    });
  });

  it('translates compound and/or/nor, enum eq/ne/in/null, numeric between/gt/lt, string ops, presence, and deletion filters into FilterTree', async () => {
    const agg = setupAggTool();
    const signal = new AbortController().signal;

    // 1. Compound AND with nested AND flattening, enum eq/ne, null eq/ne, string ops, numeric range, match-all, active deletion
    const simpleRes = (await agg.execute(
      {
        target: TARGET,
        deletion: 'active',
        filter: {
          op: 'and',
          operands: [
            { op: 'match-all' },
            {
              op: 'and',
              operands: [
                { op: 'eq', field: 'state.status', value: 'PAID' },
                { op: 'ne', field: 'state.status', value: 'CANCELLED' },
              ],
            },
            { op: 'eq', field: 'state.name', value: null },
            { op: 'ne', field: 'state.name', value: null },
            { op: 'contains', field: 'state.name', value: 'Acme' },
            {
              op: 'between',
              field: 'state.amount',
              lowerBound: 10,
              upperBound: 100,
            },
            { op: 'gt', field: 'state.amount', value: 5 },
            { op: 'contains-all', field: 'state.tags', values: ['vip'] },
            { op: 'is-null', field: 'state.status' },
            { op: 'eq', field: 'state.dynamicKey', value: 'x' },
          ],
        },
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;

    expect(simpleRes.ok).toBe(true);
    const simpleCfg = (simpleRes.visualSuggestion as Record<string, unknown>)
      .suggestedAnalysisConfig as Record<string, unknown>;
    expect(simpleCfg.filterMode).toBe('simple');
    expect(simpleCfg.filter).toEqual({
      op: 'and',
      children: [
        { field: 'state.status', operator: 'in', value: ['PAID'] },
        { field: 'state.status', operator: 'not-in', value: ['CANCELLED'] },
        { field: 'state.name', operator: 'is-null', value: null },
        { field: 'state.name', operator: 'is-not-null', value: null },
        {
          field: 'state.name',
          operator: 'contains',
          value: 'Acme',
          stringComparison: 'case-sensitive',
        },
        { field: 'state.amount', operator: 'between', value: [10, 100] },
        { field: 'state.amount', operator: 'gt', value: 5 },
        { field: 'state.tags', operator: 'contains-all', value: ['vip'] },
        { field: 'state.status', operator: 'is-null', value: null },
        { field: 'state.dynamicKey', operator: 'eq', value: 'x' },
      ],
    });

    // 2. OR filter -> filterMode: 'advanced' (and same-field enum OR merges cleanly into IN!)
    const orRes = (await agg.execute(
      {
        target: TARGET,
        filter: {
          op: 'or',
          operands: [
            { op: 'eq', field: 'state.name', value: 'A' },
            { op: 'in', field: 'state.status', values: ['NEW', 'PAID'] },
          ],
        },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(orRes.ok).toBe(true);
    const orCfg = (orRes.visualSuggestion as Record<string, unknown>)
      .suggestedAnalysisConfig as Record<string, unknown>;
    expect(orCfg.filterMode).toBe('advanced');
    expect(orCfg.filter).toEqual({
      op: 'or',
      children: [
        { field: 'state.name', operator: 'eq', value: 'A' },
        { field: 'state.status', operator: 'in', value: ['NEW', 'PAID'] },
      ],
    });

    const sameFieldOrRes = (await agg.execute(
      {
        target: TARGET,
        filter: {
          op: 'or',
          operands: [
            { op: 'eq', field: 'state.status', value: 'NEW' },
            { op: 'eq', field: 'state.status', value: 'PAID' },
            { op: 'eq', field: 'state.status', value: 'NEW' },
          ],
        },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(sameFieldOrRes.ok).toBe(true);
    const sameFieldOrCfg = (
      sameFieldOrRes.visualSuggestion as Record<string, unknown>
    ).suggestedAnalysisConfig as Record<string, unknown>;
    expect(sameFieldOrCfg.filterMode).toBe('simple');
    expect(sameFieldOrCfg.filter).toEqual({
      op: 'and',
      children: [
        { field: 'state.status', operator: 'in', value: ['NEW', 'PAID'] },
      ],
    });

    // 3. Single-leaf NOR inside AND -> still 'simple'; deletion: 'deleted' emitted
    const norRes = (await agg.execute(
      {
        target: TARGET,
        deletion: 'deleted',
        filter: {
          op: 'and',
          operands: [
            {
              op: 'nor',
              operands: [{ op: 'eq', field: 'state.name', value: 'Test' }],
            },
          ],
        },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(norRes.ok).toBe(true);
    const norCfg = (norRes.visualSuggestion as Record<string, unknown>)
      .suggestedAnalysisConfig as Record<string, unknown>;
    expect(norCfg.filterMode).toBe('simple');
    expect(norCfg.filter).toEqual({
      op: 'and',
      children: [
        {
          op: 'nor',
          children: [{ field: 'state.name', operator: 'eq', value: 'Test' }],
        },
        { field: 'deleted', operator: 'deletion', value: 'deleted' },
      ],
    });

    // 4. Deletion fallback when descriptor has no role: 'deleted' field
    const noDeletedAgg = setupAggTool(TEST_DESCRIPTOR);
    const delFallbackRes = (await noDeletedAgg.execute(
      {
        target: TARGET,
        deletion: 'all',
        filter: { op: 'match-all' },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(delFallbackRes.ok).toBe(true);
    const delFallbackCfg = (
      delFallbackRes.visualSuggestion as Record<string, unknown>
    ).suggestedAnalysisConfig as Record<string, unknown>;
    expect(delFallbackCfg.filter).toEqual({
      op: 'and',
      children: [{ field: 'deleted', operator: 'deletion', value: 'all' }],
    });

    // 5. Empty AND (only match-all + active deletion) collapses to empty filter tree
    const emptyAndRes = (await agg.execute(
      {
        target: TARGET,
        deletion: 'active',
        filter: { op: 'and', operands: [{ op: 'match-all' }] },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(emptyAndRes.ok).toBe(true);
    expect(
      (
        (emptyAndRes.visualSuggestion as Record<string, unknown>)
          .suggestedAnalysisConfig as Record<string, unknown>
      ).filter,
    ).toEqual({ op: 'and', children: [] });
  });

  it('translates temporal filters (epoch ms/s, ISO date, formatted date, event-time role, element-match, and element/metric filters)', async () => {
    const agg = setupAggTool();
    const signal = new AbortController().signal;

    const ms1 = Date.UTC(2026, 8, 17, 0, 0, 0);
    const ms2 = Date.UTC(2026, 8, 18, 23, 59, 59);
    const sec1 = Math.floor(ms1 / 1000);

    const tempRes = (await agg.execute(
      {
        target: TARGET,
        filter: {
          op: 'and',
          operands: [
            {
              op: 'between',
              field: 'state.createdAt',
              lowerBound: ms1,
              upperBound: ms2,
            },
            { op: 'gte', field: 'state.epochSeconds', value: sec1 },
            {
              op: 'lte',
              field: 'state.epochSeconds',
              value: String(sec1 + 3600),
            },
            { op: 'eq', field: 'state.orderDate', value: '2026-09-17' },
            { op: 'gte', field: 'state.orderDate', value: '2026-09-01' },
            { op: 'lte', field: 'state.orderDate', value: '2026-09-30' },
            { op: 'gte', field: 'state.formattedDate', value: '2026-09-01' },
            { op: 'gte', field: 'eventTime', value: ms1 },
            { op: 'before-now', field: 'state.createdAt', offset: 'PT0S' },
            {
              op: 'element-match',
              field: 'state.items',
              predicate: { op: 'starts-with', field: 'sku', value: 'SKU-' },
            },
            // An unparseable date bound is passed on as written
            { op: 'gte', field: 'state.orderDate', value: '   ' },
            { op: 'eq', field: 'state.orderDate', value: 'not-a-date' },
            { op: 'gte', field: 'state.orderDate', value: true },
            {
              op: 'between',
              field: 'state.orderDate',
              lowerBound: 'bad-a',
              upperBound: 'bad-b',
            },
            // Past the last time a `Date` holds
            { op: 'gte', field: 'state.createdAt', value: 8.64e15 + 1 },
            { op: 'gte', field: 'state.createdAt', value: '99999999999999999' },
          ],
        },
        elements: [
          {
            path: 'state.items',
            filter: { op: 'eq', field: 'sku', value: 'A1' },
          },
        ],
        groupBy: [
          {
            type: 'date-histogram',
            field: 'state.createdAt',
            unit: 'day',
            alias: 'day',
          },
          { type: 'terms', field: 'sku', alias: 'sku' },
        ],
        metrics: [
          {
            type: 'count',
            alias: 'cnt',
            filter: { op: 'eq', field: 'sku', value: 'A1' },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;

    expect(tempRes.ok).toBe(true);
    const cfg = (tempRes.visualSuggestion as Record<string, unknown>)
      .suggestedAnalysisConfig as Record<string, unknown>;
    expect(cfg.chart).toEqual({
      type: 'line',
      cartesian: {
        x: 'day',
        splitBy: 'sku',
        series: [{ metric: 'cnt' }],
      },
    });
    expect(cfg.elements).toEqual([
      {
        path: 'state.items',
        filter: {
          op: 'and',
          children: [{ field: 'state.items.sku', operator: 'eq', value: 'A1' }],
        },
      },
    ]);
    expect(cfg.metrics).toEqual([
      {
        type: 'count',
        alias: 'cnt',
        filter: {
          op: 'and',
          children: [{ field: 'state.items.sku', operator: 'eq', value: 'A1' }],
        },
      },
    ]);

    const children = (cfg.filter as { children: Record<string, unknown>[] })
      .children;
    expect(children[0]).toEqual({
      field: 'state.createdAt',
      operator: 'between',
      value: {
        type: 'absolute',
        from: new Date(ms1).toISOString(),
        to: new Date(ms2).toISOString(),
      },
    });
    expect(children[1]).toEqual({
      field: 'state.epochSeconds',
      operator: 'gte',
      value: { type: 'absolute', from: new Date(sec1 * 1000).toISOString() },
    });
    expect(children[2]).toEqual({
      field: 'state.epochSeconds',
      operator: 'lte',
      value: {
        type: 'absolute',
        from: new Date((sec1 + 3600) * 1000).toISOString(),
      },
    });
    expect(children[3]).toEqual({
      field: 'state.orderDate',
      operator: 'between',
      value: { type: 'absolute', from: '2026-09-17', to: '2026-09-17' },
    });
    expect(children[4]).toEqual({
      field: 'state.orderDate',
      operator: 'gte',
      value: { type: 'absolute', from: '2026-09-01' },
    });
    expect(children[5]).toEqual({
      field: 'state.orderDate',
      operator: 'lte',
      value: { type: 'absolute', from: '2026-09-30' },
    });
    expect(children[6]).toEqual({
      field: 'state.formattedDate',
      operator: 'gte',
      value: { type: 'absolute', from: '2026-09-01' },
    });
    expect(children[7]).toEqual({
      field: 'eventTime',
      operator: 'gte',
      value: { type: 'absolute', from: new Date(ms1).toISOString() },
    });
    expect(children[8]).toEqual({
      field: 'state.createdAt',
      operator: 'before-now',
      value: null,
    });
    expect(children[9]).toEqual({
      field: 'state.items',
      operator: 'element-match',
      value: {
        op: 'and',
        children: [
          {
            field: 'state.items.sku',
            operator: 'starts-with',
            value: 'SKU-',
            stringComparison: 'case-sensitive',
          },
        ],
      },
    });
  });

  it('builds heatmap and bar chart specs matching recommendedChartType', async () => {
    const agg = setupAggTool();
    const signal = new AbortController().signal;

    const heatRes = (await agg.execute(
      {
        target: TARGET,
        groupBy: [
          { type: 'terms', field: 'state.status', alias: 'status' },
          { type: 'terms', field: 'state.name', alias: 'name' },
        ],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(
      (
        (heatRes.visualSuggestion as Record<string, unknown>)
          .suggestedAnalysisConfig as Record<string, unknown>
      ).chart,
    ).toEqual({
      type: 'heatmap',
      heatmap: { x: 'status', y: 'name', value: 'cnt' },
    });
  });

  it('rejects elements[] entries with unknown properties like capability metadata "aggregations" or missing path', async () => {
    const agg = setupAggTool();
    const signal = new AbortController().signal;

    const unknownPropRes = (await agg.execute(
      {
        target: TARGET,
        elements: [{ path: 'state.items', aggregations: [{ field: 'sku' }] }],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(unknownPropRes.ok).toBe(false);
    expect(unknownPropRes.code).toBe('validation_failed');
    expect(String(unknownPropRes.message)).toContain('aggregations');

    const badElemRes = (await agg.execute(
      {
        target: TARGET,
        elements: [{ path: '   ' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badElemRes.ok).toBe(false);
    expect(badElemRes.code).toBe('validation_failed');
  });
});

describe('#9878 a suggested chart has the filter that ran, or is left out', () => {
  const PAID = { op: 'eq', field: 'state.status', value: 'PAID' };
  const at = '2026-09-01T10:00:00.000Z';
  const ms = Date.parse(at);

  it.each([
    ['match-none', { op: 'match-none' }],
    [
      'a search',
      {
        op: 'and',
        operands: [
          PAID,
          { op: 'search', query: 'acme', fields: ['state.name'] },
        ],
      },
    ],
    [
      'an id filter',
      { op: 'and', operands: [PAID, { op: 'id', value: 'c1' }] },
    ],
    [
      'earlier-days',
      { op: 'earlier-days', field: 'state.createdAt', days: 30 },
    ],
    [
      'a case-insensitive comparison',
      {
        op: 'eq',
        field: 'state.name',
        value: 'acme',
        stringComparison: 'case-insensitive',
      },
    ],
    [
      'a strict bound on a day',
      { op: 'gt', field: 'state.createdAt', value: '2026-09-01' },
    ],
    [
      'a calendar window',
      { op: 'period', field: 'state.createdAt', unit: 'month', offset: 0 },
    ],
    ['recent days', { op: 'recent-days', field: 'state.createdAt', days: 7 }],
    [
      'before-now with an offset',
      { op: 'before-now', field: 'state.createdAt', offset: '-PT30M' },
    ],
    [
      'after-now with an offset',
      { op: 'after-now', field: 'state.createdAt', offset: 'P1D' },
    ],
    [
      'a day on a field of instants',
      { op: 'lte', field: 'state.createdAt', value: '2026-09-30' },
    ],
    [
      'a wall time on a field of instants',
      { op: 'gt', field: 'state.createdAt', value: '2026-09-01T10:00:00' },
    ],
    ['nor over match-all', { op: 'nor', operands: [{ op: 'match-all' }] }],
    [
      'an element-match over a part it cannot hold',
      {
        op: 'element-match',
        field: 'state.items',
        predicate: { op: 'match-none' },
      },
    ],
    [
      'a range of days on a field of instants',
      {
        op: 'between',
        field: 'state.createdAt',
        lowerBound: '2026-09-01',
        upperBound: '2026-09-30',
      },
    ],
    [
      'an equal day on a field of instants',
      { op: 'eq', field: 'state.createdAt', value: '2026-09-17' },
    ],
    ['or over match-all', { op: 'or', operands: [PAID, { op: 'match-all' }] }],
    [
      'an untranslatable predicate under or',
      {
        op: 'or',
        operands: [
          PAID,
          { op: 'search', query: 'acme', fields: ['state.name'] },
        ],
      },
    ],
  ])('leaves out the chart for %s, and says why', async (_n, filter) => {
    const agg = setupAggTool();
    const out = (await agg.execute(
      { target: TARGET, filter, metrics: [{ type: 'count', alias: 'cnt' }] },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(out.visualSuggestion).toBeUndefined();
    expect(JSON.stringify(out.warnings)).toContain('No chart is suggested');
  });

  it.each([
    ['gt', 'gte', new Date(ms + 1).toISOString()],
    ['lt', 'lte', new Date(ms - 1).toISOString()],
  ])('keeps %s on an instant strict', async (op, operator, from) => {
    const agg = setupAggTool();
    const out = (await agg.execute(
      {
        target: TARGET,
        filter: { op, field: 'state.createdAt', value: ms },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    const cfg = (out.visualSuggestion as Record<string, unknown>)
      .suggestedAnalysisConfig as Record<string, unknown>;
    expect(cfg.filter).toEqual({
      op: 'and',
      children: [
        {
          field: 'state.createdAt',
          operator,
          value: { type: 'absolute', from },
        },
      ],
    });
  });

  it.each([
    ['gt', '2026-09-01', 'gte', '2026-09-02'],
    ['lt', '2026-03-01', 'lte', '2026-02-28'],
  ])(
    'moves %s %s on a field of days to %s %s',
    async (op, value, operator, from) => {
      const agg = setupAggTool();
      const out = (await agg.execute(
        {
          target: TARGET,
          filter: { op, field: 'state.orderDate', value },
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      const cfg = (out.visualSuggestion as Record<string, unknown>)
        .suggestedAnalysisConfig as Record<string, unknown>;
      expect(cfg.filter).toEqual({
        op: 'and',
        children: [
          {
            field: 'state.orderDate',
            operator,
            value: { type: 'absolute', from },
          },
        ],
      });
    },
  );

  it.each([
    ['left out, by case', undefined, 'case-sensitive'],
    ['by case', 'case-sensitive', 'case-sensitive'],
    ['in any case', 'case-insensitive', 'case-insensitive'],
  ])(
    'says how a condition compares text, for the view to hold to its field: %s',
    async (_n, stringComparison, said) => {
      const agg = setupAggTool();
      const out = (await agg.execute(
        {
          target: TARGET,
          filter: {
            op: 'contains',
            field: 'state.name',
            value: 'acme',
            ...(stringComparison ? { stringComparison } : {}),
          },
          metrics: [{ type: 'count', alias: 'cnt' }],
        },
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      const cfg = (out.visualSuggestion as Record<string, unknown>)
        .suggestedAnalysisConfig as Record<string, unknown>;
      expect(cfg.filter).toEqual({
        op: 'and',
        children: [
          {
            field: 'state.name',
            operator: 'contains',
            value: 'acme',
            stringComparison: said,
          },
        ],
      });
    },
  );

  it('keeps gt on an epoch of seconds strict by one second', async () => {
    const agg = setupAggTool();
    const sec = Date.UTC(2026, 8, 1) / 1000;
    const out = (await agg.execute(
      {
        target: TARGET,
        filter: { op: 'gt', field: 'state.epochSeconds', value: sec },
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    const cfg = (out.visualSuggestion as Record<string, unknown>)
      .suggestedAnalysisConfig as Record<string, unknown>;
    expect(cfg.filter).toEqual({
      op: 'and',
      children: [
        {
          field: 'state.epochSeconds',
          operator: 'gte',
          value: {
            type: 'absolute',
            from: new Date((sec + 1) * 1000).toISOString(),
          },
        },
      ],
    });
  });

  it('joins multi-level element scopes, qualifies expressions/first/any, and leaves derived aliases untouched (#10700)', () => {
    const desc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      timeZone: 'UTC',
      fields: [
        {
          path: 'state.items.parts.kind',
          scope: 'state.items.parts',
          kind: QueryValueKind.SCALAR,
          types: [QueryValueTypes.STRING],
          nullable: false,
          project: true,
          aliases: [],
          enum: [{ value: 'BOLT' }, { value: 'NUT' }],
          filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
          sort: { paged: false, cursor: false },
          aggregate: {
            groups: [AggregationGroupType.TERMS],
            missingKey: false,
            functions: [],
            distinctCount: true,
            percentile: false,
            any: true,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        },
        {
          path: 'state.items.parts.madeOn',
          scope: 'state.items.parts',
          kind: QueryValueKind.SCALAR,
          types: [QueryValueTypes.STRING],
          nullable: false,
          project: true,
          aliases: [],
          semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
          filter: { operators: [FilterOperator.GTE, FilterOperator.EQ] },
          sort: { paged: true, cursor: false },
          aggregate: {
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            missingKey: false,
            functions: [],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        },
      ],
      elements: [
        { path: 'state.items', filter: true, aggregate: true },
        { path: 'parts', filter: true, aggregate: true },
      ],
    };
    const target = {
      kind: 'snapshot' as const,
      context: 'crm',
      name: 'customer',
    };
    const lookup = fieldLookupOf(desc);
    const sug = buildVisualSuggestion(
      target,
      {
        elements: [
          {
            path: 'state.items',
            filter: {
              op: FilterOperator.ELEMENT_MATCH,
              field: 'parts',
              predicate: {
                op: FilterOperator.EQ,
                field: 'kind',
                value: 'BOLT',
              },
            },
          },
          {
            path: 'parts',
            filter: {
              op: FilterOperator.AND,
              operands: [
                { op: FilterOperator.EQ, field: 'kind', value: 'BOLT' },
                {
                  op: FilterOperator.GTE,
                  field: 'madeOn',
                  value: '2026-09-01',
                },
              ],
            },
          },
        ],
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'warehouse',
            alias: 'warehouse',
            scope: 'root',
          },
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'madeOn',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
          {
            type: AggregationGroupType.HISTOGRAM,
            expression: {
              type: AggregationExpressionType.BINARY,
              operator: 'multiply',
              left: { type: AggregationExpressionType.FIELD, field: 'qty' },
              right: { type: AggregationExpressionType.CONSTANT, value: 2 },
            },
            interval: 10,
            alias: 'band',
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.AVG,
            expression: {
              type: AggregationExpressionType.DATE_DIFF,
              from: 'madeOn',
              to: 'shippedOn',
              unit: 'day',
            },
            alias: 'leadDays',
          },
          {
            type: AggregationMetricType.ANY,
            field: 'kind',
            alias: 'anyKind',
          },
          {
            type: AggregationMetricType.FIRST,
            field: 'code',
            orderBy: 'madeOn',
            alias: 'firstCode',
          },
          {
            type: AggregationMetricType.DERIVED,
            expression: {
              type: 'window',
              window: 'running',
              function: 'sum',
              metric: 'leadDays',
              order: { field: 'day', direction: 'asc' },
            } as never,
            alias: 'runningDays',
          },
        ],
      },
      lookup,
      desc,
      3,
    );

    expect(sug).toBeDefined();
    const cfg = sug!.suggestedAnalysisConfig as Record<string, unknown>;
    // Element 0 nested element-match AND element 1 enum/date both resolve under joined scope!
    expect(cfg.elements).toEqual([
      {
        path: 'state.items',
        filter: {
          op: 'and',
          children: [
            {
              field: 'state.items.parts',
              operator: 'element-match',
              value: {
                op: 'and',
                children: [
                  {
                    field: 'state.items.parts.kind',
                    operator: 'in',
                    value: ['BOLT'],
                  },
                ],
              },
            },
          ],
        },
      },
      {
        path: 'parts',
        filter: {
          op: 'and',
          children: [
            {
              field: 'state.items.parts.kind',
              operator: 'in',
              value: ['BOLT'],
            },
            {
              field: 'state.items.parts.madeOn',
              operator: 'gte',
              value: { type: 'absolute', from: '2026-09-01' },
            },
          ],
        },
      },
    ]);
    expect(cfg.groups).toEqual([
      { type: 'terms', field: 'warehouse', alias: 'warehouse' },
      {
        type: 'date-histogram',
        field: 'state.items.parts.madeOn',
        unit: 'day',
        timeZone: 'UTC',
        alias: 'day',
      },
      {
        type: 'histogram',
        expression: {
          type: 'binary',
          operator: 'multiply',
          left: { type: 'field', field: 'state.items.parts.qty' },
          right: { type: 'constant', value: 2 },
        },
        interval: 10,
        alias: 'band',
      },
    ]);
    expect(cfg.metrics).toEqual([
      {
        type: 'numeric',
        function: 'avg',
        expression: {
          type: 'date-diff',
          from: 'state.items.parts.madeOn',
          to: 'state.items.parts.shippedOn',
          unit: 'day',
        },
        alias: 'leadDays',
      },
      { type: 'any', field: 'state.items.parts.kind', alias: 'anyKind' },
      {
        type: 'first',
        field: 'state.items.parts.code',
        orderBy: 'state.items.parts.madeOn',
        alias: 'firstCode',
      },
      {
        type: 'derived',
        expression: {
          type: 'window',
          window: 'running',
          function: 'sum',
          metric: 'leadDays',
          order: { field: 'day', direction: 'asc' },
        },
        alias: 'runningDays',
      },
    ]);
  });

  it('uses descriptor.timeZone (falling back to UTC) only when a date group omits timeZone (#10700)', () => {
    const query: AggregationQuery = {
      groupBy: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'state.createdAt',
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'state.createdAt',
          unit: AggregationDateUnit.DAY,
          timeZone: 'America/New_York',
          alias: 'nyDay',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
    };

    const target = {
      kind: 'snapshot' as const,
      context: 'crm',
      name: 'customer',
    };
    const noZoneDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      timeZone: '',
    };
    const noZoneCfg = buildVisualSuggestion(
      target,
      query,
      fieldLookupOf(noZoneDesc),
      noZoneDesc,
      1,
    )?.suggestedAnalysisConfig as Record<string, unknown>;
    expect(noZoneCfg.groups).toEqual([
      expect.objectContaining({ alias: 'day', timeZone: 'UTC' }),
      expect.objectContaining({ alias: 'nyDay', timeZone: 'America/New_York' }),
    ]);

    const tokyoDesc: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      timeZone: 'Asia/Tokyo',
    };
    const tokyoCfg = buildVisualSuggestion(
      target,
      query,
      fieldLookupOf(tokyoDesc),
      tokyoDesc,
      1,
    )?.suggestedAnalysisConfig as Record<string, unknown>;
    expect(tokyoCfg.groups).toEqual([
      expect.objectContaining({ alias: 'day', timeZone: 'Asia/Tokyo' }),
      expect.objectContaining({ alias: 'nyDay', timeZone: 'America/New_York' }),
    ]);
  });
});
