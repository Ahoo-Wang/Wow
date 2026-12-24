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
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import { compileAnalysis, drillGroups } from '../src/analysis/index.js';
import { crossDatasetDrillConditions } from '../src/analysis/drill.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
} from '../src/filter/index.js';
import type { FieldDefinition, RecordData } from '../src/model/index.js';
import { memorySource } from '../src/testing/index.js';
import { analysisConfig } from './fixtures.js';
import { drillConditions } from './fixtures/drill.js';

const SHANGHAI = 'Asia/Shanghai';
const context = { timeZone: SHANGHAI };

describe('the group without a value of a list under a non-array kind (#10510)', () => {
  const products: FieldDefinition = {
    name: 'products',
    label: 'Products',
    kind: 'reference',
    remote: 'p',
    list: true,
  };
  const customer: FieldDefinition = {
    name: 'customer',
    label: 'Customer',
    kind: 'reference',
    remote: 'c',
  };
  const flags: FieldDefinition = {
    name: 'flags',
    label: 'Flags',
    kind: 'enum',
    options: [{ value: 'VIP', label: 'VIP' }],
    list: true,
  };
  const listFields: FieldDefinition[] = [products, customer, flags];
  const groupOn = (field: string) =>
    analysisConfig({
      groups: [{ alias: field, field, type: AggregationGroupType.TERMS }],
    });

  it('asks IS_EMPTY for a list of references and selects as many records as the group counts', async () => {
    const records = [
      { id: '1', products: [] },
      { id: '2', products: null },
      { id: '3' },
      { id: '4', products: ['p-1'] },
    ];
    const source = memorySource(records);
    const config = groupOn('products');
    const agg = await source.aggregate(
      compileAnalysis(
        {
          id: 'orders',
          title: 'Orders',
          kind: 'data',
          source: 'orders',
          fields: listFields,
          analysis: {
            count: true,
            fields: [
              {
                field: 'products',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
            ],
          },
        },
        config,
        {
          kinds: builtinFieldKindRegistry,
          context: { now: new Date(0), timeZone: SHANGHAI },
        },
      ),
    );
    const missingRow = (agg.rows as RecordData[]).find(
      row => row.products === null,
    );
    expect(missingRow?.orders).toBe(3);

    const conditions = drillConditions(
      config,
      listFields,
      builtinFieldKindRegistry,
      missingRow!,
      context,
    );
    expect(conditions).toEqual([
      { field: 'products', operator: FilterOperator.IS_EMPTY, value: null },
    ]);
    const page = await source.paged({
      filter: compileFilter(
        listFields,
        { op: 'and', children: conditions! },
        builtinFieldKindRegistry,
        { now: new Date(0), timeZone: SHANGHAI },
      ),
      sort: [],
      pagination: { index: 1, size: 10 },
    });
    expect((page.list as RecordData[]).map(item => item.id)).toEqual([
      '1',
      '2',
      '3',
    ]);
    expect(page.list).toHaveLength(missingRow!.orders as number);
  });

  it('keeps IS_NULL for a reference to a single id', async () => {
    const records = [
      { id: '1', customer: null },
      { id: '2' },
      { id: '3', customer: 'c-1' },
    ];
    const source = memorySource(records);
    const config = groupOn('customer');
    const conditions = drillConditions(
      config,
      listFields,
      builtinFieldKindRegistry,
      { customer: null },
      context,
    );
    expect(conditions).toEqual([
      { field: 'customer', operator: FilterOperator.IS_NULL, value: null },
    ]);
    const page = await source.paged({
      filter: compileFilter(
        listFields,
        { op: 'and', children: conditions! },
        builtinFieldKindRegistry,
        { now: new Date(0), timeZone: SHANGHAI },
      ),
      sort: [],
      pagination: { index: 1, size: 10 },
    });
    expect((page.list as RecordData[]).map(item => item.id)).toEqual([
      '1',
      '2',
    ]);
  });

  it('offers no condition for an enum over a list unless emptyIsMissing is set, while drillGroups still names it', () => {
    const config = groupOn('flags');
    // drillGroups still names the group by IS_NULL so board presses on another dimension keep working.
    const grouped = drillGroups(
      config,
      listFields,
      builtinFieldKindRegistry,
      { flags: null },
      context,
    );
    expect(grouped?.[0]?.conditions).toEqual([
      { field: 'flags', operator: FilterOperator.IS_NULL, value: null },
    ]);
    expect(
      drillConditions(
        config,
        listFields,
        builtinFieldKindRegistry,
        { flags: null },
        context,
      ),
    ).toBeNull();

    const withEmptyIsMissing: FieldDefinition[] = [
      { ...flags, emptyIsMissing: true },
    ];
    expect(
      drillConditions(
        config,
        withEmptyIsMissing,
        builtinFieldKindRegistry,
        { flags: null },
        context,
      ),
    ).toEqual([
      { field: 'flags', operator: FilterOperator.IS_NULL, value: null },
    ]);

    // A list of references whose operators exclude IS_EMPTY behaves the same way.
    const noIsEmpty: FieldDefinition[] = [
      {
        ...products,
        operators: [FilterOperator.IN, FilterOperator.IS_NULL],
      },
    ];
    expect(
      drillConditions(
        groupOn('products'),
        noIsEmpty,
        builtinFieldKindRegistry,
        { products: null },
        context,
      ),
    ).toBeNull();
    expect(
      drillConditions(
        groupOn('products'),
        [{ ...noIsEmpty[0]!, emptyIsMissing: true }],
        builtinFieldKindRegistry,
        { products: null },
        context,
      ),
    ).toEqual([
      { field: 'products', operator: FilterOperator.IS_NULL, value: null },
    ]);
  });

  it('upgrades IS_NULL to IS_EMPTY or leaves unmatched in cross-dataset drill onto a list field', () => {
    const config = groupOn('flags');
    expect(
      crossDatasetDrillConditions(
        config,
        listFields,
        [flags],
        builtinFieldKindRegistry,
        { flags: null },
        context,
      ),
    ).toBeNull();

    // A source list-of-references without IS_EMPTY drilling onto a target that takes IS_EMPTY.
    const restrictedSource: FieldDefinition[] = [
      {
        ...products,
        operators: [FilterOperator.IN, FilterOperator.IS_NULL],
      },
    ];
    expect(
      crossDatasetDrillConditions(
        groupOn('products'),
        restrictedSource,
        [products],
        builtinFieldKindRegistry,
        { products: null },
        context,
      ),
    ).toEqual({
      conditions: [
        { field: 'products', operator: FilterOperator.IS_EMPTY, value: null },
      ],
      matched: [
        { sourceField: 'products', targetField: 'products', by: 'name' },
      ],
      unmatched: [],
    });
  });
});
