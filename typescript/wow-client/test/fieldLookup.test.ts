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

import { describe, expect, it } from 'vitest';
import {
  FilterOperator,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  SensitivityLevel,
  type DynamicFieldDescriptor,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import { fieldLookupOf, resolveModelField } from '../src/spi.js';

function field(
  path: string,
  extra: Partial<FieldDescriptor> = {},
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
    ...extra,
  };
}

function dynamic(
  pattern: string,
  extra: Partial<DynamicFieldDescriptor> = {},
): DynamicFieldDescriptor {
  return {
    pattern,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: true,
    filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
    sort: { paged: true, cursor: false },
    ...extra,
  };
}

function descriptorOf(
  fields: FieldDescriptor[],
  extra: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  return {
    model: QueryModels.SNAPSHOT,
    version: 'sha256:test',
    timeZone: 'UTC',
    record: {
      identity: 'aggregateId',
      paging: ['list', 'paged'],
      rootOperators: [],
    },
    limits: {
      maxListSize: 1000,
      defaultListSize: 20,
      maxPageSize: 100,
      maxPageWindow: 10000,
      maxFilterNodes: 64,
      maxFilterValues: 100,
      maxSortFields: 4,
      aggregation: {
        maxGroups: 16,
        maxMetrics: 16,
        maxElements: 4,
        maxLimit: 1000,
        maxExpressionDepth: 6,
        maxExpressionNodes: 64,
      },
    },
    analysis: {
      metrics: ['count', 'numeric'],
      approximate: [],
      expressions: true,
      having: { metrics: ['count', 'numeric'] },
      sort: { groups: true, metrics: true },
      dense: true,
      dateUnits: ['day'],
      dateParts: ['day-of-week'],
      dateDiffUnits: ['day'],
    },
    fields,
    elements: [],
    dynamic: [],
    constraints: [],
    ...extra,
  };
}

