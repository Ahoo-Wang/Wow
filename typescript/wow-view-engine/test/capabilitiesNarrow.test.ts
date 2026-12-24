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
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  PagingMode,
  QueryValueKind,
  SearchMode,
  type QueryModelDescriptor,
  type QuerySemanticType,
  QueryValueTypes,
  HavingExpressionType,
  TimeUnit,
  QuerySemanticTypes,
  ComparisonOperator,
  StringComparison,
  QueryConstraintTypes,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  compileFilter,
  defineView,
  type DataViewDefinition,
  type FieldDefinition,
  type Issue,
} from '../src/index.js';
import { searchFieldOf } from '../src/filter/search.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { describedField as describedFieldOf } from '../src/capabilities/match.js';
import { ordersDefinition } from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

function narrow(
  definition: DataViewDefinition,
  descriptor: QueryModelDescriptor,
): { definition: DataViewDefinition; findings: Issue[] } {
  return narrowDefinition(definition, descriptor, builtinFieldKindRegistry);
}

/** The descriptor with one field replaced. */
function withField(
  path: string,
  overrides: Parameters<typeof describedField>[1],
  base: QueryModelDescriptor = ordersDescriptor(),
): QueryModelDescriptor {
  return {
    ...base,
    fields: base.fields.map(field =>
      field.path === path ? describedField(path, overrides) : field,
    ),
  };
}

function field(
  definition: DataViewDefinition,
  name: string,
): FieldDefinition | undefined {
  return definition.fields.find(entry => entry.name === name);
}

function codes(findings: readonly Issue[]): string[] {
  return findings.map(found => `${found.severity} ${found.code}`);
}

describe('narrowing a definition to a descriptor', () => {
  it('changes no field and finds nothing where the descriptor admits everything', () => {
    const declared = ordersDefinition();
    const { definition, findings } = narrow(declared, ordersDescriptor());

    expect(findings).toEqual([]);
    expect(definition.fields).toEqual(declared.fields);
    // Only the bounds a source says are written in.
    expect(definition.record).toEqual({ ...declared.record, maxSortFields: 7 });
    expect(definition.analysis?.fields).toEqual(declared.analysis?.fields);
  });

  it('adds nothing the definition does not declare', () => {
    const declared = ordersDefinition();
    const { definition } = narrow(declared, ordersDescriptor());

    expect(definition.fields.map(entry => entry.name)).toEqual(
      declared.fields.map(entry => entry.name),
    );
    // `warehouse` declares no operators and no sort; the descriptor's every
    // operator does not become a declared list, nor its sort a sortable.
    expect(field(definition, 'warehouse')).toEqual(
      field(declared, 'warehouse'),
    );
  });
});

describe('what the source marks as withheld and no field of the definition is', () => {
  it('is carried by each of its names, whatever the field it lies in', () => {
    const pii = { sensitivity: { level: 'pii', comparable: true } } as const;
    const base = ordersDescriptor();
    const { definition } = narrow(
      ordersDefinition({
        fields: [
          ...ordersDefinition().fields,
          { name: 'buyer', label: 'Buyer', kind: 'string' },
          {
            name: 'lines',
            label: 'Lines',
            kind: 'array',
            elements: [{ name: 'serial', label: 'Serial', kind: 'string' }],
          },
          // Named at the root, where the source has it in the list.
          { name: 'lines.phone', label: 'Phone', kind: 'string' },
        ],
      }),
      {
        ...base,
        fields: [
          ...base.fields,
          describedField('customer', { ...pii, aliases: ['buyer'] }),
          describedField('lines'),
          describedField('lines.serial', { ...pii, scope: 'lines' }),
          describedField('lines.phone', { ...pii, scope: 'lines' }),
          describedField('place.hall'),
          describedField('place.phone', { ...pii, aliases: ['place.tel'] }),
        ],
      },
    );
    expect(definition.narrowing?.withheld).toEqual([
      'lines.phone',
      'place.phone',
      'place.tel',
    ]);
    expect(
      narrow(ordersDefinition(), base).definition.narrowing,
    ).not.toHaveProperty('withheld');
  });
});

describe('the metrics a definition predefines', () => {
  const over = (field: string): DataViewDefinition['metrics'] => {
    const expression = { type: AggregationExpressionType.FIELD, field };
    return [
      {
        name: 'paid',
        metric: {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          alias: 'paid',
          expression,
          filter: {
            op: FilterOperator.AND,
            operands: [
              { op: FilterOperator.GT, field, value: 0 },
              {
                op: FilterOperator.EXPRESSION,
                expression,
                comparison: ComparisonOperator.LT,
                value: 9,
              },
              { op: FilterOperator.MATCH_ALL },
            ],
          },
        },
      },
      {
        name: 'all',
        metric: { type: AggregationMetricType.COUNT, alias: 'n' },
      },
    ];
  };

  it('name a field by the path its source gives it, their conditions too', () => {
    const base = ordersDescriptor();
    const { definition } = narrow(
      ordersDefinition({ metrics: over('amount') }),
      {
        ...base,
        fields: base.fields.map(field =>
          field.path === 'amount'
            ? { ...describedField('total'), aliases: ['amount'] }
            : field,
        ),
      },
    );
    expect(definition.metrics).toEqual(over('total'));
  });
});

