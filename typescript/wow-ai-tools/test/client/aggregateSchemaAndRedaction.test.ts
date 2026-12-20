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
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  FilterOperator,
  SensitivityLevel,
  WindowFunction,
  type AggregationQuery,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolJsonObject,
  ToolSchemaObject,
} from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client/index.js';
import {
  buildEffectiveConfidentialPaths,
  validateAggregationInputs,
} from '../../src/client/aggregateValidation.js';
import { buildFieldLookup } from '../../src/client/descriptorValidation.js';
import {
  confidentialPathsOf,
  REDACTED_VALUE,
} from '../../src/client/redact.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

function createCallContext() {
  return { signal: new AbortController().signal };
}

function makeOrderDescriptor(
  overrides: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  return {
    ...TEST_DESCRIPTOR,
    elements: [{ path: 'state.items', filter: true, aggregate: true }],
    analysis: {
      ...TEST_DESCRIPTOR.analysis,
      expressions: true,
      metrics: [
        AggregationMetricType.COUNT,
        AggregationMetricType.NUMERIC,
        AggregationMetricType.DISTINCT_COUNT,
        AggregationMetricType.PERCENTILE,
        AggregationMetricType.ANY,
        AggregationMetricType.FIRST,
        AggregationMetricType.LAST,
        AggregationMetricType.DERIVED,
      ],
      dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
      dateParts: [AggregationDatePart.DAY_OF_WEEK],
      windows: [WindowFunction.TOTAL, WindowFunction.RANK],
      having: { metrics: [AggregationMetricType.COUNT] },
      dense: true,
      rootGroups: true,
    },
    fields: [
      {
        path: 'state.status',
        aliases: ['status'],
        types: ['string'],
        kind: 'scalar',
        nullable: false,
        filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
        sort: { paged: true, cursor: false },
        project: true,
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: true,
          firstLast: true,
          expressionInput: false,
          inMetricFilter: true,
        },
      },
      {
        path: 'state.amount',
        aliases: ['amount'],
        types: ['number'],
        kind: 'scalar',
        nullable: false,
        filter: { operators: [FilterOperator.GT] },
        sort: { paged: true, cursor: false },
        project: true,
        aggregate: {
          groups: [AggregationGroupType.HISTOGRAM],
          missingKey: false,
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
          distinctCount: false,
          percentile: false,
          any: true,
          firstLast: false,
          expressionInput: true,
          inMetricFilter: true,
        },
      },
      {
        path: 'state.apiKey',
        aliases: ['apiKey'],
        types: ['string'],
        kind: 'scalar',
        nullable: false,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: true, cursor: false },
        project: true,
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: true,
          firstLast: true,
          expressionInput: false,
          inMetricFilter: true,
        },
      },
      {
        path: 'state.secretScore',
        aliases: ['secretScore'],
        types: ['number'],
        kind: 'scalar',
        nullable: false,
        filter: { operators: [FilterOperator.GT] },
        sort: { paged: true, cursor: false },
        project: true,
        aggregate: {
          groups: [AggregationGroupType.HISTOGRAM],
          missingKey: false,
          functions: [AggregationFunction.SUM],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: true,
          inMetricFilter: true,
        },
      },
      {
        path: 'state.items.sku',
        scope: 'state.items',
        aliases: [],
        types: ['string'],
        kind: 'scalar',
        nullable: false,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: false, cursor: false },
        project: true,
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: true,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: true,
        },
      },
      {
        path: 'state.items.secretToken',
        scope: 'state.items',
        aliases: [],
        types: ['string'],
        kind: 'scalar',
        nullable: false,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: false, cursor: false },
        project: true,
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: true,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: true,
        },
      },
      {
        path: 'state.phone',
        aliases: ['phone'],
        types: ['string'],
        kind: 'scalar',
        nullable: false,
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
          aggregatable: false,
        },
        filter: { operators: [] },
        sort: { paged: false, cursor: false },
        project: false,
        aggregate: {
          groups: [],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
      },
    ],
    ...overrides,
  };
}

