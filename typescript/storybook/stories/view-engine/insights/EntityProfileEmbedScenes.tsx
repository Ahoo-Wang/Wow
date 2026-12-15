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

import { useMemo, useRef, useState } from 'react';
import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisViewConfig,
  FilterTree,
} from '@ahoo-wang/wow-view-engine';
import { StatusStrip } from '@ahoo-wang/wow-view-engine/ui';
import {
  QuickAnalysis,
  QuickTable,
  useViewExpansion,
} from '@ahoo-wang/wow-view-engine/ui/embed';
import { Badge } from '@/ui/components/badge';
import { Button } from '@/ui/components/button';
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from '@/ui/components/card';
import { HOST_LANGUAGE } from '../fixtures.js';
import { FakeInsightsServer } from './fakeInsightsServer.js';
import { RETAIL_DATASET_IDS } from './retailData.js';

/**
 * Scenario 5: 客户详情页嵌入式宽表视图
 *
 * Embeds customer-scoped `<QuickAnalysis />` (90-day purchase trend) and
 * `<QuickTable />` (recent orders with detail drawer & export) directly inside
 * 周涛 · C-8812's retail profile page with zero store boilerplate.
 */
export function CustomerProfileEmbedScene() {
  const [server] = useState(() => new FakeInsightsServer());
  const tablePanelRef = useRef<HTMLDivElement>(null);
  const expandBtnRef = useRef<HTMLButtonElement>(null);
  const expansion = useViewExpansion(tablePanelRef, expandBtnRef);

  const customerScope: FilterTree = useMemo(
    () => ({
      op: 'and',
      children: [
        {
          field: 'customer_id',
          operator: FilterOperator.EQ,
          value: 'C-8812',
        },
      ],
    }),
    [],
  );

  return (
    <div
      data-slot="customer-profile-embed"
      className="fve-tokens host:bg-background host:text-foreground host:grid host:h-full host:min-h-0 host:grid-cols-1 host:gap-4 host:overflow-auto host:p-5 host:lg:grid-cols-[280px_1fr]"
    >
      <Card className="host:h-fit">
        <CardHeader>
          <div className="host:flex host:items-center host:justify-between">
            <CardTitle className="host:text-base">周涛 · C-8812</CardTitle>
            <Badge variant="secondary">黑金会员</Badge>
          </div>
          <CardDescription>华东大区 · 高复购家居客户</CardDescription>
        </CardHeader>
        <CardContent>
          <dl className="host:space-y-2 host:text-xs">
            {[
              ['客户编号', 'C-8812'],
              ['联系电话', '138****0137'],
              ['信用额度', '¥200,000'],
              ['结算方式', '月结 30 天'],
              ['常购类目', '卫浴织物、床品家纺'],
            ].map(([label, value]) => (
              <div
                key={label}
                className="host:border-border/60 host:flex host:justify-between host:border-b host:pb-1.5"
              >
                <dt className="host:text-muted-foreground">{label}</dt>
                <dd className="host:font-medium">{value}</dd>
              </div>
            ))}
          </dl>
        </CardContent>
      </Card>

      <div className="host:flex host:min-w-0 host:flex-col host:gap-4">
        <Card>
          <CardHeader className="host:pb-2">
            <CardTitle className="host:text-sm">近 90 天采购趋势</CardTitle>
            <CardDescription className="host:text-xs">
              已自动锁定客户「周涛」范围，支持切换图表与汇总表格
            </CardDescription>
          </CardHeader>
          <CardContent className="host:h-72">
            <QuickAnalysis
              fetcher={server.fetcher}
              dataset={RETAIL_DATASET_IDS.SALES_PANORAMA}
              title="周涛近 90 天采购趋势"
              scopeFilter={customerScope}
              size="fill"
              {...HOST_LANGUAGE}
            />
          </CardContent>
        </Card>

        <Card ref={tablePanelRef}>
          <CardHeader className="host:flex host:flex-row host:items-center host:justify-between host:pb-2">
            <div>
              <CardTitle className="host:text-sm">近期订单宽表明细</CardTitle>
              <CardDescription className="host:text-xs">
                零跳转支持排序、导出、点击单号查看订单详情及铺满屏幕
              </CardDescription>
            </div>
            <Button
              ref={expandBtnRef}
              variant="outline"
              size="sm"
              onClick={expansion.toggle}
            >
              {expansion.expanded ? '退出全屏' : '铺满屏幕'}
            </Button>
          </CardHeader>
          <CardContent className="host:h-80">
            <QuickTable
              fetcher={server.fetcher}
              dataset={RETAIL_DATASET_IDS.SALES_PANORAMA}
              title="周涛近期订单明细"
              scopeFilter={customerScope}
              size="fill"
              {...HOST_LANGUAGE}
            />
          </CardContent>
        </Card>
      </div>
    </div>
  );
}

const PRODUCT_CHANNELS = ['全部渠道', '天猫旗舰店', '抖音直播', '小程序'];

/**
 * Scenario 6: 商品详情页嵌入式宽表视图
 *
 * Embeds product-scoped channel sales, refund reason breakdown, and linked
 * orders directly inside 「竹纤维浴巾 70×140」's product page, supporting live
 * channel linkage and one-click order jump-back.
 */
