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

import {
  AggregationGroupType,
  AggregationMetricType,
  fieldLookupOf,
  FilterOperator,
  QueryValueKind,
  QueryValueTypes,
  SensitivityLevel,
  SortDirection,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  buildEffectiveConfidentialPaths,
  normalizeGroupByMissingKeys,
  validateAggregationAgainstDescriptor,
} from '../../src/client/aggregateValidation.js';
import {
  checkAggregatableField,
  sampleFilterableFields,
  sampleProjectableFields,
  sampleSortableFields,
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from '../../src/client/descriptorValidation.js';
import { enrichClientError } from '../../src/client/errorHints.js';
import {
  isConfidentialSensitivity,
  isScopedMasked,
  isSensitivityAggregatable,
  isSensitivityAggregationFilterable,
  isSensitivityComparable,
  resolveScopedField,
} from '../../src/client/fieldLookup.js';
import { resolveManifestSchema } from '../../src/client/manifestSchema.js';
import {
  confidentialPathsOf,
  readableMetrics,
} from '../../src/client/redact.js';
import {
  elementScopesOf,
  innerElementScope,
} from '../../src/core/elementScope.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';
import { result, serve, signal, toolsOf } from './toolServer.js';

function field(
  path: string,
  overrides: Partial<FieldDescriptor> = {},
): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    project: true,
    filter: { operators: [FilterOperator.EQ] },
    sort: { paged: true, cursor: false },
    aliases: [],
    ...overrides,
  };
}

function descriptorWith(
  overrides: Partial<QueryModelDescriptor>,
): QueryModelDescriptor {
  return {
    ...TEST_DESCRIPTOR,
    ...overrides,
  };
}

