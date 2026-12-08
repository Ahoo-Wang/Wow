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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  DatasetResources,
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type AnalysisViewConfig,
  type DashboardDefinition,
  type DashboardViewConfig,
  type DatasetDuplicate,
  type DatasetOverrides,
  type Issue,
  type RecordViewConfig,
  type ViewInstance,
  type ViewPermissions,
} from '@ahoo-wang/wow-view-engine';
import { datasetCatalogOf } from '@ahoo-wang/wow-view-store';
import { FakeDatasetServer, type WireRequestLog } from './fakeDatasetFetch.js';
import {
  DATASET_IDS,
  campaignsDatasetSeed,
  coreDatasetSeeds,
  salesDatasetSeed,
  settlementsDatasetSeed,
  shipmentsDatasetSeed,
} from './sampleData.js';
import {
  HOST_DATASET_OVERRIDES,
  createWordingStore,
  type MemoryDatasetWordingStore,
} from './wordingStore.js';

/** Dashboard definition id for the multi-catalog cross-dataset board. */
export const CROSS_DATASET_BOARD_ID = 'cross-dataset-ops';

/** Display title of the cross-dataset dashboard definition. */
export const CROSS_DATASET_BOARD_TITLE = '跨数据集经营总览';

/** Saved instance id of the pre-seeded cross-dataset dashboard. */
export const CROSS_DATASET_BOARD_INSTANCE_ID = 'cross-dataset-ops-overview';

/** Saved view instance ids referenced by the cross-dataset dashboard panels. */
export const CROSS_DATASET_VIEW_IDS = {
  SALES_BY_REGION: 'dataset-sales-by-region',
  SHIPMENTS_BY_CARRIER: 'dataset-shipments-by-carrier',
  SETTLEMENTS_BY_CHANNEL: 'dataset-settlements-by-channel',
  RECENT_SALES: 'dataset-recent-sales',
  CAMPAIGNS_LIST: 'dataset-campaigns-all',
} as const;

/** Catalog error recorded when one catalog in a multi-catalog refresh fails. */
export interface CatalogErrorEvent {
  readonly catalog: number;
  readonly name: string;
  readonly message: string;
}

/** Shared shape of every Storybook dataset session. */
export interface DatasetSessionBase {
  readonly engine: ViewEngine;
  readonly resources: DatasetResources;
  readonly issues: readonly Issue[];
  dispose(): void;
}

/** Session for Story 1 (`DatasetDiscovery`): single Wow service, zero `defineView`. */
export interface DiscoverySession extends DatasetSessionBase {
  readonly server: FakeDatasetServer;
}

/** Session for Story 2 (`WordingAndOverrides`): host overrides + tenant wording store. */
export interface WordingSession extends DatasetSessionBase {
  readonly server: FakeDatasetServer;
  readonly wordingStore: MemoryDatasetWordingStore;
}

/** Session for Story 3 (`CrossDatasetDashboard`): two catalogs + cross-dataset board. */
export interface MultiCatalogSession extends DatasetSessionBase {
  readonly commerceServer: FakeDatasetServer;
  readonly financeServer: FakeDatasetServer;
  readonly boardDefinitionId: string;
  readonly boardInstanceId: string;
  /** Enables/disables `marketing.campaigns` on the second catalog before refreshing. */
  setDynamicCampaignsEnabled(enabled: boolean): void;
  isDynamicCampaignsEnabled(): boolean;
  /** Duplicates reported during the most recent `resources.refresh()`. */
  getDuplicates(): readonly DatasetDuplicate[];
  /** Catalog errors reported during the most recent `resources.refresh()`. */
  getCatalogErrors(): readonly CatalogErrorEvent[];
  /** Combined wire request logs across both catalogs (chronological by arrival). */
  getRequests(): readonly WireRequestLog[];
  /** Subscribes to dynamic dataset, duplicate, catalog-error, and wire log updates. */
  subscribe(listener: () => void): () => void;
}

function fullPermissions(editDatasetWording: boolean): () => ViewPermissions {
  return () => ({
    createPersonal: true,
    createShared: true,
    reorder: true,
    setDefault: true,
    editDatasetWording,
    instance: () => ({
      save: true,
      rename: true,
      delete: true,
      changeAudience: true,
    }),
  });
}

