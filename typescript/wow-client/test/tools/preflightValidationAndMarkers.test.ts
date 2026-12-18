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
import type { QueryModelDescriptor } from '../../src/dsl/descriptor.js';
import type { FieldDescriptor } from '../../src/dsl/fieldDescriptor.js';
import type { ToolJsonObject } from '../../src/dsl/toolContract.js';
import { createWowClientTools } from '../../src/tools.js';
import {
  buildFieldLookup,
  isArrayField,
  supportsMissingKey,
  validateProjection,
} from '../../src/tools/descriptorValidation.js';
import { enrichClientError } from '../../src/tools/errorHints.js';
import { toolError } from '../../src/tools/serviceRegistry.js';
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

describe('wow_aggregate preflight: metric-filter-array-field & missing-key-requires-string', () => {
  afterEach(() => vi.unstubAllGlobals());

  const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

  it('rejects array/collection fields inside metrics[].filter client-side before HTTP POST', async () => {
    const descriptor = buildPreflightDescriptor();
    const { requests } = stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        return jsonResponse({ rows: [{ cnt: 5 }] });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const agg = tools.find(t => t.name === 'wow_aggregate')!;
    const signal = new AbortController().signal;

    // 1. Direct array field predicate in metric.filter
    const directRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'withImages',
            filter: { op: 'is-empty', field: 'state.images' },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(directRes.ok).toBe(false);
    expect(directRes.code).toBe('validation_failed');
    expect(directRes.message as string).toContain('state.images');
    expect((directRes.hints as string[])[0]).toContain('element-match');
    expect((directRes.hints as string[])[0]).toContain('scalar');

    // 2. Nested inside logical operand (nor -> and -> array field)
    const nestedRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'hasImages',
            filter: {
              op: 'and',
              operands: [
                { op: 'eq', field: 'state.status', value: 'ACTIVE' },
                {
                  op: 'nor',
                  operands: [{ op: 'is-empty', field: 'state.images' }],
                },
              ],
            },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(nestedRes.ok).toBe(false);
    expect(nestedRes.code).toBe('validation_failed');
    expect(nestedRes.message as string).toContain('state.images');

    // 3. Array field inside expression filter in metric.filter
    const exprRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'highScores',
            filter: {
              op: 'expression',
              expression: { type: 'field', field: 'state.scores' },
              comparison: 'gt',
              value: 10,
            },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(exprRes.ok).toBe(false);
    expect(exprRes.code).toBe('validation_failed');
    expect(exprRes.message as string).toContain('state.scores');

    // 4. Union field with inMetricFilter: false
    const unionRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'mixed',
            filter: { op: 'eq', field: 'state.mixedTag', value: 'vip' },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(unionRes.ok).toBe(false);
    expect(unionRes.code).toBe('validation_failed');
    expect(unionRes.message as string).toContain('state.mixedTag');

    // 5. Nested array field inside active elements[]
    const elemArrRes = (await agg.execute(
      {
        target,
        elements: [{ path: 'state.children' }],
        metrics: [
          {
            type: 'count',
            alias: 'taggedChildren',
            filter: { op: 'is-empty', field: 'tags' },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(elemArrRes.ok).toBe(false);
    expect(elemArrRes.code).toBe('validation_failed');
    expect(elemArrRes.message as string).toContain('tags');

    // 6. element-match and search inside metric.filter are rejected client-side
    const emRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'em',
            filter: {
              op: 'element-match',
              field: 'state.items',
              predicate: { op: 'eq', field: 'sku', value: 'A1' },
            },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(emRes.ok).toBe(false);
    expect(emRes.code).toBe('validation_failed');
    expect(emRes.message as string).toContain('element-match');

    const searchRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'srch',
            filter: { op: 'search', query: 'acme' },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(searchRes.ok).toBe(false);
    expect(searchRes.code).toBe('validation_failed');
    expect(searchRes.message as string).toContain('search');

    // None of the rejected calls issued a POST request!
    expect(requests.filter(r => r.method === 'POST')).toHaveLength(0);

    // 7. Scalar field + root metadata filters inside metric.filter succeed
    const validRes = (await agg.execute(
      {
        target,
        metrics: [
          {
            type: 'count',
            alias: 'cnt',
            filter: {
              op: 'and',
              operands: [
                { op: 'eq', field: 'state.status', value: 'ACTIVE' },
                { op: 'id', value: 'c-1' },
                { op: 'ids', values: ['c-1', 'c-2'] },
                { op: 'deletion', state: 'active' },
              ],
            },
          },
        ],
      },
      { signal },
    )) as Record<string, unknown>;
    expect(validRes.ok).toBe(true);
    expect(requests.filter(r => r.method === 'POST')).toHaveLength(1);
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

describe('wow_query preflight: not-projectable on include and exclude', () => {
  afterEach(() => vi.unstubAllGlobals());

  const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

  it('rejects non-projectable fields in projection.include and projection.exclude before HTTP POST with parent/sibling suggestions', async () => {
    const descriptor = buildPreflightDescriptor();
    const { requests } = stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(descriptor);
      }
      if (req.method === 'POST' && req.url.endsWith('/query')) {
        return jsonResponse({ list: [], limited: false });
      }
      return new Response(null, { status: 404 });
    });

    const tools = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    });
    const query = tools.find(t => t.name === 'wow_query')!;
    const signal = new AbortController().signal;

    // 1. Nested non-projectable field in include -> suggests projectable parent "state.children"
    const incRes = (await query.execute(
      {
        target,
        mode: 'list',
        projection: { include: ['state.children.level'] },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(incRes.ok).toBe(false);
    expect(incRes.code).toBe('validation_failed');
    expect(incRes.message as string).toContain('state.children.level');
    expect(
      (incRes.details as Record<string, unknown>).nonProjectableFields,
    ).toEqual(['state.children.level']);
    expect((incRes.hints as string[])[0]).toContain('state.children.level');
    expect((incRes.hints as string[])[0]).toContain('omit "projection"');
    expect((incRes.hints as string[])[0]).toContain(
      'Projectable parent/sibling fields: state.children',
    );

    // 2. Non-projectable field in exclude -> rejected client-side
    const excRes = (await query.execute(
      {
        target,
        mode: 'list',
        projection: { exclude: ['state.unprojectable'] },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(excRes.ok).toBe(false);
    expect(excRes.code).toBe('validation_failed');
    expect(excRes.message as string).toContain('state.unprojectable');
    expect(
      (excRes.details as Record<string, unknown>).nonProjectableFields,
    ).toEqual(['state.unprojectable']);
    expect((excRes.hints as string[])[0]).toContain('state.unprojectable');

    // 3. Duplicate non-projectable across include & exclude is deduplicated
    const lookup = buildFieldLookup(descriptor);
    const dupCheck = validateProjection(
      {
        include: ['state.children.level'],
        exclude: ['state.children.level', 'state.unprojectable'],
      },
      lookup,
    );
    expect(dupCheck.ok).toBe(false);
    if (!dupCheck.ok) {
      expect(dupCheck.nonProjectableFields).toEqual([
        'state.children.level',
        'state.unprojectable',
      ]);
    }

    // No POST calls were made for any rejected projection
    expect(requests.filter(r => r.method === 'POST')).toHaveLength(0);

    // 4. Projectable field in exclude succeeds
    const validExc = (await query.execute(
      {
        target,
        mode: 'list',
        projection: { exclude: ['state.name'] },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(validExc.ok).toBe(true);
    expect(requests.filter(r => r.method === 'POST')).toHaveLength(1);
  });

  it('handles non-projectable rejection cleanly when model has zero projectable fields', async () => {
    const noProjDescriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        {
          path: 'state.blob',
          types: ['string'],
          kind: 'scalar',
          nullable: true,
          project: false,
          filter: { operators: ['eq'] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
      ],
    };
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        return jsonResponse(noProjDescriptor);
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
        projection: { include: ['state.blob'] },
      },
      { signal: new AbortController().signal },
    )) as Record<string, unknown>;
    expect(res.ok).toBe(false);
    expect(res.code).toBe('validation_failed');
    expect((res.hints as string[])[0]).toBe(
      'Field(s) state.blob do not support projection; omit "projection" or select projectable parent/sibling fields instead.',
    );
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