describe('fail-closed sensitivity rule (TB-2)', () => {
  const descriptor = descriptorWith({
    fields: [
      field('state.name', {
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: true,
          functions: [],
          distinctCount: true,
          percentile: false,
          any: true,
          firstLast: true,
          expressionInput: false,
          inMetricFilter: true,
        },
      }),
      field('state.phone', {
        sensitivity: { level: SensitivityLevel.DISPLAY, comparable: true },
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
      }),
      field('state.tierMasked', {
        sensitivity: {
          level: SensitivityLevel.DISPLAY,
          comparable: true,
          aggregatable: true,
          mask: 'partial',
        },
      }),
      field('state.sealedCode', {
        sensitivity: { level: 'sealed', comparable: true },
      }),
      field('state.regulatedNote', {
        sensitivity: { level: 'regulated', comparable: false },
      }),
      field('state.contact.phone', { aliases: ['state.tel'] }),
      field('state.items.card', {
        scope: 'state.items',
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
          aggregationFilterable: false,
        },
      }),
    ],
    access: {
      scoped: true,
      maskedColumns: ['state.contact'],
    },
    metrics: [
      {
        name: 'item_card_count',
        metric: {
          type: AggregationMetricType.COUNT,
          alias: 'n',
          filter: {
            op: FilterOperator.EQ,
            field: 'state.items.card',
            value: 'secret-val',
          },
        },
      },
    ],
  });

  const lookup = fieldLookupOf(descriptor);

  it('refuses unknown sensitivity levels in filter, search, sort, projection, and aggregation', () => {
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.sealedCode', value: 'x' },
        descriptor,
        lookup,
      ),
    ).toEqual([
      'Field "state.sealedCode" is protected (sealed) and cannot be filtered.',
    ]);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'x', fields: ['state.sealedCode'] },
        descriptor,
        lookup,
      ),
    ).toEqual([
      'Field "state.sealedCode" is protected (sealed) and cannot be searched.',
    ]);
    expect(
      validateSortList(
        [{ field: 'state.sealedCode', direction: SortDirection.ASC }],
        descriptor,
        lookup,
      ),
    ).toMatchObject({ ok: false });
    expect(
      validateProjection({ include: ['state.sealedCode'] }, lookup),
    ).toMatchObject({ ok: false });
    expect(checkAggregatableField('state.sealedCode', lookup)).toContain(
      'cannot be aggregated',
    );

    // Unnamed model-wide search (omitted or empty fields) is refused when the
    // model has a sealed/unknown-level field alone (without maskedColumns).
    const sealedOnlyDescriptor = descriptorWith({
      fields: [
        field('state.name'),
        field('state.sealedCode', {
          sensitivity: {
            level: 'sealed',
            comparable: true,
            aggregatable: true,
          },
        }),
      ],
      access: undefined,
    });
    const sealedOnlyLookup = fieldLookupOf(sealedOnlyDescriptor);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'Ada' },
        sealedOnlyDescriptor,
        sealedOnlyLookup,
      ),
    ).toEqual([
      'Model-wide search is unavailable because the model contains protected or masked fields; name searchable fields explicitly.',
    ]);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'Ada', fields: [] },
        sealedOnlyDescriptor,
        sealedOnlyLookup,
      ),
    ).toEqual([
      'Model-wide search is unavailable because the model contains protected or masked fields; name searchable fields explicitly.',
    ]);

    // Unnamed model-wide search is also refused when access.maskedColumns is
    // non-empty alone (with no sensitive fields at all).
    const maskedOnlyDescriptor = descriptorWith({
      fields: [field('state.name')],
      access: { scoped: true, maskedColumns: ['state.taxId'] },
    });
    const maskedOnlyLookup = fieldLookupOf(maskedOnlyDescriptor);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'Ada' },
        maskedOnlyDescriptor,
        maskedOnlyLookup,
      ),
    ).toEqual([
      'Model-wide search is unavailable because the model contains protected or masked fields; name searchable fields explicitly.',
    ]);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'Ada', fields: [] },
        maskedOnlyDescriptor,
        maskedOnlyLookup,
      ),
    ).toEqual([
      'Model-wide search is unavailable because the model contains protected or masked fields; name searchable fields explicitly.',
    ]);

    // A descriptor with an omitted sensitivity.level on { comparable: true, aggregatable: true }
    // also fails closed on predicates, filter, unnamed search, and aggregation (access: undefined).
    const omittedLevel = { comparable: true, aggregatable: true } as never;
    expect(isConfidentialSensitivity(omittedLevel)).toBe(true);
    expect(isSensitivityComparable(omittedLevel)).toBe(false);
    expect(isSensitivityAggregatable(omittedLevel)).toBe(false);
    const missingLevelDescriptor = descriptorWith({
      fields: [
        field('state.name'),
        field('state.opaque', { sensitivity: omittedLevel }),
      ],
      access: undefined,
    });
    const missingLevelLookup = fieldLookupOf(missingLevelDescriptor);
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.opaque', value: 'x' },
        missingLevelDescriptor,
        missingLevelLookup,
      ),
    ).toHaveLength(1);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'Ada' },
        missingLevelDescriptor,
        missingLevelLookup,
      ),
    ).toHaveLength(1);
    expect(
      checkAggregatableField('state.opaque', missingLevelLookup),
    ).toContain('cannot be aggregated');

    // Unnamed model-wide search is accepted when no described field is protected or masked.
    const openDescriptor = descriptorWith({
      fields: [field('state.name')],
      access: undefined,
    });
    const openLookup = fieldLookupOf(openDescriptor);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'Ada' },
        openDescriptor,
        openLookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        { op: FilterOperator.SEARCH, query: 'Ada', fields: [] },
        openDescriptor,
        openLookup,
      ),
    ).toEqual([]);
  });

  it('refuses aggregation unless aggregatable === true (omitted refuses)', () => {
    expect(checkAggregatableField('state.phone', lookup)).toContain(
      'cannot be aggregated',
    );
    expect(checkAggregatableField('state.tierMasked', lookup)).toBeUndefined();
    expect(checkAggregatableField('state.name', lookup)).toBeUndefined();
  });

  it('redacts unknown sensitivity levels, ancestor maskedColumns, and scoped element fields via fieldAt', () => {
    const confidential = confidentialPathsOf(descriptor);
    expect(confidential.has('state.sealedCode')).toBe(true);
    expect(confidential.has('state.regulatedNote')).toBe(true);
    expect(confidential.has('state.contact')).toBe(true);
    expect(confidential.has('state.contact.phone')).toBe(true);
    expect(confidential.has('state.tel')).toBe(true);
    expect(confidential.has('state.phone')).toBe(false);
    expect(confidential.has('state.items.card')).toBe(true);

    // Element-scoped sensitive field items.card is still withheld in metric conditions via fieldAt.
    const metrics = readableMetrics(descriptor);
    expect(JSON.stringify(metrics)).not.toContain('secret-val');
    expect(JSON.stringify(metrics)).toContain('"withheld":true');
  });

  it('excludes unknown sensitivity levels from sample field lists and not-projectable suggestions', () => {
    expect(sampleFilterableFields(descriptor)).not.toContain(
      'state.sealedCode',
    );
    expect(sampleSortableFields(descriptor, false)).not.toContain(
      'state.sealedCode',
    );
    expect(sampleProjectableFields(descriptor)).not.toContain(
      'state.sealedCode',
    );
    const enriched = enrichClientError(
      {
        ok: false,
        code: 'validation_failed',
        message: 'Field not projectable',
        details: {
          violations: [{ code: 'not-projectable', path: 'state.sealed' }],
        },
      },
      { descriptor },
    );
    expect(enriched.hints?.join(' ') ?? '').not.toContain('state.sealedCode');
  });
});