function hostOverridesFor(
  context: string,
  dataset: string,
): DatasetOverrides | undefined {
  return HOST_DATASET_OVERRIDES[`${context}.${dataset}`];
}

function recordViewInstance(input: {
  id: string;
  definitionId: string;
  title: string;
  columns: readonly string[];
  pinned: string;
  sortField: string;
  cardTitle: string;
  cardFields: readonly string[];
  summaries?: RecordViewConfig['summaries'];
}): ViewInstance {
  const config: RecordViewConfig = {
    kind: 'record',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    sort: [{ field: input.sortField, direction: SortDirection.DESC }],
    pageSize: 10,
    layout: 'table',
    summaries: input.summaries ?? [],
    table: {
      columns: input.columns.map(field =>
        field === input.pinned ? { field, pinned: true } : { field },
      ),
    },
    card: { title: input.cardTitle, fields: [...input.cardFields] },
  };
  return {
    id: input.id,
    definitionId: input.definitionId,
    title: input.title,
    scope: 'shared',
    revision: '1',
    config,
  };
}

function coreRecordViews(
  prefix: string,
  withSummaries: boolean,
): ViewInstance[] {
  return [
    recordViewInstance({
      id: `${prefix}-sales-all`,
      definitionId: DATASET_IDS.SALES,
      title: '销售订单明细',
      pinned: 'order_no',
      sortField: 'order_date',
      columns: [
        'order_no',
        'order_date',
        'region',
        'channel',
        'status',
        'amount',
        'customer_phone',
        'cost_secret',
      ],
      cardTitle: 'order_no',
      cardFields: ['region', 'channel', 'status', 'amount'],
      summaries: withSummaries
        ? [{ field: 'amount', function: AggregationFunction.SUM }]
        : [],
    }),
    recordViewInstance({
      id: `${prefix}-shipments-all`,
      definitionId: DATASET_IDS.SHIPMENTS,
      title: '履约运单明细',
      pinned: 'shipment_no',
      sortField: 'ship_date',
      columns: [
        'shipment_no',
        'ship_date',
        'warehouse',
        'carrier',
        'status',
        'transit_hours',
        'freight_amount',
      ],
      cardTitle: 'shipment_no',
      cardFields: ['warehouse', 'carrier', 'status', 'transit_hours'],
      summaries: withSummaries
        ? [{ field: 'freight_amount', function: AggregationFunction.SUM }]
        : [],
    }),
    recordViewInstance({
      id: `${prefix}-settlements-all`,
      definitionId: DATASET_IDS.SETTLEMENTS,
      title: '资金结算明细',
      pinned: 'settlement_no',
      sortField: 'settled_date',
      columns: [
        'settlement_no',
        'settled_date',
        'merchant_tier',
        'pay_channel',
        'status',
        'settled_amount',
        'fee_amount',
      ],
      cardTitle: 'settlement_no',
      cardFields: ['merchant_tier', 'pay_channel', 'status', 'settled_amount'],
      summaries: withSummaries
        ? [{ field: 'settled_amount', function: AggregationFunction.SUM }]
        : [],
    }),
  ];
}

/**
 * Story 1 factory: discovers `ordering.sales`, `fulfillment.shipments`, and
 * `finance.settlements` purely from `DatasetClient` → `datasetCatalogOf` →
 * `DatasetResources`, with zero hand-written `defineView` calls.
 */
export function createDiscoverySession(): DiscoverySession {
  const issues: Issue[] = [];
  const server = new FakeDatasetServer({
    name: 'commerce',
    baseUrl: 'http://dataset-discovery.test',
    datasets: coreDatasetSeeds(),
  });
  const engine = new ViewEngine({
    resources: [],
    store: new MemoryViewStore({
      instances: coreRecordViews('discovery', false),
      permissions: fullPermissions(false),
    }),
    onIssue: issue => issues.push(issue),
  });
  const resources = new DatasetResources(engine, {
    catalogs: datasetCatalogOf(server.client),
  });
  return {
    engine,
    resources,
    server,
    issues,
    dispose: () => engine.dispose(),
  };
}

