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
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import {
  ViewEngine,
  builtinFieldKindRegistry,
  defineDataset,
  ephemeralViewStore,
  validateDefinition,
} from '@ahoo-wang/wow-view-engine';
import {
  FakeInsightsServer,
  findDeveloperJargon,
} from './fakeInsightsServer.js';
import {
  RETAIL_DATASET_IDS,
  SCOPED_SALES_ACCESS,
  allRetailDatasetSeeds,
} from './retailData.js';

describe('retail insights data and wire server', () => {
  it('lists all four retail datasets with business metadata, tag filtering, and 304 caching', async () => {
    const server = new FakeInsightsServer();
    const first = await server.datasetClient.listTagged();
    expect(first.notModified).toBe(false);
    if (!first.notModified) {
      expect(first.list.datasets.map(e => e.name)).toEqual([
        RETAIL_DATASET_IDS.SALES_PANORAMA,
        RETAIL_DATASET_IDS.REFUND_ATTRIBUTION,
        RETAIL_DATASET_IDS.MEMBER_RETENTION,
        RETAIL_DATASET_IDS.LIVE_ORDER_LEDGER,
      ]);
      for (const entry of first.list.datasets) {
        expect(entry.title).toBeTruthy();
        expect(entry.description).toBeTruthy();
        expect(entry.tags?.length).toBeGreaterThan(0);
        expect(entry.actionsPath).toMatch(/\/actions$/);
      }
    }

    const cached = await server.datasetClient.listTagged(first.version);
    expect(cached.notModified).toBe(true);

    const refundTag = await server.datasetClient.list({ tag: '售后归因' });
    expect(refundTag.datasets.map(e => e.name)).toEqual([
      RETAIL_DATASET_IDS.REFUND_ATTRIBUTION,
    ]);
  });

  it('serves relative action discovery, live state preview (no statePath), and state-mutating commands', async () => {
    const server = new FakeInsightsServer();
    const { datasets: entries } = await server.datasetClient.list();
    const sales = entries.find(
      e => e.name === RETAIL_DATASET_IDS.SALES_PANORAMA,
    )!;

    const actionsResult = await server.actionsClient.list(sales);
    expect(actionsResult.notModified).toBe(false);
    if (!actionsResult.notModified) {
      expect(actionsResult.actions.fields.map(f => f.field)).toEqual([
        'order_no',
        'customer_id',
        'product_id',
      ]);
      for (const field of actionsResult.actions.fields) {
        expect(field.statePreview).toBe(true);
        expect('statePath' in field).toBe(false);
      }
    }

    const before = (await server.actionsClient.readState(sales, 'order_no', {
      id: 'ORD-20260925-01',
      tenantId: 'qimu-retail',
    })) as unknown as Record<string, unknown>;
    expect(before['当前状态']).toBe('待发货');

    await server.actionsClient.send(sales, 'order_no', 'ship', {
      target: { id: 'ORD-20260925-01', tenantId: 'qimu-retail' },
      body: { carrier: '顺丰速运' },
    });

    const after = (await server.actionsClient.readState(sales, 'order_no', {
      id: 'ORD-20260925-01',
      tenantId: 'qimu-retail',
    })) as unknown as Record<string, unknown>;
    expect(after['当前状态']).toBe('已发货');
    expect(server.getExecutedActions()).toHaveLength(1);
    expect(server.getExecutedActions()[0]?.summary).toContain(
      'ORD-20260925-01',
    );
  });

  it('simulates 403 forbidden, 409 unavailable, scoped access, and version bumps', async () => {
    const server = new FakeInsightsServer({
      initialAccess: {
        [RETAIL_DATASET_IDS.SALES_PANORAMA]: SCOPED_SALES_ACCESS,
      },
    });
    const salesTarget = { context: 'retail', dataset: 'sales_panorama' };
    const opened = await server.datasetClient.open(salesTarget);
    expect(opened.descriptor.access?.scoped).toBe(true);
    expect(opened.descriptor.access?.maskedColumns).toEqual(['customer_phone']);

    server.setBoundary(RETAIL_DATASET_IDS.SALES_PANORAMA, 'forbidden');
    await expect(server.datasetClient.open(salesTarget)).rejects.toThrow();

    server.setBoundary(RETAIL_DATASET_IDS.SALES_PANORAMA, 'unavailable');
    await expect(server.datasetClient.open(salesTarget)).rejects.toThrow();

    server.setBoundary(RETAIL_DATASET_IDS.SALES_PANORAMA, 'normal');
    server.publishVersionBump(RETAIL_DATASET_IDS.SALES_PANORAMA, '2026.09.28');
    expect(server.getSeed(RETAIL_DATASET_IDS.SALES_PANORAMA)?.version).toBe(
      '2026.09.28',
    );
  });

  it('validates all four datasets cleanly via defineDataset with zero definition errors', async () => {
    const server = new FakeInsightsServer();
    for (const seed of allRetailDatasetSeeds()) {
      const id = `${seed.context}.${seed.dataset}`;
      const def = defineDataset(seed.descriptor, {
        id,
        source: id,
        title: seed.title,
      });
      const errors = validateDefinition(def, builtinFieldKindRegistry).filter(
        f => f.severity === 'error',
      );
      expect(errors, id).toEqual([]);
    }
    const opened = await server.datasetClient.open({
      context: 'retail',
      dataset: 'sales_panorama',
    });
    const def = defineDataset(opened.descriptor, {
      id: RETAIL_DATASET_IDS.SALES_PANORAMA,
      source: RETAIL_DATASET_IDS.SALES_PANORAMA,
      title: '销售与商品全景',
    });
    const engine = new ViewEngine({
      resources: [{ definition: def, source: opened.client }],
      store: ephemeralViewStore(),
    });
    const page = await opened.client.paged({
      filter: { op: FilterOperator.AND, operands: [] },
      pagination: { index: 1, size: 10 },
    });
    expect(page.list.length).toBeGreaterThan(0);
    engine.dispose();
  });

  it('contains zero developer jargon across all dataset titles, descriptions, field labels, and glossary terms', () => {
    for (const seed of allRetailDatasetSeeds()) {
      const userFacing = [
        seed.title,
        seed.description,
        seed.updatedLabel,
        seed.scopeSummary,
        ...seed.tags,
        ...seed.metricGlossary,
        ...seed.descriptor.fields.map(f => f.title ?? ''),
        ...(seed.descriptor.metrics ?? []).map(
          m => `${m.title ?? ''} ${m.description ?? ''}`,
        ),
      ].join(' ');
      expect(findDeveloperJargon(userFacing)).toEqual([]);
    }
    expect(findDeveloperJargon('ClickHouse Manifest SQL')).toEqual([
      'Manifest',
      'ClickHouse',
      'SQL',
    ]);
  });
});