describe('FieldLookup dynamic patterns and enclosing prefix aliases (TB-5)', () => {
  const descriptor = descriptorWith({
    fields: [
      field('state.items', {
        kind: QueryValueKind.ARRAY,
        types: [QueryValueTypes.OBJECT],
        aliases: ['state.lines'],
      }),
      field('state.items.sku', {
        scope: 'state.items',
        aliases: ['state.items.code'],
      }),
      field('state.items.secret', {
        scope: 'state.items',
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
        },
      }),
      field('state.attributes', {
        kind: QueryValueKind.OBJECT,
        types: [QueryValueTypes.OBJECT],
        aliases: ['state.oldAttrs'],
      }),
      field('state.attributes.color', {
        types: [QueryValueTypes.STRING],
        filter: { operators: [FilterOperator.EQ] },
      }),
      field('state.contact', {
        kind: QueryValueKind.OBJECT,
        types: [QueryValueTypes.OBJECT],
        aliases: ['state.oldContact'],
      }),
      field('state.secretAttrs', {
        kind: QueryValueKind.OBJECT,
        types: [QueryValueTypes.OBJECT],
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
        },
      }),
    ],
    dynamic: [
      {
        pattern: 'state.attributes.{key}',
        types: [QueryValueTypes.INTEGER],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        filter: { operators: [] },
        sort: { paged: false, cursor: false },
        excludedKeys: [['color']],
      },
      {
        pattern: 'state.secretAttrs.{key}',
        types: [QueryValueTypes.STRING],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: false, cursor: false },
      },
      {
        pattern: 'state.matrix.{key}.cell.{key}',
        types: [QueryValueTypes.STRING],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: false, cursor: false },
        excludedKeys: [['reserved'], ['blocked']],
      },
    ],
    access: {
      scoped: false,
      maskedColumns: ['state.oldContact'],
    },
  });

  const lookup = fieldLookupOf(descriptor);

  it('resolves enclosing prefix aliases and chained aliases without leaking root fields into element scopes (L11)', () => {
    expect(resolveScopedField(lookup, 'secret', 'state.lines')?.path).toBe(
      'state.items.secret',
    );
    expect(resolveScopedField(lookup, 'code', 'state.lines')?.path).toBe(
      'state.items.sku',
    );
    expect(lookup.fieldAt('state.lines.code')?.path).toBe('state.items.sku');
    // Root field looked up inside an element scope returns undefined (never falls back to root)
    expect(
      resolveScopedField(lookup, 'state.attributes.color', 'state.items'),
    ).toBeUndefined();
    expect(
      lookup.resolve('state.attributes.color', 'state.items'),
    ).toBeUndefined();
  });

  it('resolves masked ancestor columns across aliases', () => {
    expect(lookup.isMasked('state.contact.phone')).toBe(true);
    expect(lookup.isMasked('state.oldContact.phone')).toBe(true);
    expect(isScopedMasked(lookup, 'phone', 'state.contact')).toBe(true);
  });

  it('matches dynamic {key} patterns while respecting per-slot excludedKeys and aliased prefixes', () => {
    // Declared excluded key resolves to its own FieldDescriptor (EQ filterable).
    const color = lookup.resolve('state.attributes.color');
    expect(color?.filter.operators).toEqual([FilterOperator.EQ]);

    // Non-excluded key resolves to dynamic pattern (non-filterable integer).
    const count = lookup.resolve('state.attributes.count');
    expect(count?.types).toEqual([QueryValueTypes.INTEGER]);
    expect(count?.filter.operators).toEqual([]);
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.attributes.count', value: 1 },
        descriptor,
        lookup,
      ),
    ).toEqual(['Field "state.attributes.count" does not support filtering.']);

    // Dynamic key reached via enclosing prefix alias.
    expect(lookup.resolve('state.oldAttrs.count')?.path).toBe(
      'state.attributes.count',
    );

    // Two-slot pattern respects per-slot excludedKeys independently.
    expect(lookup.resolve('state.matrix.reserved.cell.ok')).toBeUndefined();
    expect(lookup.resolve('state.matrix.ok.cell.blocked')).toBeUndefined();
    expect(lookup.resolve('state.matrix.blocked.cell.reserved')?.path).toBe(
      'state.matrix.blocked.cell.reserved',
    );

    // Non-string dynamic field strips missingKey.
    const { groupBy, warnings } = normalizeGroupByMissingKeys(
      [
        {
          type: AggregationGroupType.TERMS,
          field: 'state.attributes.count',
          alias: 'c',
          missingKey: 'NONE',
        },
      ],
      lookup,
      descriptor,
      undefined,
    );
    expect((groupBy as Record<string, unknown>[])[0]).not.toHaveProperty(
      'missingKey',
    );
    expect(warnings).toHaveLength(1);
  });

  it('inherits nearest declared ancestor sensitivity for dynamic keys', () => {
    const dynamicSecret = lookup.resolve('state.secretAttrs.token');
    expect(dynamicSecret?.sensitivity?.level).toBe(
      SensitivityLevel.CONFIDENTIAL,
    );
    expect(
      validateFilterExpression(
        {
          op: FilterOperator.EQ,
          field: 'state.secretAttrs.token',
          value: 'abc',
        },
        descriptor,
        lookup,
      ),
    ).toEqual([
      'Field "state.secretAttrs.token" is protected (confidential) and cannot be filtered.',
    ]);
    expect(checkAggregatableField('state.secretAttrs.token', lookup)).toContain(
      'cannot be aggregated',
    );
  });
});

