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

import { StrictMode } from 'react';
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  AggregationFunction,
  AggregationGroupType,
  QueryFieldRoles,
  QueryModels,
  QueryValueTypes,
} from '@ahoo-wang/wow-client/dsl';
import { act, render, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ordersDescriptor, describedField } from '../fixtures/descriptor.js';
import {
  ActionInputError,
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type RecordAction,
} from '@ahoo-wang/wow-view-engine';
import {
  ToolRegistryContext,
  useRegisterPendingActionForm,
  useToolRegistry,
} from '../../src/registry/index.js';
import {
  useRecordActions,
  type RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import {
  DashboardWorkbench,
  DataWorkbench,
  DatasetWorkbench,
  EmbeddedDashboard,
  EmbeddedView,
  QuickAnalysis,
  QuickTable,
  ViewHost,
} from '@ahoo-wang/wow-view-engine/ui';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function PendingActionHarness({
  actionList,
  onController,
}: {
  actionList: readonly RecordAction[];
  onController: (ctrl: RecordActionsController) => void;
}) {
  const controller = useRecordActions({
    actions: actions(actionList),
    table: {
      rows: [{ key: 'o1', data: { id: 'o1', status: 'NEW' } }],
      selection: [],
      selectedRows: [],
      select: () => {},
      refresh: () => {},
    },
  });
  onController(controller);
  useRegisterPendingActionForm(controller);
  return null;
}

describe('React toolRegistry hooks & UI auto-wiring', () => {
  it('bridges useRegisterPendingActionForm under StrictMode with optionsFor, prefill, ActionInputError, and confirm', async () => {
    const registry = createViewToolRegistry();
    let ctrl!: RecordActionsController;
    let rejectFirst = true;

    const actionList: RecordAction[] = [
      {
        id: 'assign',
        label: 'Assign Owner',
        form: {
          owner: {
            label: 'Owner',
            optionsFor: () =>
              Promise.resolve([
                { value: 'u1', label: 'Alice' },
                { value: 'u2', label: 'Bob' },
              ]),
          },
          note: { label: 'Note', required: false },
        },
        run: (_row, input) => {
          if (rejectFirst) {
            rejectFirst = false;
            return Promise.reject(
              new ActionInputError('Invalid owner', { owner: 'Owner is busy' }),
            );
          }
          expect(input.owner).toBe('u2');
          return Promise.resolve();
        },
      },
    ];

    render(
      <StrictMode>
        <ToolRegistryContext.Provider value={registry}>
          <PendingActionHarness
            actionList={actionList}
            onController={c => {
              ctrl = c;
            }}
          />
        </ToolRegistryContext.Provider>
      </StrictMode>,
    );

    // Open pending action form
    act(() => {
      ctrl.start('assign', 'row', {
        key: 'o1',
        data: { id: 'o1', status: 'NEW' },
      });
    });

    await waitFor(() => {
      expect(registry.resolveForm().status).toBe('ok');
    });

    const resolved = registry.resolveForm();
    if (resolved.status !== 'ok') throw new Error('expected open form');
    const handle = resolved.entry.handle;

    // Wait for dynamic optionsFor to resolve into PendingAction.fieldOptions
    await waitFor(() => {
      const ownerField = handle.snapshot().fields.find(f => f.path === 'owner');
      expect(ownerField?.options?.length).toBe(2);
    });

    // Search options
    const searched = await handle.searchOptions?.('owner', 'ali');
    expect(searched?.items).toEqual([{ value: 'u1', label: 'Alice' }]);

    // Prefill u1
    act(() => {
      handle.prefill({ values: { owner: 'u1', note: 'hello' } });
    });
    expect(handle.snapshot().values.owner).toBe('u1');

    // Submit -> ActionInputError comes back as validation_failed!
    let firstPromise!: ReturnType<NonNullable<typeof handle.submit>>;
    act(() => {
      firstPromise = handle.submit!({ signal: new AbortController().signal });
    });
    const firstOutcome = await firstPromise;
    expect(firstOutcome.ok).toBe(false);
    if (!firstOutcome.ok) {
      expect(firstOutcome.code).toBe('validation_failed');
      expect(firstOutcome.fieldErrors?.owner).toBe('Owner is busy');
    }

    // Prefill u2 and submit -> succeeds!
    act(() => {
      handle.prefill({ values: { owner: 'u2' } });
    });
    let secondPromise!: ReturnType<NonNullable<typeof handle.submit>>;
    act(() => {
      secondPromise = handle.submit!({ signal: new AbortController().signal });
    });
    const secondOutcome = await secondPromise;
    expect(secondOutcome.ok).toBe(true);
  });

  it('auto-registers ViewHost, DataWorkbench, DatasetWorkbench, DashboardWorkbench, EmbeddedView, and EmbeddedDashboard', async () => {
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition({
            views: [
              { id: 'all', title: 'All orders', config: recordConfig() },
              { id: 'by-wh', title: 'By WH', config: analysisConfig() },
            ],
          }),
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
        {
          definition: {
            id: 'exec-board',
            title: 'Exec Board',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });

    const registry = createViewToolRegistry();
    const seenRegistry = vi.fn();
    function RegistryProbe() {
      seenRegistry(useToolRegistry());
      return null;
    }

    const baseDesc = ordersDescriptor();
    const datasetDesc = {
      ...baseDesc,
      model: QueryModels.DATASET,
      version: 'sha256:tools-quick-1',
      record: { ...baseDesc.record, identity: 'id', rootOperators: [] },
      fields: [
        describedField('id', {
          title: 'Order ID',
          role: QueryFieldRoles.IDENTITY,
        }),
        describedField('warehouse', {
          title: 'Warehouse',
          aggregate: {
            groups: [AggregationGroupType.TERMS],
            missingKey: false,
            functions: [],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        }),
        describedField('amount', {
          title: 'Amount',
          types: [QueryValueTypes.DECIMAL],
          aggregate: {
            groups: [],
            missingKey: false,
            functions: [AggregationFunction.SUM],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        }),
      ],
      elements: [],
    };
    vi.stubGlobal(
      'fetch',
      vi.fn((_url: string, init?: RequestInit) => {
        const method = (init?.method ?? 'GET').toUpperCase();
        if (method === 'GET') {
          return Promise.resolve(
            new Response(JSON.stringify(datasetDesc), {
              status: 200,
              headers: { 'content-type': 'application/json' },
            }),
          );
        }
        const body =
          typeof init?.body === 'string'
            ? (JSON.parse(init.body) as { kind?: string })
            : {};
        if (body.kind === 'aggregate') {
          return Promise.resolve(
            new Response(
              JSON.stringify({ rows: [{ warehouse: 'CN', count: 1 }] }),
              { status: 200, headers: { 'content-type': 'application/json' } },
            ),
          );
        }
        return Promise.resolve(
          new Response(
            JSON.stringify({
              total: 1,
              nextCursor: null,
              list: [{ id: 'o1', warehouse: 'CN', amount: 100 }],
            }),
            { status: 200, headers: { 'content-type': 'application/json' } },
          ),
        );
      }) as typeof fetch,
    );
    const quickFetcher = new Fetcher({
      baseURL: 'http://localhost',
    });
    const datasetEntry = {
      name: 'sales.orders',
      context: 'sales',
      dataset: 'orders',
      title: 'Sales Orders',
      path: '/wow/dataset/sales/orders/query',
    };

    try {
      const { unmount } = render(
        <StrictMode>
          <ViewHost engine={engine} surfaceHost={registry}>
            <RegistryProbe />
            <DataWorkbench
              definitionId="orders"
              instanceId="system:orders:all"
            />
            <EmbeddedView instanceId="system:orders:by-wh" />
            <QuickAnalysis fetcher={quickFetcher} dataset={datasetEntry} />
            <QuickTable fetcher={quickFetcher} dataset={datasetEntry} />
            <DashboardWorkbench
              definitionId="exec-board"
              instanceId="system:exec-board:main"
            />
            <EmbeddedDashboard instanceId="system:exec-board:main" />
            <DatasetWorkbench
              datasets={{
                datasets: [
                  {
                    id: 'orders',
                    entry: {
                      context: 'sales',
                      dataset: 'orders',
                      title: 'Orders Dataset',
                      tags: ['ops'],
                    },
                    catalog: 0,
                  },
                ],
                duplicates: [],
                missing: [],
                status: 'success',
                error: null,
                refresh: () => {},
              }}
              datasetId="orders"
            />
          </ViewHost>
        </StrictMode>,
      );

      expect(seenRegistry).toHaveBeenCalledWith(registry);
      expect(registry.getHostContext().engine).toBe(engine);

      await waitFor(() => {
        const surfaces = registry.getSnapshot().surfaces;
        const kinds = surfaces.map(
          s => `${s.binding.surfaceRole}:${s.binding.kind}`,
        );
        expect(kinds).toContain('workbench:record');
        expect(kinds).toContain('embed:analysis');
        expect(kinds).toContain('workbench:dashboard');
        expect(kinds).toContain('embed:dashboard');
      });

      // EmbeddedDashboard must be non-editable while DashboardWorkbench is editable or respects permissions
      const embedDash = registry
        .getSnapshot()
        .surfaces.find(
          s =>
            s.binding.kind === 'dashboard' && s.binding.surfaceRole === 'embed',
        );
      expect(
        embedDash?.binding.kind === 'dashboard' && embedDash.binding.editable,
      ).toBe(false);

      // DatasetWorkbench populated listDatasets into hostContext
      const listed = await registry.getHostContext().listDatasets?.();
      expect(listed?.datasets[0].id).toBe('orders');

      // View tools can inspect registered surfaces seamlessly
      const tools = createViewEngineTools({ registry, profile: 'readonly' });
      const inspect = tools.find(t => t.name === 'view_inspect')!;
      const out = (await inspect.execute(
        { targetId: embedDash!.targetId },
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      expect(out.ok).toBe(true);
      expect(out.editable).toBe(false);

      unmount();
      expect(registry.getSnapshot().surfaces).toHaveLength(0);
    } finally {
      vi.unstubAllGlobals();
      engine.dispose();
    }
  });
});
