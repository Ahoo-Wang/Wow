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

import { describe, expect, it, vi } from 'vitest';
import { FrameworkErrorCodes, WowProblemError } from '@ahoo-wang/wow-client';
import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  QueryModels,
} from '@ahoo-wang/wow-client/dsl';
import {
  ViewStoreError,
  defineDataset,
  type DataViewDefinition,
  type DashboardRuntime,
} from '@ahoo-wang/wow-view-engine';
import { datasetCatalogOf } from '@ahoo-wang/wow-view-store';
import { FakeDatasetServer } from './fakeDatasetFetch.js';
import {
  CROSS_DATASET_BOARD_INSTANCE_ID,
  CROSS_DATASET_VIEW_IDS,
  createDiscoverySession,
  createMultiCatalogSession,
  createWordingSession,
} from './datasetRuntime.js';
import {
  DATASET_IDS,
  coreDatasetSeeds,
  salesDatasetSeed,
  shipmentsDatasetSeed,
} from './sampleData.js';
import { HOST_DATASET_OVERRIDES, createWordingStore } from './wordingStore.js';

describe('FakeDatasetServer & DatasetClient wire contract', () => {
  it('serves directory, ETag 200/304 descriptors, paged/cursor/aggregate queries, and 404 problems', async () => {
    const server = new FakeDatasetServer({
      name: 'wire-test',
      baseUrl: 'http://wire-test.local',
      datasets: coreDatasetSeeds(),
    });
    const catalog = datasetCatalogOf(server.client);
    const { datasets: listed } = await catalog.list();
    expect(listed.map(entry => `${entry.context}.${entry.dataset}`)).toEqual([
      DATASET_IDS.SALES,
      DATASET_IDS.SHIPMENTS,
      DATASET_IDS.SETTLEMENTS,
    ]);

    const salesClient = server.client.dataset('ordering', 'sales');
    const first = await salesClient.describe();
    expect(first.notModified).toBe(false);
    if (first.notModified) throw new Error('expected full descriptor');
    expect(first.descriptor.model).toBe(QueryModels.DATASET);
    expect(first.version).toBe(first.descriptor.version);

    // Conditional GET with matching ETag returns 304 Not Modified.
    const cached = await salesClient.describe(first.version);
    expect(cached).toEqual({ notModified: true, version: first.version });

    // Bumping the server descriptor version yields a fresh 200.
    const nextVersion = server.bumpVersion('ordering', 'sales');
    const updated = await salesClient.describe(first.version);
    expect(updated.notModified).toBe(false);
    if (!updated.notModified) {
      expect(updated.version).toBe(nextVersion);
    }

    // Paged query on ordering.sales.
    const paged = await salesClient.paged({
      filter: { op: FilterOperator.MATCH_ALL },
      pagination: { index: 1, size: 5 },
    });
    expect(paged.list).toHaveLength(5);
    expect(paged.total).toBe(36);

    // Cursor query on fulfillment.shipments.
    const shipmentsClient = server.client.dataset('fulfillment', 'shipments');
    const page1 = await shipmentsClient.cursor({
      filter: { op: FilterOperator.MATCH_ALL },
      size: 10,
    });
    expect(page1.list).toHaveLength(10);
    expect(page1.nextCursor).not.toBeNull();

    // Aggregate query on ordering.sales.
    const grouped = await salesClient.aggregate({
      filter: { op: FilterOperator.MATCH_ALL },
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'region',
          alias: 'region',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          alias: 'total',
        },
        { type: AggregationMetricType.COUNT, alias: 'count' },
      ],
    });
    expect(grouped.rows).toHaveLength(4);

    // Unknown dataset returns 404 wow.query.dataset-not-found.
    await expect(
      server.client.dataset('ordering', 'missing').describe(),
    ).rejects.toSatisfy(
      (error: unknown) =>
        error instanceof WowProblemError &&
        error.status === 404 &&
        error.code === FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND,
    );

    const statuses = server
      .getRequests()
      .map(req => `${req.method} ${req.path} ${req.status}`);
    expect(statuses).toContain('GET /wow/dataset 200');
    expect(statuses).toContain('GET /wow/dataset/ordering/sales/query 200');
    expect(statuses).toContain('GET /wow/dataset/ordering/sales/query 304');
    expect(statuses).toContain('POST /wow/dataset/ordering/sales/query 200');
    expect(statuses).toContain('GET /wow/dataset/ordering/missing/query 404');
  });
});