export function ProductProfileEmbedScene() {
  const [server] = useState(() => new FakeInsightsServer());
  const [selectedChannel, setSelectedChannel] = useState<string>('全部渠道');
  const [openedOrder, setOpenedOrder] = useState<string | null>(null);

  const productScope: FilterTree = useMemo(
    () => ({
      op: 'and',
      children: [
        {
          field: 'product_id',
          operator: FilterOperator.EQ,
          value: 'SKU-BT-70140',
        },
        ...(selectedChannel !== '全部渠道'
          ? [
              {
                field: 'channel',
                operator: FilterOperator.EQ,
                value: selectedChannel,
              },
            ]
          : []),
      ],
    }),
    [selectedChannel],
  );

  const channelSalesConfig: AnalysisViewConfig = useMemo(
    () => ({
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
          alias: 'sales_amount',
          label: '销售额',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
        },
      ],
      sort: [{ alias: 'sales_amount', direction: SortDirection.DESC }],
      limit: 10,
      layout: 'chart',
      table: { columns: [] },
      chart: {
        type: 'bar',
        cartesian: { x: 'channel', series: [{ metric: 'sales_amount' }] },
      },
    }),
    [],
  );

  const refundReasonConfig: AnalysisViewConfig = useMemo(
    () => ({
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
      limit: 10,
      layout: 'chart',
      table: { columns: [] },
      chart: {
        type: 'bar',
        cartesian: { x: 'refund_reason', series: [{ metric: 'refund_total' }] },
      },
    }),
    [],
  );

  return (
    <div
      data-slot="product-profile-embed"
      className="fve-tokens host:bg-background host:text-foreground host:flex host:h-full host:min-h-0 host:flex-col host:gap-4 host:overflow-auto host:p-5"
    >
      <div className="host:border-border host:bg-card host:flex host:flex-wrap host:items-center host:justify-between host:gap-3 host:rounded-lg host:border host:p-4">
        <div>
          <div className="host:flex host:items-center host:gap-2">
            <h1 className="host:text-base host:font-semibold">
              竹纤维浴巾 70×140
            </h1>
            <Badge variant="outline">SKU-BT-70140</Badge>
            <Badge variant="secondary">卫浴织物 · ¥69.00</Badge>
          </div>
          <p className="host:text-muted-foreground host:mt-1 host:text-xs">
            在售库存 1,240 件 · 选择渠道即可联动下方退款原因分布与关联订单明细
          </p>
        </div>
        <div
          role="group"
          aria-label="按渠道联动筛选"
          className="host:flex host:flex-wrap host:items-center host:gap-1.5"
        >
          {PRODUCT_CHANNELS.map(channel => (
            <Button
              key={channel}
              size="sm"
              variant={selectedChannel === channel ? 'default' : 'outline'}
              aria-pressed={selectedChannel === channel}
              onClick={() => setSelectedChannel(channel)}
            >
              {channel}
            </Button>
          ))}
        </div>
      </div>

      {openedOrder && (
        <div data-slot="order-jump-banner">
          <StatusStrip
            tone="info"
            title={`已跳转查看关联订单 ${openedOrder} 详情页`}
          />
        </div>
      )}

      <div className="host:grid host:grid-cols-1 host:gap-4 host:lg:grid-cols-2">
        <Card>
          <CardHeader className="host:pb-2">
            <CardTitle className="host:text-sm">各渠道近 30 天销售额</CardTitle>
          </CardHeader>
          <CardContent className="host:h-72">
            <QuickAnalysis
              fetcher={server.fetcher}
              dataset={RETAIL_DATASET_IDS.SALES_PANORAMA}
              title="各渠道近 30 天销售额"
              config={channelSalesConfig}
              scopeFilter={productScope}
              size="fill"
              {...HOST_LANGUAGE}
            />
          </CardContent>
        </Card>

        <Card>
          <CardHeader className="host:pb-2">
            <CardTitle className="host:text-sm">退款原因分布</CardTitle>
          </CardHeader>
          <CardContent className="host:h-72">
            <QuickAnalysis
              fetcher={server.fetcher}
              dataset={RETAIL_DATASET_IDS.REFUND_ATTRIBUTION}
              title="退款原因分布"
              config={refundReasonConfig}
              scopeFilter={productScope}
              size="fill"
              {...HOST_LANGUAGE}
            />
          </CardContent>
        </Card>
      </div>

      <Card>
        <CardHeader className="host:pb-2">
          <CardTitle className="host:text-sm">关联订单明细</CardTitle>
          <CardDescription className="host:text-xs">
            点击任意订单的「查看订单」可直接跳回订单详情页
          </CardDescription>
        </CardHeader>
        <CardContent className="host:h-80">
          <QuickTable
            fetcher={server.fetcher}
            dataset={RETAIL_DATASET_IDS.SALES_PANORAMA}
            title="竹纤维浴巾关联订单"
            scopeFilter={productScope}
            size="fill"
            rowActions={row => (
              <Button
                variant="outline"
                size="sm"
                onClick={() => setOpenedOrder(String(row.data.order_no ?? ''))}
              >
                查看订单
              </Button>
            )}
            {...HOST_LANGUAGE}
          />
        </CardContent>
      </Card>
    </div>
  );
}
