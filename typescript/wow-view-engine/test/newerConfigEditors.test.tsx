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

/**
 * Every UI editor and React hook preserves members it does not show (issue
 * #10468, model.md「新引擎写的配置在旧引擎里」): labelled options on a board
 * filter's list, unknown members on record table/columns/sorts/summaries/card,
 * analysis elements/sort/top/funnel/compare/formulas/metrics, content links,
 * panel clicks and refresh configs.
 */

import {
  act,
  cleanup,
  fireEvent,
  render,
  renderHook,
  screen,
  waitFor,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  DerivedExpressionType,
  FilterOperator,
  HavingExpressionType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type FieldDefinition,
  type FieldOption,
  type RecordSort,
  type RecordViewConfig,
  type RecordViewRuntime,
  type ViewInstance,
} from '../src/index.js';
import {
  useAnalysisEditor,
  useDashboard,
  useRecordTable,
} from '../src/react/index.js';
import { useAutoRefresh } from '../src/react/useAutoRefresh.js';
import type { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { SortSettings } from '../src/ui/sort/SortSettings.js';
import { ResultSlot } from '../src/ui/analysis/ResultSlot.js';
import { headerSorted, useHeaderSort } from '../src/ui/analysis/headerSort.js';
import { TopRow, useTop } from '../src/ui/analysis/TopRow.js';
import { DataTab } from '../src/ui/analysis/DataTab.js';
import {
  DerivedControls,
  FormulaControls,
} from '../src/ui/analysis/FormulaCard.js';
import { keepingOwn } from '../src/ui/analysis/editing.js';
import {
  ContentEditor,
  type ContentTarget,
} from '../src/ui/dashboard/ContentEditor.js';
import { FilterSettings } from '../src/ui/dashboard/FilterSettings.js';
import { ClickSettings } from '../src/ui/dashboard/ClickSettings.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import { tableController } from './fixtures/columns.js';

afterEach(cleanup);

function engineWith(
  instances: ViewInstance[],
  options?: { having?: boolean },
): ViewEngine {
  const orders = options?.having
    ? ordersDefinition({
        analysis: { ...ordersDefinition().analysis!, having: true },
      })
    : ordersDefinition();
  return new ViewEngine({
    resources: resourcesOf([orders, overviewDefinition()], () => testSource()),
    store: new MemoryViewStore({ instances }),
    environment: testEnvironment().environment,
  });
}

describe('record view hooks and SortSettings keep unknown members', () => {
  it('preserves unknown members on table, columns, sort, summaries, card and refresh across useRecordTable and useAutoRefresh', async () => {
    const base = recordConfig();
    const config = {
      ...base,
      refresh: { interval: 60, mode: 'adaptive' },
      table: {
        columns: [
          { field: 'id', width: 100, wrap: 'never' },
          { field: 'amount', pinned: true, align: 'right' },
          { field: 'warehouse', tag: 'keep' },
        ],
        density: 'dense',
      },
      sort: [{ field: 'amount', direction: SortDirection.ASC, nulls: 'last' }],
      summaries: [
        {
          field: 'amount',
          function: AggregationFunction.SUM,
          format: 'compact',
        },
        {
          field: 'id',
          function: AggregationFunction.MIN,
          badge: 'total',
        },
      ],
      card: {
        title: 'id',
        fields: ['amount'],
        image: 'warehouse',
        accent: 'warm',
      },
    } as unknown as RecordViewConfig;

    const engine = engineWith([
      {
        id: 'rec-newer',
        definitionId: 'orders',
        title: 'Orders',
        scope: 'personal',
        revision: '1',
        config,
      },
    ]);
    const runtime = (await engine.open('rec-newer')) as RecordViewRuntime;
    await nextTask();

    const { result } = renderHook(() => ({
      table: useRecordTable(runtime),
      refresh: useAutoRefresh(runtime),
    }));

    act(() => result.current.table.setColumnWidth('id', 180));
    act(() => result.current.table.setPinned('amount', false));
    act(() =>
      result.current.table.setColumnOrder(['amount', 'id', 'warehouse']),
    );
    act(() => result.current.table.setColumns(['amount', 'id']));
    act(() => result.current.table.toggleSort('amount'));
    act(() =>
      result.current.table.setSummary('amount', AggregationFunction.AVG),
    );
    act(() => result.current.table.setCard({ image: undefined }));
    act(() => result.current.refresh.setInterval(30));

    const draft = runtime.getSnapshot().draft as unknown as Record<
      string,
      unknown
    >;
    expect(draft.table).toEqual({
      density: 'dense',
      columns: [
        { field: 'amount', align: 'right' },
        { field: 'id', width: 180, wrap: 'never' },
        { field: 'warehouse', hidden: true, tag: 'keep' },
      ],
    });
    expect(
      'pinned' in
        (draft.table as { columns: Record<string, unknown>[] }).columns[0],
    ).toBe(false);
    expect(draft.sort).toEqual([
      { field: 'amount', direction: SortDirection.DESC, nulls: 'last' },
    ]);
    expect(draft.summaries).toEqual([
      {
        field: 'id',
        function: AggregationFunction.MIN,
        badge: 'total',
      },
      { field: 'amount', function: AggregationFunction.AVG, format: 'compact' },
    ]);
    expect(draft.card).toEqual({
      title: 'id',
      fields: ['amount'],
      accent: 'warm',
    });
    expect('image' in (draft.card as Record<string, unknown>)).toBe(false);
    expect(draft.refresh).toEqual({ interval: 30, mode: 'adaptive' });
  });

  it('keeps unknown members on sort entries when flipping direction in SortSettings', async () => {
    const user = userEvent.setup();
    const sortEntry = {
      field: 'amount',
      direction: SortDirection.ASC,
      nulls: 'last',
    } as RecordSort & { nulls: string };
    const table = tableController({ sort: [sortEntry] });
    const fields: FieldDefinition[] = [
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
    ];

    render(<SortSettings table={table} fields={fields} />);
    await user.click(document.querySelector('[data-control="sort"]')!);
    await user.click(
      screen.getByRole('button', { name: /direction.*Amount/i }),
    );

    expect(table.setSort).toHaveBeenCalledWith([
      { field: 'amount', direction: SortDirection.DESC, nulls: 'last' },
    ]);
  });
});

describe('analysis view editors keep unknown members', () => {
  function newerAnalysisConfig(): AnalysisViewConfig {
    const base = analysisConfig();
    return {
      ...base,
      elements: [
        {
          path: 'items',
          filter: {
            op: 'and',
            children: [
              { field: 'items.sku', operator: FilterOperator.EQ, value: 'A' },
            ],
          },
          elemExtra: 'keep-elem',
        },
      ],
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'warehouse',
          alias: 'warehouse',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'status',
          alias: 'status',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.COUNT,
          alias: 'orders',
          metricExtra: 'keep-metric',
        },
        {
          type: AggregationMetricType.NUMERIC,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.SUBTRACT,
            left: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
              operandExtra: 'keep-formula-left',
            },
            right: {
              type: AggregationExpressionType.CONSTANT,
              value: 1,
              operandExtra: 'keep-formula-right',
            },
            exprExtra: 'keep-formula-expr',
          },
          function: AggregationFunction.SUM,
          alias: 'net',
        },
        {
          type: AggregationMetricType.DERIVED,
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: {
              type: DerivedExpressionType.METRIC_REF,
              metric: 'net',
              operandExtra: 'keep-derived-left',
            },
            right: {
              type: DerivedExpressionType.METRIC_REF,
              metric: 'orders',
              operandExtra: 'keep-derived-right',
            },
            derivedExprExtra: 'keep-derived-expr',
          },
          format: {
            style: 'currency',
            decimals: 2,
            currency: 'USD',
            fmtExtra: 'keep-fmt',
          },
          alias: 'avg_net',
        },
      ],
      sort: [{ alias: 'orders', direction: SortDirection.ASC, nulls: 'last' }],
      top: {
        within: 'warehouse',
        metric: 'orders',
        count: 3,
        direction: SortDirection.ASC,
        tieBreak: 'dense',
      },
    } as unknown as AnalysisViewConfig;
  }

  async function openAnalysis() {
    const config = newerAnalysisConfig();
    const engine = engineWith([
      {
        id: 'ana-newer',
        definitionId: 'orders',
        title: 'Analysis',
        scope: 'personal',
        revision: '1',
        config,
      },
    ]);
    const runtime = (await engine.open('ana-newer')) as AnalysisViewRuntime;
    await nextTask();
    return { config, runtime };
  }

  it('preserves unknown members on elements, analysis sort and headerSort', async () => {
    const user = userEvent.setup();
    const { runtime } = await openAnalysis();

    const { result } = renderHook(() => useAnalysisEditor(runtime));
    act(() => result.current.setElementFilter(0, undefined));
    const elem = (
      runtime.getSnapshot().draft as unknown as {
        elements: Record<string, unknown>[];
      }
    ).elements[0];
    expect(elem).toEqual({ path: 'items', elemExtra: 'keep-elem' });
    expect('filter' in elem).toBe(false);

    expect(
      headerSorted(
        [
          {
            alias: 'orders',
            direction: SortDirection.ASC,
            nulls: 'last',
          } as never,
        ],
        'orders',
        [],
      ),
    ).toEqual([
      { alias: 'orders', direction: SortDirection.DESC, nulls: 'last' },
    ]);

    // Plain-clicking a secondary sort column keeps its unknown members too.
    expect(
      headerSorted(
        [
          { alias: 'warehouse', direction: SortDirection.ASC },
          {
            alias: 'orders',
            direction: SortDirection.DESC,
            nulls: 'first',
          } as never,
        ],
        'orders',
        [],
      ),
    ).toEqual([
      { alias: 'orders', direction: SortDirection.ASC, nulls: 'first' },
    ]);

    const { result: headerResult } = renderHook(() => {
      const editor = useAnalysisEditor(runtime);
      return useHeaderSort(editor, editor.sort);
    });
    act(() => headerResult.current.onToggle('orders', { exclusive: false }));
    expect(runtime.getSnapshot().draft.sort).toEqual([
      { alias: 'orders', direction: SortDirection.DESC, nulls: 'last' },
    ]);

    const setSort = vi.fn();
    render(
      <ResultSlot
        analysis={{
          ...result.current,
          sort: [
            {
              alias: 'orders',
              direction: SortDirection.DESC,
              nulls: 'last',
            } as never,
          ],
          setSort,
        }}
      />,
    );
    await user.click(document.querySelector('[data-control="sort"]')!);
    await user.click(screen.getByRole('button', { name: /direction/i }));
    expect(setSort).toHaveBeenCalledWith([
      { alias: 'orders', direction: SortDirection.ASC, nulls: 'last' },
    ]);
  });

  it('preserves unknown members on top N when flipping ranking direction back to highest first', async () => {
    const user = userEvent.setup();
    const { runtime } = await openAnalysis();
    const { result } = renderHook(() => useAnalysisEditor(runtime));
    const setTop = vi.fn();
    function TopHarness() {
      const top = useTop({ ...result.current, setTop });
      return <TopRow top={top} />;
    }
    render(<TopHarness />);
    await user.click(screen.getByRole('combobox', { name: 'Ranking order' }));
    await user.click(
      await screen.findByRole('option', { name: /highest first/i }),
    );
    expect(setTop).toHaveBeenCalledTimes(1);
    const writtenTop = setTop.mock.calls[0][0] as Record<string, unknown>;
    expect(writtenTop).toEqual({
      within: 'warehouse',
      metric: 'orders',
      count: 3,
      tieBreak: 'dense',
    });
    expect('direction' in writtenTop).toBe(false);
  });

  it('preserves unknown members on funnel stages and metric compare in DataTab', async () => {
    const user = userEvent.setup();
    const onChartChange = vi.fn();
    const { unmount } = render(
      <DataTab
        chart={{
          type: 'funnel',
          funnel: {
            stages: {
              from: 'metrics',
              items: [
                { metric: 'orders', label: 'A', itemExtra: 1 } as never,
                { metric: 'net', label: 'B', itemExtra: 2 } as never,
              ],
              stagesExtra: 'keep-stages',
            } as never,
          },
        }}
        shape={{
          groups: [],
          metrics: [
            { value: 'orders', label: 'Orders' },
            { value: 'net', label: 'Net' },
          ],
          quantities: [
            { value: 'orders', label: 'Orders' },
            { value: 'net', label: 'Net' },
          ],
          additive: new Set(['orders', 'net']),
          moments: new Set(),
          measures: new Map(),
        }}
        rows={[]}
        label={(_a, v) => String(v)}
        onChange={onChartChange}
      />,
    );
    const stageInputs = screen.getAllByRole('textbox');
    fireEvent.change(stageInputs[0], { target: { value: 'Step 1' } });
    fireEvent.blur(stageInputs[0]);
    expect(onChartChange).toHaveBeenCalled();
    const funnelAfter =
      onChartChange.mock.calls[onChartChange.mock.calls.length - 1][0].funnel;
    expect(funnelAfter.stages.stagesExtra).toBe('keep-stages');
    expect(funnelAfter.stages.items[0].itemExtra).toBe(1);
    unmount();

    const onMetricCardChange = vi.fn();
    render(
      <DataTab
        chart={{
          type: 'metric',
          metric: {
            metric: 'orders',
            compare: {
              metric: 'net',
              mode: 'percent',
              compareExtra: 'keep-compare',
            } as never,
          },
        }}
        shape={{
          groups: [],
          metrics: [
            { value: 'orders', label: 'Orders' },
            { value: 'net', label: 'Net' },
            { value: 'avg_net', label: 'Avg Net' },
          ],
          quantities: [
            { value: 'orders', label: 'Orders' },
            { value: 'net', label: 'Net' },
            { value: 'avg_net', label: 'Avg Net' },
          ],
          additive: new Set(['orders', 'net']),
          moments: new Set(),
          measures: new Map(),
        }}
        rows={[]}
        label={(_a, v) => String(v)}
        onChange={onMetricCardChange}
      />,
    );
    await user.click(screen.getByLabelText('Compared with'));
    await user.click(await screen.findByRole('option', { name: 'Avg Net' }));
    expect(
      onMetricCardChange.mock.calls[onMetricCardChange.mock.calls.length - 1][0]
        .metric.compare,
    ).toEqual({
      metric: 'avg_net',
      mode: 'percent',
      compareExtra: 'keep-compare',
    });
  });

  it('preserves unknown members on formula expressions, derived format and metric summary swap', async () => {
    const user = userEvent.setup();
    const { config, runtime } = await openAnalysis();
    const { result } = renderHook(() => useAnalysisEditor(runtime));
    const updateMetric = vi.fn();
    const replaceMetric = vi.fn();

    const { unmount } = render(
      <FormulaControls
        analysis={{ ...result.current, updateMetric }}
        metric={config.metrics[1]}
        index={1}
        name="Net"
      />,
    );
    await user.click(screen.getByRole('combobox', { name: /operation/i }));
    await user.click(await screen.findByRole('option', { name: '+' }));
    expect(updateMetric.mock.calls[0][1].expression.exprExtra).toBe(
      'keep-formula-expr',
    );
    const valueInput = screen.getByRole('textbox', { name: /number in net/i });
    updateMetric.mockClear();
    fireEvent.change(valueInput, { target: { value: '5' } });
    fireEvent.blur(valueInput);
    expect(
      updateMetric.mock.calls[updateMetric.mock.calls.length - 1][1].expression
        .right,
    ).toEqual({
      type: AggregationExpressionType.CONSTANT,
      value: 5,
      operandExtra: 'keep-formula-right',
    });
    updateMetric.mockClear();
    await user.click(screen.getByRole('combobox', { name: /right side/i }));
    await user.click(await screen.findByRole('option', { name: /amount/i }));
    expect(updateMetric.mock.calls[0][1].expression.right).toEqual({
      type: AggregationExpressionType.FIELD,
      field: 'amount',
      operandExtra: 'keep-formula-right',
    });
    unmount();

    updateMetric.mockClear();
    render(
      <DerivedControls
        analysis={{ ...result.current, updateMetric, replaceMetric }}
        metric={config.metrics[2]}
        index={2}
        name="Avg Net"
      />,
    );
    await user.click(screen.getByRole('combobox', { name: /operation/i }));
    await user.click(await screen.findByRole('option', { name: '+' }));
    expect(updateMetric.mock.calls[0][1].expression.derivedExprExtra).toBe(
      'keep-derived-expr',
    );
    await user.click(screen.getByRole('combobox', { name: /left side/i }));
    await user.click(
      await screen.findByRole('option', { name: /record count/i }),
    );
    expect(updateMetric.mock.calls[1][1].expression.left).toEqual({
      type: DerivedExpressionType.METRIC_REF,
      metric: 'orders',
      operandExtra: 'keep-derived-left',
    });
    await user.click(screen.getByRole('combobox', { name: /right side/i }));
    await user.click(await screen.findByRole('option', { name: /a number/i }));
    expect(updateMetric.mock.calls[2][1].expression.right).toEqual({
      type: DerivedExpressionType.CONSTANT,
      value: 0,
      operandExtra: 'keep-derived-right',
    });
    await user.click(
      screen.getByRole('combobox', { name: 'How Avg Net reads' }),
    );
    await user.click(await screen.findByRole('option', { name: /percent/i }));
    expect(replaceMetric.mock.calls[0][1].format).toEqual({
      style: 'percent',
      decimals: 2,
      fmtExtra: 'keep-fmt',
    });

    const swapped = keepingOwn(
      {
        type: AggregationMetricType.NUMERIC,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
        function: AggregationFunction.AVG,
        alias: 'orders',
      },
      config.metrics[0] as AnalysisMetric,
    ) as unknown as Record<string, unknown>;
    expect(swapped.metricExtra).toBe('keep-metric');
  });

  it('preserves unknown members on having conditions and AND root when editing a row in ResultSlot', async () => {
    const config = {
      ...newerAnalysisConfig(),
      having: {
        type: HavingExpressionType.AND,
        andExtra: 'keep-and',
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GT,
            value: 10,
            condExtra: 'keep-first',
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'net',
            operator: ComparisonOperator.GTE,
            value: 50,
            condExtra: 'keep-second',
          },
        ],
      },
    } as unknown as AnalysisViewConfig;
    const engine = engineWith(
      [
        {
          id: 'ana-having',
          definitionId: 'orders',
          title: 'Analysis Having',
          scope: 'personal',
          revision: '1',
          config,
        },
      ],
      { having: true },
    );
    const runtime = (await engine.open('ana-having')) as AnalysisViewRuntime;
    await nextTask();

    function HavingHarness() {
      const analysis = useAnalysisEditor(runtime);
      return <ResultSlot analysis={analysis} />;
    }

    render(<HavingHarness />);
    const inputs = screen.getAllByRole('textbox', { name: /value/i });
    fireEvent.change(inputs[0], { target: { value: '25' } });
    fireEvent.blur(inputs[0]);

    await waitFor(() => {
      expect(runtime.getSnapshot().draft.having).toEqual({
        type: HavingExpressionType.AND,
        andExtra: 'keep-and',
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GT,
            value: 25,
            condExtra: 'keep-first',
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'net',
            operator: ComparisonOperator.GTE,
            value: 50,
            condExtra: 'keep-second',
          },
        ],
      });
    });

    // Clearing a row's value temporarily drops to one condition, then typing a
    // new number restores both the row's and the AND root's unknown members.
    fireEvent.change(inputs[0], { target: { value: '' } });
    fireEvent.blur(inputs[0]);
    await waitFor(() => {
      expect(runtime.getSnapshot().draft.having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'net',
        operator: ComparisonOperator.GTE,
        value: 50,
        condExtra: 'keep-second',
      });
    });
    fireEvent.change(inputs[0], { target: { value: '30' } });
    fireEvent.blur(inputs[0]);
    await waitFor(() => {
      expect(runtime.getSnapshot().draft.having).toEqual({
        type: HavingExpressionType.AND,
        andExtra: 'keep-and',
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GT,
            value: 30,
            condExtra: 'keep-first',
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'net',
            operator: ComparisonOperator.GTE,
            value: 50,
            condExtra: 'keep-second',
          },
        ],
      });
    });

    // Removing all rows drops having cleanly (and does not resurrect old extras).
    const removeButtons = screen.getAllByRole('button', { name: /remove/i });
    fireEvent.click(removeButtons[1]);
    await waitFor(() => {
      expect(runtime.getSnapshot().draft.having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'orders',
        operator: ComparisonOperator.GT,
        value: 30,
        condExtra: 'keep-first',
      });
    });
    fireEvent.click(screen.getByRole('button', { name: /remove/i }));
    await waitFor(() => {
      expect(runtime.getSnapshot().draft.having).toBeUndefined();
    });
  });
});

