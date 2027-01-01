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
  AggregationFunction,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  AggregationExpressionType,
  DeletionState,
  FilterOperator,
  SortDirection,
  type AggregationQuery,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../src/index.js';
import { memorySource } from '../src/testing/index.js';

const ALL = {
  op: FilterOperator.DELETION,
  state: DeletionState.ALL,
} as const;

describe('memorySource ROOT grouping with shared nested objects', () => {
  it('matches deep-copy parity across grouping, count, sum, and tie-breaking when parents share an element object', async () => {
    const sharedLine = { sku: 'SKU-SHARED', qty: 3, price: 10 };
    const sharedRecords: RecordData[] = [
      {
        aggregateId: 'o-2',
        tenantId: 't-1',
        version: 1,
        deleted: false,
        state: {
          region: 'north',
          lines: [sharedLine, { sku: 'SKU-Z', qty: 2 }],
        },
      },
      {
        aggregateId: 'o-1',
        tenantId: 't-1',
        version: 1,
        deleted: false,
        state: { region: 'north', lines: [{ sku: 'SKU-A', qty: 4 }] },
      },
      {
        aggregateId: 'o-3',
        tenantId: 't-1',
        version: 1,
        deleted: false,
        state: { region: 'south', lines: [sharedLine] },
      },
    ];
    // JSON round-trip allocates independent nested objects (unlike structuredClone,
    // which preserves intra-graph aliases).
    const independentRecords = JSON.parse(
      JSON.stringify(sharedRecords),
    ) as RecordData[];
    expect((sharedRecords[0]!.state as { lines: unknown[] }).lines[0]).toBe(
      (sharedRecords[2]!.state as { lines: unknown[] }).lines[0],
    );
    expect(
      (independentRecords[0]!.state as { lines: unknown[] }).lines[0],
    ).not.toBe((independentRecords[2]!.state as { lines: unknown[] }).lines[0]);

    const query: AggregationQuery = {
      filter: ALL,
      elements: [{ path: 'state.lines' }],
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'state.region',
          alias: 'region',
          scope: AggregationGroupScope.ROOT,
        },
      ],
      metrics: [
        { type: AggregationMetricType.COUNT, alias: 'lineCount' },
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: { type: AggregationExpressionType.FIELD, field: 'qty' },
          alias: 'totalQty',
        },
        {
          type: AggregationMetricType.ANY,
          field: 'sku',
          alias: 'sampleSku',
        },
      ],
      sort: [{ field: 'region', direction: SortDirection.ASC }],
    };

    const fromShared = await memorySource(sharedRecords).aggregate(query);
    const fromIndependent =
      await memorySource(independentRecords).aggregate(query);

    expect(fromShared.rows).toEqual(fromIndependent.rows);
    expect(fromShared.rows).toEqual([
      { region: 'north', lineCount: 3, totalQty: 9, sampleSku: 'SKU-A' },
      { region: 'south', lineCount: 1, totalQty: 3, sampleSku: 'SKU-SHARED' },
    ]);
  });

  it('matches deep-copy parity across multi-level unwind with shared intermediate and leaf objects', async () => {
    const sharedLeaf = { code: 'L1', weight: 5 };
    const sharedGroup = { label: 'box', items: [sharedLeaf, sharedLeaf] };
    const sharedRecords: RecordData[] = [
      {
        aggregateId: 'p-1',
        deleted: false,
        state: { warehouse: 'CN', packages: [sharedGroup] },
      },
      {
        aggregateId: 'p-2',
        deleted: false,
        state: { warehouse: 'EU', packages: [sharedGroup] },
      },
      {
        aggregateId: 'p-3',
        deleted: false,
        state: { warehouse: 'US', packages: [sharedGroup] },
      },
    ];
    const independentRecords = JSON.parse(
      JSON.stringify(sharedRecords),
    ) as RecordData[];
    expect(
      (sharedRecords[0]!.state as { packages: unknown[] }).packages[0],
    ).toBe((sharedRecords[1]!.state as { packages: unknown[] }).packages[0]);
    expect(
      (independentRecords[0]!.state as { packages: unknown[] }).packages[0],
    ).not.toBe(
      (independentRecords[1]!.state as { packages: unknown[] }).packages[0],
    );

    const query: AggregationQuery = {
      filter: ALL,
      elements: [{ path: 'state.packages' }, { path: 'items' }],
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'state.warehouse',
          alias: 'warehouse',
          scope: AggregationGroupScope.ROOT,
        },
      ],
      metrics: [
        { type: AggregationMetricType.COUNT, alias: 'leafCount' },
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'weight',
          },
          alias: 'totalWeight',
        },
      ],
      sort: [{ field: 'warehouse', direction: SortDirection.ASC }],
    };

    const fromShared = await memorySource(sharedRecords).aggregate(query);
    const fromIndependent =
      await memorySource(independentRecords).aggregate(query);

    expect(fromShared.rows).toEqual(fromIndependent.rows);
    expect(fromShared.rows).toEqual([
      { warehouse: 'CN', leafCount: 2, totalWeight: 10 },
      { warehouse: 'EU', leafCount: 2, totalWeight: 10 },
      { warehouse: 'US', leafCount: 2, totalWeight: 10 },
    ]);
  });
});
