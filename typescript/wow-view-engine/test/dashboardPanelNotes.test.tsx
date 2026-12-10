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

import { cleanup, render, waitFor } from '@testing-library/react';
import {
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardRuntime,
  type ViewInstance,
} from '../src/index.js';
import { DashboardWorkbench } from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { panel } from './fixtures/dashboard.js';

afterEach(cleanup);

function slot(name: string): Element | null {
  return document.querySelector(`[data-slot="${name}"]`);
}

describe('dashboard panel filter notes (#8709)', () => {
  it('shows the empty-is-missing note once on a list panel, naming the field by its label', async () => {
    const base = ordersDefinition();
    const definition = ordersDefinition({
      fields: [
        ...base.fields,
        {
          name: 'state.successorSkuIds',
          label: 'Successor SKUs',
          kind: 'array',
          emptyIsMissing: true,
        },
      ],
    });
    const listView: ViewInstance = {
      id: 'without-successors',
      definitionId: 'orders',
      title: 'Without successors',
      scope: 'shared',
      revision: '1',
      config: recordConfig({
        filter: {
          op: 'and',
          children: [
            {
              field: 'status',
              operator: FilterOperator.IN,
              value: ['pending'],
            },
            {
              field: 'state.successorSkuIds',
              operator: FilterOperator.IS_EMPTY,
              value: null,
            },
          ],
        },
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([definition, overviewDefinition()], () =>
        testSource(),
      ),
      store: new MemoryViewStore({
        instances: [
          listView,
          {
            id: 'overview-1',
            definitionId: 'overview',
            title: 'Operations',
            scope: 'personal',
            revision: '1',
            config: dashboardConfig({
              panels: [
                panel({
                  title: 'Without successors',
                  instanceId: 'without-successors',
                }),
              ],
            }),
          },
        ],
      }),
    });
    const runtime = (await engine.open('overview-1')) as DashboardRuntime;
    await waitFor(() => {
      expect(runtime.getSnapshot().panels[0]?.runtime).not.toBeNull();
    });
    const noteIssues = runtime
      .getSnapshot()
      .panels[0].issues.filter(
        found => found.code === 'filter.presence.empty-is-missing',
      );
    expect(noteIssues).toHaveLength(1);
    expect(noteIssues[0].params).toEqual({ field: 'state.successorSkuIds' });
    runtime.dispose();

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="overview-1"
      />,
    );
    const marker = await waitFor(() => {
      const found = slot('panel-note');
      expect(found).not.toBeNull();
      return found!;
    });
    expect(marker.getAttribute('aria-label')).toBe(
      'On this source, an empty value of Successor SKUs counts as no value.',
    );
  });

  it('deduplicates repeated empty-is-missing notes within one panel and names analysis root fields by label', async () => {
    const base = ordersDefinition();
    const definition = ordersDefinition({
      fields: [
        ...base.fields,
        {
          name: 'state.successorSkuIds',
          label: 'Successor SKUs',
          kind: 'array',
          emptyIsMissing: true,
        },
        {
          name: 'items',
          label: 'Items',
          kind: 'array',
          elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
        },
      ],
      analysis: {
        count: true,
        fields: [
          {
            field: 'warehouse',
            groups: [AggregationGroupType.TERMS],
            functions: [],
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
            ],
          },
        ],
      },
    });
    const expandedAnalysis: ViewInstance = {
      id: 'items-by-sku',
      definitionId: 'orders',
      title: 'Items by SKU',
      scope: 'shared',
      revision: '1',
      config: analysisConfig({
        elements: [{ path: 'items' }],
        groups: [
          { alias: 'g_sku', field: 'sku', type: AggregationGroupType.TERMS },
        ],
        metrics: [{ alias: 'm_n', type: AggregationMetricType.COUNT }],
        filter: {
          op: 'or',
          children: [
            {
              op: 'and',
              children: [
                {
                  field: 'state.successorSkuIds',
                  operator: FilterOperator.IS_EMPTY,
                  value: null,
                },
              ],
            },
            {
              op: 'and',
              children: [
                {
                  field: 'state.successorSkuIds',
                  operator: FilterOperator.IS_NOT_NULL,
                  value: null,
                },
              ],
            },
          ],
        },
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([definition, overviewDefinition()], () =>
        testSource(),
      ),
      store: new MemoryViewStore({
        instances: [
          expandedAnalysis,
          {
            id: 'overview-1',
            definitionId: 'overview',
            title: 'Operations',
            scope: 'personal',
            revision: '1',
            config: dashboardConfig({
              panels: [
                panel({
                  title: 'Items by SKU',
                  instanceId: 'items-by-sku',
                }),
              ],
            }),
          },
        ],
      }),
    });
    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="overview-1"
      />,
    );
    const marker = await waitFor(() => {
      const found = slot('panel-note');
      expect(found).not.toBeNull();
      return found!;
    });
    expect(marker.getAttribute('aria-label')).toBe(
      'On this source, an empty value of Successor SKUs counts as no value.',
    );
  });

  it('does not duplicate a filter note when a panel child is refused for another error', async () => {
    const base = ordersDefinition();
    const definition = ordersDefinition({
      fields: [
        ...base.fields,
        {
          name: 'state.successorSkuIds',
          label: 'Successor SKUs',
          kind: 'array',
          emptyIsMissing: true,
        },
      ],
    });
    const brokenList: ViewInstance = {
      id: 'broken-list',
      definitionId: 'orders',
      title: 'Broken list',
      scope: 'shared',
      revision: '1',
      config: recordConfig({
        sort: [{ field: 'warehouse', direction: SortDirection.ASC }],
        filter: {
          op: 'and',
          children: [
            {
              field: 'state.successorSkuIds',
              operator: FilterOperator.IS_EMPTY,
              value: null,
            },
          ],
        },
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([definition, overviewDefinition()], () =>
        testSource(),
      ),
      store: new MemoryViewStore({
        instances: [
          brokenList,
          {
            id: 'overview-1',
            definitionId: 'overview',
            title: 'Operations',
            scope: 'personal',
            revision: '1',
            config: dashboardConfig({
              panels: [
                panel({
                  title: 'Broken list',
                  instanceId: 'broken-list',
                }),
              ],
            }),
          },
        ],
      }),
    });
    const runtime = (await engine.open('overview-1')) as DashboardRuntime;
    await waitFor(() => {
      expect(
        runtime
          .getSnapshot()
          .panels[0]?.issues.some(
            found => found.code === 'record.sort.not-sortable',
          ),
      ).toBe(true);
    });
    const noteIssues = runtime
      .getSnapshot()
      .panels[0].issues.filter(
        found => found.code === 'filter.presence.empty-is-missing',
      );
    expect(noteIssues).toHaveLength(1);
    runtime.dispose();
  });
});