describe('what the source marks more strictly than the definition does', () => {
  const said = (level: string, mask?: string) => ({
    level,
    comparable: true,
    ...(mask === undefined ? {} : { mask }),
  });

  it.each([
    ['a level', said('display'), said('confidential'), said('confidential')],
    ['a mask', said('internal'), said('display', '*'), said('internal', '*')],
    ['a weaker level', said('pii'), said('internal'), said('pii')],
    ['neither', said('internal'), said('display'), said('internal')],
  ])('is as strict in the field, by %s', (_by, own, source, held) => {
    const { definition } = narrow(
      ordersDefinition({
        fields: ordersDefinition().fields.map(field =>
          field.name === 'warehouse' ? { ...field, sensitivity: own } : field,
        ),
      }),
      withField('warehouse', { sensitivity: source as never }),
    );
    expect(field(definition, 'warehouse')?.sensitivity).toEqual(held);
  });
});

describe('4.1 fields', () => {
  it('keeps a field the descriptor does not list on screen, without a query capability', () => {
    const descriptor = ordersDescriptor();
    descriptor.fields = descriptor.fields.filter(
      entry => entry.path !== 'amount',
    );
    const { definition, findings } = narrow(ordersDefinition(), descriptor);

    expect(field(definition, 'amount')).toEqual({
      name: 'amount',
      label: 'Amount',
      kind: 'number',
      operators: [],
      sortable: false,
    });
    expect(findings).toContainEqual({
      code: 'capability.field.unknown',
      severity: 'warning',
      path: ['fields', 3],
      params: { field: 'amount' },
    });
    // Nor is it aggregated.
    expect(definition.analysis?.fields.map(entry => entry.field)).toEqual([
      'warehouse',
    ]);
  });

  it('matches a key under a dynamic pattern, its excluded keys left out', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'tags.color', label: 'Colour', kind: 'string' },
        { name: 'tags.size', label: 'Size', kind: 'string' },
      ],
    });
    const descriptor = ordersDescriptor({
      dynamic: [
        {
          pattern: 'tags.{key}',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR as never,
          nullable: false,
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: false, cursor: false },
          excludedKeys: [['size']],
        },
        {
          pattern: 'tags.{key}',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.ARRAY as never,
          nullable: false,
          filter: { operators: [FilterOperator.IN] },
          sort: { paged: false, cursor: false },
        },
      ],
    });
    const { definition, findings } = narrow(declared, descriptor);

    expect(field(definition, 'tags.color')?.operators).toEqual([
      FilterOperator.EQ,
      FilterOperator.IN,
    ]);
    // `size` is excluded from the first pattern, and only the second admits it.
    expect(field(definition, 'tags.size')?.operators).toEqual([
      HavingExpressionType.IN,
    ]);
    expect(codes(findings)).toEqual([
      'warning capability.field.operators-narrowed',
      'warning capability.field.operators-narrowed',
    ]);
  });

  it('keeps a key whose dynamic pattern admits no operator shown and unfilterable', () => {
    // A protected dynamic value, or a key under a non-element array, lists
    // no operator (#3604): the key stays a field of the view, never asked
    // about.
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'secrets.pin', label: 'PIN', kind: 'string' },
      ],
    });
    const descriptor = ordersDescriptor({
      dynamic: [
        {
          pattern: 'secrets.{key}',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR as never,
          nullable: false,
          filter: { operators: [] },
          sort: { paged: false, cursor: false },
        },
      ],
    });
    const { definition, findings } = narrow(declared, descriptor);

    expect(field(definition, 'secrets.pin')?.operators).toEqual([]);
    expect(codes(findings)).toEqual(['warning capability.field.unfilterable']);
  });

  it('checks a declared time storage against the one the descriptor names, as an error', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'createdAt', label: 'Created', kind: 'datetime' },
        {
          name: 'shippedAt',
          label: 'Shipped',
          kind: 'datetime',
          temporal: { type: 'epoch', timeUnit: TimeUnit.SECONDS },
        },
        {
          name: 'dueOn',
          label: 'Due',
          kind: 'date',
          temporal: { type: 'date' },
        },
      ],
    });
    const base = ordersDescriptor();
    const descriptor = {
      ...base,
      fields: [
        ...base.fields,
        // Milliseconds, as declared by default: no finding.
        describedField('createdAt', {
          semantic: { type: QuerySemanticTypes.TEMPORAL_EPOCH },
        }),
        // Declared seconds, kept as milliseconds.
        describedField('shippedAt', {
          semantic: {
            type: QuerySemanticTypes.TEMPORAL_EPOCH,
            timeUnit: TimeUnit.MILLISECONDS as never,
          },
        }),
        // Declared a date, kept as text.
        describedField('dueOn', {
          semantic: {
            type: QuerySemanticTypes.TEMPORAL_FORMATTED,
            pattern: 'yyyy-MM-dd',
          },
        }),
      ],
    };
    const { findings } = narrow(declared, descriptor);

    expect(findings).toEqual([
      {
        code: 'capability.field.temporal-mismatch',
        severity: 'error',
        path: ['fields', 5],
        params: {
          field: 'shippedAt',
          declared: 'epoch seconds',
          described: 'epoch milliseconds',
        },
      },
      {
        code: 'capability.field.temporal-mismatch',
        severity: 'error',
        path: ['fields', 6],
        params: {
          field: 'dueOn',
          declared: 'date',
          described: 'text yyyy-MM-dd',
        },
      },
    ]);
  });

  it('keeps an option the descriptor does not list, and says so', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields.filter(entry => entry.name !== 'status'),
        {
          name: 'status',
          label: 'Status',
          kind: 'enum',
          options: [
            { value: 'PENDING', label: '待发' },
            { value: 'LEGACY', label: '旧状态' },
          ],
        },
      ],
    });
    const descriptor = withField('status', {
      enum: [{ value: 'PENDING' }, { value: 'SHIPPED' }],
    });
    const { definition, findings } = narrow(declared, descriptor);

    // Neither `SHIPPED` added nor `LEGACY` dropped: labels are the definition's.
    expect(field(definition, 'status')?.options?.map(o => o.value)).toEqual([
      'PENDING',
      'LEGACY',
    ]);
    expect(findings).toEqual([
      expect.objectContaining({
        code: 'capability.field.options-undescribed',
        severity: 'warning',
        params: { field: 'status', values: 'LEGACY' },
      }),
    ]);
  });
});

