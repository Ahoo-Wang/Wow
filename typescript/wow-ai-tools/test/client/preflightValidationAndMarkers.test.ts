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
import { fieldLookupOf } from '@ahoo-wang/wow-client/spi';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import type { FieldDescriptor } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client.js';
import { validateAggregationAgainstDescriptor } from '../../src/client/aggregateValidation.js';
import {
  checkAggregatableField,
  isArrayField,
  supportsMissingKey,
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from '../../src/client/descriptorValidation.js';
import { enrichClientError } from '../../src/client/errorHints.js';
import { toolError } from '../../src/client/serviceRegistry.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

function buildPreflightDescriptor(): QueryModelDescriptor {
  return {
    ...TEST_DESCRIPTOR,
    fields: [
      ...TEST_DESCRIPTOR.fields,
      {
        path: 'state.images',
        types: ['string'],
        kind: 'array',
        nullable: false,
        project: true,
        filter: { operators: ['is-empty', 'is-null', 'exists', 'in'] },
        sort: { paged: false, cursor: false },
        aliases: [],
      },
      {
        path: 'state.departments',
        types: ['string'],
        kind: 'array',
        nullable: false,
        project: true,
        filter: { operators: ['eq', 'in', 'is-empty', 'contains-all'] },
        sort: { paged: false, cursor: false },
        aggregate: {
          groups: ['terms'],
          missingKey: false,
          functions: [],
          distinctCount: true,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
        aliases: [],
      },
      {
        path: 'state.scores',
        types: ['integer'],
        kind: 'array',
        nullable: false,
        project: false,
        filter: { operators: ['gt', 'is-empty'] },
        sort: { paged: false, cursor: false },
        aggregate: {
          groups: ['terms'],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
        aliases: [],
      },
      {
        path: 'state.mixedTag',
        types: ['string'],
        kind: 'union',
        nullable: true,
        project: true,
        filter: { operators: ['eq', 'in'] },
        sort: { paged: false, cursor: false },
        aggregate: {
          groups: ['terms'],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
        aliases: [],
      },
      {
        path: 'state.active',
        types: ['boolean'],
        kind: 'scalar',
        nullable: false,
        project: true,
        filter: { operators: ['eq'] },
        sort: { paged: true, cursor: false },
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
      {
        path: 'state.level',
        types: ['integer'],
        kind: 'scalar',
        nullable: true,
        project: true,
        filter: { operators: ['eq', 'gt'] },
        sort: { paged: true, cursor: false },
        aggregate: {
          groups: ['terms', 'histogram'],
          missingKey: false,
          functions: ['min', 'max'],
          distinctCount: true,
          percentile: false,
          any: true,
          firstLast: false,
          expressionInput: true,
          inMetricFilter: true,
        },
        aliases: [],
      },
      {
        path: 'state.children',
        types: ['object'],
        kind: 'object',
        nullable: false,
        project: true,
        filter: { operators: ['is-empty', 'exists'] },
        sort: { paged: false, cursor: false },
        aliases: [],
      },
      {
        path: 'state.children.level',
        scope: 'state.children',
        types: ['integer'],
        kind: 'scalar',
        nullable: true,
        project: false,
        filter: { operators: ['eq', 'gt'] },
        sort: { paged: false, cursor: false },
        aggregate: {
          groups: ['terms', 'histogram'],
          missingKey: false,
          functions: ['min', 'max'],
          distinctCount: true,
          percentile: false,
          any: true,
          firstLast: false,
          expressionInput: true,
          inMetricFilter: true,
        },
        aliases: [],
      },
      {
        path: 'state.children.tags',
        scope: 'state.children',
        types: ['string'],
        kind: 'array',
        nullable: false,
        project: false,
        filter: { operators: ['is-empty', 'in'] },
        sort: { paged: false, cursor: false },
        aggregate: {
          groups: ['terms'],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
        aliases: [],
      },
    ],
    elements: [
      ...TEST_DESCRIPTOR.elements,
      { path: 'state.children', filter: true, aggregate: true },
    ],
  };
}

describe('catalog_discover(model_descriptor) compact capability markers', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('surfaces array: true for array/collection fields and projectable: false only for non-projectable fields', async () => {
    const descriptor = buildPreflightDescriptor();
    stubFetch(req => {
      if (req.url.endsWith('/crm/customer/snapshot/query')) {
        return jsonResponse(descriptor);
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
      includeCatalogTool: true,
    });
    const discover = tools.find(t => t.name === 'catalog_discover')!;
    const signal = new AbortController().signal;

    const result = (await discover.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'crm', name: 'customer' },
      },
      { signal },
    )) as Record<string, unknown>;

    expect(result.ok).toBe(true);
    const fields = result.fields as Record<string, unknown>[];
    const byPath = new Map(fields.map(f => [f.path as string, f]));

    // Scalar projectable field omits both array and projectable markers (saves tokens)
    const nameField = byPath.get('state.name')!;
    expect('array' in nameField).toBe(false);
    expect('projectable' in nameField).toBe(false);
    expect('project' in nameField).toBe(false);

    // Array projectable fields surface array: true and omit projectable
    const imagesField = byPath.get('state.images')!;
    expect(imagesField.array).toBe(true);
    expect('projectable' in imagesField).toBe(false);

    const deptField = byPath.get('state.departments')!;
    expect(deptField.array).toBe(true);
    expect('projectable' in deptField).toBe(false);

    // Element-declared array field (even with non-array kind) surfaces array: true
    const childrenField = byPath.get('state.children')!;
    expect(childrenField.array).toBe(true);
    expect('projectable' in childrenField).toBe(false);

    // Union field with inMetricFilter: false surfaces array: true
    const mixedField = byPath.get('state.mixedTag')!;
    expect(mixedField.array).toBe(true);

    // Non-projectable scalar field surfaces projectable: false and omits array
    const unprojField = byPath.get('state.unprojectable')!;
    expect(unprojField.projectable).toBe(false);
    expect('array' in unprojField).toBe(false);

    // Non-projectable array field surfaces both array: true and projectable: false
    const scoresField = byPath.get('state.scores')!;
    expect(scoresField.array).toBe(true);
    expect(scoresField.projectable).toBe(false);

    // Nested element non-projectable scalar field
    const childLevelField = byPath.get('state.children.level')!;
    expect(childLevelField.projectable).toBe(false);
    expect('array' in childLevelField).toBe(false);
  });

  it('evaluates isArrayField and supportsMissingKey helpers accurately across field shapes', () => {
    const base: FieldDescriptor = {
      path: 'state.f',
      types: ['string'],
      kind: 'scalar',
      nullable: true,
      project: true,
      filter: { operators: ['eq'] },
      sort: { paged: false, cursor: false },
      aliases: [],
    };
    const elements = new Set(['state.elem']);

    expect(isArrayField(base, elements)).toBe(false);
    expect(isArrayField({ ...base, kind: 'array' }, elements)).toBe(true);
    expect(isArrayField({ ...base, path: 'state.elem' }, elements)).toBe(true);
    expect(
      isArrayField(
        {
          ...base,
          kind: 'union',
          aggregate: {
            groups: ['terms'],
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
        elements,
      ),
    ).toBe(true);

    expect(supportsMissingKey(base, elements)).toBe(true);
    expect(supportsMissingKey({ ...base, kind: 'array' }, elements)).toBe(
      false,
    );
    expect(supportsMissingKey({ ...base, types: ['integer'] }, elements)).toBe(
      false,
    );
    expect(
      supportsMissingKey({ ...base, types: ['string', 'integer'] }, elements),
    ).toBe(false);
    expect(
      supportsMissingKey(
        {
          ...base,
          aggregate: {
            groups: ['terms'],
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
        elements,
      ),
    ).toBe(false);
  });
});

describe('wow_aggregate preflight & server ProblemDetails: missing-key-requires-string & metric-filter-array-field', () => {
  afterEach(() => vi.unstubAllGlobals());

  const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

  it('enriches server metric-filter-array-field ProblemDetails end-to-end on wow_aggregate', async () => {
    const descriptor = buildPreflightDescriptor();
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.query.invalid',
            title: 'Invalid query',
            status: 400,
            detail: 'Metric filter cannot reference array field state.images.',
            code: 'wow.query.invalid',
            violations: [
              { path: 'state.images', code: 'metric-filter-array-field' },
            ],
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
    const res = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'cnt',
            filter: { op: 'not-empty', field: 'state.images' },
          },
        ],
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(res.ok).toBe(false);
    expect(res.code).toBe('validation_failed');
    expect((res.hints as string[]).join(' ')).toContain('scalar predicates');
  });

  it('gracefully strips groupBy[].missingKey on non-string or array fields without mutating caller input and appends warnings', async () => {
    const descriptor = buildPreflightDescriptor();
    const postedBodies: Record<string, unknown>[] = [];
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        postedBodies.push(req.body as Record<string, unknown>);
        return jsonResponse({ rows: [{ lvl: 1, cnt: 3 }] });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const signal = new AbortController().signal;

    // 1. Root-scoped valid string + root-scoped boolean + root date-histogram + element-scoped integer
    const callerGroupBy: ToolJsonObject[] = [
      {
        type: 'terms',
        field: 'state.name',
        scope: 'root',
        alias: 'customerName',
        missingKey: '(none)',
      },
      {
        type: 'terms',
        field: 'state.active',
        scope: 'root',
        alias: 'isActive',
        missingKey: 'FALSE',
      },
      {
        type: 'date-histogram',
        field: 'state.createdAt',
        scope: 'root',
        unit: 'day',
        alias: 'day',
      },
      { type: 'terms', field: 'level', alias: 'lvl', missingKey: 'UNKNOWN' },
    ];
    const snapshotBefore = structuredClone(callerGroupBy);

    const res = (await agg.execute(
      {
        target,
        elements: [{ path: 'state.children' }],
        groupBy: callerGroupBy,
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;

    expect(res.ok).toBe(true);
    // Caller input was NOT mutated
    expect(callerGroupBy).toEqual(snapshotBefore);

    // Server received preserved missingKey on index 0, stripped missingKey on index 1 & 3
    expect(postedBodies).toHaveLength(1);
    const sentGroups = postedBodies[0].groupBy as Record<string, unknown>[];
    expect(sentGroups[0].missingKey).toBe('(none)');
    expect(sentGroups[1]).not.toHaveProperty('missingKey');
    expect(sentGroups[3]).not.toHaveProperty('missingKey');

    // Visual suggestion also omits stripped missingKey
    const suggestedGroups = (
      (res.visualSuggestion as Record<string, unknown>)
        .suggestedAnalysisConfig as Record<string, unknown>
    ).groups as Record<string, unknown>[];
    expect(suggestedGroups[0].missingKey).toBe('(none)');
    expect(suggestedGroups[1]).not.toHaveProperty('missingKey');
    expect(suggestedGroups[3]).not.toHaveProperty('missingKey');

    // Gentle warnings explain each ignored missingKey
    const warnings = res.warnings as string[];
    expect(warnings).toContain(
      'Ignored groupBy[1].missingKey for field "state.active": missingKey is only supported on single-valued string fields.',
    );
    expect(warnings).toContain(
      'Ignored groupBy[3].missingKey for field "level": missingKey is only supported on single-valued string fields.',
    );
    expect(warnings.some(w => w.includes('state.name'))).toBe(false);

    // 2. Array field (state.departments) strips missingKey with warning
    const arrRes = (await agg.execute(
      {
        target,
        groupBy: [
          {
            type: 'terms',
            field: 'state.departments',
            alias: 'dept',
            missingKey: 'NONE',
          },
        ],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(arrRes.ok).toBe(true);
    const arrSentGroups = postedBodies[1].groupBy as Record<string, unknown>[];
    expect(arrSentGroups[0]).not.toHaveProperty('missingKey');
    expect(arrRes.warnings).toEqual([
      'Ignored groupBy[0].missingKey for field "state.departments": missingKey is only supported on single-valued string fields.',
    ]);

    // 3. Valid single-valued string field preserves missingKey with NO warning
    const strRes = (await agg.execute(
      {
        target,
        groupBy: [
          {
            type: 'terms',
            field: 'state.name',
            alias: 'name',
            missingKey: 'N/A',
          },
        ],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(strRes.ok).toBe(true);
    expect(
      (postedBodies[2].groupBy as Record<string, unknown>[])[0].missingKey,
    ).toBe('N/A');
    expect(strRes.warnings).toBeUndefined();
  });
});

describe('wow_query server ProblemDetails: not-projectable enrichment', () => {
  afterEach(() => vi.unstubAllGlobals());

  const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

  it('enriches server not-projectable violations with parent/sibling projectable suggestions', async () => {
    const descriptor = buildPreflightDescriptor();
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.query.invalid',
            title: 'Invalid query',
            status: 400,
            detail: 'Field state.children.level cannot be projected.',
            code: 'wow.query.invalid',
            violations: [
              { path: 'state.children.level', code: 'not-projectable' },
            ],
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
    const query = tools.find(t => t.name === 'wow_query')!;
    const res = (await query.execute(
      {
        target,
        mode: 'list',
        projection: { include: ['state.children.level'] },
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(res.ok).toBe(false);
    expect(res.code).toBe('validation_failed');
    expect((res.hints as string[])[0]).toContain('state.children');
    expect((res.hints as string[])[0]).toContain('Projectable parent/sibling');
  });
});

describe('errorHints.ts backend 400 fallback hints', () => {
  it('provides crisp actionable hints for metric-filter-array-field, missing-key-requires-string, and not-projectable', () => {
    const metricArray = enrichClientError(
      toolError('validation_failed', 'Array field in metric filter', {
        details: {
          status: 400,
          violations: [
            { path: 'state.images', code: 'metric-filter-array-field' },
          ],
        },
      }),
    );
    expect(metricArray.hints?.[0]).toContain('scalar');
    expect(metricArray.hints?.[0]).toContain('array fields');

    const missingKey = enrichClientError(
      toolError('validation_failed', 'missingKey requires string', {
        details: {
          status: 400,
          violations: [
            {
              path: 'state.children.level',
              code: 'missing-key-requires-string',
            },
          ],
        },
      }),
    );
    expect(missingKey.hints?.[0]).toContain('missingKey');
    expect(missingKey.hints?.[0]).toContain('single-valued string');

    const notProj = enrichClientError(
      toolError('validation_failed', 'Field cannot be projected', {
        details: {
          status: 400,
          violations: [
            { path: 'state.unprojectable', code: 'not-projectable' },
          ],
        },
      }),
    );
    expect(notProj.hints?.[0]).toContain('projection');
    expect(notProj.hints?.[0]).toContain('model_descriptor');
  });
});

describe('sensitive-key preflight blocking and nested element masked scope', () => {
  afterEach(() => vi.unstubAllGlobals());

  const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

  function buildSensitiveAndNestedDescriptor(): QueryModelDescriptor {
    return {
      ...TEST_DESCRIPTOR,
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.apiKey',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: true,
          filter: { operators: ['eq', 'in'] },
          sort: { paged: true, cursor: false },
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
          path: 'state.orders',
          types: ['object'],
          kind: 'array',
          nullable: false,
          project: true,
          filter: { operators: ['exists'] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
        {
          path: 'state.orders.items',
          scope: 'state.orders',
          types: ['object'],
          kind: 'array',
          nullable: false,
          project: false,
          filter: { operators: ['exists'] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
        {
          path: 'state.orders.items.price',
          scope: 'state.orders.items',
          types: ['integer'],
          kind: 'scalar',
          nullable: false,
          project: false,
          filter: { operators: ['eq', 'gt'] },
          sort: { paged: false, cursor: false },
          aggregate: {
            groups: ['terms'],
            missingKey: false,
            functions: ['sum'],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: true,
            inMetricFilter: true,
          },
          aliases: [],
        },
      ],
      elements: [
        ...TEST_DESCRIPTOR.elements,
        { path: 'state.orders', filter: true, aggregate: true },
        { path: 'state.orders.items', filter: true, aggregate: true },
      ],
      access: {
        scoped: true,
        maskedColumns: ['state.orders.items'],
      },
    };
  }

  it('blocks filter, search, sort, projection.include, groupBy, and metrics on isSensitiveKey fields', async () => {
    const descriptor = buildSensitiveAndNestedDescriptor();
    const postSpy = vi.fn();
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      postSpy(req.body);
      return jsonResponse({ list: [], rows: [] });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const query = tools.find(t => t.name === 'wow_query')!;
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const signal = new AbortController().signal;

    const filterRes = (await query.execute(
      {
        target,
        mode: 'list',
        filter: { op: 'eq', field: 'state.apiKey', value: 'sk-123' },
      },
      { signal },
    )) as ToolJsonObject;
    expect(filterRes.ok).toBe(false);
    expect(filterRes.code).toBe('validation_failed');

    const searchRes = (await query.execute(
      {
        target,
        mode: 'list',
        filter: { op: 'search', fields: ['state.apiKey'], value: 'sk' },
      },
      { signal },
    )) as ToolJsonObject;
    expect(searchRes.ok).toBe(false);
    expect(searchRes.code).toBe('validation_failed');

    const sortRes = (await query.execute(
      {
        target,
        mode: 'list',
        sort: [{ field: 'state.apiKey', direction: 'asc' }],
      },
      { signal },
    )) as ToolJsonObject;
    expect(sortRes.ok).toBe(false);
    expect(sortRes.code).toBe('validation_failed');

    const groupRes = (await agg.execute(
      {
        target,
        groupBy: [{ type: 'terms', field: 'state.apiKey', alias: 'k' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as ToolJsonObject;
    expect(groupRes.ok).toBe(false);
    expect(groupRes.code).toBe('validation_failed');

    expect(postSpy).not.toHaveBeenCalled();
  });

  it('blocks nested elements scopes when the joined element path is masked by FieldLookup.isMasked', async () => {
    const descriptor = buildSensitiveAndNestedDescriptor();
    const postSpy = vi.fn();
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      postSpy(req.body);
      return jsonResponse({ rows: [] });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const signal = new AbortController().signal;

    const nestedMasked = (await agg.execute(
      {
        target,
        elements: [{ path: 'state.orders' }, { path: 'items' }],
        metrics: [{ type: 'count', alias: 'cnt' }],
      },
      { signal },
    )) as ToolJsonObject;
    expect(nestedMasked.ok).toBe(false);
    expect(nestedMasked.code).toBe('validation_failed');
    expect(postSpy).not.toHaveBeenCalled();
  });

  it('strips isSensitiveKey fields from projection.include and refuses one of nothing else', async () => {
    const sent: ToolJsonObject[] = [];
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(buildSensitiveAndNestedDescriptor());
      }
      sent.push(
        (typeof req.body === 'string'
          ? JSON.parse(req.body)
          : req.body) as ToolJsonObject,
      );
      return jsonResponse({ list: [], limited: false });
    });
    const query = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(t => t.name === 'wow_query')!;
    const ask = async (include: string[]) =>
      (await query.execute(
        { target, mode: 'list', projection: { include } },
        { signal: new AbortController().signal },
      )) as ToolJsonObject;

    const shown = TEST_DESCRIPTOR.fields.find(
      f => f.project && f.sensitivity === undefined,
    )!.path;
    expect(await ask([shown, 'state.apiKey'])).toMatchObject({ ok: true });
    expect(JSON.stringify(sent)).toContain(shown);
    expect(JSON.stringify(sent)).not.toContain('apiKey');

    const refused = await ask(['state.apiKey']);
    expect(refused).toMatchObject({ ok: false, code: 'validation_failed' });
    // Neither what it suggests instead names it.
    expect(JSON.stringify([refused.hints, refused.details])).not.toContain(
      'apiKey',
    );
    expect(sent).toHaveLength(1);
  });

  it('refuses a search that names no field where any field is an isSensitiveKey one, declared or under a dynamic key', () => {
    const plain = {
      ...TEST_DESCRIPTOR,
      fields: TEST_DESCRIPTOR.fields.filter(f => f.sensitivity === undefined),
      dynamic: [],
      access: undefined,
    } as unknown as QueryModelDescriptor;
    const issuesOf = (descriptor: QueryModelDescriptor) =>
      validateFilterExpression(
        { op: 'search', value: 'sk' },
        descriptor,
        fieldLookupOf(descriptor),
      );
    expect(issuesOf(plain)).toEqual([]);
    const apiKey = buildSensitiveAndNestedDescriptor().fields.find(
      f => f.path === 'state.apiKey',
    )!;
    const declared = { ...plain, fields: [...plain.fields, apiKey] };
    const dynamic = {
      ...plain,
      dynamic: [{ ...apiKey, pattern: 'state.credentials.{key}' }],
    } as unknown as QueryModelDescriptor;
    for (const descriptor of [declared, dynamic])
      expect(issuesOf(descriptor)).toEqual([
        expect.stringContaining('Model-wide search is unavailable'),
      ]);
  });

  it('judges a field by the names of the lists around it, and one the descriptor does not declare by its own', () => {
    const descriptor = buildSensitiveAndNestedDescriptor();
    const lookup = fieldLookupOf(descriptor);
    expect(checkAggregatableField('price', lookup, 'state.secrets')).toContain(
      'sensitive',
    );
    expect(checkAggregatableField('price', lookup, 'state.lines')).toBe(
      undefined,
    );
    expect(
      validateFilterExpression(
        { op: 'eq', field: 'state.dbPassword', value: 'x' },
        descriptor,
        lookup,
      ),
    ).toEqual([
      'Field "state.dbPassword" is sensitive and cannot be filtered.',
    ]);
    // An alias that is not named like the credential it stands for.
    const aliased = {
      ...descriptor,
      fields: descriptor.fields.map(f =>
        f.path === 'state.apiKey' ? { ...f, aliases: ['state.ref'] } : f,
      ),
    } as QueryModelDescriptor;
    const byAlias = fieldLookupOf(aliased);
    expect(checkAggregatableField('state.ref', byAlias)).toContain('sensitive');
    expect(
      validateFilterExpression(
        { op: 'eq', field: 'state.ref', value: 'x' },
        aliased,
        byAlias,
      ),
    ).toEqual(['Field "state.ref" is sensitive and cannot be filtered.']);
    expect(
      validateSortList(
        [{ field: 'state.ref', direction: 'asc' }],
        aliased,
        byAlias,
      ),
    ).toMatchObject({ ok: false });
    expect(
      validateProjection({ include: ['state.name', 'state.ref'] }, byAlias),
    ).toEqual({ ok: true, projection: { include: ['state.name'] } });
    // An undeclared child under an aliased sensitive parent object is blocked too.
    expect(checkAggregatableField('state.ref.other', byAlias)).toContain(
      'sensitive',
    );
    expect(
      validateFilterExpression(
        { op: 'eq', field: 'state.ref.other', value: 'x' },
        aliased,
        byAlias,
      ),
    ).toEqual(['Field "state.ref.other" is sensitive and cannot be filtered.']);
    expect(
      validateSortList(
        [{ field: 'state.ref.other', direction: 'asc' }],
        aliased,
        byAlias,
      ),
    ).toMatchObject({ ok: false });
    expect(
      validateProjection(
        { include: ['state.name', 'state.ref.other'] },
        byAlias,
      ),
    ).toEqual({ ok: true, projection: { include: ['state.name'] } });
    // A list named like a credential is not counted either.
    expect(
      validateAggregationAgainstDescriptor(
        {
          elements: [{ path: 'state.orders' }, { path: 'tokens' }],
          metrics: [{ type: 'count', alias: 'cnt' }],
        } as never,
        descriptor,
        lookup,
      ),
    ).toEqual(['Field "tokens" is sensitive and cannot be aggregated.']);
  });
});