describe('nested elements[] cumulative scope resolution (TB-3)', () => {
  const nestedDescriptor = descriptorWith({
    fields: [
      field('state.orders', {
        kind: QueryValueKind.ARRAY,
        types: [QueryValueTypes.OBJECT],
      }),
      field('state.orders.items', {
        scope: 'state.orders',
        kind: QueryValueKind.ARRAY,
        types: [QueryValueTypes.OBJECT],
      }),
      field('state.orders.items.secret', {
        scope: 'state.orders.items',
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
        },
      }),
      field('state.orders.items.qty', {
        scope: 'state.orders.items',
        types: [QueryValueTypes.INTEGER],
      }),
    ],
    elements: [
      { path: 'state.orders', filter: true, aggregate: true },
      { path: 'state.orders.items', filter: true, aggregate: true },
    ],
  });

  const lookup = fieldLookupOf(nestedDescriptor);

  it('computes cumulative scopes step by step', () => {
    const elements = [{ path: 'state.orders' }, { path: 'items' }];
    expect(elementScopesOf(elements)).toEqual([
      'state.orders',
      'state.orders.items',
    ]);
    expect(innerElementScope(elements)).toBe('state.orders.items');
  });

  it('validates nested element filters, metrics, and effective confidential aliases under cumulative scope', () => {
    const query = {
      elements: [
        { path: 'state.orders' },
        {
          path: 'items',
          filter: { op: FilterOperator.EQ, field: 'secret', value: 'x' },
        },
      ],
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'secret',
          alias: 's',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'n' }],
    } as const;

    const issues = validateAggregationAgainstDescriptor(
      query as never,
      nestedDescriptor,
      lookup,
    );
    expect(issues.some(i => i.includes('Field "secret" is protected'))).toBe(
      true,
    );

    const confidential = confidentialPathsOf(nestedDescriptor);
    const effective = buildEffectiveConfidentialPaths(
      query as never,
      confidential,
      lookup,
    );
    expect(effective.has('s')).toBe(true);
  });

  it('enforces nested element filter scope in wow_aggregate tool execution', async () => {
    serve({
      describe: new Response(JSON.stringify(nestedDescriptor), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    });
    const tools = toolsOf({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const answer = await tools.aggregate.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        elements: [
          { path: 'state.orders' },
          {
            path: 'items',
            filter: { op: FilterOperator.EQ, field: 'secret', value: 'x' },
          },
        ],
        metrics: [{ type: 'count', alias: 'n' }],
      },
      { signal },
    );
    expect(result(answer)).toMatchObject({
      ok: false,
      code: 'validation_failed',
    });
    expect(String(result(answer).message)).toContain('elements[1].filter');
    expect(String(result(answer).message)).toContain('protected');
  });
});

