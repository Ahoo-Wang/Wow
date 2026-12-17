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

/**
 * A reference read as names (D354 ⑤): the server sorts and searches the
 * stored id, never the name shown, so it sorts only where the definition
 * asks and says so, a saved sort or a search on it is refused with the fix,
 * and its emptiness is a question of its own.
 */

import {
  AggregationGroupType,
  filter,
  FilterOperator,
  QueryValueKind,
  QueryValueTypes,
  SortDirection,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileFilter,
  defineView,
  projectRecord,
  validateDefinition,
  validateRecord,
  type DataViewDefinition,
  type FieldDefinition,
  type FilterTree,
} from '../src/index.js';
import { describeFilter } from '../src/filter/describe.js';
import { referenceFieldKind } from '../src/filter/kinds/reference.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { recordMessages } from '../src/ui/messages/record.js';
import { definitionMessages } from '../src/ui/messages/definition.js';
import { zhCN } from '../src/ui/messages/zh-CN.js';
import { ordersDefinition, recordConfig } from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const customer: FieldDefinition = {
  name: 'customerId',
  label: 'Customer',
  kind: 'reference',
  remote: 'customers',
};

function withCustomer(
  over: Partial<FieldDefinition> = {},
  more: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: [...base.fields, { ...customer, ...over }],
    ...more,
  });
}

function descriptor(
  granted: Pick<
    QueryModelDescriptor['dynamic'][number],
    'sort' | 'aggregate'
  > = {
    sort: { paged: false, cursor: false },
  },
): QueryModelDescriptor {
  return ordersDescriptor({
    fields: [
      describedField('id'),
      describedField('customerId'),
      describedField('status'),
    ],
    dynamic: [
      {
        pattern: 'state.tags.{key}',
        types: [QueryValueTypes.INTEGER],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        filter: { operators: [FilterOperator.EQ, FilterOperator.GT] },
        ...granted,
        excludedKeys: [['color']],
      },
    ],
  });
}

const define = (
  fields: Parameters<typeof defineView>[1]['fields'],
  from: QueryModelDescriptor = descriptor(),
) =>
  defineView(from, {
    id: 'orders',
    source: 'orders',
    title: 'Orders',
    fields,
  });

const fieldOf = (definition: DataViewDefinition, name: string) =>
  definition.fields.find(field => field.name === name);

describe('defineView on a reference read as names', () => {
  it('offers no sort on it by default, though the descriptor sorts, and stays closed when reopened', () => {
    const definition = define({
      id: 'Order',
      customerId: {
        label: 'Customer',
        kind: 'reference',
        more: { remote: 'customers' },
      },
    });
    expect(fieldOf(definition, 'customerId')?.sortable).toBeUndefined();
    expect(definition.described?.open?.sort).not.toContain('customerId');
    // A path read as itself still sorts by default and stays open.
    expect(fieldOf(definition, 'id')?.sortable).toBe(true);
    expect(definition.described?.open?.sort).toContain('id');

    // Runtime narrowing against an online descriptor that sorts the field
    // must not reopen `sortable: true` or derive `sortsById: true`.
    const narrowed = narrowDefinition(
      definition,
      descriptor(),
      builtinFieldKindRegistry,
    ).definition;
    expect(fieldOf(narrowed, 'customerId')?.sortable).toBeUndefined();
    const column = projectRecord(
      narrowed,
      recordConfig({
        table: { columns: [{ field: 'id' }, { field: 'customerId' }] },
      }),
      { total: 0, exact: true, list: [] },
    ).columns.find(entry => entry.field === 'customerId');
    expect(column?.sortable).toBe(false);
    expect(column?.sortsById).toBeUndefined();
  });

  it('keeps explicit sortable: false closed on a reference read as names', () => {
    const definition = define({
      id: 'Order',
      customerId: {
        label: 'Customer',
        kind: 'reference',
        sortable: false,
        more: { remote: 'customers' },
      },
    });
    expect(fieldOf(definition, 'customerId')?.sortable).toBeUndefined();
    expect(definition.described?.open?.sort).not.toContain('customerId');
    const narrowed = narrowDefinition(
      definition,
      descriptor(),
      builtinFieldKindRegistry,
    ).definition;
    expect(fieldOf(narrowed, 'customerId')?.sortable).toBeUndefined();
  });

  it('sorts by the id where the spec says `sortable: true`, including when reopened on a sortable store', () => {
    const unsortedSnapshot = ordersDescriptor({
      fields: [
        describedField('id'),
        describedField('customerId', {
          sort: { paged: false, cursor: false },
        }),
      ],
    });
    const definition = define(
      {
        id: 'Order',
        customerId: {
          label: 'Customer',
          kind: 'reference',
          sortable: true,
          more: { remote: 'customers' },
        },
      },
      unsortedSnapshot,
    );
    expect(fieldOf(definition, 'customerId')?.sortable).toBeUndefined();
    expect(definition.described?.open?.sort).toContain('customerId');

    const narrowed = narrowDefinition(
      definition,
      descriptor(),
      builtinFieldKindRegistry,
    ).definition;
    expect(fieldOf(narrowed, 'customerId')?.sortable).toBe(true);
    const column = projectRecord(
      narrowed,
      recordConfig({
        table: { columns: [{ field: 'id' }, { field: 'customerId' }] },
      }),
      { total: 0, exact: true, list: [] },
    ).columns.find(entry => entry.field === 'customerId');
    expect(column?.sortable).toBe(true);
    expect(column?.sortsById).toBe(true);

    // Also stays sortable when the snapshot itself already grants sort.
    const sortableDefinition = define({
      id: 'Order',
      customerId: {
        label: 'Customer',
        kind: 'reference',
        sortable: true,
        more: { remote: 'customers' },
      },
    });
    expect(fieldOf(sortableDefinition, 'customerId')?.sortable).toBe(true);
    expect(sortableDefinition.described?.open?.sort).toContain('customerId');
  });

  it('keeps the default for a reference with no remote', () => {
    const definition = define({
      id: 'Order',
      customerId: { label: 'Customer', kind: 'reference' },
    });
    expect(fieldOf(definition, 'customerId')?.sortable).toBe(true);
    expect(definition.described?.open?.sort).toContain('customerId');
  });
});

