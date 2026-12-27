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
import { fieldLookupOf } from '@ahoo-wang/wow-client/spi';
import type {
  ToolJsonObject,
  ToolSchemaObject,
} from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client/index.js';
import {
  buildEffectiveConfidentialPaths,
  validateAggregationInputs,
} from '../../src/client/aggregateValidation.js';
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

  it('rejects malformed entries on elements[], groupBy[], and metrics[] client-side without issuing aggregate HTTP requests', async () => {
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

    // 1. Non-object / blank path in elements[]
    const blankElem = validateAggregationInputs(
      [{ path: '   ' }, 'not-an-object'],
      undefined,
      [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
    );
    expect(blankElem.ok).toBe(false);
    if (!blankElem.ok) {
      expect(blankElem.issues).toHaveLength(2);
      expect(blankElem.hints[0]).toContain('elements');
    }

    // 2. Non-object / missing type on groupBy[]
    const badGroup = (await agg.execute(
      {
        target,
        groupBy: [{ alias: 'g1' }, 'bad-group'],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(badGroup.ok).toBe(false);
    expect(badGroup.code).toBe('validation_failed');
    expect(String(badGroup.message)).toContain('groupBy[0]');

    // 3. Missing alias / non-object on metrics[]
    const badMetric = (await agg.execute(
      {
        target,
        metrics: [{ type: AggregationMetricType.COUNT }, null],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(badMetric.ok).toBe(false);
    expect(badMetric.code).toBe('validation_failed');
    expect(String(badMetric.message)).toContain('alias');

    // Zero aggregate POST requests!
    expect(postCount).toBe(0);
  });
});

describe('#9663 #3b: wow_aggregate redacts aliased sensitive/masked/derived fields in returned rows', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('maps group, metric, expression, orderBy, element-scoped, and derived aliases to source sensitivity, and wow_aggregate refuses each source named like a credential', async () => {
    const descriptor = makeOrderDescriptor();
    const lookup = fieldLookupOf(descriptor);
    const post = vi.fn();
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      post(req.body);
      return jsonResponse({ rows: [] });
    });
    /** The aliases of `query` whose values would be redacted. */
    const redacted = (query: AggregationQuery) => {
      const confidential = confidentialPathsOf(descriptor);
      return [
        ...buildEffectiveConfidentialPaths(query, confidential, lookup),
      ].filter(path => !confidential.has(path));
    };

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    // 1. Sensitive-named fields aliased as benign g0 / g_expr / m_any / m_edge / m_num / m_derived / m_win
    const byCredentials = {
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
    } as unknown as AggregationQuery;
    expect(redacted(byCredentials)).toEqual([
      'g0',
      'g_expr',
      'm_any',
      'm_edge',
      'm_num',
      'm_derived',
      'm_win',
    ]);
    const res = (await agg.execute(
      { target, ...(byCredentials as unknown as ToolJsonObject) },
      createCallContext(),
    )) as ToolJsonObject;
    expect(res).toMatchObject({
      ok: false,
      code: 'validation_failed',
      details: {
        // The group and metric on each: apiKey thrice, secretScore twice.
        issues: [
          'Field "state.apiKey" is sensitive and cannot be aggregated.',
          'Field "state.secretScore" is sensitive and cannot be aggregated.',
          'Field "state.apiKey" is sensitive and cannot be aggregated.',
          'Field "state.apiKey" is sensitive and cannot be aggregated.',
          'Field "state.secretScore" is sensitive and cannot be aggregated.',
        ],
      },
    });
    // The fields it suggests instead name none that it would refuse.
    expect(String(res.hints)).toContain('state.amount');
    expect(String(res.hints)).not.toMatch(/apiKey|secretScore|secretToken/);

    // 2. Element-scoped sensitive field vs root-scoped safe field
    const byElement = {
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
    } as unknown as AggregationQuery;
    expect(redacted(byElement)).toEqual(['g_el']);
    const elRes = (await agg.execute(
      { target, ...(byElement as unknown as ToolJsonObject) },
      createCallContext(),
    )) as ToolJsonObject;
    expect(elRes).toMatchObject({
      ok: false,
      message: 'Field "secretToken" is sensitive and cannot be aggregated.',
    });
    expect(post).not.toHaveBeenCalled();
  });

  it('buildEffectiveConfidentialPaths covers descriptor maskedColumns, confidential canonical paths via alias, and scoped confidential paths', () => {
    const descriptor = makeOrderDescriptor({
      access: {
        scoped: false,
        maskedColumns: ['state.status'],
      },
    });
    const lookup = fieldLookupOf(descriptor);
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
    // Its field may be aggregated; its alias is named like a credential.
    const originalSecretMetric = {
      type: 'numeric',
      function: 'sum',
      field: 'state.amount',
      alias: 'secretTotal',
    };
    const originalMetrics = [
      originalMetric,
      { type: 'count', alias: 'cnt' },
      originalSecretMetric,
    ];
    const originalArgs = {
      target,
      groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
      metrics: originalMetrics,
      sort: [{ field: 'total', direction: 'desc' }],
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
      expression: { type: 'field', field: 'state.amount' },
      alias: 'secretTotal',
    });

    // Downstream redaction still protected the alias
    const rows = res.rows as ToolJsonObject[];
    expect(rows[0].total).toBe('120');
    expect(rows[0].secretTotal).toBe(REDACTED_VALUE);

    // Normalization warnings merged cleanly alongside limit + redaction warnings
    const warnings = res.warnings as string[];
    expect(warnings).toContain(
      'Normalized metrics[0] (type "numeric"): moved top-level "field" ("state.amount") to expression: { type: "field", field: "state.amount" }. Prefer the expression form directly.',
    );
    expect(warnings).toContain(
      'Normalized metrics[2] (type "numeric"): moved top-level "field" ("state.amount") to expression: { type: "field", field: "state.amount" }. Prefer the expression form directly.',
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
  });

  it('preserves strict validation for conflicting expression+field, blank/non-string field, confidential fields, and server unknown-field hints', async () => {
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
      'cannot specify both "expression" and top-level "field"',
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
      if (typeof badField === 'string') {
        expect(String(badRes.message)).toContain('non-empty string field path');
      } else {
        expect(String(badRes.message)).toContain('metrics[0].field');
      }
    }

    // 3. Normalized confidential/non-aggregatable field is rejected client-side by descriptor validation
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

    // 4. Normalized unknown field gets enriched with closest-field hint when backend rejects unknown-field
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

describe('wow_aggregate truncation and limit warnings (#10796)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  function setupAggregate(
    rows: readonly Record<string, unknown>[],
    options?: { maxOutputBytes?: number },
  ) {
    const descriptor = makeOrderDescriptor();
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        return jsonResponse({ rows });
      }
      return new Response(null, { status: 404 });
    });
    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      ...(options?.maxOutputBytes !== undefined
        ? { maxOutputBytes: options.maxOutputBytes }
        : {}),
    });
    return tools.find(t => t.name === 'wow_aggregate')!;
  }

  const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

  it('does not mark an unsorted aggregation returning exactly limit rows as truncated (default limit 50 and explicit limit)', async () => {
    const fiftyRows = Array.from({ length: 50 }, (_, i) => ({
      status: `S${i}`,
      cnt: i + 1,
    }));
    const aggDefault = setupAggregate(fiftyRows);
    const defaultRes = (await aggDefault.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(defaultRes.ok).toBe(true);
    expect(defaultRes.rowCount).toBe(50);
    expect(defaultRes.truncated).toBe(false);
    expect(defaultRes.warnings).toBeUndefined();

    const aggExplicit = setupAggregate([{ status: 'PAID', cnt: 3 }]);
    const explicitRes = (await aggExplicit.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
        limit: 1,
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(explicitRes.ok).toBe(true);
    expect(explicitRes.rowCount).toBe(1);
    expect(explicitRes.truncated).toBe(false);
    expect(explicitRes.warnings).toBeUndefined();
  });

  it('marks a sorted aggregation returning limit rows as truncated and advises raising limit without advising sort', async () => {
    const agg = setupAggregate([
      { status: 'PAID', cnt: 10 },
      { status: 'NEW', cnt: 5 },
    ]);
    const res = (await agg.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
        sort: [{ field: 'cnt', direction: 'desc' }],
        limit: 2,
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(res.ok).toBe(true);
    expect(res.truncated).toBe(true);
    const warnings = res.warnings as string[];
    expect(warnings).toHaveLength(1);
    expect(warnings[0]).toContain(
      'Result reached limit (2); additional groups may exist. Raise limit',
    );
    expect(warnings[0]).not.toMatch(/add sort/i);
  });

  it('does not mark a sorted aggregation with fewer than limit rows as truncated', async () => {
    const agg = setupAggregate([{ status: 'PAID', cnt: 10 }]);
    const res = (await agg.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
        sort: [{ field: 'cnt', direction: 'desc' }],
        limit: 5,
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(res.ok).toBe(true);
    expect(res.truncated).toBe(false);
    expect(res.warnings).toBeUndefined();
  });

  it('still marks an unsorted aggregation truncated when byte-budget truncation fires', async () => {
    const wideRows = Array.from({ length: 10 }, (_, i) => ({
      status: `${'X'.repeat(80)}-${i}`,
      cnt: i,
    }));
    const agg = setupAggregate(wideRows, { maxOutputBytes: 400 });
    const res = (await agg.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.status', alias: 'status' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
        limit: 50,
      },
      createCallContext(),
    )) as ToolJsonObject;
    expect(res.ok).toBe(true);
    expect(res.outputTruncated).toBe(true);
    expect(res.truncated).toBe(true);
    expect((res.warnings as string[])[0]).toContain('response byte budget');
  });
});
