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

import { useEffect, useMemo, useState, useSyncExternalStore } from 'react';
import type { DatasetEntry } from '@ahoo-wang/wow-client';
import {
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  crossDatasetDrillConditions,
  datasetReferenceActions,
  ephemeralViewStore,
  type AnalysisViewConfig,
  type DatasetReferenceActions,
} from '@ahoo-wang/wow-view-engine';
import {
  DataWorkbench,
  RowActions,
  StatusStrip,
  ViewHost,
  bindEntity,
  createWowViewApp,
  type WowViewApp,
} from '@ahoo-wang/wow-view-engine/ui';
import { Button } from '@/ui/components/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuTrigger,
} from '@/ui/components/dropdown-menu';
import { HOST_LANGUAGE } from '../fixtures.js';
import { FakeInsightsServer } from './fakeInsightsServer.js';
import { RETAIL_DATASET_IDS } from './retailData.js';

interface LiveStateDrawerItem {
  readonly entityTitle: string;
  readonly entityId: string;
  readonly fields: readonly (readonly [string, string])[];
}

/**
 * Scenario 2: 跨表探索与行级业务操作
 *
 * Explores 「销售与商品全景」 (analysis + detail table), drills into 「售后退款归因」
 * on the shared product entity, clicks entity chips (order / customer / product)
 * to open the live right-side state drawer, and runs entity-grouped row actions
 * (`发货`, `取消订单`, `查看客户并加标签`, `核查商品`).
 */
