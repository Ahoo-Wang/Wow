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
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  defaultAnalysisConfig,
  defaultRecordConfig,
  emptyDashboardConfig,
  type DashboardDefinition,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolCallContext } from '../../src/core/contract.js';

export function toolCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return { signal: controller.signal };
}

const CONFIDENTIAL = { level: 'confidential', comparable: true } as const;

export function sensitiveOrdersDefinition(): DataViewDefinition {
  const def: DataViewDefinition = {
    id: 'secret-orders',
    kind: 'data',
    source: 'secret-orders',
    title: 'Orders',
    recordNoun: 'Order',
    timeField: 'createdAt',
    access: {
      scoped: false,
      maskedColumns: ['cost'],
    },
    fields: [
      { name: 'id', label: 'ID', kind: 'string', sortable: true },
      {
        name: 'region',
        label: 'Region',
        kind: 'enum',
        sortable: true,
        options: [
          { value: 'north', label: 'North' },
          { value: 'south', label: 'South' },
        ],
      },
      {
        name: 'ssn',
        label: 'SSN',
        kind: 'string',
        sensitivity: CONFIDENTIAL,
        options: [
          { value: 'ssn-vip', label: 'Executive VIP' },
          { value: 'ssn-std', label: 'Standard' },
        ],
      },
      {
        name: 'cost',
        label: 'Cost',
        kind: 'number',
        sortable: true,
      },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        sortable: true,
      },
      {
        name: 'createdAt',
        label: 'Created At',
        kind: 'datetime',
        sortable: true,
      },
      {
        name: 'q',
        label: 'Search',
        kind: 'search',
        searchFields: ['region', 'ssn'],
      },
      {
        name: 'items',
        label: 'Items',
        kind: 'elementMatch',
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          {
            name: 'unitCost',
            label: 'Unit Cost',
            kind: 'number',
            sensitivity: CONFIDENTIAL,
          },
        ],
      },
    ],
    metrics: [
      {
        name: 'vipRevenue',
        title: 'VIP Revenue',
        metric: {
          type: AggregationMetricType.NUMERIC,
          alias: 'vipRevenue',
          function: AggregationFunction.SUM,
          expression: { type: 'field', field: 'amount' },
          filter: {
            op: FilterOperator.EQ,
            field: 'ssn',
            value: '999-secret-000',
          },
        },
      },
    ],
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table', 'card'],
    },
    analysis: {
      count: true,
      expressions: true,
      having: true,
      metricSort: true,
      dense: true,
      fields: [
        {
          field: 'region',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'ssn',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'cost',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
      ],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
            {
              field: 'unitCost',
              groups: [],
              functions: [AggregationFunction.SUM],
            },
          ],
        },
      ],
    },
    views: [],
  };

  def.views = [
    {
      id: 'all',
      title: 'All Orders',
      config: defaultRecordConfig(def),
    },
    {
      id: 'by-region',
      title: 'Orders by Region',
      config: {
        ...defaultAnalysisConfig(def),
        groups: [
          {
            type: AggregationGroupType.TERMS,
            field: 'region',
            alias: 'region',
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'totalCost',
            function: AggregationFunction.SUM,
            expression: { type: 'field', field: 'cost' },
          },
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'totalAmount',
            function: AggregationFunction.SUM,
            expression: { type: 'field', field: 'amount' },
          },
        ],
        sort: [],
        chart: {
          type: 'bar',
          cartesian: {
            x: 'region',
            series: [{ metric: 'totalAmount' }],
          },
        },
      },
    },
  ];
  return def;
}

export function publicBillingDefinition(): DataViewDefinition {
  const def: DataViewDefinition = {
    id: 'public-billing',
    kind: 'data',
    source: 'public-billing',
    title: 'Public Billing',
    fields: [
      { name: 'id', label: 'ID', kind: 'string', sortable: true },
      {
        name: 'region',
        label: 'Region',
        kind: 'enum',
        options: [
          { value: 'north', label: 'North' },
          { value: 'south', label: 'South' },
        ],
      },
      { name: 'ssn', label: 'Reference Code', kind: 'string' },
      { name: 'amount', label: 'Amount', kind: 'number' },
    ],
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table'],
    },
    views: [],
  };
  def.views = [
    {
      id: 'all',
      title: 'All Billing',
      config: defaultRecordConfig(def),
    },
  ];
  return def;
}

export function createWithheldEngine(options?: {
  readonly rows?: readonly Record<string, unknown>[];
  readonly boardDef?: DashboardDefinition;
}) {
  const ordersDef = sensitiveOrdersDefinition();
  const billingDef = publicBillingDefinition();
  const boardDef: DashboardDefinition = options?.boardDef ?? {
    id: 'exec-board',
    kind: 'dashboard',
    title: 'Executive Board',
    views: [
      {
        id: 'main',
        title: 'Main Board',
        config: emptyDashboardConfig(),
      },
    ],
  };
  const rows = options?.rows ?? [
    {
      id: 'o1',
      region: 'north',
      ssn: 'ssn-vip',
      cost: 4200,
      amount: 10000,
      createdAt: '2026-06-01T00:00:00Z',
      items: [{ sku: 'A1', unitCost: 700 }],
    },
    {
      id: 'o2',
      region: 'south',
      ssn: 'ssn-std',
      cost: 1500,
      amount: 5000,
      createdAt: '2026-06-02T00:00:00Z',
      items: [{ sku: 'B2', unitCost: 300 }],
    },
  ];
  const store = new MemoryViewStore();
  const engine = new ViewEngine({
    resources: [
      { definition: ordersDef, source: memorySource(rows) },
      { definition: billingDef, source: memorySource([]) },
      { definition: boardDef },
    ],
    store,
  });
  return { engine, store, ordersDef, billingDef, boardDef };
}