/**
 * Story 2 factory: layers host `DatasetCatalog.overrides` (hiding `tenant_id`,
 * friendly Chinese labels/order) with a tenant `DatasetWordingStore` and
 * `editDatasetWording: true` so administrators can edit dataset wording live
 * in **管理视图 → 措辞** (`DatasetWordingForm`).
 */
export function createWordingSession(
  initialWordings: Readonly<Record<string, DatasetOverrides>> = {},
): WordingSession {
  const issues: Issue[] = [];
  const server = new FakeDatasetServer({
    name: 'wording',
    baseUrl: 'http://dataset-wording.test',
    datasets: coreDatasetSeeds(),
  });
  const wordingStore = createWordingStore(initialWordings);
  const engine = new ViewEngine({
    resources: [],
    store: new MemoryViewStore({
      instances: coreRecordViews('wording', true),
      permissions: fullPermissions(true),
    }),
    onIssue: issue => issues.push(issue),
  });
  const resources = new DatasetResources(engine, {
    catalogs: {
      ...datasetCatalogOf(server.client),
      overrides: entry => hostOverridesFor(entry.context, entry.dataset),
      wordings: wordingStore,
    },
  });
  return {
    engine,
    resources,
    server,
    wordingStore,
    issues,
    dispose: () => engine.dispose(),
  };
}