describe('4.2 conditions', () => {
  it("cuts a field's operators to the ones its path admits", () => {
    const descriptor = withField('warehouse', {
      filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
    });
    const { definition, findings } = narrow(ordersDefinition(), descriptor);

    expect(field(definition, 'warehouse')?.operators).toEqual([
      FilterOperator.EQ,
      FilterOperator.IN,
    ]);
    expect(findings).toEqual([
      expect.objectContaining({
        code: 'capability.field.operators-narrowed',
        params: expect.objectContaining({ field: 'warehouse' }),
      }),
    ]);
  });

  it('narrows a declared operator list and never widens it', () => {
    const declared = ordersDefinition();
    declared.fields[1] = {
      ...declared.fields[1],
      operators: [FilterOperator.EQ, FilterOperator.NE],
    };
    const descriptor = withField('warehouse', {
      filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
    });

    expect(
      field(narrow(declared, descriptor).definition, 'warehouse')?.operators,
    ).toEqual([ComparisonOperator.EQ]);
  });

  it('offers no condition on a field whose path admits none', () => {
    const descriptor = withField('status', { filter: { operators: [] } });
    const { definition, findings } = narrow(ordersDefinition(), descriptor);

    expect(field(definition, 'status')?.operators).toEqual([]);
    expect(codes(findings)).toEqual(['warning capability.field.unfilterable']);
  });

  it('takes STARTS_WITH off a case-insensitive field where the source matches a prefix only by case', () => {
    const declared = ordersDefinition();
    declared.fields[2] = {
      ...declared.fields[2],
      stringComparison: StringComparison.CASE_SENSITIVE,
    };
    const descriptor = ordersDescriptor({
      constraints: [{ type: QueryConstraintTypes.STARTS_WITH_REQUIRES_PREFIX }],
    });
    const { definition } = narrow(declared, descriptor);

    expect(field(definition, 'warehouse')?.operators).not.toContain(
      FilterOperator.STARTS_WITH,
    );
    expect(field(definition, 'id')?.operators).not.toContain(
      FilterOperator.STARTS_WITH,
    );
    // `status` compares case-sensitively and keeps it.
    expect(field(definition, 'status')?.operators).toBeUndefined();
  });

  it('checks a metadata condition against the root operators', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: '@tenantId', label: 'Tenant', kind: 'tenantId' },
        { name: '@deleted', label: 'Deleted', kind: 'deletion' },
      ],
    });
    const descriptor = ordersDescriptor();
    descriptor.record = {
      ...descriptor.record,
      rootOperators: [FilterOperator.ID, FilterOperator.DELETION],
    };
    const { definition, findings } = narrow(declared, descriptor);

    expect(field(definition, '@tenantId')?.operators).toEqual([]);
    expect(field(definition, '@deleted')?.operators).toBeUndefined();
    expect(findings).toEqual([
      expect.objectContaining({
        code: 'capability.field.unfilterable',
        params: { field: '@tenantId' },
      }),
    ]);
  });

  describe('an element array', () => {
    const items: FieldDefinition = {
      name: 'items',
      label: 'Items',
      kind: 'elementMatch',
      elements: [
        { name: 'sku', label: 'SKU', kind: 'string' },
        { name: 'qty', label: 'Qty', kind: 'number' },
      ],
    };
    const declared = ordersDefinition({
      fields: [...ordersDefinition().fields, items],
    });
    const described = (filter: boolean): QueryModelDescriptor => {
      const base = ordersDescriptor();
      return {
        ...base,
        fields: [
          ...base.fields,
          describedField('items'),
          describedField('items.sku', { scope: 'items' }),
          describedField('items.qty', {
            scope: 'items',
            filter: { operators: [FilterOperator.GT] },
          }),
        ],
        elements: [{ path: 'items', filter, aggregate: true }],
      };
    };

    it('narrows the fields inside it by their scope', () => {
      const { definition } = narrow(declared, described(true));
      const narrowed = field(definition, 'items');

      expect(narrowed?.operators).toBeUndefined();
      expect(narrowed?.elements?.[1].operators).toEqual([
        ComparisonOperator.GT,
      ]);
    });

    it("admits ELEMENT_MATCH from the element's entry, never from the array's own operators", () => {
      // As a Wow server describes an array (EventStream's `body` on
      // MongoDB): presence and emptiness only, `ELEMENT_MATCH` granted by
      // `elements[].filter`.
      const base = described(true);
      const { definition, findings } = narrow(declared, {
        ...base,
        fields: base.fields.map(entry =>
          entry.path === 'items'
            ? describedField('items', {
                kind: QueryValueKind.ARRAY,
                filter: {
                  operators: [
                    FilterOperator.IS_EMPTY,
                    FilterOperator.IS_NULL,
                    FilterOperator.IS_NOT_NULL,
                  ],
                },
              })
            : entry,
        ),
      });

      // Nothing taken away: the two questions of entries are each sent as
      // `IS_EMPTY` or `IS_NULL`, both of which the array admits, so the kind's
      // own three stand (the field names none of its own).
      expect(field(definition, 'items')?.operators).toBeUndefined();
      expect(
        findings.filter(
          found =>
            found.code === 'capability.field.operators-narrowed' &&
            found.params?.field === 'items',
        ),
      ).toEqual([]);
      expect(findings.map(found => found.code)).not.toContain(
        'capability.field.unfilterable',
      );
    });

    it('withholds a question of entries whose parts the array does not admit', () => {
      // 「没有条目」 is sent as `IS_EMPTY` or `IS_NULL`: an array that admits
      // only the first cannot answer it whole, so neither question is
      // offered rather than one that misses the absent lists.
      const base = described(true);
      const { definition } = narrow(declared, {
        ...base,
        fields: base.fields.map(entry =>
          entry.path === 'items'
            ? describedField('items', {
                kind: QueryValueKind.ARRAY,
                filter: { operators: [FilterOperator.IS_EMPTY] },
              })
            : entry,
        ),
      });
      expect(field(definition, 'items')?.operators).toEqual([
        FilterOperator.ELEMENT_MATCH,
      ]);
    });

    it('offers no element condition where the elements cannot be filtered', () => {
      const { definition, findings } = narrow(declared, described(false));

      expect(field(definition, 'items')?.operators).toEqual([]);
      expect(findings).toContainEqual(
        expect.objectContaining({
          code: 'capability.field.unfilterable',
          path: ['fields', 4],
        }),
      );
    });
  });
});

