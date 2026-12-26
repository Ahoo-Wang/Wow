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

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DashboardPanel,
  type DashboardViewConfig,
  type DashboardRuntime,
  type PanelPresentation,
  type ViewInstance,
} from '../src/index.js';
import { useDashboard } from '../src/react/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { PresentationDialog } from '../src/ui/dashboard/PresentationDialog.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

function twoAxisAnalysis(
  chart: AnalysisViewConfig['chart'],
): AnalysisViewConfig {
  return analysisConfig({
    layout: 'chart',
    groups: [
      {
        alias: 'warehouse',
        field: 'warehouse',
        type: AggregationGroupType.TERMS,
      },
    ],
    metrics: [
      { alias: 'orders', type: AggregationMetricType.COUNT },
      {
        alias: 'total',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'amount',
        },
      },
    ],
    chart,
  });
}

describe('axis range refusal in workbench (#10266)', () => {
  it('opens the Axes tab from the status strip and marks only the offending axis', async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const instance: ViewInstance = {
      id: 'orders-1',
      definitionId: 'orders',
      title: 'Two axes',
      scope: 'personal',
      revision: '1',
      config: twoAxisAnalysis({
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          series: [
            { metric: 'orders', axis: 'left' },
            { metric: 'total', axis: 'right' },
          ],
          yAxis: {
            left: { min: 0, max: 100 },
            right: { min: 0, max: 200 },
          },
        },
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({
          aggregate: (_query, options) => {
            options?.onFreshness?.('current');
            return Promise.resolve({
              rows: [{ warehouse: 'CN', orders: 5, total: 120 }],
            });
          },
        }),
      ),
      store: new MemoryViewStore({ instances: [instance] }),
    });

    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );

    await waitFor(() => expect(engine.openRuntimes()).toHaveLength(1));
    await waitFor(() =>
      expect(engine.openRuntimes()[0]!.getSnapshot().result).not.toBeNull(),
    );
    const runtime = engine.openRuntimes()[0]!;
    act(() => {
      const current = runtime.getSnapshot().draft as AnalysisViewConfig;
      runtime.edit({
        chart: {
          ...current.chart,
          cartesian: {
            ...current.chart.cartesian!,
            yAxis: {
              left: { min: 0, max: 100 },
              right: { min: 200, max: 50 },
            },
          },
        },
      });
    });

    const openOptions = await screen.findByRole('button', {
      name: 'Open chart options',
    });
    await user.click(openOptions);

    // Status strip opens directly onto the Axes tab, not Data.
    const axesTab = await screen.findByRole('tab', { name: 'Axes' });
    expect(axesTab.getAttribute('aria-selected')).toBe('true');

    const leftSection = document.querySelector<HTMLElement>(
      '[data-slot="chart-options-axis-left"]',
    )!;
    const rightSection = document.querySelector<HTMLElement>(
      '[data-slot="chart-options-axis-right"]',
    )!;
    expect(leftSection).not.toBeNull();
    expect(rightSection).not.toBeNull();

    // Left axis (0..100) is clean.
    expect(
      within(leftSection)
        .getByLabelText('Minimum')
        .getAttribute('aria-invalid'),
    ).not.toBe('true');
    expect(
      within(leftSection)
        .getByLabelText('Maximum')
        .getAttribute('aria-invalid'),
    ).not.toBe('true');
    expect(within(leftSection).queryByRole('alert')).toBeNull();

    // Right axis (200..50) marks both bounds and states the issue under them.
    const rightMin = within(rightSection).getByLabelText('Minimum');
    const rightMax = within(rightSection).getByLabelText('Maximum');
    expect(rightMin.getAttribute('aria-invalid')).toBe('true');
    expect(rightMax.getAttribute('aria-invalid')).toBe('true');
    const alert = within(rightSection).getByRole('alert');
    expect(alert.textContent).toContain('200');
    expect(alert.textContent).toContain('50');
    expect(rightMin.getAttribute('aria-describedby')).toBe(alert.id);
    expect(rightMax.getAttribute('aria-describedby')).toBe(alert.id);

    // Switching away to Data and pressing the status-strip button again brings
    // focus back to Axes while the options panel stays mounted.
    const dataTab = screen.getByRole('tab', { name: 'Data' });
    await user.click(dataTab);
    expect(dataTab.getAttribute('aria-selected')).toBe('true');
    await user.click(openOptions);
    expect(
      screen.getByRole('tab', { name: 'Axes' }).getAttribute('aria-selected'),
    ).toBe('true');
  });
});