export function CrossDatasetActionsScene() {
  const [drawer, setDrawer] = useState<LiveStateDrawerItem | null>(null);
  const [activeDatasetId, setActiveDatasetId] = useState<string>(
    RETAIL_DATASET_IDS.SALES_PANORAMA,
  );
  const [drillBanner, setDrillBanner] = useState<string | null>(null);
  const [actionList, setActionList] = useState<DatasetReferenceActions | null>(
    null,
  );
  const [salesEntry, setSalesEntry] = useState<DatasetEntry | null>(null);
  const [ready, setReady] = useState(false);

  const [app, setApp] = useState<WowViewApp | null>(null);
  const [server] = useState(() => new FakeInsightsServer());
  const executed = useSyncExternalStore(
    server.subscribe,
    server.getExecutedActions,
  );

  const openLiveState = useMemo(
    () =>
      async (
        fieldName: 'order_no' | 'customer_id' | 'product_id',
        entityTitle: string,
        entityId: string,
      ) => {
        const entryPath = `/wow/dataset/retail/sales_panorama/actions`;
        const snapshot = (await server.actionsClient.readState(
          entryPath,
          fieldName,
          { id: entityId, tenantId: 'qimu-retail' },
        )) as unknown as Record<string, unknown>;
        setDrawer({
          entityTitle,
          entityId,
          fields: Object.entries(snapshot).map(([k, v]) => [k, String(v)]),
        });
      },
    [server],
  );

  useEffect(() => {
    let cancelled = false;
    const nextApp = createWowViewApp({
      fetcher: server.fetcher,
      datasets: true,
      store: ephemeralViewStore(),
      entities: [
        bindEntity('ordering.order', {
          detail: 'auto-state',
          renderChip: id => (
            <button
              type="button"
              data-entity-chip="ordering.order"
              className="host:text-primary host:underline-offset-2 hover:host:underline host:font-medium"
              onClick={() => void openLiveState('order_no', '订单实时状态', id)}
            >
              {id}
            </button>
          ),
        }),
        bindEntity('crm.customer', {
          detail: 'auto-state',
          renderChip: id => (
            <button
              type="button"
              data-entity-chip="crm.customer"
              className="host:text-primary host:underline-offset-2 hover:host:underline host:font-medium"
              onClick={() =>
                void openLiveState('customer_id', '客户档案状态', id)
              }
            >
              {id}
            </button>
          ),
        }),
        bindEntity('catalog.product', {
          detail: 'auto-state',
          renderChip: id => (
            <button
              type="button"
              data-entity-chip="catalog.product"
              className="host:text-primary host:underline-offset-2 hover:host:underline host:font-medium"
              onClick={() =>
                void openLiveState('product_id', '商品实时库存与退货', id)
              }
            >
              {id}
            </button>
          ),
        }),
      ],
      onIssue: () => {},
    });
    void (async () => {
      const [{ datasets }] = await Promise.all([
        server.datasetClient.list(),
        nextApp.ready(),
      ]);
      const sales = datasets.find(
        d => d.name === RETAIL_DATASET_IDS.SALES_PANORAMA,
      );
      const discovered = sales
        ? await server.actionsClient.list(sales)
        : undefined;
      if (!cancelled) {
        setSalesEntry(sales ?? null);
        if (discovered && !discovered.notModified) {
          setActionList(discovered.actions);
        }
        setApp(nextApp);
        setReady(true);
      }
    })();
    return () => {
      cancelled = true;
      nextApp.dispose();
    };
  }, [openLiveState, server]);

  const groupedActions = useMemo(() => {
    if (!actionList || !salesEntry) return null;
    return datasetReferenceActions({
      referenceActions: actionList,
      client: server.actionsClient,
      entryOrPath: salesEntry,
    });
  }, [actionList, salesEntry, server.actionsClient]);

  const handleCrossDatasetDrill = () => {
    if (!app) return;
    const sourceDef = app.engine.definitions.get(
      RETAIL_DATASET_IDS.SALES_PANORAMA,
    );
    const targetDef = app.engine.definitions.get(
      RETAIL_DATASET_IDS.REFUND_ATTRIBUTION,
    );
    if (sourceDef?.kind === 'data' && targetDef?.kind === 'data') {
      const drillAnalysis: AnalysisViewConfig = {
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
      const drill = crossDatasetDrillConditions(
        drillAnalysis,
        sourceDef.fields,
        targetDef.fields,
        builtinFieldKindRegistry,
        { product_id: 'SKU-BT-70140' },
        { timeZone: 'Asia/Shanghai' },
      );
      setDrillBanner(
        `已按商品「竹纤维浴巾 70×140」跨表定位至售后退款归因（已带入 ${drill?.conditions.length ?? 0} 项联动条件）`,
      );
      setActiveDatasetId(RETAIL_DATASET_IDS.REFUND_ATTRIBUTION);
    }
  };

  const latestAction = executed.at(-1);

  return (
    <div
      data-slot="cross-dataset-actions"
      className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col"
    >
      <div className="host:border-border host:bg-card host:flex host:flex-wrap host:items-center host:justify-between host:gap-2 host:border-b host:px-4 host:py-2.5">
        <div className="host:flex host:flex-wrap host:items-center host:gap-2">
          <Button
            size="sm"
            variant={
              activeDatasetId === RETAIL_DATASET_IDS.SALES_PANORAMA
                ? 'default'
                : 'outline'
            }
            onClick={() => {
              setActiveDatasetId(RETAIL_DATASET_IDS.SALES_PANORAMA);
              setDrillBanner(null);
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
            disabled={!ready}
            onClick={handleCrossDatasetDrill}
          >
            跨表排查「竹纤维浴巾」售后
          </Button>
        </div>
        <div className="host:flex host:flex-wrap host:items-center host:gap-2 host:text-xs">
          <span className="host:text-muted-foreground">快速查看实体：</span>
          <Button
            size="sm"
            variant="ghost"
            onClick={() =>
              void openLiveState('order_no', '订单实时状态', 'ORD-20260925-01')
            }
          >
            订单 ORD-20260925-01
          </Button>
          <Button
            size="sm"
            variant="ghost"
            onClick={() =>
              void openLiveState('customer_id', '客户档案状态', 'C-8812')
            }
          >
            客户 周涛
          </Button>
          <Button
            size="sm"
            variant="ghost"
            onClick={() =>
              void openLiveState(
                'product_id',
                '商品实时库存与退货',
                'SKU-BT-70140',
              )
            }
          >
            商品 竹纤维浴巾
          </Button>
        </div>
      </div>

      {drillBanner && (
        <div className="host:px-4 host:pt-2" data-slot="cross-drill-banner">
          <StatusStrip tone="info" title={drillBanner} />
        </div>
      )}

      {latestAction && (
        <div className="host:px-4 host:pt-2" data-slot="action-outcome-banner">
          <StatusStrip
            tone="info"
            title={`操作已完成：${latestAction.summary}`}
          />
        </div>
      )}

      <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1">
        <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col">
          {ready && app && (
            <ViewHost
              app={app}
              height="fill"
              rolePreset="analyst"
              {...HOST_LANGUAGE}
            >
              <DataWorkbench
                key={activeDatasetId}
                definitionId={activeDatasetId}
                record={{
                  slots: groupedActions
                    ? {
                        row: ({ row }) => (
                          <RowActions>
                            <DropdownMenu>
                              <DropdownMenuTrigger
                                render={
                                  <Button variant="outline" size="sm">
                                    业务操作
                                  </Button>
                                }
                              />
                              <DropdownMenuContent align="end">
                                {groupedActions.groups.map(group => (
                                  <DropdownMenuGroup key={group.entityKey}>
                                    <DropdownMenuLabel>
                                      {group.label}
                                    </DropdownMenuLabel>
                                    {group.actions.map(action => (
                                      <DropdownMenuItem
                                        key={action.id}
                                        onClick={() => {
                                          void action.run(
                                            row,
                                            {},
                                            {
                                              signal: new AbortController()
                                                .signal,
                                            },
                                          );
                                        }}
                                      >
                                        {typeof action.label === 'string'
                                          ? action.label
                                          : action.id}
                                      </DropdownMenuItem>
                                    ))}
                                  </DropdownMenuGroup>
                                ))}
                              </DropdownMenuContent>
                            </DropdownMenu>
                          </RowActions>
                        ),
                      }
                    : undefined,
                }}
                {...HOST_LANGUAGE}
              />
            </ViewHost>
          )}
        </div>

        {drawer && (
          <aside
            aria-label={drawer.entityTitle}
            data-slot="live-entity-drawer"
            className="host:border-border host:bg-card host:flex host:w-80 host:shrink-0 host:flex-col host:gap-3 host:border-l host:p-4"
          >
            <div className="host:flex host:items-center host:justify-between">
              <div>
                <h2 className="host:text-sm host:font-semibold">
                  {drawer.entityTitle}
                </h2>
                <p className="host:text-muted-foreground host:text-xs">
                  实时业务快照 · {drawer.entityId}
                </p>
              </div>
              <Button variant="ghost" size="sm" onClick={() => setDrawer(null)}>
                关闭
              </Button>
            </div>
            <dl className="host:space-y-2 host:text-xs">
              {drawer.fields.map(([label, value]) => (
                <div
                  key={label}
                  className="host:border-border/60 host:flex host:justify-between host:gap-2 host:border-b host:pb-1.5"
                >
                  <dt className="host:text-muted-foreground">{label}</dt>
                  <dd className="host:font-medium">{value}</dd>
                </div>
              ))}
            </dl>
          </aside>
        )}
      </div>
    </div>
  );
}