describe('4.2 search (G15)', () => {
  /** The compensation console's 「搜索错误」, as batch 1 declared it. */
  const errorSearch: FieldDefinition = {
    name: 'keyword',
    label: 'Search errors',
    kind: 'search',
    searchFields: ['state.error.errorMsg', 'state.error.stackTrace'],
    searchMode: SearchMode.PHRASE,
  };
  const declared = ordersDefinition({
    fields: [...ordersDefinition().fields, errorSearch],
  });
  const searching = (
    search: QueryModelDescriptor['record']['search'],
  ): QueryModelDescriptor => {
    const base = ordersDescriptor();
    return { ...base, record: { ...base.record, search } };
  };
  const both = [SearchMode.TERMS, SearchMode.PHRASE];
  const errorFields = ['state.error.errorMsg', 'state.error.stackTrace'];

  it('keeps the phrase search where the model searches by phrase (Elasticsearch)', () => {
    const { definition, findings } = narrow(
      declared,
      searching({ modes: both, fields: errorFields }),
    );

    expect(findings).toEqual([]);
    expect(searchFieldOf(definition.fields)).toEqual(errorSearch);
  });

  it('draws no search box where the model has no full-text search (MongoDB without a text index)', () => {
    const { definition, findings } = narrow(declared, searching(undefined));

    expect(searchFieldOf(definition.fields)).toBeNull();
    expect(findings).toEqual([
      {
        code: 'capability.search.unavailable',
        severity: 'warning',
        path: ['fields', 4],
        params: { field: 'keyword' },
      },
    ]);
  });

  it("draws no search box where the model's search modes lack both", () => {
    const { definition } = narrow(
      declared,
      searching({ modes: [], fields: errorFields }),
    );

    expect(searchFieldOf(definition.fields)).toBeNull();
  });

  it('searches a phrase as words where the model matches words only, and notes it', () => {
    const { definition, findings } = narrow(
      declared,
      searching({ modes: [SearchMode.TERMS], fields: errorFields }),
    );

    expect(searchFieldOf(definition.fields)?.searchMode).toBe(SearchMode.TERMS);
    expect(codes(findings)).toEqual(['note capability.search.as-terms']);
  });

  it('never narrows words into a phrase', () => {
    const words = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { ...errorSearch, searchMode: SearchMode.TERMS },
      ],
    });
    const { definition } = narrow(
      words,
      searching({ modes: [SearchMode.PHRASE], fields: errorFields }),
    );

    expect(searchFieldOf(definition.fields)).toBeNull();
  });

  it('searches only the fields the model searches in', () => {
    const { definition, findings } = narrow(
      declared,
      searching({ modes: both, fields: ['state.error.errorMsg'] }),
    );

    expect(searchFieldOf(definition.fields)?.searchFields).toEqual([
      'state.error.errorMsg',
    ]);
    expect(findings).toEqual([
      expect.objectContaining({
        code: 'capability.search.fields-narrowed',
        params: { field: 'keyword', fields: 'state.error.stackTrace' },
      }),
    ]);
    // None in common: no search at all.
    expect(
      searchFieldOf(
        narrow(declared, searching({ modes: both, fields: ['other'] }))
          .definition.fields,
      ),
    ).toBeNull();
  });

  it('searches the whole model where the box names no fields, written by hand or by defineView', () => {
    // A model that searches model-wide, by words, in two of its fields.
    const model = searching({ modes: both, fields: errorFields });
    const byHand = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'keyword', label: 'Search', kind: 'search', searchFields: [] },
      ],
    });
    const defined = defineView(model, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: { id: 'Order', keyword: { search: { fields: [] } } },
    });
    // `defineView` writes what the author wrote.
    expect(
      defined.fields.find(entry => entry.name === 'keyword')?.searchFields,
    ).toEqual([]);

    for (const definition of [byHand, defined]) {
      // An empty list names no field, so nothing is narrowed away: the box
      // stays, as admission, the compiler and the wire read it.
      const narrowed = narrow(definition, model);
      expect(codes(narrowed.findings)).not.toContain(
        'warning capability.search.unavailable',
      );
      expect(searchFieldOf(narrowed.definition.fields)?.name).toBe('keyword');
      // What it sends is a search across the model: `fields: []` is the
      // client's spelling of "the backend's default search fields".
      expect(
        compileFilter(
          narrowed.definition.fields,
          {
            op: 'and',
            children: [
              {
                field: 'keyword',
                operator: FilterOperator.SEARCH,
                value: 'late',
              },
            ],
          },
          builtinFieldKindRegistry,
          { now: new Date('2026-11-10T00:00:00Z'), timeZone: 'UTC' },
        ),
      ).toEqual({
        op: 'search',
        query: 'late',
        fields: [],
        mode: SearchMode.TERMS,
      });
    }
  });
});