describe('fieldLookupOf & resolveModelField', () => {
  const shared = descriptorOf(
    [
      field('state.name', { aliases: ['state.title'] }),
      field('state.customer', {
        kind: QueryValueKind.OBJECT,
        aliases: ['state.buyer'],
      }),
      field('state.customer.contact', {
        kind: QueryValueKind.OBJECT,
        aliases: ['state.customer.info'],
      }),
      field('state.customer.contact.email', {
        aliases: ['state.customer.contact.mail'],
      }),
      field('state.items', {
        kind: QueryValueKind.ARRAY,
        aliases: ['state.lines'],
      }),
      field('state.items.sku', {
        scope: 'state.items',
        aliases: ['state.items.code'],
      }),
      field('state.items.card', {
        scope: 'state.items',
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
          aggregationFilterable: false,
          aggregatable: false,
          mask: 'full',
        },
      }),
      field('state.orders', { kind: QueryValueKind.ARRAY }),
      field('state.orders.lines', {
        kind: QueryValueKind.ARRAY,
        scope: 'state.orders',
      }),
      field('state.orders.lines.sku', { scope: 'state.orders.lines' }),
      field('state.attrs.color'),
      field('state.secretMap', {
        kind: QueryValueKind.OBJECT,
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
          aggregationFilterable: false,
        },
      }),
    ],
    {
      dynamic: [
        dynamic('state.attrs.{key}', {
          excludedKeys: [['color']],
          sensitivity: {
            level: SensitivityLevel.DISPLAY,
            comparable: true,
            aggregationFilterable: false,
            aggregatable: false,
            mask: 'keep',
          },
        }),
        dynamic('state.secretMap.{key}'),
        dynamic('state.overlap.{key}', {
          types: [QueryValueTypes.STRING],
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: true, cursor: true },
          sensitivity: {
            level: SensitivityLevel.DISPLAY,
            comparable: true,
            aggregationFilterable: true,
            aggregatable: false,
            mask: 'keep',
          },
        }),
        dynamic('state.overlap.{key}', {
          types: [QueryValueTypes.INTEGER],
          filter: { operators: [FilterOperator.GT] },
          sort: { paged: true, cursor: false },
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregationFilterable: false,
            aggregatable: false,
            mask: 'full',
          },
        }),
        dynamic('state.dual.{key}.sub.{key}', {
          excludedKeys: [['x'], ['y']],
          aggregate: {
            groups: ['terms'],
            missingKey: true,
            functions: [],
            distinctCount: true,
            percentile: false,
            any: true,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        }),
      ],
      access: {
        scoped: true,
        maskedColumns: ['state.customer.contact'],
      },
    },
  );

  it('resolves aliases, chained prefix aliases, excluded keys, multi-pattern strictest sensitivity, and masked ancestors in one table', () => {
    const lookup = fieldLookupOf(shared);

    // Direct alias
    expect(lookup.resolve('state.title')).toMatchObject({
      path: 'state.name',
      dynamic: false,
      masked: false,
    });

    // Chained prefix alias: state.buyer -> state.customer, state.customer.info -> state.customer.contact, .mail -> .email
    expect(lookup.resolve('state.buyer.info.mail')).toMatchObject({
      path: 'state.customer.contact.email',
      dynamic: false,
      masked: true,
    });
    expect(lookup.isMasked('state.buyer.info.mail')).toBe(true);
    expect(lookup.isMasked('state.customer.contact.email')).toBe(true);
    expect(lookup.isMasked('state.customer.contact')).toBe(true);
    expect(lookup.isMasked('state.name')).toBe(false);

    // Dynamic pattern with per-slot excludedKeys & sensitivity
    const attrSize = lookup.resolve('state.attrs.size');
    expect(attrSize).toMatchObject({
      path: 'state.attrs.size',
      dynamic: true,
      sensitivity: {
        level: SensitivityLevel.DISPLAY,
        comparable: true,
        aggregationFilterable: false,
        aggregatable: false,
        mask: 'keep',
      },
    });
    expect(attrSize?.project).toBeUndefined();
    // Excluded key resolves to the static field, not dynamic
    const attrColor = lookup.resolve('state.attrs.color');
    expect(attrColor).toMatchObject({
      path: 'state.attrs.color',
      dynamic: false,
    });
    expect(attrColor?.sensitivity).toBeUndefined();

    // Two-slot dynamic pattern respects per-slot excludedKeys independently
    expect(lookup.resolve('state.dual.x.sub.z')).toBeUndefined();
    expect(lookup.resolve('state.dual.z.sub.y')).toBeUndefined();
    expect(lookup.resolve('state.dual.y.sub.x')).toMatchObject({
      path: 'state.dual.y.sub.x',
      dynamic: true,
    });

    // Inherited ancestor sensitivity on dynamic key
    expect(lookup.resolve('state.secretMap.token')).toMatchObject({
      path: 'state.secretMap.token',
      dynamic: true,
      sensitivity: {
        level: SensitivityLevel.CONFIDENTIAL,
        comparable: false,
        aggregationFilterable: false,
      },
      filter: { operators: [] },
      sort: { paged: false, cursor: false },
    });

    // Conservative multi-pattern merge takes strictest sensitivity (CONFIDENTIAL wins over DISPLAY)
    expect(lookup.resolve('state.overlap.k')).toMatchObject({
      path: 'state.overlap.k',
      dynamic: true,
      types: [QueryValueTypes.STRING, QueryValueTypes.INTEGER],
      sensitivity: {
        level: SensitivityLevel.CONFIDENTIAL,
        comparable: false,
        aggregationFilterable: false,
        aggregatable: false,
      },
      filter: { operators: [] },
      sort: { paged: false, cursor: false },
    });
  });

  it('enforces exact scope on resolve (L11) including doubly nested elements, while fieldAt matches any scope for redaction', () => {
    const lookup = fieldLookupOf(shared);

    // Root field looked up inside an element scope -> undefined (never falls back to root)
    expect(lookup.resolve('state.name', 'state.items')).toBeUndefined();
    // Element field looked up at root -> undefined
    expect(lookup.resolve('state.items.sku')).toBeUndefined();
    // Element field looked up in its exact scope -> found (including aliased scope/path)
    expect(lookup.resolve('state.items.sku', 'state.items')).toMatchObject({
      path: 'state.items.sku',
      scope: 'state.items',
      dynamic: false,
    });
    expect(lookup.resolve('state.lines.code', 'state.lines')).toMatchObject({
      path: 'state.items.sku',
      scope: 'state.items',
    });

    // Doubly nested field in outer element scope -> undefined (matches server AggregationResolution)
    expect(
      lookup.resolve('state.orders.lines.sku', 'state.orders'),
    ).toBeUndefined();
    // Doubly nested field in its own inner element scope -> found
    expect(
      lookup.resolve('state.orders.lines.sku', 'state.orders.lines'),
    ).toMatchObject({
      path: 'state.orders.lines.sku',
      scope: 'state.orders.lines',
    });

    // fieldAt resolves across any scope so row redaction still finds element fields like items.card
    expect(lookup.fieldAt('state.items.card')).toMatchObject({
      path: 'state.items.card',
      scope: 'state.items',
      sensitivity: { level: SensitivityLevel.CONFIDENTIAL },
    });
    expect(lookup.fieldAt('state.orders.lines.sku')?.path).toBe(
      'state.orders.lines.sku',
    );
    expect(resolveModelField(shared, 'state.title')?.path).toBe('state.name');
  });

  it('merges multiple non-protected dynamic patterns conservatively', () => {
    const desc = descriptorOf([], {
      dynamic: [
        dynamic('m.{key}', {
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          semantic: { type: 'temporal-date' },
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: true, cursor: true },
          aggregate: {
            groups: ['terms', 'date-part'],
            missingKey: true,
            functions: ['min', 'max'],
            distinctCount: true,
            percentile: false,
            any: true,
            firstLast: true,
            expressionInput: false,
            inMetricFilter: true,
          },
        }),
        dynamic('m.{key}', {
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.ARRAY,
          nullable: true,
          semantic: { type: 'decimal', scale: 2 },
          filter: { operators: [FilterOperator.IN] },
          sort: { paged: true, cursor: false },
          aggregate: {
            groups: ['terms'],
            missingKey: false,
            functions: ['max'],
            distinctCount: true,
            percentile: false,
            any: false,
            firstLast: true,
            expressionInput: false,
            inMetricFilter: false,
          },
        }),
      ],
    });
    const resolved = resolveModelField(desc, 'm.a');
    expect(resolved).toMatchObject({
      path: 'm.a',
      dynamic: true,
      kind: QueryValueKind.UNKNOWN,
      nullable: true,
      types: [QueryValueTypes.STRING, QueryValueTypes.INTEGER],
      filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
      sort: { paged: true, cursor: false },
      aggregate: {
        groups: ['terms'],
        missingKey: false,
        functions: ['max'],
        distinctCount: true,
        percentile: false,
        any: false,
        firstLast: true,
        expressionInput: false,
        inMetricFilter: false,
      },
    });
    expect(resolved?.semantic).toBeUndefined();
  });

  it('covers alias-masked columns, equal multi-pattern semantics/kinds, display sensitivity merges, missing dynamic/aliases, and fieldAt dynamic lookup', () => {
    const desc = descriptorOf(
      [
        field('state.phone', { aliases: ['state.tel'] }),
        field('state.note', { aliases: undefined as unknown as string[] }),
      ],
      {
        dynamic: [
          dynamic('meta.{key}', {
            kind: QueryValueKind.SCALAR,
            semantic: { type: 'temporal-date' },
            sensitivity: {
              level: SensitivityLevel.DISPLAY,
              comparable: true,
              aggregationFilterable: true,
              aggregatable: true,
            },
          }),
          dynamic('meta.{key}', {
            kind: QueryValueKind.SCALAR,
            semantic: { type: 'temporal-date' },
            sensitivity: {
              level: SensitivityLevel.DISPLAY,
              comparable: true,
              aggregationFilterable: true,
              aggregatable: true,
              mask: 'keep',
            },
          }),
          dynamic('noagg.{key}', {
            sensitivity: {
              level: SensitivityLevel.DISPLAY,
              comparable: true,
            },
          }),
          dynamic('noagg.{key}', {
            sensitivity: {
              level: SensitivityLevel.DISPLAY,
              comparable: true,
              mask: 'full',
            },
          }),
          dynamic('plain.{key}', {
            semantic: { type: 'decimal', scale: 2 },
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
          }),
        ],
        access: {
          scoped: false,
          maskedColumns: ['state.tel'],
        },
      },
    );

    const lookup = fieldLookupOf(desc);
    // Alias listed in maskedColumns masks both canonical and alias paths
    expect(lookup.isMasked('state.phone')).toBe(true);
    expect(lookup.isMasked('state.tel')).toBe(true);
    expect(lookup.resolve('state.note')?.masked).toBe(false);

    // Multi-pattern display+display merge keeps DISPLAY, equal kind, equal semantic, aggregatable: true, and mask
    expect(lookup.resolve('meta.k')).toMatchObject({
      path: 'meta.k',
      kind: QueryValueKind.SCALAR,
      semantic: { type: 'temporal-date' },
      sensitivity: {
        level: SensitivityLevel.DISPLAY,
        comparable: true,
        aggregationFilterable: true,
        aggregatable: true,
        mask: 'keep',
      },
    });
    // Multi-pattern merge without aggregatable omits aggregatable and keeps second mask
    const noagg = lookup.resolve('noagg.k');
    expect(noagg?.sensitivity).toEqual({
      level: SensitivityLevel.DISPLAY,
      comparable: true,
      aggregationFilterable: false,
      mask: 'full',
    });
    expect(noagg?.aggregate).toBeUndefined();

    // fieldAt resolves dynamic patterns and returns undefined for unknown paths
    expect(lookup.fieldAt('plain.x')).toMatchObject({
      path: 'plain.x',
      dynamic: true,
      semantic: { type: 'decimal', scale: 2 },
    });
    expect(lookup.fieldAt('unknown.x')).toBeUndefined();
    expect(lookup.resolve('unknown.x', 'scope')).toBeUndefined();

    // Descriptor without dynamic array or aliases exercises empty fast paths
    const bare = fieldLookupOf(
      descriptorOf([field('id')], {
        dynamic: undefined as unknown as DynamicFieldDescriptor[],
      }),
    );
    expect(bare.resolve('id')?.path).toBe('id');
    expect(bare.resolve('missing')).toBeUndefined();
    expect(bare.isMasked('missing')).toBe(false);

    // Unknown/missing sensitivity level normalizes fail-closed to confidential
    const odd = fieldLookupOf(
      descriptorOf([], {
        dynamic: [
          dynamic('odd.{key}', {
            sensitivity: {
              level: undefined as unknown as SensitivityLevel,
              comparable: true,
              aggregatable: true,
            },
          }),
          dynamic('odd.{key}', {
            sensitivity: {
              level: SensitivityLevel.DISPLAY,
              comparable: true,
            },
          }),
        ],
      }),
    );
    expect(odd.resolve('odd.k')?.sensitivity).toEqual({
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
      aggregationFilterable: false,
      aggregatable: false,
    });
  });

  it('derives element scopes for dynamic {key} patterns from descriptor.elements and caches resolveModelField per descriptor', () => {
    const desc = descriptorOf(
      [
        field('state.items', {
          kind: QueryValueKind.ARRAY,
          aliases: ['state.lines'],
        }),
      ],
      {
        elements: [
          { path: 'state.items', filter: true, aggregate: true },
          { path: 'state.items.parts', filter: true, aggregate: true },
        ],
        dynamic: [
          dynamic('state.labels.{key}'),
          dynamic('state.items.attrs.{key}', {
            sensitivity: {
              level: SensitivityLevel.CONFIDENTIAL,
              comparable: false,
              aggregationFilterable: false,
            },
          }),
          dynamic('state.items.parts.meta.{key}'),
          // Overlaps with state.items.attrs.{key} at root to cover differing-scope fieldAt merge
          dynamic('state.{key}.attrs.{key}'),
        ],
      },
    );

    const lookup = fieldLookupOf(desc);

    // Element-scoped dynamic pattern resolves in its exact element scope (canonical or aliased)
    expect(lookup.resolve('state.items.attrs.k', 'state.items')).toMatchObject({
      path: 'state.items.attrs.k',
      scope: 'state.items',
      dynamic: true,
      sensitivity: {
        level: SensitivityLevel.CONFIDENTIAL,
        comparable: false,
        aggregationFilterable: false,
      },
    });
    expect(lookup.resolve('state.lines.attrs.k', 'state.lines')).toMatchObject({
      path: 'state.items.attrs.k',
      scope: 'state.items',
      dynamic: true,
    });

    // Root dynamic pattern does not resolve inside element scope
    expect(lookup.resolve('state.labels.k', 'state.items')).toBeUndefined();
    expect(lookup.resolve('state.labels.k')).toMatchObject({
      path: 'state.labels.k',
      dynamic: true,
    });

    // Doubly-nested element dynamic pattern resolves only in its innermost element scope
    expect(
      lookup.resolve('state.items.parts.meta.k', 'state.items'),
    ).toBeUndefined();
    expect(lookup.resolve('state.items.parts.meta.k')).toBeUndefined();
    expect(
      lookup.resolve('state.items.parts.meta.k', 'state.items.parts'),
    ).toMatchObject({
      path: 'state.items.parts.meta.k',
      scope: 'state.items.parts',
      dynamic: true,
    });

    // fieldAt resolves across all element scopes
    expect(lookup.fieldAt('state.items.parts.meta.k')).toMatchObject({
      path: 'state.items.parts.meta.k',
      scope: 'state.items.parts',
      dynamic: true,
    });
    // When fieldAt hits patterns from differing scopes, scope is omitted while strictest sensitivity wins
    const mixed = lookup.fieldAt('state.items.attrs.k');
    expect(mixed).toMatchObject({
      path: 'state.items.attrs.k',
      dynamic: true,
      sensitivity: {
        level: SensitivityLevel.CONFIDENTIAL,
        comparable: false,
        aggregationFilterable: false,
      },
    });
    expect(mixed?.scope).toBeUndefined();

    // Element-scoped dynamic pattern without root overlap does not resolve at root
    const singleElemDesc = descriptorOf([], {
      elements: [{ path: 'state.items', filter: true, aggregate: true }],
      dynamic: [
        dynamic('state.items.attrs.{key}', {
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregationFilterable: false,
          },
        }),
      ],
    });
    expect(
      resolveModelField(singleElemDesc, 'state.items.attrs.k'),
    ).toBeUndefined();
    expect(
      resolveModelField(singleElemDesc, 'state.items.attrs.k', 'state.items'),
    ).toMatchObject({
      path: 'state.items.attrs.k',
      scope: 'state.items',
      dynamic: true,
    });
  });
});