function crossDatasetViews(): ViewInstance[] {
  const salesByRegion: AnalysisViewConfig = {
    kind: 'analysis',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    groups: [
      {
        alias: 'region',
        field: 'region',
        type: AggregationGroupType.TERMS,
        label: '销售大区',
      },
    ],
    metrics: [
      {
        alias: 'gmv',
        label: '实付金额',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'amount',
        },
      },
      {
        alias: 'orders',
        label: '订单数',
        type: AggregationMetricType.COUNT,
      },
    ],
    sort: [{ alias: 'gmv', direction: SortDirection.DESC }],
    limit: 20,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'bar',
      cartesian: { x: 'region', series: [{ metric: 'gmv' }] },
    },
  };

  const shipmentsByCarrier: AnalysisViewConfig = {
    kind: 'analysis',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    groups: [
      {
        alias: 'carrier',
        field: 'carrier',
        type: AggregationGroupType.TERMS,
        label: '承运商',
      },
    ],
    metrics: [
      {
        alias: 'avg_hours',
        label: '平均在途时长',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.AVG,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'transit_hours',
        },
      },
      {
        alias: 'shipments',
        label: '运单数',
        type: AggregationMetricType.COUNT,
      },
    ],
    sort: [{ alias: 'avg_hours', direction: SortDirection.ASC }],
    limit: 20,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'bar',
      cartesian: { x: 'carrier', series: [{ metric: 'avg_hours' }] },
    },
  };

  const settlementsByChannel: AnalysisViewConfig = {
    kind: 'analysis',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    groups: [
      {
        alias: 'pay_channel',
        field: 'pay_channel',
        type: AggregationGroupType.TERMS,
        label: '支付渠道',
      },
    ],
    metrics: [
      {
        alias: 'settled',
        label: '结算金额',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'settled_amount',
        },
      },
    ],
    sort: [{ alias: 'settled', direction: SortDirection.DESC }],
    limit: 20,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'pie',
      pie: { category: 'pay_channel', value: 'settled' },
    },
  };

  const recentSales: RecordViewConfig = {
    kind: 'record',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    sort: [{ field: 'order_date', direction: SortDirection.DESC }],
    pageSize: 10,
    layout: 'table',
    summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    table: {
      columns: [
        { field: 'order_no', pinned: true },
        { field: 'order_date' },
        { field: 'region' },
        { field: 'channel' },
        { field: 'status' },
        { field: 'amount' },
      ],
    },
    card: { title: 'order_no', fields: ['region', 'status', 'amount'] },
  };

  const boardConfig: DashboardViewConfig = {
    ...emptyDashboardConfig(),
    width: 'full',
    panels: [
      {
        id: 'panel-sales-region',
        kind: 'view',
        title: '各销售大区实付金额（ordering.sales）',
        instanceId: CROSS_DATASET_VIEW_IDS.SALES_BY_REGION,
        bindings: [],
        layout: { x: 0, y: 0, w: 12, h: 4 },
      },
      {
        id: 'panel-shipments-carrier',
        kind: 'view',
        title: '各承运商平均履约时效（fulfillment.shipments）',
        instanceId: CROSS_DATASET_VIEW_IDS.SHIPMENTS_BY_CARRIER,
        bindings: [],
        layout: { x: 12, y: 0, w: 12, h: 4 },
      },
      {
        id: 'panel-settlements-channel',
        kind: 'view',
        title: '各支付渠道结算占比（finance.settlements）',
        instanceId: CROSS_DATASET_VIEW_IDS.SETTLEMENTS_BY_CHANNEL,
        bindings: [],
        layout: { x: 0, y: 4, w: 10, h: 4 },
      },
      {
        id: 'panel-recent-sales',
        kind: 'view',
        title: '最新销售订单明细（ordering.sales）',
        instanceId: CROSS_DATASET_VIEW_IDS.RECENT_SALES,
        bindings: [],
        layout: { x: 10, y: 4, w: 14, h: 4 },
      },
    ],
  };

  return [
    {
      id: CROSS_DATASET_VIEW_IDS.SALES_BY_REGION,
      definitionId: DATASET_IDS.SALES,
      title: '各大区销售汇总',
      scope: 'shared',
      revision: '1',
      config: salesByRegion,
    },
    {
      id: CROSS_DATASET_VIEW_IDS.SHIPMENTS_BY_CARRIER,
      definitionId: DATASET_IDS.SHIPMENTS,
      title: '承运商履约时效',
      scope: 'shared',
      revision: '1',
      config: shipmentsByCarrier,
    },
    {
      id: CROSS_DATASET_VIEW_IDS.SETTLEMENTS_BY_CHANNEL,
      definitionId: DATASET_IDS.SETTLEMENTS,
      title: '支付渠道结算分布',
      scope: 'shared',
      revision: '1',
      config: settlementsByChannel,
    },
    {
      id: CROSS_DATASET_VIEW_IDS.RECENT_SALES,
      definitionId: DATASET_IDS.SALES,
      title: '近期销售订单',
      scope: 'shared',
      revision: '1',
      config: recentSales,
    },
    recordViewInstance({
      id: CROSS_DATASET_VIEW_IDS.CAMPAIGNS_LIST,
      definitionId: DATASET_IDS.CAMPAIGNS,
      title: '营销活动投放明细',
      pinned: 'campaign_code',
      sortField: 'launch_date',
      columns: [
        'campaign_code',
        'campaign_name',
        'launch_date',
        'channel',
        'status',
        'spend_amount',
        'attributed_gmv',
        'conversions',
      ],
      cardTitle: 'campaign_name',
      cardFields: ['channel', 'status', 'spend_amount', 'attributed_gmv'],
    }),
    {
      id: CROSS_DATASET_BOARD_INSTANCE_ID,
      definitionId: CROSS_DATASET_BOARD_ID,
      title: CROSS_DATASET_BOARD_TITLE,
      scope: 'shared',
      revision: '1',
      config: boardConfig,
    },
  ];
}

/**
 * Story 3 factory: two independent Wow dataset catalogs (`commerce` & `finance`)
 * driving one `ViewEngine` and a pre-seeded cross-dataset dashboard:
 * - `commerceServer` (catalog 0): `ordering.sales`, `fulfillment.shipments`
 * - `financeServer` (catalog 1): `finance.settlements`, deliberate duplicate
 *   `ordering.sales` (catalog 0 wins; reported in `duplicates`), and toggleable
 *   `marketing.campaigns` (starts off; toggle + refresh to add/unregister live).
 *
 * Notice the engine starts with only the `DashboardDefinition` registered;
 * datasets register asynchronously via `DatasetResources.refresh()`, which
 * wakes up the dashboard's panels via `DashboardViewRuntime.retryReferences()`.
 */