describe('4.3 sort and paging', () => {
  it('turns off a sort the path does not take, by the paging the view reads', () => {
    const descriptor = withField('amount', {
      sort: { paged: false, cursor: true },
    });
    const paged = narrow(ordersDefinition(), descriptor);
    const cursor = narrow(
      ordersDefinition({
        record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
      }),
      descriptor,
    );

    expect(field(paged.definition, 'amount')?.sortable).toBe(false);
    expect(codes(paged.findings)).toEqual([
      'warning capability.field.unsortable',
    ]);
    expect(field(cursor.definition, 'amount')?.sortable).toBe(true);
  });

  it('refuses paging the source does not offer', () => {
    const descriptor = ordersDescriptor();
    descriptor.record = { ...descriptor.record, paging: [PagingMode.CURSOR] };

    expect(narrow(ordersDefinition(), descriptor).findings).toEqual([
      {
        code: 'capability.record.paging',
        severity: 'error',
        path: ['record', 'paging'],
        params: { paging: 'paged' },
      },
    ]);
  });

  it('refuses a cursor the source ends on another field than the row key', () => {
    const cursor = ordersDefinition({
      record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
    });
    const ended = (appended: string) =>
      narrow(
        cursor,
        ordersDescriptor({
          constraints: [
            { type: QueryConstraintTypes.CURSOR_UNIQUE_SORT, appended },
          ],
        }),
      ).findings;

    expect(ended('id')).toEqual([]);
    expect(codes(ended('aggregateId'))).toEqual([
      'error capability.record.cursor-appended',
    ]);
  });

  it('asks a paged view for a condition where the source counts only what one narrows (Q3)', () => {
    const counted = ordersDescriptor({
      constraints: [{ type: QueryConstraintTypes.COUNT_REQUIRES_FILTER }],
    });

    expect(
      narrow(ordersDefinition(), counted).definition.record?.requiresFilter,
    ).toBe(true);
    // A cursor counts nothing.
    expect(
      narrow(
        ordersDefinition({
          record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
        }),
        counted,
      ).definition.record,
    ).not.toHaveProperty('requiresFilter');
  });

  it('refuses a row key the source cannot sort by', () => {
    const descriptor = withField('id', {
      sort: { paged: false, cursor: false },
    });

    expect(codes(narrow(ordersDefinition(), descriptor).findings)).toEqual([
      'warning capability.field.unsortable',
      'error capability.record.row-key-unsortable',
    ]);
  });

  it("bounds the sort by the source's, the row key taking one place", () => {
    const descriptor = ordersDescriptor();
    descriptor.limits = { ...descriptor.limits, maxSortFields: 3 };
    const declared = ordersDefinition();

    expect(narrow(declared, descriptor).definition.record?.maxSortFields).toBe(
      2,
    );
    // A lower bound the definition declares stands.
    declared.record = { ...declared.record!, maxSortFields: 1 };
    expect(narrow(declared, descriptor).definition.record?.maxSortFields).toBe(
      1,
    );
  });

  it("cuts a column's summaries to the metrics its path feeds", () => {
    const declared = ordersDefinition();
    declared.fields[3] = {
      ...declared.fields[3],
      summary: [AggregationFunction.SUM, AggregationMetricType.COUNT],
    };
    const descriptor = ordersDescriptor();
    descriptor.analysis = {
      ...descriptor.analysis,
      metrics: [AggregationMetricType.COUNT],
    };
    const { definition, findings } = narrow(declared, descriptor);

    expect(field(definition, 'amount')?.summary).toEqual([
      AggregationMetricType.COUNT,
    ]);
    expect(findings).toContainEqual(
      expect.objectContaining({
        code: 'capability.field.summary-narrowed',
        params: { field: 'amount', summaries: AggregationFunction.SUM },
      }),
    );
  });
});

