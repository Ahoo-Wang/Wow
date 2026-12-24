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

import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  DEFAULT_RUNTIME_LIMITS,
  MemoryViewStore,
  validateFilter,
  validateRecord,
  ViewEngine,
  type SortDirectionName,
  type ViewInstance,
} from '../src/index.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { validateDataConfig } from '../src/runtime/execute.js';
import { DataWorkbench } from '../src/ui/index.js';
import {
  ordersDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';
import {
  FilterOperator,
  QueryConstraintTypes,
  QueryValueKind,
  QueryValueTypes,
  SensitivityLevel,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

function withFields(
  fields: QueryModelDescriptor['fields'],
  overrides: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  return ordersDescriptor({ fields, ...overrides });
}

const narrow = (descriptor: QueryModelDescriptor) =>
  narrowDefinition(ordersDefinition(), descriptor, builtinFieldKindRegistry);

describe('a protected field (#3519)', () => {
  it('keeps its column, loses every comparison, and is said once as protected', () => {
    const { definition, findings } = narrow(
      withFields([
        ...ordersDescriptor().fields.filter(field => field.path !== 'status'),
        describedField('status', {
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL as never,
            comparable: false,
          },
          filter: { operators: [] },
          sort: { paged: false, cursor: true },
        }),
      ]),
    );

    const status = definition.fields.find(field => field.name === 'status');
    expect(status?.operators).toEqual([]);
    expect(findings.map(found => found.code)).toEqual([
      'capability.field.protected',
    ]);
  });
});

describe('a deprecated field (#3519)', () => {
  const deprecated = (message?: string) =>
    withFields(
      ordersDescriptor().fields.map(field =>
        field.path === 'warehouse'
          ? describedField('warehouse', {
              deprecated: message === undefined ? {} : { message },
            })
          : field,
      ),
    );

  it('is still offered and queried, and carries the reason', () => {
    const plain = narrow(deprecated());
    const because = narrow(deprecated('Use region.'));

    expect(
      plain.definition.fields.find(field => field.name === 'warehouse')
        ?.deprecated,
    ).toEqual({});
    expect(plain.findings.map(found => found.code)).toEqual([
      'capability.field.deprecated',
    ]);
    expect(because.findings).toEqual([
      expect.objectContaining({
        code: 'capability.field.deprecated-because',
        params: { field: 'warehouse', reason: 'Use region.' },
      }),
    ]);
  });

  it('warns a view that uses it, without holding its query', () => {
    const { definition } = narrow(deprecated('Use region.'));
    const context = {
      definition,
      kinds: builtinFieldKindRegistry,
      limits: DEFAULT_RUNTIME_LIMITS,
    };
    const using = recordConfig({
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      },
    });

    expect(validateDataConfig(context, using)).toEqual([
      {
        code: 'view.field.deprecated-because',
        severity: 'warning',
        path: [],
        params: { field: 'Warehouse', reason: 'Use region.' },
      },
    ]);
    expect(validateDataConfig(context, recordConfig())).toEqual([]);
  });

  it('wears a badge in the condition picker', async () => {
    const saved: ViewInstance = {
      id: 'mine',
      definitionId: 'orders',
      title: 'Mine',
      scope: 'personal',
      revision: '1',
      config: recordConfig(),
    };
    const descriptor = deprecated();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({ describe: () => Promise.resolve(read(descriptor)) }),
      ),
      store: new MemoryViewStore({ instances: [saved] }),
    });
    render(
      <DataWorkbench engine={engine} definitionId="orders" instanceId="mine" />,
    );
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: /^Filter/ }));
    await user.click(await screen.findByRole('button', { name: 'Add' }));
    const picker = await screen.findByRole('dialog');
    const box = within(picker).getByRole('checkbox', { name: /Warehouse/ });
    expect(box.closest('[data-slot="field"]')?.textContent).toContain(
      'Deprecated',
    );
  });
});

