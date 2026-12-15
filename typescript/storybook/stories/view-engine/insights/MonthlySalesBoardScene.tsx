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

import { useEffect, useState } from 'react';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  emptyDashboardConfig,
  localViewStore,
  type AnalysisViewConfig,
  type DashboardDefinition,
  type DashboardViewConfig,
  type RecordViewConfig,
  type ViewInstance,
} from '@ahoo-wang/wow-view-engine';
import {
  DashboardWorkbench,
  StatusStrip,
  ViewHost,
  createWowViewApp,
} from '@ahoo-wang/wow-view-engine/ui';
import { Badge } from '@/ui/components/badge';
import { Button } from '@/ui/components/button';
import { HOST_LANGUAGE } from '../fixtures.js';
import { FakeInsightsServer } from './fakeInsightsServer.js';
import { RETAIL_DATASET_IDS } from './retailData.js';

const MONTHLY_BOARD_DEF_ID = 'retail-monthly-review';
const MONTHLY_BOARD_INSTANCE_ID = 'retail-monthly-review-main';

function createMemoryStorage() {
  const map = new Map<string, string>();
  return {
    getItem: (key: string) => map.get(key) ?? null,
    setItem: (key: string, value: string) => {
      map.set(key, value);
    },
    removeItem: (key: string) => {
      map.delete(key);
    },
  };
}

function buildMonthlyBoardSeed(): ViewInstance[] {
  const salesTrend: AnalysisViewConfig = {
    kind: 'analysis',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    groups: [
      {
        alias: 'order_period',
        field: 'order_time',
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit: AggregationDateUnit.MONTH,
        label: '下单周期',
      },
    ],
    metrics: [
      {
        alias: 'gmv',
        label: '成交总额',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      },
    ],
    sort: [{ alias: 'order_period', direction: SortDirection.ASC }],
    limit: 50,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'line',
      cartesian: { x: 'order_period', series: [{ metric: 'gmv' }] },
    },
  };

  const salesByChannel: AnalysisViewConfig = {
    kind: 'analysis',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    groups: [
      {
        alias: 'channel',
        field: 'channel',
        type: AggregationGroupType.TERMS,
        label: '销售渠道',
      },
    ],
    metrics: [
      {
        alias: 'gmv',
        label: '成交总额',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      },
    ],
    sort: [{ alias: 'gmv', direction: SortDirection.DESC }],
    limit: 20,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'bar',
      cartesian: { x: 'channel', series: [{ metric: 'gmv' }] },
    },
  };

  const refundByReason: AnalysisViewConfig = {
    kind: 'analysis',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    groups: [
      {
        alias: 'refund_reason',
        field: 'refund_reason',
        type: AggregationGroupType.TERMS,
        label: '退款原因',
      },
    ],
    metrics: [
      {
        alias: 'refund_total',
        label: '退款金额',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'refund_amount',
        },
      },
    ],
    sort: [{ alias: 'refund_total', direction: SortDirection.DESC }],
    limit: 20,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'bar',
      cartesian: { x: 'refund_reason', series: [{ metric: 'refund_total' }] },
    },
  };

  const highRefundProducts: RecordViewConfig = {
    kind: 'record',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    sort: [{ field: 'refund_amount', direction: SortDirection.DESC }],
    pageSize: 10,
    layout: 'table',
    summaries: [],
    table: {
      columns: [
        { field: 'product_name', pinned: true },
        { field: 'channel' },
        { field: 'refund_reason' },
        { field: 'refund_amount' },
        { field: 'refund_status' },
      ],
    },
    card: {
      title: 'product_name',
      fields: ['channel', 'refund_reason', 'refund_amount'],
    },
  };

  const boardConfig: DashboardViewConfig = {
    ...emptyDashboardConfig(),
    width: 'full',
    timeGrouping: {
      units: [
        AggregationDateUnit.MONTH,
        AggregationDateUnit.WEEK,
        AggregationDateUnit.DAY,
      ],
      default: AggregationDateUnit.MONTH,
    },
    fields: [
      {
        name: 'channel',
        label: '销售渠道',
        kind: 'enum',
        options: [
          { value: '小程序', label: '小程序' },
          { value: '天猫旗舰店', label: '天猫旗舰店' },
          { value: '抖音直播', label: '抖音直播' },
          { value: '线下门店', label: '线下门店' },
        ],
      },
      {
        name: 'product_id',
        label: '商品',
        kind: 'enum',
        options: [
          { value: 'SKU-BT-70140', label: '竹纤维浴巾 70×140' },
          { value: 'SKU-BD-200230', label: '纯棉四件套 200×230' },
          { value: 'SKU-KT-480', label: '便携保温杯 480ml' },
        ],
      },
    ],
    panels: [
      {
        id: 'panel-monthly-trend',
        kind: 'view',
        title: '月度销售趋势',
        instanceId: 'view-monthly-trend',
        bindings: [
          { dashboardField: 'channel', panelField: 'channel' },
          { dashboardField: 'product_id', panelField: 'product_id' },
        ],
        layout: { x: 0, y: 0, w: 12, h: 4 },
      },
      {
        id: 'panel-channel-gmv',
        kind: 'view',
        title: '各渠道成交额',
        instanceId: 'view-channel-gmv',
        bindings: [
          { dashboardField: 'channel', panelField: 'channel' },
          { dashboardField: 'product_id', panelField: 'product_id' },
        ],
        click: { kind: 'filter', filter: 'channel' },
        layout: { x: 12, y: 0, w: 12, h: 4 },
      },
      {
        id: 'panel-refund-reason',
        kind: 'view',
        title: '售后退款原因分布',
        instanceId: 'view-refund-reason',
        bindings: [
          { dashboardField: 'channel', panelField: 'channel' },
          { dashboardField: 'product_id', panelField: 'product_id' },
        ],
        layout: { x: 0, y: 4, w: 10, h: 4 },
      },
      {
        id: 'panel-high-refund-products',
        kind: 'view',
        title: '退款偏高商品清单',
        instanceId: 'view-high-refund-products',
        bindings: [
          { dashboardField: 'channel', panelField: 'channel' },
          { dashboardField: 'product_id', panelField: 'product_id' },
        ],
        layout: { x: 10, y: 4, w: 14, h: 4 },
      },
    ],
  };

  return [
    {
      id: 'view-monthly-trend',
      definitionId: RETAIL_DATASET_IDS.SALES_PANORAMA,
      title: '月度销售趋势',
      scope: 'shared',
      revision: '1',
      config: salesTrend,
    },
    {
      id: 'view-channel-gmv',
      definitionId: RETAIL_DATASET_IDS.SALES_PANORAMA,
      title: '各渠道成交额',
      scope: 'shared',
      revision: '1',
      config: salesByChannel,
    },
    {
      id: 'view-refund-reason',
      definitionId: RETAIL_DATASET_IDS.REFUND_ATTRIBUTION,
      title: '售后退款原因分布',
      scope: 'shared',
      revision: '1',
      config: refundByReason,
    },
    {
      id: 'view-high-refund-products',
      definitionId: RETAIL_DATASET_IDS.REFUND_ATTRIBUTION,
      title: '退款偏高商品清单',
      scope: 'shared',
      revision: '1',
      config: highRefundProducts,
    },
    {
      id: MONTHLY_BOARD_INSTANCE_ID,
      definitionId: MONTHLY_BOARD_DEF_ID,
      title: '月度销售复盘联动看板',
      scope: 'shared',
      revision: '1',
      config: boardConfig,
    },
  ];
}