describe('#9660 #2: WOW_AGGREGATE_PARAMETERS schema & client-side unknown-key validation', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('declares strict additionalProperties:false item schemas within the 16 KB schema budget', () => {
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const serializedBytes = new TextEncoder().encode(
      JSON.stringify(agg.parameters),
    ).length;
    expect(serializedBytes).toBeLessThan(16 * 1024);

    const props = (agg.parameters as ToolSchemaObject).properties as Record<
      string,
      ToolSchemaObject
    >;
    const elementsItems = props.elements.items as ToolSchemaObject;
    expect(elementsItems.additionalProperties).toBe(false);
    expect(elementsItems.required).toEqual(['path']);
    expect(Object.keys(elementsItems.properties ?? {})).toEqual([
      'path',
      'filter',
    ]);

    const groupByItems = props.groupBy.items as ToolSchemaObject;
    expect(groupByItems.additionalProperties).toBe(false);
    expect(groupByItems.required).toEqual(['type', 'alias']);

    const metricsItems = props.metrics.items as ToolSchemaObject;
    expect(metricsItems.additionalProperties).toBe(false);
    expect(metricsItems.required).toEqual(['type', 'alias']);
  });

  it('rejects malformed entries and undocumented keys on elements[], groupBy[], and metrics[] client-side without issuing aggregate HTTP requests', async () => {
    const descriptor = makeOrderDescriptor();
    let postCount = 0;
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST') {
        postCount += 1;
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 1. Unknown key on elements[] (e.g. Elasticsearch-style aggregations)
    const badElem = (await agg.execute(
      {
        target,
        elements: [{ path: 'state.items', aggregations: [] }],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(badElem.ok).toBe(false);
    expect(badElem.code).toBe('validation_failed');
    expect(String(badElem.message)).toContain('aggregations');
    expect((badElem.hints as string[])[0]).toContain('path, filter');

    // 2. Non-object / blank path in elements[]
    const blankElem = validateAggregationInputs(
      [{ path: '   ' }, 'not-an-object'],
      undefined,
      [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
    );
    expect(blankElem.ok).toBe(false);
    if (!blankElem.ok) {
      expect(blankElem.issues).toHaveLength(2);
      expect(blankElem.hints[0]).toContain('elements[] allowed keys');
    }

    // 3. Unknown key, missing type, and unsupported type on groupBy[]
    const badGroup = (await agg.execute(
      {
        target,
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'state.status',
            alias: 'g0',
            size: 10,
          },
          { type: 'bucket', alias: 'g1' },
          'bad-group',
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(badGroup.ok).toBe(false);
    expect(badGroup.code).toBe('validation_failed');
    expect(String(badGroup.message)).toContain('size');
    expect(String(badGroup.message)).toContain('bucket');
    expect(
      (badGroup.hints as string[]).some(h => h.includes('missingKey')),
    ).toBe(true);

    // 4. Unknown key (e.g. `field` on `numeric`), missing type, and unsupported type on metrics[]
    const badMetric = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            field: 'state.amount',
            alias: 'total',
          },
          { type: 'sum', alias: 'bad_type' },
          null,
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(badMetric.ok).toBe(false);
    expect(badMetric.code).toBe('validation_failed');
    expect(String(badMetric.message)).toContain('"field"');
    expect(String(badMetric.message)).toContain('"sum"');
    expect(
      (badMetric.hints as string[]).some(h => h.includes('expression')),
    ).toBe(true);

    // Zero aggregate POST requests!
    expect(postCount).toBe(0);
  });
});

describe('#9663 #3b: wow_aggregate redacts aliased sensitive/masked/derived fields in returned rows', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('maps group, metric, expression, orderBy, element-scoped, and derived aliases to source sensitivity in wow_aggregate', async () => {
    const descriptor = makeOrderDescriptor();
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        const body = (
          typeof req.body === 'string' ? JSON.parse(req.body) : req.body
        ) as {
          elements?: unknown[];
          query?: AggregationQuery;
        };
        const q = body.query ?? body;
        if (q.elements && q.elements.length > 0) {
          return jsonResponse({
            rows: [
              {
                g_root: 'ACTIVE',
                g_el: 'tok-999',
                m_cnt: 3,
              },
            ],
          });
        }
        return jsonResponse({
          rows: [
            {
              g0: 'sk-live-secret',
              g_expr: 42,
              m_any: 'sk-live-secret',
              m_edge: 'ACTIVE',
              m_num: 900,
              m_safe: 120,
              m_derived: 901,
              m_win: 900,
            },
          ],
        });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 1. Sensitive-named fields aliased as benign g0 / g_expr / m_any / m_edge / m_num / m_derived / m_win
    const res = (await agg.execute(
      {
        target,
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'state.apiKey',
            alias: 'g0',
          },
          {
            type: AggregationGroupType.TERMS,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'state.secretScore',
            },
            alias: 'g_expr',
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.ANY,
            field: 'state.apiKey',
            alias: 'm_any',
          },
          {
            type: AggregationMetricType.FIRST,
            field: 'state.status',
            orderBy: 'state.apiKey',
            alias: 'm_edge',
          },
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'state.secretScore',
            },
            alias: 'm_num',
          },
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'state.amount',
            },
            alias: 'm_safe',
          },
          {
            type: AggregationMetricType.DERIVED,
            alias: 'm_derived',
            expression: {
              type: DerivedExpressionType.BINARY,
              operator: 'add',
              left: { type: DerivedExpressionType.METRIC_REF, metric: 'm_num' },
              right: { type: DerivedExpressionType.CONSTANT, value: 1 },
            },
          },
          {
            type: AggregationMetricType.DERIVED,
            alias: 'm_win',
            expression: {
              type: DerivedExpressionType.TOTAL,
              metric: 'm_num',
            },
          },
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;

    expect(res, JSON.stringify(res)).toMatchObject({ ok: true });
    const row = (res.rows as ToolJsonObject[])[0];
    expect(row.g0).toBe(REDACTED_VALUE);
    expect(row.g_expr).toBe(REDACTED_VALUE);
    expect(row.m_any).toBe(REDACTED_VALUE);
    expect(row.m_edge).toBe(REDACTED_VALUE);
    expect(row.m_num).toBe(REDACTED_VALUE);
    expect(row.m_derived).toBe(REDACTED_VALUE);
    expect(row.m_win).toBe(REDACTED_VALUE);
    expect(row.m_safe).toBe(120);

    // 2. Element-scoped sensitive field vs root-scoped safe field
    const elRes = (await agg.execute(
      {
        target,
        elements: [{ path: 'state.items' }],
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'state.status',
            scope: AggregationGroupScope.ROOT,
            alias: 'g_root',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'secretToken',
            alias: 'g_el',
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'm_cnt' }],
      },
      createCallContext(),
    )) as ToolJsonObject;

    expect(elRes.ok).toBe(true);
    const elRow = (elRes.rows as ToolJsonObject[])[0];
    expect(elRow.g_root).toBe('ACTIVE');
    expect(elRow.g_el).toBe(REDACTED_VALUE);
    expect(elRow.m_cnt).toBe(3);
  });

  it('buildEffectiveConfidentialPaths covers descriptor maskedColumns, confidential canonical paths via alias, and scoped confidential paths', () => {
    const descriptor = makeOrderDescriptor({
      access: {
        scoped: false,
        maskedColumns: ['state.status'],
      },
    });
    const lookup = buildFieldLookup(descriptor);
    const baseConfidential = new Set<string>([
      ...confidentialPathsOf(descriptor),
      'state.items.sku',
    ]);
    const query: AggregationQuery = {
      elements: [{ path: 'state.items' }],
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'status',
          scope: AggregationGroupScope.ROOT,
          alias: 'g_masked',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'phone',
          scope: AggregationGroupScope.ROOT,
          alias: 'g_conf',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'sku',
          alias: 'g_scoped_conf',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.ANY,
          field: 'state.phone',
          alias: 'm_conf',
        },
        {
          type: AggregationMetricType.COUNT,
          alias: 'm_safe',
        },
      ],
    };

    const effective = buildEffectiveConfidentialPaths(
      query,
      baseConfidential,
      lookup,
    );
    expect(effective.has('g_masked')).toBe(true);
    expect(effective.has('g_conf')).toBe(true);
    expect(effective.has('g_scoped_conf')).toBe(true);
    expect(effective.has('m_conf')).toBe(true);
    expect(effective.has('m_safe')).toBe(false);

    // Also test canonical descriptor path match when only canonical path (not alias) is in confidential
    const canonicalOnly = buildEffectiveConfidentialPaths(
      {
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'phone',
            alias: 'g_via_alias',
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'c' }],
      },
      new Set(['state.phone']),
      lookup,
    );
    expect(canonicalOnly.has('g_via_alias')).toBe(true);
  });
});