describe('the storage facts of #3515', () => {
  it('notes a presence condition on a field whose empty value reads as missing', () => {
    const { definition } = narrow(
      ordersDescriptor({
        constraints: [
          {
            type: QueryConstraintTypes.NULL_OR_EMPTY_AS_MISSING,
            fields: ['warehouse'],
          },
        ],
      }),
    );
    expect(
      definition.fields.find(field => field.name === 'warehouse')
        ?.emptyIsMissing,
    ).toBe(true);

    const tree = {
      op: 'and' as const,
      children: [
        {
          field: 'warehouse',
          operator: FilterOperator.IS_NOT_NULL,
          value: null,
        },
        {
          field: 'status',
          operator: FilterOperator.IS_NULL,
          value: null,
        },
      ],
    };
    expect(
      validateFilter(definition.fields, tree, builtinFieldKindRegistry),
    ).toEqual([
      {
        code: 'filter.presence.empty-is-missing',
        severity: 'note',
        path: ['children', 0],
        params: { field: 'warehouse' },
      },
    ]);
  });

  it('refuses a sort by two arrays the source cannot order together', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'tags', label: 'Tags', kind: 'array', sortable: true },
        { name: 'codes', label: 'Codes', kind: 'array', sortable: true },
      ],
    });
    const base = ordersDescriptor();
    const { definition } = narrowDefinition(
      declared,
      {
        ...base,
        fields: [
          ...base.fields,
          describedField('tags'),
          describedField('codes'),
        ],
        constraints: [
          {
            type: QueryConstraintTypes.PARALLEL_ARRAY_SORT,
            fields: ['tags', 'codes'],
          },
        ],
      },
      builtinFieldKindRegistry,
    );

    const codes = (sort: { field: string; direction: SortDirectionName }[]) =>
      validateRecord(
        definition,
        recordConfig({ sort }),
        builtinFieldKindRegistry,
      ).map(found => found.code);
    expect(
      codes([
        { field: 'tags', direction: SortDirection.ASC },
        { field: 'amount', direction: SortDirection.DESC },
        { field: 'codes', direction: SortDirection.ASC },
      ]),
    ).toContain('record.sort.parallel-arrays');
    expect(
      codes([
        { field: 'tags', direction: SortDirection.ASC },
        { field: 'amount', direction: SortDirection.DESC },
      ]),
    ).not.toContain('record.sort.parallel-arrays');
  });

  it('never compares a whole array for equality (ARRAY_EQUALITY)', () => {
    // An array is matched by its elements; no built-in kind of a list
    // offers EQ or NE, so the engine never writes what the constraint refuses.
    for (const id of ['array', 'elementMatch'])
      expect(builtinFieldKindRegistry.get(id)?.operators).not.toEqual(
        expect.arrayContaining([FilterOperator.EQ]),
      );
  });

  it('marks paths whose descriptor kind is array, not scalar, even when every operator is admitted (#10510)', () => {
    const allOperators = Object.values(FilterOperator);
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'products', label: 'Products', kind: 'reference', remote: 'p' },
        { name: 'customer', label: 'Customer', kind: 'reference', remote: 'c' },
        {
          name: 'flags',
          label: 'Flags',
          kind: 'enum',
          options: [{ value: 'VIP', label: 'VIP' }],
        },
        { name: 'attrs.tags', label: 'Attr tags', kind: 'string' },
        { name: 'meta.note', label: 'Meta note', kind: 'string' },
        { name: 'mixed.key', label: 'Mixed', kind: 'string' },
      ],
    });
    const base = ordersDescriptor();
    const { definition } = narrowDefinition(
      declared,
      {
        ...base,
        fields: [
          ...base.fields,
          describedField('products', {
            kind: QueryValueKind.ARRAY,
            filter: { operators: allOperators },
          }),
          describedField('customer', {
            kind: QueryValueKind.SCALAR,
            filter: { operators: allOperators },
          }),
          describedField('flags', {
            kind: QueryValueKind.ARRAY,
            filter: { operators: allOperators },
          }),
        ],
        dynamic: [
          {
            pattern: 'attrs.{key}',
            types: [QueryValueTypes.STRING],
            kind: QueryValueKind.ARRAY,
            nullable: true,
            filter: { operators: allOperators },
            sort: { paged: false, cursor: false },
          },
          {
            pattern: 'meta.{key}',
            types: [QueryValueTypes.STRING],
            kind: QueryValueKind.SCALAR,
            nullable: true,
            filter: { operators: allOperators },
            sort: { paged: false, cursor: false },
          },
          {
            pattern: 'mixed.{key}',
            types: [QueryValueTypes.STRING],
            kind: QueryValueKind.ARRAY,
            nullable: true,
            filter: { operators: allOperators },
            sort: { paged: false, cursor: false },
          },
          {
            pattern: 'mixed.{key}',
            types: [QueryValueTypes.STRING],
            kind: QueryValueKind.SCALAR,
            nullable: true,
            filter: { operators: allOperators },
            sort: { paged: false, cursor: false },
          },
        ],
      },
      builtinFieldKindRegistry,
    );
    const listOf = (name: string) =>
      definition.fields.find(field => field.name === name)?.list;
    expect(listOf('products')).toBe(true);
    expect(listOf('flags')).toBe(true);
    expect(listOf('attrs.tags')).toBe(true);
    expect(listOf('customer')).toBeUndefined();
    expect(listOf('warehouse')).toBeUndefined();
    expect(listOf('meta.note')).toBeUndefined();
    expect(listOf('mixed.key')).toBeUndefined();
  });
});