describe('defineDataset sensitivity, temporal & paging derivation', () => {
  it('excludes DISPLAY/CONFIDENTIAL fields from analysis, locks CONFIDENTIAL filtering/sorting, and preserves TEMPORAL_DATE', () => {
    const seed = salesDatasetSeed();
    const definition = defineDataset(seed.descriptor, {
      id: DATASET_IDS.SALES,
      source: DATASET_IDS.SALES,
      title: seed.title,
    });

    expect(definition.record?.rowKey).toBe('id');
    expect(definition.record?.paging).toBe('paged');
    expect(
      definition.described?.findings.filter(f => f.severity === 'error'),
    ).toEqual([]);

    const orderDate = definition.fields.find(f => f.name === 'order_date');
    expect(orderDate).toMatchObject({
      kind: 'date',
      temporal: { type: 'date' },
    });

    const phone = definition.fields.find(f => f.name === 'customer_phone');
    expect(phone?.sortable).toBe(true);
    expect(phone?.operators?.length).toBeGreaterThan(0);

    const secret = definition.fields.find(f => f.name === 'cost_secret');
    expect(secret?.sortable).toBeUndefined();
    expect(secret?.operators).toEqual([]);

    const analysisFields = new Set(
      (definition.analysis?.fields ?? []).map(f => f.field),
    );
    expect(analysisFields.has('region')).toBe(true);
    expect(analysisFields.has('amount')).toBe(true);
    expect(analysisFields.has('customer_phone')).toBe(false);
    expect(analysisFields.has('cost_secret')).toBe(false);
  });

  it('derives cursor paging for fulfillment.shipments', () => {
    const seed = shipmentsDatasetSeed();
    const definition = defineDataset(seed.descriptor, {
      id: DATASET_IDS.SHIPMENTS,
      source: DATASET_IDS.SHIPMENTS,
      title: seed.title,
    });
    expect(definition.record?.paging).toBe('cursor');
  });
});

describe('Discovery & Wording sessions', () => {
  it('registers all core datasets with zero definition errors in createDiscoverySession', async () => {
    const session = createDiscoverySession();
    try {
      const refreshed = await session.resources.refresh();
      expect(refreshed.datasets.map(d => d.id)).toEqual([
        DATASET_IDS.SALES,
        DATASET_IDS.SHIPMENTS,
        DATASET_IDS.SETTLEMENTS,
      ]);
      expect(refreshed.duplicates).toEqual([]);
      expect(session.issues.filter(i => i.severity === 'error')).toEqual([]);

      // Each core dataset has a pre-seeded record view that opens & runs cleanly.
      for (const id of [
        'discovery-sales-all',
        'discovery-shipments-all',
        'discovery-settlements-all',
      ]) {
        const runtime = await session.engine.open(id);
        await vi.waitFor(() => {
          const snap = runtime.getSnapshot();
          expect(snap.issues.filter(i => i.severity === 'error')).toEqual([]);
          expect(snap.query.status).toBe('success');
        });
      }
    } finally {
      session.dispose();
    }
  });

  it('layers host overrides with tenant wording store, checks revisions, and re-registers on save', async () => {
    const session = createWordingSession();
    try {
      await session.resources.refresh();
      const before = session.engine.definitions.get(
        DATASET_IDS.SALES,
      ) as DataViewDefinition;
      expect(before.title).toBe(
        HOST_DATASET_OVERRIDES[DATASET_IDS.SALES].title,
      );
      expect(before.recordNoun).toBe('销售订单');
      expect(before.fields.some(f => f.name === 'tenant_id')).toBe(false);
      expect(before.fields[0].name).toBe('order_no');
      expect(before.fields[0].label).toBe('订单号');
      expect(session.issues.filter(i => i.severity === 'error')).toEqual([]);

      // Tenant wording editor saves a new title & field label and increments revision.
      const editor = session.engine.wordingOf(DATASET_IDS.SALES);
      expect(editor).toBeDefined();
      expect(editor?.revision).toBe('0');
      await editor!.save(
        {
          title: '华东销售专题表',
          recordNoun: '专题订单',
          fields: {
            amount: '成交总额',
            order_no: '单据号',
            tenant_id: false,
            id: '主键',
          },
        },
        { requestId: 'req-wording-1' },
      );

      const after = session.engine.definitions.get(
        DATASET_IDS.SALES,
      ) as DataViewDefinition;
      expect(after.title).toBe('华东销售专题表');
      expect(after.recordNoun).toBe('专题订单');
      expect(after.fields[0].name).toBe('amount');
      expect(after.fields[0].label).toBe('成交总额');
      expect(session.engine.wordingOf(DATASET_IDS.SALES)?.revision).toBe('1');
    } finally {
      session.dispose();
    }
  });

  it('enforces optimistic revision conflicts and idempotent requestId replay in MemoryDatasetWordingStore', async () => {
    const store = createWordingStore();
    const rev1 = await store.set(DATASET_IDS.SALES, { title: '第一版' }, '0', {
      requestId: 'r-1',
    });
    expect(rev1).toBe('1');
    // Replaying the same requestId returns the same revision without failing.
    expect(
      await store.set(DATASET_IDS.SALES, { title: '第一版' }, '0', {
        requestId: 'r-1',
      }),
    ).toBe('1');
    // A stale revision with a new requestId is rejected as CONFLICT.
    await expect(
      store.set(DATASET_IDS.SALES, { title: '冲突版' }, '0', {
        requestId: 'r-2',
      }),
    ).rejects.toBeInstanceOf(ViewStoreError);
  });
});