describe('defineView on a dynamic key', () => {
  it("reads its kind off the pattern's types, so it needs no `kind`", () => {
    const definition = define({ id: 'Order', 'state.tags.size': 'Size' });
    expect(fieldOf(definition, 'state.tags.size')).toMatchObject({
      kind: 'number',
    });
    expect(
      definition.described?.findings.map(found => found.code),
    ).not.toContain('definition.field.kind-unknown');
    // The pattern grants no sort, nor any aggregation.
    expect(fieldOf(definition, 'state.tags.size')?.sortable).toBeUndefined();
    expect(definition.analysis?.fields.map(entry => entry.field)).not.toContain(
      'state.tags.size',
    );
  });

  it('sorts and groups it where the pattern grants', () => {
    const definition = define(
      { id: 'Order', 'state.tags.size': 'Size' },
      descriptor({
        sort: { paged: true, cursor: false },
        aggregate: {
          ...describedField('status').aggregate!,
          groups: [AggregationGroupType.TERMS],
        },
      }),
    );
    expect(fieldOf(definition, 'state.tags.size')?.sortable).toBe(true);
    expect(
      definition.analysis?.fields.find(
        entry => entry.field === 'state.tags.size',
      ),
    ).toMatchObject({ groups: [AggregationGroupType.TERMS] });
  });

  it('finds no kind for a key the pattern excludes and nothing declares', () => {
    const definition = define({ id: 'Order', 'state.tags.color': 'Color' });
    expect(fieldOf(definition, 'state.tags.color')).toBeUndefined();
    expect(definition.described?.findings.map(found => found.code)).toContain(
      'definition.field.undescribed',
    );
  });
});

describe('the column of a reference read as names', () => {
  const columns = (definition: DataViewDefinition) =>
    projectRecord(
      definition,
      recordConfig({
        table: { columns: [{ field: 'id' }, { field: 'customerId' }] },
      }),
      { total: 0, exact: true, list: [] },
    ).columns;
  const byId = (definition: DataViewDefinition) =>
    columns(definition).find(column => column.field === 'customerId')
      ?.sortsById;

  it('says it sorts by id where it sorts', () => {
    expect(byId(withCustomer({ sortable: true }))).toBe(true);
    expect(
      columns(withCustomer({ sortable: true })).find(
        column => column.field === 'id',
      )?.sortsById,
    ).toBeUndefined();
  });

  it('says nothing where it does not sort, or reads as its id', () => {
    expect(byId(withCustomer())).toBeUndefined();
    expect(
      byId(withCustomer({ sortable: true, remote: undefined })),
    ).toBeUndefined();
  });
});