describe('4.4 analysis', () => {
  it("cuts a field's groups and functions to what its path feeds", () => {
    const declared = ordersDefinition();
    declared.analysis!.fields[0] = {
      field: 'warehouse',
      groups: [AggregationGroupType.TERMS, AggregationGroupType.HISTOGRAM],
      functions: [],
    };
    const descriptor = withField('warehouse', {
      aggregate: {
        ...describedField('warehouse').aggregate!,
        groups: [AggregationGroupType.TERMS],
      },
    });
    const { definition, findings } = narrow(declared, descriptor);

    expect(definition.analysis?.fields[0].groups).toEqual([
      AggregationGroupType.TERMS,
    ]);
    expect(findings).toEqual([
      expect.objectContaining({
        code: 'capability.analysis.field-narrowed',
        params: {
          field: 'warehouse',
          dropped: `label.group.type.${AggregationGroupType.HISTOGRAM}`,
        },
      }),
    ]);
  });

  it('buckets dates by the units both declare, and offers no date histogram with none in common (#3489)', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'createdAt', label: 'Created', kind: 'datetime' },
      ],
    });
    declared.analysis!.fields.push({
      field: 'createdAt',
      groups: [AggregationGroupType.DATE_HISTOGRAM, AggregationGroupType.TERMS],
      functions: [],
      dateUnits: [
        AggregationDateUnit.MONTH,
        AggregationDateUnit.DAY,
        AggregationDateUnit.HOUR,
      ],
    });
    const base = ordersDescriptor();
    const described = (units: AggregationDateUnit[]): QueryModelDescriptor => ({
      ...base,
      fields: [...base.fields, describedField('createdAt')],
      analysis: { ...base.analysis, dateUnits: units },
    });

    const some = narrow(
      declared,
      described([AggregationDateUnit.DAY, AggregationDateUnit.MONTH]),
    );
    expect(some.definition.analysis?.fields[2]).toMatchObject({
      groups: [AggregationGroupType.DATE_HISTOGRAM, AggregationGroupType.TERMS],
      dateUnits: [AggregationDateUnit.MONTH, AggregationDateUnit.DAY],
    });
    expect(some.findings).toEqual([
      expect.objectContaining({
        code: 'capability.analysis.field-narrowed',
        params: {
          field: 'createdAt',
          dropped: `label.date-unit.${AggregationDateUnit.HOUR}`,
        },
      }),
    ]);

    const none = narrow(declared, described([AggregationDateUnit.YEAR]));
    expect(none.definition.analysis?.fields[2]).toMatchObject({
      groups: [AggregationGroupType.TERMS],
      dateUnits: [],
    });
  });

  it('takes a metric type the model does not offer off every field', () => {
    const declared = ordersDefinition();
    declared.analysis!.fields[1] = {
      field: 'amount',
      groups: [],
      functions: [AggregationFunction.SUM],
      distinctCount: true,
      percentile: true,
      any: true,
    };
    const descriptor = ordersDescriptor();
    descriptor.analysis = {
      ...descriptor.analysis,
      metrics: [AggregationMetricType.COUNT, AggregationMetricType.ANY],
    };
    const { definition } = narrow(declared, descriptor);

    expect(definition.analysis?.fields[1]).toEqual({
      field: 'amount',
      groups: [],
      functions: [],
      distinctCount: false,
      percentile: false,
      any: true,
    });
  });

  it('takes away the count, formulas and having where the model has none', () => {
    const declared = ordersDefinition();
    declared.analysis = {
      ...declared.analysis!,
      expressions: true,
      having: true,
    };
    const descriptor = ordersDescriptor();
    descriptor.analysis = {
      ...descriptor.analysis,
      metrics: [AggregationMetricType.NUMERIC],
      expressions: false,
      having: { metrics: [] },
    };
    const { definition, findings } = narrow(declared, descriptor);

    expect(definition.analysis).toMatchObject({
      count: false,
      expressions: false,
      having: false,
    });
    expect(codes(findings)).toEqual([
      'warning capability.analysis.count',
      'warning capability.analysis.expressions',
      'warning capability.analysis.having',
    ]);
  });

  it('narrows a nested element chain by full path, keeping both, losing the second, or ending at the first (#10666)', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'orders',
          label: 'Orders',
          kind: 'elementMatch',
          elements: [
            { name: 'sku', label: 'SKU', kind: 'string' },
            {
              name: 'lines',
              label: 'Lines',
              kind: 'elementMatch',
              elements: [{ name: 'qty', label: 'Qty', kind: 'number' }],
            },
          ],
        },
      ],
    });
    declared.analysis = {
      ...declared.analysis!,
      elements: [
        {
          path: 'orders',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
          ],
        },
        {
          path: 'lines',
          aggregations: [
            {
              field: 'qty',
              groups: [],
              functions: [AggregationFunction.SUM, AggregationFunction.AVG],
            },
          ],
        },
      ],
    };
    const base = ordersDescriptor();
    const withElements = (
      first: boolean,
      second: boolean,
    ): QueryModelDescriptor => ({
      ...base,
      fields: [
        ...base.fields,
        describedField('orders'),
        describedField('orders.sku', { scope: 'orders' }),
        describedField('orders.lines', { scope: 'orders' }),
        describedField('orders.lines.qty', {
          scope: 'orders.lines',
          aggregate: {
            ...describedField('x').aggregate!,
            functions: [AggregationFunction.SUM],
          },
        }),
      ],
      elements: [
        { path: 'orders', filter: true, aggregate: first },
        { path: 'orders.lines', filter: true, aggregate: second },
      ],
    });

    const both = narrow(declared, withElements(true, true));
    expect(both.definition.analysis?.elements).toEqual([
      {
        path: 'orders',
        aggregations: [
          { field: 'sku', groups: [AggregationGroupType.TERMS], functions: [] },
        ],
      },
      {
        path: 'lines',
        aggregations: [
          { field: 'qty', groups: [], functions: [AggregationFunction.SUM] },
        ],
      },
    ]);
    expect(codes(both.findings)).toEqual([
      'warning capability.analysis.field-narrowed',
    ]);

    const firstOnly = narrow(declared, withElements(true, false));
    expect(firstOnly.definition.analysis?.elements).toEqual([
      {
        path: 'orders',
        aggregations: [
          { field: 'sku', groups: [AggregationGroupType.TERMS], functions: [] },
        ],
      },
    ]);
    expect(firstOnly.findings).toEqual([
      {
        code: 'capability.analysis.element-unavailable',
        severity: 'warning',
        path: ['analysis', 'elements', 1],
        params: { path: 'orders.lines' },
      },
    ]);

    const neither = narrow(declared, withElements(false, true));
    expect(neither.definition.analysis?.elements).toEqual([]);
    expect(neither.findings).toEqual([
      {
        code: 'capability.analysis.element-unavailable',
        severity: 'warning',
        path: ['analysis', 'elements', 0],
        params: { path: 'orders' },
      },
    ]);
  });

  it("lowers the aggregation sizes to the entry's", () => {
    const declared = ordersDefinition();
    declared.analysis = { ...declared.analysis!, limits: { maxGroups: 2 } };
    const { definition } = narrow(declared, ordersDescriptor());

    expect(definition.analysis?.limits).toEqual({
      maxGroups: 2,
      maxMetrics: 16,
      maxElements: 4,
    });
  });

  it('takes the analysis away, as a warning, when not one metric is left', () => {
    const descriptor = ordersDescriptor();
    descriptor.analysis = { ...descriptor.analysis, metrics: [] };
    const { definition, findings } = narrow(ordersDefinition(), descriptor);

    expect(definition.analysis).toBeUndefined();
    expect(findings[findings.length - 1]).toEqual({
      code: 'capability.analysis.unavailable',
      severity: 'warning',
      path: ['analysis'],
    });
    expect(findings.every(found => found.severity !== 'error')).toBe(true);
  });
});