describe('Multi-catalog deduplication, resilience, dynamic refresh & cross-dataset dashboard recovery', () => {
  it('deduplicates ordering.sales across catalogs, wakes cross-dataset dashboard panels, toggles marketing.campaigns, and survives single-catalog failure', async () => {
    const session = createMultiCatalogSession();
    try {
      // Open the cross-dataset dashboard BEFORE datasets are discovered.
      const board = (await session.engine.open(
        CROSS_DATASET_BOARD_INSTANCE_ID,
      )) as DashboardRuntime;
      await vi.waitFor(() => {
        const snap = board.getSnapshot();
        expect(snap.resolving).toBe(false);
        expect(snap.panels).toHaveLength(4);
        expect(snap.panels.every(panel => panel.runtime === null)).toBe(true);
      });

      // Refresh both catalogs: commerce (0) wins ordering.sales; finance (1) duplicate is reported.
      const refreshed = await session.resources.refresh();
      expect(refreshed.datasets.map(d => `${d.id}@${d.catalog}`)).toEqual([
        `${DATASET_IDS.SALES}@0`,
        `${DATASET_IDS.SHIPMENTS}@0`,
        `${DATASET_IDS.SETTLEMENTS}@1`,
      ]);
      expect(refreshed.duplicates).toHaveLength(1);
      expect(refreshed.duplicates[0]).toMatchObject({
        id: DATASET_IDS.SALES,
        kept: 0,
        dropped: 1,
      });
      expect(session.getDuplicates()).toHaveLength(1);

      // `engine.register()` triggered `retryReferences()` on the open dashboard:
      // every panel resolves its runtime and completes its query with data.
      await vi.waitFor(() => {
        const snap = board.getSnapshot();
        expect(snap.resolving).toBe(false);
        expect(
          snap.panels.map(panel => ({
            id: panel.id,
            hasRuntime: panel.runtime !== null,
            status: panel.runtime?.getSnapshot().query.status ?? null,
            issues: panel.issues.map(item => item.code),
          })),
        ).toEqual(
          snap.panels.map(panel => ({
            id: panel.id,
            hasRuntime: true,
            status: 'success',
            issues: [],
          })),
        );
      });

      // Toggle marketing.campaigns ON -> refresh registers it dynamically and its pre-seeded view runs.
      session.setDynamicCampaignsEnabled(true);
      const withCampaigns = await session.resources.refresh();
      expect(withCampaigns.datasets.map(d => d.id)).toContain(
        DATASET_IDS.CAMPAIGNS,
      );
      expect(session.engine.definitions.has(DATASET_IDS.CAMPAIGNS)).toBe(true);
      const campaignsView = await session.engine.open(
        CROSS_DATASET_VIEW_IDS.CAMPAIGNS_LIST,
      );
      await vi.waitFor(() => {
        const snap = campaignsView.getSnapshot();
        expect(snap.issues.filter(i => i.severity === 'error')).toEqual([]);
        expect(snap.query.status).toBe('success');
      });

      // Single-catalog failure keeps previously served datasets from that catalog and reports onCatalogError.
      session.financeServer.setListFailure('finance warehouse maintenance');
      const resilient = await session.resources.refresh();
      expect(resilient.datasets.map(d => d.id)).toContain(
        DATASET_IDS.SETTLEMENTS,
      );
      expect(resilient.datasets.map(d => d.id)).toContain(
        DATASET_IDS.CAMPAIGNS,
      );
      expect(session.getCatalogErrors()).toHaveLength(1);
      expect(session.getCatalogErrors()[0].catalog).toBe(1);

      // Restore finance catalog, toggle marketing.campaigns OFF -> refresh unregisters it.
      session.financeServer.setListFailure(null);
      session.setDynamicCampaignsEnabled(false);
      const withoutCampaigns = await session.resources.refresh();
      expect(withoutCampaigns.datasets.map(d => d.id)).not.toContain(
        DATASET_IDS.CAMPAIGNS,
      );
      expect(session.engine.definitions.has(DATASET_IDS.CAMPAIGNS)).toBe(false);
    } finally {
      session.dispose();
    }
  });
});