describe('admitting a sort on a reference read as names', () => {
  const sortBy = (definition: DataViewDefinition) =>
    validateRecord(
      definition,
      recordConfig({
        sort: [{ field: 'customerId', direction: SortDirection.ASC }],
      }),
      builtinFieldKindRegistry,
    );

  it('refuses it where the field does not sort, naming the fix', () => {
    const found = sortBy(withCustomer());
    expect(found).toEqual([
      expect.objectContaining({
        code: 'record.sort.reference-label',
        path: ['sort', 0, 'field'],
        params: { field: 'customerId' },
      }),
    ]);
    expect(recordMessages['record.sort.reference-label']).toContain(
      'customerName',
    );
    expect(zhCN['record.sort.reference-label']).toContain('customerName');
  });

  it('admits it where the definition says it sorts', () => {
    expect(sortBy(withCustomer({ sortable: true }))).toEqual([]);
  });

  it('keeps the plain refusal for a field that holds what it shows', () => {
    const plain = ordersDefinition();
    expect(
      validateRecord(
        plain,
        recordConfig({
          sort: [{ field: 'warehouse', direction: SortDirection.ASC }],
        }),
        builtinFieldKindRegistry,
      ).map(found => found.code),
    ).toEqual(['record.sort.not-sortable']);
  });
});

describe('admitting a search on a reference read as names', () => {
  const searching = (over: Partial<FieldDefinition> = {}) =>
    withCustomer(over, {}).fields.concat({
      name: 'q',
      label: 'Search',
      kind: 'search',
      searchFields: ['warehouse', 'customerId'],
    });

  it('refuses it, naming the field and the fix', () => {
    const found = validateDefinition(
      ordersDefinition({ fields: searching() }),
      builtinFieldKindRegistry,
    ).filter(entry => entry.code === 'definition.search.reference-label');
    expect(found).toEqual([
      expect.objectContaining({
        severity: 'error',
        params: { field: 'q', references: 'customerId' },
      }),
    ]);
    expect(definitionMessages['definition.search.reference-label']).toContain(
      'customerName',
    );
    expect(zhCN['definition.search.reference-label']).toContain('customerName');
  });

  it('admits a reference read as its id', () => {
    expect(
      validateDefinition(
        ordersDefinition({ fields: searching({ remote: undefined }) }),
        builtinFieldKindRegistry,
      ).map(entry => entry.code),
    ).not.toContain('definition.search.reference-label');
  });
});

describe('a reference with no entries', () => {
  const customers: FieldDefinition = {
    ...customer,
    name: 'customerIds',
    label: 'Customers',
  };
  const narrowed = (operators: FilterOperator[]) =>
    narrowDefinition(
      ordersDefinition({ fields: [ordersDefinition().fields[0], customers] }),
      ordersDescriptor({
        fields: [
          describedField('id'),
          describedField('customerIds', {
            kind: QueryValueKind.ARRAY,
            filter: { operators },
          }),
        ],
      }),
      builtinFieldKindRegistry,
    ).definition.fields[1];
  const offered = (field: FieldDefinition) =>
    field.operators ?? referenceFieldKind.operators;

  it('is offered where the descriptor admits it', () => {
    const field = narrowed([
      FilterOperator.IN,
      FilterOperator.NOT_IN,
      FilterOperator.IS_EMPTY,
      FilterOperator.IS_NULL,
    ]);
    expect(offered(field)).toContain(FilterOperator.IS_EMPTY);
  });

  it('is not offered where it does not', () => {
    const field = narrowed([FilterOperator.IN, FilterOperator.NOT_IN]);
    expect(offered(field)).not.toContain(FilterOperator.IS_EMPTY);
  });

  it('asks for no ids, compiles and is described', () => {
    const definition = ordersDefinition({
      fields: [...ordersDefinition().fields, customers],
    });
    const tree: FilterTree = {
      op: 'and',
      children: [
        {
          field: 'customerIds',
          operator: FilterOperator.IS_EMPTY,
          value: { items: [] },
        },
      ],
    };
    expect(
      referenceFieldKind.editor(FilterOperator.IS_EMPTY, customers),
    ).toEqual({ input: 'none' });
    expect(
      compileFilter(definition.fields, tree, builtinFieldKindRegistry, {
        now: new Date(0),
        timeZone: 'UTC',
      }),
    ).toEqual(
      // An empty list, or none at all, as the array kind reads it.
      filter.or([filter.isEmpty('customerIds'), filter.isNull('customerIds')]),
    );
    expect(
      describeFilter(definition.fields, tree, builtinFieldKindRegistry),
    ).toMatchObject([{ relation: 'has-no-entries', value: { kind: 'none' } }]);
  });
});