export function createMultiCatalogSession(): MultiCatalogSession {
  const issues: Issue[] = [];
  const commerceServer = new FakeDatasetServer({
    name: 'commerce',
    baseUrl: 'http://commerce-datasets.test',
    datasets: [salesDatasetSeed(), shipmentsDatasetSeed()],
  });
  const financeServer = new FakeDatasetServer({
    name: 'finance',
    baseUrl: 'http://finance-datasets.test',
    datasets: [
      settlementsDatasetSeed(),
      // Deliberate cross-catalog duplicate: catalog 0 (`commerce`) wins.
      salesDatasetSeed('sha256:finance-shadow-sales-v1'),
      // Dynamic dataset toggled on/off at runtime.
      { seed: campaignsDatasetSeed(), enabled: false },
    ],
  });

  const boardDefinition: DashboardDefinition = {
    id: CROSS_DATASET_BOARD_ID,
    kind: 'dashboard',
    title: CROSS_DATASET_BOARD_TITLE,
  };

  const engine = new ViewEngine({
    resources: [{ definition: boardDefinition }],
    store: new MemoryViewStore({
      instances: crossDatasetViews(),
      permissions: fullPermissions(false),
    }),
    onIssue: issue => issues.push(issue),
  });

  let duplicates: DatasetDuplicate[] = [];
  let catalogErrors: CatalogErrorEvent[] = [];
  let mergedRequests: WireRequestLog[] = [];
  let nextMergedId = 1;
  const listeners = new Set<() => void>();
  const catalogNames = [commerceServer.name, financeServer.name] as const;

  const emit = () => {
    for (const listener of listeners) listener();
  };

  let lastCommerceCount = 0;
  let lastFinanceCount = 0;
  const appendFrom = (server: FakeDatasetServer, seen: number): number => {
    const all = server.getRequests();
    if (all.length <= seen) return seen;
    const added = all.slice(seen).map(item => ({
      ...item,
      id: nextMergedId++,
    }));
    mergedRequests = [...mergedRequests, ...added];
    return all.length;
  };

  const unsubCommerce = commerceServer.subscribe(() => {
    lastCommerceCount = appendFrom(commerceServer, lastCommerceCount);
    emit();
  });
  const unsubFinance = financeServer.subscribe(() => {
    lastFinanceCount = appendFrom(financeServer, lastFinanceCount);
    emit();
  });

  const resources = new DatasetResources(engine, {
    catalogs: [
      {
        ...datasetCatalogOf(commerceServer.client),
        overrides: entry => hostOverridesFor(entry.context, entry.dataset),
      },
      {
        ...datasetCatalogOf(financeServer.client),
        overrides: entry => hostOverridesFor(entry.context, entry.dataset),
      },
    ],
    onDuplicate: duplicate => {
      duplicates = [...duplicates, duplicate];
      emit();
    },
    onCatalogError: (catalog, error) => {
      catalogErrors = [
        ...catalogErrors,
        {
          catalog,
          name: catalogNames[catalog] ?? `catalog-${catalog}`,
          message: error instanceof Error ? error.message : String(error),
        },
      ];
      emit();
    },
  });

  // Reset per-refresh diagnostic buffers whenever a new refresh starts.
  const originalRefresh = resources.refresh.bind(resources);
  resources.refresh = async options => {
    duplicates = [];
    catalogErrors = [];
    emit();
    return originalRefresh(options);
  };

  return {
    engine,
    resources,
    commerceServer,
    financeServer,
    boardDefinitionId: CROSS_DATASET_BOARD_ID,
    boardInstanceId: CROSS_DATASET_BOARD_INSTANCE_ID,
    issues,
    setDynamicCampaignsEnabled(enabled: boolean) {
      financeServer.setDatasetEnabled(DATASET_IDS.CAMPAIGNS, enabled);
    },
    isDynamicCampaignsEnabled() {
      return financeServer.isDatasetEnabled(DATASET_IDS.CAMPAIGNS);
    },
    getDuplicates: () => duplicates,
    getCatalogErrors: () => catalogErrors,
    getRequests: () => mergedRequests,
    subscribe: listener => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    dispose() {
      unsubCommerce();
      unsubFinance();
      engine.dispose();
    },
  };
}
