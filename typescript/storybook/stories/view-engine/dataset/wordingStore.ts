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

import { AggregationFunction } from '@ahoo-wang/wow-client/dsl';
import {
  ViewStoreError,
  type DatasetOverrides,
  type DatasetWordingStore,
  type ReadOptions,
  type StoredDatasetWording,
  type WriteOptions,
} from '@ahoo-wang/wow-view-engine';
import { DATASET_IDS } from './sampleData.js';

/**
 * Layer 1 (Host code overrides): friendly Chinese titles, record nouns,
 * field order/labels, and hiding the internal `tenant_id` column while
 * letting the runtime descriptor drive capabilities and sensitivity rules.
 */
export const HOST_DATASET_OVERRIDES: Readonly<
  Record<string, DatasetOverrides>
> = {
  [DATASET_IDS.SALES]: {
    title: '销售订单宽表',
    recordNoun: '销售订单',
    fields: {
      order_no: '订单号',
      order_date: '下单日期',
      region: '销售大区',
      channel: '下单渠道',
      status: '订单状态',
      amount: {
        label: '实付金额',
        summary: [AggregationFunction.SUM, AggregationFunction.AVG],
      },
      customer_phone: '客户手机（脱敏）',
      cost_secret: '成本秘钥（机密）',
      id: '记录主键',
      tenant_id: false,
    },
  },
  [DATASET_IDS.SHIPMENTS]: {
    title: '履约运单宽表',
    recordNoun: '履约运单',
    fields: {
      shipment_no: '运单号',
      ship_date: '发货日期',
      warehouse: '发货仓',
      carrier: '承运商',
      status: '履约状态',
      transit_hours: {
        label: '在途时长（小时）',
        summary: [AggregationFunction.AVG],
      },
      freight_amount: {
        label: '运费金额',
        summary: [AggregationFunction.SUM],
      },
      id: '记录主键',
      tenant_id: false,
    },
  },
  [DATASET_IDS.SETTLEMENTS]: {
    title: '资金结算宽表',
    recordNoun: '结算单',
    fields: {
      settlement_no: '结算单号',
      settled_date: '结算日期',
      merchant_tier: '商户等级',
      pay_channel: '支付渠道',
      status: '结算状态',
      settled_amount: {
        label: '结算金额',
        summary: [AggregationFunction.SUM],
      },
      fee_amount: {
        label: '手续费',
        summary: [AggregationFunction.SUM],
      },
      id: '记录主键',
      tenant_id: false,
    },
  },
  [DATASET_IDS.CAMPAIGNS]: {
    title: '营销活动宽表',
    recordNoun: '营销活动',
    fields: {
      campaign_code: '活动编号',
      campaign_name: '活动名称',
      launch_date: '上线日期',
      channel: '投放渠道',
      status: '活动状态',
      spend_amount: '投放花费',
      attributed_gmv: '归因 GMV',
      conversions: '转化人数',
      id: '记录主键',
      tenant_id: false,
    },
  },
};

/**
 * Layer 2 (Tenant-stored dataset wordings): an in-memory `DatasetWordingStore`
 * mirroring `@ahoo-wang/wow-view-store`'s `WowDatasetWordings` semantics
 * (optimistic revision check, idempotent `requestId` replay, whole replacement).
 */
export class MemoryDatasetWordingStore implements DatasetWordingStore {
  private entries = new Map<string, StoredDatasetWording>();
  private readonly replayed = new Map<string, string>();
  private readonly listeners = new Set<() => void>();
  private snapshotCache: ReadonlyMap<string, StoredDatasetWording> = new Map();
  private failure: string | null = null;

  constructor(initial: Readonly<Record<string, DatasetOverrides>> = {}) {
    for (const [dataset, wording] of Object.entries(initial)) {
      this.entries.set(dataset, {
        wording: structuredClone(wording),
        revision: '1',
      });
    }
    this.rebuildSnapshot();
  }

  /** Current stored wordings (immutable snapshot for `useSyncExternalStore`). */
  snapshot = (): ReadonlyMap<string, StoredDatasetWording> =>
    this.snapshotCache;

  /** Subscribes to stored wording mutations. */
  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  /** Causes subsequent writes to reject when set, for error-state demos/tests. */
  setWriteFailure(message: string | null): void {
    this.failure = message;
  }

  async list(
    options: ReadOptions = {},
  ): Promise<ReadonlyMap<string, StoredDatasetWording>> {
    options.signal?.throwIfAborted();
    return new Map(
      [...this.entries.entries()].map(([id, stored]) => [
        id,
        {
          wording: structuredClone(stored.wording),
          revision: stored.revision,
        },
      ]),
    );
  }

  async set(
    dataset: string,
    wording: DatasetOverrides,
    revision: string,
    context: WriteOptions,
  ): Promise<string> {
    context.signal?.throwIfAborted();
    if (this.failure !== null) {
      throw new ViewStoreError('UNAVAILABLE', this.failure);
    }
    const replayKey = `${dataset}\u0000${context.requestId}`;
    const already = this.replayed.get(replayKey);
    if (already !== undefined) return already;

    const currentRevision = this.entries.get(dataset)?.revision ?? '0';
    if (currentRevision !== revision) {
      throw new ViewStoreError(
        'CONFLICT',
        `Dataset wording [${dataset}] expected revision ${revision}, found ${currentRevision}.`,
      );
    }
    const nextRevision = String(Number(currentRevision) + 1);
    this.entries.set(dataset, {
      wording: structuredClone(wording),
      revision: nextRevision,
    });
    this.replayed.set(replayKey, nextRevision);
    this.rebuildSnapshot();
    this.emit();
    return nextRevision;
  }

  async clear(
    dataset: string,
    revision: string,
    context: WriteOptions,
  ): Promise<string> {
    return this.set(dataset, {}, revision, context);
  }

  private rebuildSnapshot(): void {
    this.snapshotCache = new Map(this.entries);
  }

  private emit(): void {
    for (const listener of this.listeners) listener();
  }
}

/** Creates a fresh in-memory `DatasetWordingStore`. */
export function createWordingStore(
  initial: Readonly<Record<string, DatasetOverrides>> = {},
): MemoryDatasetWordingStore {
  return new MemoryDatasetWordingStore(initial);
}
