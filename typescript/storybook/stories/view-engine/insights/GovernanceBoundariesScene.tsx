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

import { useMemo, useState } from 'react';
import { StatusStrip } from '@ahoo-wang/wow-view-engine/ui';
import { QuickTable } from '@ahoo-wang/wow-view-engine/ui/embed';
import { Button } from '@/ui/components/button';
import { Input } from '@/ui/components/input';
import { HOST_LANGUAGE } from '../fixtures.js';
import {
  FakeInsightsServer,
  type DatasetBoundaryMode,
} from './fakeInsightsServer.js';
import { RETAIL_DATASET_IDS, SCOPED_SALES_ACCESS } from './retailData.js';

type BoundaryScenarioTab = 'scoped' | 'forbidden' | 'unavailable' | 'updated';

/**
 * Scenario 4: 权限与数据更新边界态
 *
 * Demonstrates all four real end-user governance boundary states:
 * 1) Scoped org/region access + masked customer phone (accurate GMV, non-aggregatable note)
 * 2) Forbidden (403) neutral lock with zero retry
 * 3) Syncing/Unavailable (409) clock with live retry recovery
 * 4) Non-intrusive top refresh strip when a newer metric version publishes without losing draft notes
 */
export function GovernanceBoundariesScene() {
  const [tab, setTab] = useState<BoundaryScenarioTab>('scoped');
  const [draftNote, setDraftNote] = useState('重点核查华东卫浴类目退货');
  const [newVersionAvailable, setNewVersionAvailable] = useState<string | null>(
    null,
  );
  const [refreshTick, setRefreshTick] = useState(0);

  const server = useMemo(() => {
    const boundary: DatasetBoundaryMode =
      tab === 'forbidden'
        ? 'forbidden'
        : tab === 'unavailable'
          ? 'unavailable'
          : 'normal';
    return new FakeInsightsServer({
      initialBoundary: {
        [RETAIL_DATASET_IDS.SALES_PANORAMA]: boundary,
      },
      initialAccess:
        tab === 'scoped'
          ? { [RETAIL_DATASET_IDS.SALES_PANORAMA]: SCOPED_SALES_ACCESS }
          : undefined,
    });
  }, [tab]);

  const handleRecoverUnavailable = () => {
    server.setBoundary(RETAIL_DATASET_IDS.SALES_PANORAMA, 'normal');
    setRefreshTick(prev => prev + 1);
  };

  const handlePublishUpdate = () => {
    server.publishVersionBump(RETAIL_DATASET_IDS.SALES_PANORAMA, '2026.09.28');
    setNewVersionAvailable('2026.09.28');
  };

  const handleApplyRefresh = () => {
    setNewVersionAvailable(null);
    setRefreshTick(prev => prev + 1);
  };

  return (
    <div
      data-slot="governance-boundaries"
      className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col"
    >
      <div className="host:border-border host:bg-card host:flex host:flex-wrap host:items-center host:justify-between host:gap-2 host:border-b host:px-4 host:py-2.5">
        <div
          role="group"
          aria-label="边界场景切换"
          className="host:flex host:flex-wrap host:items-center host:gap-2"
        >
          <Button
            size="sm"
            variant={tab === 'scoped' ? 'default' : 'outline'}
            onClick={() => {
              setTab('scoped');
              setNewVersionAvailable(null);
            }}
          >
            范围裁剪与隐私保护
          </Button>
          <Button
            size="sm"
            variant={tab === 'forbidden' ? 'default' : 'outline'}
            onClick={() => {
              setTab('forbidden');
              setNewVersionAvailable(null);
            }}
          >
            无权查看
          </Button>
          <Button
            size="sm"
            variant={tab === 'unavailable' ? 'default' : 'outline'}
            onClick={() => {
              setTab('unavailable');
              setNewVersionAvailable(null);
            }}
          >
            宽表同步中
          </Button>
          <Button
            size="sm"
            variant={tab === 'updated' ? 'default' : 'outline'}
            onClick={() => {
              setTab('updated');
              setNewVersionAvailable('2026.09.28');
            }}
          >
            新口径发布提示
          </Button>
        </div>
        {tab === 'unavailable' && (
          <Button
            size="sm"
            variant="secondary"
            onClick={handleRecoverUnavailable}
          >
            模拟同步完成并重试
          </Button>
        )}
        {tab === 'updated' && (
          <div className="host:flex host:items-center host:gap-2">
            <Input
              aria-label="当前复盘草稿"
              value={draftNote}
              onChange={event => setDraftNote(event.target.value)}
              className="host:w-56"
            />
            {!newVersionAvailable && (
              <Button size="sm" variant="outline" onClick={handlePublishUpdate}>
                模拟发布新口径
              </Button>
            )}
          </div>
        )}
      </div>

      {tab === 'scoped' && (
        <div
          className="host:px-4 host:pt-2"
          data-slot="privacy-aggregation-note"
        >
          <StatusStrip
            tone="info"
            title="当前视图已按大区范围自动筛选，主表成交金额保持完整准确；客户手机号已脱敏保护，不支持用于分组汇总。"
          />
        </div>
      )}

      {tab === 'updated' && newVersionAvailable && (
        <div className="host:px-4 host:pt-2" data-slot="version-refresh-strip">
          <StatusStrip
            tone="info"
            title={`数据口径已更新至 ${newVersionAvailable}，点击刷新即可加载最新数据，当前草稿内容不会丢失。`}
            action={
              <Button size="sm" variant="outline" onClick={handleApplyRefresh}>
                刷新最新数据
              </Button>
            }
          />
        </div>
      )}

      <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col host:p-4">
        <QuickTable
          key={`${tab}-${refreshTick}`}
          fetcher={server.fetcher}
          dataset={RETAIL_DATASET_IDS.SALES_PANORAMA}
          title="销售与商品全景"
          size="fill"
          {...HOST_LANGUAGE}
        />
      </div>
    </div>
  );
}