describe('M4/M5 aggregationFilterable, dynamic sensitivity, and H5 nullable read-only schema', () => {
  it('enforces aggregationFilterable on DISPLAY fields and dynamic sensitivity in aggregation filters', () => {
    const desc = descriptorWith({
      fields: [
        field('state.phoneOff', {
          sensitivity: {
            level: SensitivityLevel.DISPLAY,
            comparable: true,
            aggregationFilterable: false,
            aggregatable: false,
          },
        }),
        field('state.phoneOn', {
          sensitivity: {
            level: SensitivityLevel.DISPLAY,
            comparable: true,
            aggregationFilterable: true,
            aggregatable: false,
          },
        }),
        field('state.secret', {
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregationFilterable: false,
            aggregatable: false,
          },
        }),
      ],
      dynamic: [
        {
          pattern: 'state.attrs.{key}',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          sensitivity: {
            level: SensitivityLevel.DISPLAY,
            comparable: true,
            aggregationFilterable: false,
            aggregatable: false,
            mask: 'full',
          },
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: true, cursor: false },
        },
      ],
    });
    const lookup = fieldLookupOf(desc);

    expect(
      isSensitivityAggregationFilterable(
        lookup.resolve('state.phoneOff')?.sensitivity,
      ),
    ).toBe(false);
    expect(
      isSensitivityAggregationFilterable(
        lookup.resolve('state.phoneOn')?.sensitivity,
      ),
    ).toBe(true);

    // Regular query allows DISPLAY comparable fields (both static and dynamic)
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.phoneOff', value: '1' },
        desc,
        lookup,
      ),
    ).toEqual([]);
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.attrs.k', value: '1' },
        desc,
        lookup,
      ),
    ).toEqual([]);

    // Aggregation filters block DISPLAY when aggregationFilterable is false (static & dynamic)
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.phoneOff', value: '1' },
        desc,
        lookup,
        undefined,
        { aggregation: true },
      ),
    ).toEqual([
      'Field "state.phoneOff" is protected (display) and cannot be filtered.',
    ]);
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.attrs.k', value: '1' },
        desc,
        lookup,
        undefined,
        { aggregation: true },
      ),
    ).toEqual([
      'Field "state.attrs.k" is protected (display) and cannot be filtered.',
    ]);

    // Aggregation filters allow DISPLAY when aggregationFilterable is true
    expect(
      validateFilterExpression(
        { op: FilterOperator.EQ, field: 'state.phoneOn', value: '1' },
        desc,
        lookup,
        undefined,
        { aggregation: true },
      ),
    ).toEqual([]);
  });

  it('omits nullable anyOf/oneOf readOnly properties from required input fields (H5)', () => {
    const defs = {
      'a.ReadOnly': { type: 'string', readOnly: true },
      'a.Cmd': {
        type: 'object',
        properties: {
          name: { type: 'string' },
          nullableComputed: {
            anyOf: [{ $ref: '#/$defs/a.ReadOnly' }, { type: 'null' }],
          },
          oneOfComputed: {
            oneOf: [{ type: 'string', readOnly: true }, { type: ['null'] }],
          },
        },
        required: ['name', 'nullableComputed', 'oneOfComputed'],
      },
    };
    const resolved = resolveManifestSchema(
      { $ref: '#/$defs/a.Cmd' },
      defs,
      'input',
    ) as Record<string, unknown>;
    expect(resolved.required).toEqual(['name']);
  });
});