/**
 * Scenario 3: 月度销售复盘联动看板
 *
 * Cross-dataset retail review board orchestrating sales trend, channel sales,
 * refund reasons, and high-refund product list with shared time-grain switching,
 * cross-dataset entity filtering, editing, and portable board sharing.
 */
export function MonthlySalesBoardScene() {
  const [server] = useState(() => new FakeInsightsServer());
  const [state, setState] = useState<{
    store: ReturnType<typeof localViewStore>;
    app: ReturnType<typeof createWowViewApp>;
  } | null>(null);
  const [shareMessage, setShareMessage] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    const memStorage = createMemoryStorage();
    const nextStore = localViewStore('retail-monthly-sales-board', {
      portable: true,
      storage: () => memStorage,
      seed: buildMonthlyBoardSeed(),
    });
    const boardDef: DashboardDefinition = {
      kind: 'dashboard',
      id: MONTHLY_BOARD_DEF_ID,
      title: '月度销售复盘联动看板',
    };
    const nextApp = createWowViewApp({
      fetcher: server.fetcher,
      datasets: true,
      resources: [{ definition: boardDef }],
      store: nextStore,
      onIssue: () => {},
    });
    void nextApp.ready().then(() => {
      if (!cancelled) setState({ store: nextStore, app: nextApp });
    });
    return () => {
      cancelled = true;
      nextApp.dispose();
    };
  }, [server]);

  const handleShareBoard = () => {
    const bundle = state?.store.exportBundle() ?? '';
    const count = bundle.length > 0 ? 5 : 0;
    setShareMessage(
      `已打包当前复盘看板及 ${count} 份关联视图配置，可直接发送给运营同事一键导入`,
    );
  };

  return (
    <div
      data-slot="monthly-sales-board"
      className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col"
    >
      <div className="host:border-border host:bg-card host:flex host:flex-wrap host:items-center host:justify-between host:gap-2 host:border-b host:px-4 host:py-2.5">
        <div className="host:flex host:items-center host:gap-2">
          <span className="host:text-sm host:font-semibold">
            月度销售复盘联动看板
          </span>
          <Badge variant="secondary">跨宽表自动联动</Badge>
        </div>
        <Button variant="outline" size="sm" onClick={handleShareBoard}>
          分享看板配置
        </Button>
      </div>
      {shareMessage && (
        <div className="host:px-4 host:pt-2" data-slot="board-share-banner">
          <StatusStrip tone="info" title={shareMessage} />
        </div>
      )}
      <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col">
        {state && (
          <ViewHost
            app={state.app}
            height="fill"
            rolePreset="analyst"
            {...HOST_LANGUAGE}
          >
            <DashboardWorkbench
              definitionId={MONTHLY_BOARD_DEF_ID}
              instanceId={MONTHLY_BOARD_INSTANCE_ID}
              {...HOST_LANGUAGE}
            />
          </ViewHost>
        )}
      </div>
    </div>
  );
}