describe('dashboard UI editors keep unshown and unknown members', () => {
  it('keeps existing labels, tone, group, disabled and unknown members when adding a value to a board filter list', async () => {
    const user = userEvent.setup();
    const storedOption: FieldOption & {
      group: string;
      disabled: boolean;
      customTag: string;
    } = {
      value: 'SKU-1',
      label: 'Bath towel',
      tone: 'success',
      group: 'Home',
      disabled: true,
      customTag: 'keep-opt',
    };
    const board = dashboardConfig({
      fields: [
        {
          name: 'sku',
          label: 'SKU',
          kind: 'string',
          options: [storedOption],
        },
      ],
      panels: [],
    });
    const engine = engineWith([
      {
        id: 'board-filter-list',
        definitionId: 'overview',
        title: 'Board',
        scope: 'personal',
        revision: '1',
        config: board,
      },
    ]);
    const runtime = (await engine.open(
      'board-filter-list',
    )) as DashboardViewRuntime;
    await nextTask();
    runtime.setBuilding(true);

    function Harness() {
      const dashboard = useDashboard(runtime);
      const field = dashboard.filterFields[0];
      return (
        <FilterSettings
          field={field}
          dashboard={dashboard}
          open
          onOpenChange={() => {}}
          onWire={() => {}}
          onRemoved={() => {}}
        />
      );
    }

    render(<Harness />);
    const input = await screen.findByRole('combobox', { name: /values|list/i });
    await user.type(input, 'SKU-2{Enter}');

    await waitFor(() => {
      expect(runtime.getSnapshot().draft.fields[0].options).toEqual([
        storedOption,
        { value: 'SKU-2', label: 'SKU-2' },
      ]);
    });
  });

  it('keeps unknown members on every link in ContentEditor even when only the title changes, and omits blank descriptions', () => {
    const onSubmit = vi.fn();
    const target: ContentTarget = {
      mode: 'edit',
      panelId: 'links-1',
      panel: {
        id: 'links-1',
        kind: 'links',
        layout: { x: 0, y: 0, w: 6, h: 2 },
        title: 'Old Title',
        items: [
          {
            label: 'First',
            href: 'https://first.example/a',
            icon: 'book',
            openExternal: true,
          } as never,
          {
            label: 'Second',
            href: 'https://second.example/b',
            description: 'Keep desc',
            badge: 'beta',
          } as never,
        ],
      },
    };

    const { baseElement } = render(
      <ContentEditor
        target={target}
        open
        onClose={() => {}}
        finalFocus={() => true}
        onSubmit={onSubmit}
      />,
    );

    const titleInput = screen.getByLabelText(/title/i) as HTMLInputElement;
    fireEvent.change(titleInput, { target: { value: 'New Title' } });
    fireEvent.click(
      baseElement.querySelector(
        '[data-slot="content-submit"]',
      ) as HTMLButtonElement,
    );

    expect(onSubmit).toHaveBeenCalledTimes(1);
    const submitted = onSubmit.mock.calls[0][0] as {
      title: string;
      items: Record<string, unknown>[];
    };
    expect(submitted.title).toBe('New Title');
    expect(submitted.items).toEqual([
      {
        label: 'First',
        href: 'https://first.example/a',
        icon: 'book',
        openExternal: true,
      },
      {
        label: 'Second',
        href: 'https://second.example/b',
        description: 'Keep desc',
        badge: 'beta',
      },
    ]);
    expect('description' in submitted.items[0]).toBe(false);
  });

  it('keeps unknown members on panel.click when ClickSettings is confirmed', async () => {
    const user = userEvent.setup();
    const storedClick = {
      kind: 'view',
      instanceId: 'view-1',
      openIn: 'drawer',
    };
    const board = dashboardConfig({
      fields: [{ name: 'region', label: 'Region', kind: 'string' }],
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'view-1',
          bindings: [],
          layout: { x: 0, y: 0, w: 12, h: 4 },
          click: storedClick as never,
        },
      ],
    });
    const engine = engineWith([
      {
        id: 'view-1',
        definitionId: 'orders',
        title: 'Orders View',
        scope: 'shared',
        revision: '1',
        config: analysisConfig({
          groups: [
            {
              type: AggregationGroupType.DATE_HISTOGRAM,
              field: 'createdAt',
              unit: AggregationDateUnit.DAY,
              alias: 'day',
            },
          ],
        }),
      },
      {
        id: 'board-click',
        definitionId: 'overview',
        title: 'Board',
        scope: 'personal',
        revision: '1',
        config: board,
      },
    ]);
    const runtime = (await engine.open('board-click')) as DashboardViewRuntime;
    await nextTask();
    runtime.setBuilding(true);

    function Harness() {
      const dashboard = useDashboard(runtime);
      const panel = dashboard.panels[0] ?? null;
      return (
        <ClickSettings
          engine={engine}
          dashboard={dashboard}
          panel={panel}
          name="Orders View"
          open
          onClose={() => {}}
          finalFocus={() => true}
          routed
        />
      );
    }

    render(<Harness />);
    const submitButton = await screen.findByRole('button', {
      name: /done|apply|save|confirm/i,
    });
    await user.click(submitButton);

    await waitFor(() => {
      const panel = runtime.getSnapshot().draft.panels[0];
      expect(panel.kind === 'view' ? panel.click : undefined).toEqual(
        storedClick,
      );
    });
  });
});