function BoardLookHarness({
  board,
  panelId,
}: {
  board: DashboardRuntime;
  panelId: string;
}) {
  const { panels } = useDashboard(board);
  const panel = panels.find(entry => entry.id === panelId) ?? null;
  return (
    <PresentationDialog
      panel={panel}
      name="Sales"
      editing={board}
      onOpenChange={() => {}}
    />
  );
}

describe('panel look override keeps choices when axis or gauge bounds are refused (#10266)', () => {
  async function openBoard(
    config: AnalysisViewConfig,
    presentation?: PanelPresentation,
  ) {
    const panel: DashboardPanel = {
      id: 'sales',
      kind: 'view',
      title: 'Sales',
      owned: { definitionId: 'orders', config },
      bindings: [],
      layout: { x: 0, y: 0, w: 12, h: 4 },
      ...(presentation ? { presentation } : {}),
    } as DashboardPanel;
    const board: ViewInstance = {
      id: 'board-1',
      definitionId: 'overview',
      title: 'Overview',
      scope: 'personal',
      revision: '1',
      config: dashboardConfig({ panels: [panel] }) as DashboardViewConfig,
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource({
          aggregate: (_query, options) => {
            options?.onFreshness?.('current');
            return Promise.resolve({
              rows: [{ warehouse: 'CN', orders: 5, total: 120 }],
            });
          },
        }),
      ),
      store: new MemoryViewStore({ instances: [board] }),
    });
    const runtime = (await engine.open('board-1')) as DashboardRuntime;
    runtime.setBuilding(true);
    return runtime;
  }

  function presentationOf(board: DashboardRuntime, panelId: string) {
    const found = board
      .getSnapshot()
      .draft.panels.find(entry => entry.id === panelId);
    return found?.kind === 'view' ? found.presentation : undefined;
  }

  it('keeps other chart choices and says what is refused when min > max is typed on an axis', async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const base = analysisConfig({
      layout: 'table',
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
      metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }],
      chart: {
        type: 'bar',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
    });
    const board = await openBoard(base);
    render(<BoardLookHarness board={board} panelId="sales" />);
    const dialog = await screen.findByRole('dialog');

    // Choose bar chart, open options, set horizontal orientation + axis title + min 100.
    await user.click(await within(dialog).findByRole('radio', { name: 'bar' }));
    await user.click(
      within(dialog).getByRole('button', { name: 'bar options' }),
    );
    await user.click(
      await within(dialog).findByRole('tab', { name: 'Display' }),
    );
    await user.click(
      within(dialog).getByRole('checkbox', { name: 'Horizontal' }),
    );
    await user.click(within(dialog).getByRole('tab', { name: 'Axes' }));

    const titleInput = within(dialog).getByLabelText('Axis title');
    fireEvent.change(titleInput, { target: { value: 'Orders count' } });
    fireEvent.change(within(dialog).getByLabelText('Minimum'), {
      target: { value: '100' },
    });
    fireEvent.change(within(dialog).getByLabelText('Maximum'), {
      target: { value: '50' },
    });

    // The panel keeps its child runtime and all other override choices, and says the refusal.
    const panelState = board.getSnapshot().panels[0]!;
    expect(panelState.runtime).not.toBeNull();
    expect(panelState.issues.map(found => found.code)).toContain(
      'chart.axis.min-above-max',
    );
    expect(panelState.issues.map(found => found.code)).not.toContain(
      'dashboard.panel.presentation-dropped',
    );
    expect(presentationOf(board, 'sales')).toMatchObject({
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          orientation: 'horizontal',
          yAxis: {
            left: { label: 'Orders count', min: 100, max: 50 },
          },
        },
      },
    });
    expect(
      within(dialog).getByLabelText('Maximum').getAttribute('aria-invalid'),
    ).toBe('true');
    expect(
      within(dialog)
        .getAllByRole('alert')
        .some(node => node.textContent?.includes('100')),
    ).toBe(true);

    // Fixing Maximum clears the refusal while preserving Horizontal and Axis title.
    fireEvent.change(within(dialog).getByLabelText('Maximum'), {
      target: { value: '200' },
    });
    await waitFor(() =>
      expect(board.getSnapshot().panels[0]!.issues).toEqual([]),
    );
    expect(presentationOf(board, 'sales')).toMatchObject({
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          orientation: 'horizontal',
          yAxis: {
            left: { label: 'Orders count', min: 100, max: 200 },
          },
        },
      },
    });
  });

  it('keeps other choices and says what is refused when gauge bounds are empty', async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const base = analysisConfig({
      layout: 'table',
      groups: [],
      sort: [],
      metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }],
      chart: { type: 'metric', metric: { metric: 'orders' } },
    });
    const board = await openBoard(base);
    render(<BoardLookHarness board={board} panelId="sales" />);
    const dialog = await screen.findByRole('dialog');

    await user.click(
      await within(dialog).findByRole('radio', { name: 'gauge' }),
    );
    expect(board.getSnapshot().panels[0]!.issues).toEqual([]);
    expect(presentationOf(board, 'sales')).toMatchObject({
      layout: 'chart',
      chart: { type: 'gauge' },
    });
    await user.click(
      await within(dialog).findByRole('button', { name: 'gauge options' }),
    );
    await user.click(
      await within(dialog).findByRole('tab', { name: 'Display' }),
    );
    fireEvent.change(within(dialog).getByLabelText('Scale starts at'), {
      target: { value: '100' },
    });
    fireEvent.change(within(dialog).getByLabelText('Scale ends at'), {
      target: { value: '50' },
    });

    const panelState = board.getSnapshot().panels[0]!;
    expect(panelState.runtime).not.toBeNull();
    expect(panelState.issues.map(found => found.code)).toContain(
      'chart.gauge.empty-scale',
    );
    expect(presentationOf(board, 'sales')).toMatchObject({
      layout: 'chart',
      chart: { type: 'gauge', gauge: { min: 100, max: 50 } },
    });
    expect(within(dialog).getAllByRole('alert').length).toBeGreaterThan(0);
  });

  it('keeps a saved panel look with an invalid axis range openable and runs once fixed', async () => {
    const base = analysisConfig({
      layout: 'table',
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
      metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }],
      chart: {
        type: 'bar',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
    });
    const board = await openBoard(base, {
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          orientation: 'horizontal',
          series: [{ metric: 'orders' }],
          yAxis: { left: { min: 100, max: 50 } },
        },
      },
    });
    expect(board.getSnapshot().panels[0]!.runtime).not.toBeNull();
    expect(
      board.getSnapshot().panels[0]!.issues.map(found => found.code),
    ).toContain('chart.axis.min-above-max');

    board.setPresentation('sales', {
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          orientation: 'horizontal',
          series: [{ metric: 'orders' }],
          yAxis: { left: { min: 100, max: 200 } },
        },
      },
    });
    await waitFor(() =>
      expect(board.getSnapshot().panels[0]!.issues).toEqual([]),
    );
    await waitFor(() =>
      expect(
        board.getSnapshot().panels[0]!.runtime?.getSnapshot().result,
      ).not.toBeNull(),
    );
  });
});
