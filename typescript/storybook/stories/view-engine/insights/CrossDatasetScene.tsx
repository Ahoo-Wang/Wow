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

import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  crossDatasetDrillConditions,
  ephemeralViewStore,
  systemInstanceId,
  type AnalysisViewConfig,
  type SavedViewTarget,
} from '@ahoo-wang/wow-view-engine';
import {
  DataWorkbench,
  StatusStrip,
  ViewHost,
  bindEntity,
  createWowViewApp,
  type WowViewApp,
} from '@ahoo-wang/wow-view-engine/ui';
import { Button } from '@/ui/components/button';
import { HOST_LANGUAGE } from '../fixtures.js';
import { FakeInsightsServer } from './fakeInsightsServer.js';
import { RETAIL_DATASET_IDS } from './retailData.js';

/** What the drill starts from: a group per product, as an analysis shows it. */
const PRODUCT_GROUPS: AnalysisViewConfig = {
  kind: 'analysis',
  filter: { op: 'and', children: [] },
  filterMode: 'simple',
  refresh: { interval: null },
  groups: [
    {
      alias: 'product_id',
      field: 'product_id',
      type: AggregationGroupType.TERMS,
      label: '商品编号',
    },
  ],
  metrics: [{ alias: 'cnt', type: AggregationMetricType.COUNT }],
  sort: [],
  limit: 20,
  layout: 'chart',
  table: { columns: [] },
  chart: { type: 'bar', cartesian: { x: 'product_id', series: [] } },
};

/**
 * A product's refunds: the refund dataset's detail view, handed the conditions
 * the product carries over from the sales dataset. They open among the view's
 * own, where the reader takes them off again.
 */
function refundsOf(app: WowViewApp, productId: string): SavedViewTarget | null {
  const source = app.engine.definitions.get(RETAIL_DATASET_IDS.SALES_PANORAMA);
  const target = app.engine.definitions.get(
    RETAIL_DATASET_IDS.REFUND_ATTRIBUTION,
  );
  if (source?.kind !== 'data' || target?.kind !== 'data') return null;
  const drill = crossDatasetDrillConditions(
    PRODUCT_GROUPS,
    source.fields,
    target.fields,
    builtinFieldKindRegistry,
    { product_id: productId },
    { timeZone: 'Asia/Shanghai' },
  );
  if (!drill) return null;
  return {
    kind: 'view',
    definitionId: target.id,
    instanceId: systemInstanceId(target.id, 'detail'),
    scopeFilter: null,
    filter: { op: 'and', children: drill.conditions },
  };
}

/**
 * Scenario 2: 跨表探索
 *
 * Explores 「销售与商品全景」 (analysis + detail table) and drills into
 * 「售后退款归因」 on the shared product entity, from the bar or from the
 * product's own chip in a row.
 */
export function CrossDatasetScene() {
  const [activeDatasetId, setActiveDatasetId] = useState<string>(
    RETAIL_DATASET_IDS.SALES_PANORAMA,
  );
  // An object per press: the same product pressed again is drilled again
  const [drilled, setDrilled] = useState<{ productId: string } | null>(null);
  const [app, setApp] = useState<WowViewApp | null>(null);

  const drillInto = useCallback((productId: string) => {
    setDrilled({ productId });
    setActiveDatasetId(RETAIL_DATASET_IDS.REFUND_ATTRIBUTION);
  }, []);
  const handOver = useMemo(
    () => (app && drilled ? refundsOf(app, drilled.productId) : null),
    [app, drilled],
  );

  useEffect(() => {
    let cancelled = false;
    const nextApp = createWowViewApp({
      fetcher: new FakeInsightsServer().fetcher,
      datasets: true,
      store: ephemeralViewStore(),
      entities: [
        bindEntity('catalog.product', {
          renderChip: id => (
            <button
              type="button"
              data-entity-chip="catalog.product"
              className="host:text-primary host:underline-offset-2 hover:host:underline host:font-medium"
              onClick={() => drillInto(id)}
            >
              {id}
            </button>
          ),
        }),
      ],
      onIssue: () => {},
    });
    void nextApp.ready().then(() => {
      if (!cancelled) setApp(nextApp);
    });
    return () => {
      cancelled = true;
      nextApp.dispose();
    };
  }, [drillInto]);

  return (
    <div
      data-slot="cross-dataset"
      className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col"
    >
      <div className="host:border-border host:bg-card host:flex host:flex-wrap host:items-center host:gap-2 host:border-b host:px-4 host:py-2.5">
        <Button
          size="sm"
          variant={
            activeDatasetId === RETAIL_DATASET_IDS.SALES_PANORAMA
              ? 'default'
              : 'outline'
          }
          onClick={() => {
            setActiveDatasetId(RETAIL_DATASET_IDS.SALES_PANORAMA);
            setDrilled(null);
          }}
        >
          销售与商品全景
        </Button>
        <Button
          size="sm"
          variant={
            activeDatasetId === RETAIL_DATASET_IDS.REFUND_ATTRIBUTION
              ? 'default'
              : 'outline'
          }
          onClick={() =>
            setActiveDatasetId(RETAIL_DATASET_IDS.REFUND_ATTRIBUTION)
          }
        >
          售后退款归因
        </Button>
        <Button
          size="sm"
          variant="secondary"
          disabled={!app}
          onClick={() => drillInto('SKU-BT-70140')}
        >
          跨表排查「竹纤维浴巾」售后
        </Button>
      </div>

      {drilled && handOver && (
        <div className="host:px-4 host:pt-2" data-slot="cross-drill-banner">
          <StatusStrip
            tone="info"
            title={`已按商品 ${drilled.productId} 跨表定位至售后退款归因（已带入 ${handOver.filter?.children.length ?? 0} 项联动条件）`}
          />
        </div>
      )}

      <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col">
        {app && (
          <ViewHost
            app={app}
            height="fill"
            rolePreset="analyst"
            {...HOST_LANGUAGE}
          >
            <DataWorkbench
              key={activeDatasetId}
              definitionId={activeDatasetId}
              handOver={handOver}
              {...HOST_LANGUAGE}
            />
          </ViewHost>
        )}
      </div>
    </div>
  );
}