describe('wow_aggregate numeric metric top-level field schema & safe normalization', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  function makeElementQtyDescriptor(): QueryModelDescriptor {
    const base = makeOrderDescriptor();
    return {
      ...base,
      fields: [
        ...base.fields,
        {
          path: 'state.items.qty',
          scope: 'state.items',
          aliases: [],
          types: ['number'],
          kind: 'scalar',
          nullable: false,
          filter: { operators: [FilterOperator.GT] },
          sort: { paged: false, cursor: false },
          project: true,
          aggregate: {
            groups: [AggregationGroupType.HISTOGRAM],
            missingKey: false,
            functions: [AggregationFunction.SUM, AggregationFunction.AVG],
            distinctCount: false,
            percentile: false,
            any: true,
            firstLast: false,
            expressionInput: true,
            inMetricFilter: true,
          },
        },
      ],
    };
  }

  it('places the minimal numeric metric example prominently at the top of metrics schema description', () => {
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const props = (agg.parameters as ToolSchemaObject).properties as Record<
      string,
      ToolSchemaObject
    >;
    const metricsDesc = String(props.metrics.description ?? '');
    const minimalExample =
      '{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }';
    expect(
      metricsDesc.startsWith(`Numeric metric example: ${minimalExample}`),
    ).toBe(true);
    expect(metricsDesc).toContain('do NOT pass a top-level "field" property');
    expect(metricsDesc).toContain(
      'expression: { "type": "field", "field": "<path>" }',
    );

    const metricItemProps = (props.metrics.items as ToolSchemaObject)
      .properties as Record<string, ToolSchemaObject>;
    expect(String(metricItemProps.field.description ?? '')).toContain(
      'do NOT use on "numeric"',
    );
  });

  it('auto-normalizes numeric metrics with top-level field without mutating caller input and preserves existing warnings', async () => {
    const descriptor = makeElementQtyDescriptor();
    const capturedQueries: AggregationQuery[] = [];
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        const body = (
          typeof req.body === 'string' ? JSON.parse(req.body) : req.body
        ) as { query?: AggregationQuery } & AggregationQuery;
        capturedQueries.push(body.query ?? body);
        return jsonResponse({
          rows: [{ total: '120', secretTotal: '999', cnt: 2 }],
        });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    const originalMetric = {
      type: 'numeric',
      function: 'sum',
      field: '  state.amount  ',
      alias: 'total',
      filter: { op: 'eq', field: 'state.status', value: 'PAID' },
    };
    const originalSecretMetric = {
      type: 'numeric',
      function: 'sum',
      field: 'state.secretScore',
      alias: 'secretTotal',
    };
    const originalMetrics = [
      originalMetric,
      { type: 'count', alias: 'cnt' },
      originalSecretMetric,
    ];
    const originalArgs = {
      target,
      metrics: originalMetrics,
      limit: 1,
    };

    const res = (await agg.execute(
      originalArgs,
      createCallContext(),
    )) as ToolJsonObject;

    expect(res.ok).toBe(true);
    // Caller input was NOT mutated
    expect(originalMetric).toEqual({
      type: 'numeric',
      function: 'sum',
      field: '  state.amount  ',
      alias: 'total',
      filter: { op: 'eq', field: 'state.status', value: 'PAID' },
    });
    expect('expression' in originalMetric).toBe(false);
    expect('expression' in originalSecretMetric).toBe(false);

    // Backend received canonical expression form without top-level field
    expect(capturedQueries).toHaveLength(1);
    const sent = capturedQueries[0] as unknown as {
      metrics: Array<Record<string, unknown>>;
    };
    expect(sent.metrics[0]).toEqual({
      type: 'numeric',
      function: 'sum',
      expression: { type: 'field', field: 'state.amount' },
      alias: 'total',
      filter: { op: 'eq', field: 'state.status', value: 'PAID' },
    });
    expect('field' in sent.metrics[0]).toBe(false);
    expect(sent.metrics[2]).toEqual({
      type: 'numeric',
      function: 'sum',
      expression: { type: 'field', field: 'state.secretScore' },
      alias: 'secretTotal',
    });

    // Downstream redaction still protected alias derived from sensitive field
    const rows = res.rows as ToolJsonObject[];
    expect(rows[0].total).toBe('120');
    expect(rows[0].secretTotal).toBe(REDACTED_VALUE);

    // Normalization warnings merged cleanly alongside limit + redaction warnings
    const warnings = res.warnings as string[];
    expect(warnings).toContain(
      'Normalized metrics[0] (type "numeric"): moved top-level "field" ("state.amount") to expression: { type: "field", field: "state.amount" }. Prefer the expression form directly.',
    );
    expect(warnings).toContain(
      'Normalized metrics[2] (type "numeric"): moved top-level "field" ("state.secretScore") to expression: { type: "field", field: "state.secretScore" }. Prefer the expression form directly.',
    );
    expect(warnings.some(w => w.includes('Result reached limit (1)'))).toBe(
      true,
    );
    expect(warnings.some(w => w.includes('[REDACTED]'))).toBe(true);
  });

  it('auto-normalizes element-scoped numeric metrics and enforces relative path & descriptor checks', async () => {
    const descriptor = makeElementQtyDescriptor();
    const capturedQueries: AggregationQuery[] = [];
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        const body = (
          typeof req.body === 'string' ? JSON.parse(req.body) : req.body
        ) as { query?: AggregationQuery } & AggregationQuery;
        capturedQueries.push(body.query ?? body);
        return jsonResponse({ rows: [{ totalQty: 7 }] });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // Valid element-scoped relative field on numeric metric
    const okElemRes = (await agg.execute(
      {
        target,
        elements: [{ path: 'state.items' }],
        metrics: [
          { type: 'numeric', function: 'sum', field: 'qty', alias: 'totalQty' },
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(okElemRes.ok).toBe(true);
    expect(capturedQueries).toHaveLength(1);
    expect(capturedQueries[0].metrics).toEqual([
      {
        type: 'numeric',
        function: 'sum',
        expression: { type: 'field', field: 'qty' },
        alias: 'totalQty',
      },
    ]);
    expect(okElemRes.warnings).toEqual([
      'Normalized metrics[0] (type "numeric"): moved top-level "field" ("qty") to expression: { type: "field", field: "qty" }. Prefer the expression form directly.',
    ]);

    // Prefixed element field is still caught by relative-path validation after normalization
    const prefixedElemRes = (await agg.execute(
      {
        target,
        elements: [{ path: 'state.items' }],
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            field: 'state.items.qty',
            alias: 'totalQty',
          },
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(prefixedElemRes.ok).toBe(false);
    expect(prefixedElemRes.code).toBe('validation_failed');
    expect(String(prefixedElemRes.message)).toContain(
      'must be relative to active elements path "state.items"',
    );
    expect(capturedQueries).toHaveLength(1);
  });

  it('preserves strict validation for conflicting expression+field, blank/non-string field, non-numeric metrics, and unknown fields', async () => {
    const descriptor = makeElementQtyDescriptor();
    let postCount = 0;
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        postCount += 1;
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.query.invalid',
            title: 'Invalid query',
            status: 400,
            detail: 'Unknown field "state.amnt".',
            code: 'wow.query.invalid',
            violations: [{ code: 'unknown-field', path: 'state.amnt' }],
          }),
          {
            status: 400,
            headers: { 'content-type': 'application/problem+json' },
          },
        );
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 1. Both expression AND top-level field -> rejected, never silently ignored
    const bothPresent = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            field: 'state.amount',
            expression: { type: 'field', field: 'state.amount' },
            alias: 'total',
          },
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(bothPresent.ok).toBe(false);
    expect(bothPresent.code).toBe('validation_failed');
    expect(String(bothPresent.message)).toContain(
      'contains unsupported property "field"',
    );

    // 2. Empty, whitespace, and non-string field without expression -> rejected
    for (const badField of ['', '   ', 123, null, {}]) {
      const badRes = (await agg.execute(
        {
          target,
          metrics: [
            {
              type: 'numeric',
              function: 'sum',
              field: badField,
              alias: 'total',
            },
          ],
        },
        createCallContext(),
      )) as ToolJsonObject;
      expect(badRes.ok).toBe(false);
      expect(badRes.code).toBe('validation_failed');
      expect(String(badRes.message)).toContain(
        'contains unsupported property "field"',
      );
    }

    // 3. Non-numeric metrics with top-level field remain untouched (still rejected for count/distinct-count/derived)
    for (const badMetric of [
      { type: 'count', field: 'state.amount', alias: 'c' },
      { type: 'distinct-count', field: 'state.status', alias: 'dc' },
      { type: 'derived', field: 'state.amount', alias: 'd' },
    ]) {
      const res = (await agg.execute(
        { target, metrics: [badMetric] },
        createCallContext(),
      )) as ToolJsonObject;
      expect(res.ok).toBe(false);
      expect(res.code).toBe('validation_failed');
      expect(String(res.message)).toContain(
        'contains unsupported property "field"',
      );
    }

    // 4. Normalized field that does not support numeric function is rejected client-side by descriptor validation
    const unsupportedFnRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            field: 'state.status',
            alias: 'badSum',
          },
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(unsupportedFnRes.ok).toBe(false);
    expect(unsupportedFnRes.code).toBe('validation_failed');
    expect(String(unsupportedFnRes.message)).toContain(
      'does not support numeric aggregation function "sum"',
    );
    expect((unsupportedFnRes.hints as string[]).join(' ')).toContain(
      'Sample aggregatable fields',
    );
    expect(postCount).toBe(0);

    // 5. Normalized confidential/non-aggregatable field is rejected client-side by descriptor validation
    const confidentialRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            field: 'state.phone',
            alias: 'badConf',
          },
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(confidentialRes.ok).toBe(false);
    expect(confidentialRes.code).toBe('validation_failed');
    expect(String(confidentialRes.message)).toContain('cannot be aggregated');
    expect(postCount).toBe(0);

    // 6. Normalized unknown field still gets enriched with closest-field hint when backend rejects unknown-field
    const unknownFieldRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'numeric',
            function: 'sum',
            field: 'state.amnt',
            alias: 'total',
          },
        ],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(unknownFieldRes.ok).toBe(false);
    expect(unknownFieldRes.code).toBe('validation_failed');
    expect((unknownFieldRes.hints as string[]).join(' ')).toContain(
      'state.amount',
    );
    expect(postCount).toBe(1);
  });
});