describe('a key under a dynamic pattern sorts and aggregates where it grants', () => {
  const pattern = (
    overrides: Partial<QueryModelDescriptor['dynamic'][number]> = {},
  ): QueryModelDescriptor['dynamic'][number] => ({
    pattern: 'tags.{key}',
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR as never,
    nullable: false,
    filter: { operators: [FilterOperator.EQ] },
    sort: { paged: false, cursor: false },
    ...overrides,
  });
  const declared = (paging: 'paged' | 'cursor' = 'paged') => {
    const definition = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'tags.color', label: 'Colour', kind: 'string', sortable: true },
      ],
      record: { rowKey: 'id', paging, layouts: ['table'] },
    });
    definition.analysis!.fields.push({
      field: 'tags.color',
      groups: [AggregationGroupType.TERMS, AggregationGroupType.HISTOGRAM],
      functions: [],
    });
    return definition;
  };
  const terms = {
    ...describedField('warehouse').aggregate!,
    groups: [AggregationGroupType.TERMS],
  };

  it('sorts by the paging the pattern grants', () => {
    const descriptor = ordersDescriptor({
      dynamic: [pattern({ sort: { paged: true, cursor: false } })],
    });
    const paged = narrow(declared(), descriptor);
    const cursor = narrow(declared('cursor'), descriptor);

    expect(field(paged.definition, 'tags.color')?.sortable).toBe(true);
    expect(codes(paged.findings)).not.toContain(
      'warning capability.field.unsortable',
    );
    expect(field(cursor.definition, 'tags.color')?.sortable).toBe(false);
    expect(codes(cursor.findings)).toContain(
      'warning capability.field.unsortable',
    );
  });

  it('groups by the terms the pattern grants, the rest narrowed away', () => {
    const descriptor = ordersDescriptor({
      dynamic: [pattern({ aggregate: terms })],
    });
    const { definition, findings } = narrow(declared(), descriptor);

    expect(
      definition.analysis?.fields.find(entry => entry.field === 'tags.color'),
    ).toMatchObject({ groups: [AggregationGroupType.TERMS] });
    expect(findings).toContainEqual(
      expect.objectContaining({
        code: 'capability.analysis.field-narrowed',
        params: {
          field: 'tags.color',
          dropped: `label.group.type.${AggregationGroupType.HISTOGRAM}`,
        },
      }),
    );
  });

  it('neither sorts nor aggregates where the pattern grants neither', () => {
    const { definition, findings } = narrow(
      declared(),
      ordersDescriptor({ dynamic: [pattern()] }),
    );

    expect(field(definition, 'tags.color')?.sortable).toBe(false);
    expect(codes(findings)).toContain('warning capability.field.unsortable');
    expect(definition.analysis?.fields.map(entry => entry.field)).toEqual([
      'warehouse',
      'amount',
    ]);
  });

  it('keeps only what every matched pattern grants', () => {
    const descriptor = ordersDescriptor({
      dynamic: [
        pattern({ sort: { paged: true, cursor: true }, aggregate: terms }),
        pattern({
          sort: { paged: true, cursor: false },
          aggregate: {
            ...terms,
            groups: [
              AggregationGroupType.TERMS,
              AggregationGroupType.HISTOGRAM,
            ],
            missingKey: false,
          },
        }),
      ],
    });

    expect(describedFieldOf(descriptor, 'tags.color')).toMatchObject({
      sort: { paged: true, cursor: false },
      aggregate: { groups: [AggregationGroupType.TERMS], missingKey: false },
    });
    // One pattern that cannot be aggregated leaves the key unaggregated.
    expect(
      describedFieldOf(
        ordersDescriptor({
          dynamic: [pattern({ aggregate: terms }), pattern()],
        }),
        'tags.color',
      )?.aggregate,
    ).toBeUndefined();
  });

  it('means what every matched pattern says its values mean', () => {
    const epoch = { type: QuerySemanticTypes.TEMPORAL_EPOCH } as const;
    const seconds = {
      type: QuerySemanticTypes.TEMPORAL_EPOCH,
      timeUnit: TimeUnit.SECONDS,
    } as const;
    const meaning = (...semantics: (QuerySemanticType | undefined)[]) =>
      describedFieldOf(
        ordersDescriptor({
          dynamic: semantics.map(semantic =>
            pattern(semantic ? { semantic } : {}),
          ),
        }),
        'tags.color',
      )?.semantic;

    expect(meaning(epoch)).toEqual(epoch);
    expect(meaning(epoch, epoch)).toEqual(epoch);
    // Two meanings, or one only some patterns say, leave the key none.
    expect(meaning(epoch, seconds)).toBeUndefined();
    expect(meaning(epoch, undefined)).toBeUndefined();
    expect(meaning()).toBeUndefined();
  });
});
