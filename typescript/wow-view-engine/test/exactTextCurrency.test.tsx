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

import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  projectAnalysis,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type MetricCardData,
  type RecordData,
  type RecordRow,
} from '../src/index.js';
import { currencyOfRows } from '../src/model/currency.js';
import { pageSummaries } from '../src/record/summaries.js';
import { useAnalysisResult } from '../src/react/useAnalysisResult.js';
import {
  analysisCellText,
  analysisCsvCell,
} from '../src/ui/analysis/tableColumns.js';
import { analysisFile } from '../src/ui/analysis/exportOffer.js';
import { MetricCard } from '../src/ui/charts/MetricCard.js';
import { currencyText } from '../src/runtime/reading/currency.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { ViewSurface, zhCN } from '../src/ui/index.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import { formattersFor } from './fixtures/columns.js';

const en = formattersFor(defaultMessages);
const zh = formattersFor(zhCN);
const EN = { locale: 'en-US', timeZone: 'UTC' };
const ZH = { locale: 'zh-CN', timeZone: 'UTC' };

const BIG_INT = '9007199254740993';
const BIG_DEC = '123456789012345.6789';

afterEach(cleanup);

function moneyDefinition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'region',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          distinctCount: true,
          any: true,
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
          any: true,
        },
      ],
    },
  });
}

function sumConfig(
  overrides: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig {
  return analysisConfig({
    groups: [
      { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
    ],
    metrics: [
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
    sort: [{ alias: 'total', direction: SortDirection.DESC }],
    layout: 'table',
    ...overrides,
  });
}

describe('row-currency money with exact text past 2^53 or decimal (#9039)', () => {
  it('keeps each row in its own currency when another row is a JS number in a different currency', () => {
    const view = projectAnalysis(moneyDefinition(), sumConfig(), [
      {
        region: 'A',
        total: 100,
        total__currencies: 1,
        total__currency: 'CNY',
      },
      {
        region: 'B',
        total: BIG_INT,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ]);
    const total = view.columns.find(column => column.alias === 'total')!;
    // Must not lock the column format to CNY just because row B is exact text.
    expect(total.numberFormat?.currency).toBeUndefined();
    expect(
      analysisCellText(view.rows[0].total, total, zh, ZH, view.rows[0]),
    ).toBe('¥100.00');
    // Exact digits preserved in JPY (ending in 993, not 992).
    expect(
      analysisCellText(view.rows[1].total, total, zh, ZH, view.rows[1]),
    ).toBe('JP¥9,007,199,254,740,993.00');
    // Negative exact text stays numeric so CSV export does not neutralize it.
    expect(
      analysisCsvCell(`-${BIG_INT}`, total, en, EN, view.rows[1]).numeric,
    ).toBe(true);
    // CSV export keeps the raw exact text beside its currency column.
    const file = analysisFile(view, zh, ZH);
    expect(file.rows).toEqual([
      ['A', '100', 'CNY'],
      ['B', BIG_INT, 'JPY'],
    ]);
  });

  it('nulls an exact-text sum of mixed currencies and reports mixed in table and export', () => {
    const view = projectAnalysis(moneyDefinition(), sumConfig(), [
      {
        region: 'A',
        total: BIG_INT,
        total__currencies: 2,
        total__currency: 'JPY',
      },
      {
        region: 'B',
        total: BIG_DEC,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ]);
    const total = view.columns.find(column => column.alias === 'total')!;
    expect(view.rows[0].total).toBeNull();
    // Only surviving row is USD, so column format adopts USD.
    expect(total.numberFormat?.currency).toBe('USD');
    expect(
      analysisCellText(view.rows[0].total, total, zh, ZH, view.rows[0]),
    ).toBe('多种货币');
    expect(
      analysisCellText(view.rows[1].total, total, en, EN, view.rows[1]),
    ).toBe('$123,456,789,012,345.68');
    // currencyText directly preserves exact decimal digits when scale allows.
    expect(
      currencyText(
        BIG_DEC,
        { type: 'one', code: 'USD' },
        { minimumFractionDigits: 4, maximumFractionDigits: 4 },
        en,
        'en-US',
      ),
    ).toBe('$123,456,789,012,345.6789');

    const file = analysisFile(view, zh, ZH);
    expect(file.rows).toEqual([
      ['A', '', '多种货币'],
      ['B', BIG_DEC, 'USD'],
    ]);
  });

  it('settles mixed-currency LAST of a money field past 2^53 (#9039, #9152)', () => {
    const config = sumConfig({
      metrics: [
        {
          alias: 'lastAmount',
          type: AggregationMetricType.LAST,
          field: 'amount',
        },
      ],
      sort: [],
    });
    const view = projectAnalysis(moneyDefinition(), config, [
      {
        region: 'A',
        lastAmount: BIG_INT,
        lastAmount__currencies: 2,
        lastAmount__currency: 'JPY',
      },
    ]);
    expect(view.rows[0].lastAmount).toBeNull();
  });

  it('detects mixed and single currencies for exact-text amounts in record page summaries', () => {
    const rows: RecordData[] = [
      { amount: 100, currency: 'CNY' },
      { amount: BIG_INT, currency: 'JPY' },
    ];
    expect(
      currencyOfRows(
        rows,
        row => row.amount,
        row => row.currency,
      ),
    ).toEqual({ type: 'mixed', count: 2 });

    const single = currencyOfRows(
      [{ amount: BIG_INT, currency: 'JPY' }],
      row => row.amount,
      row => row.currency,
    );
    expect(single).toEqual({ type: 'one', code: 'JPY' });

    const summary = pageSummaries(
      [
        {
          field: 'amount',
          label: 'Amount',
          function: AggregationFunction.SUM,
          value: null,
          currencyPath: 'currency',
        },
      ],
      rows.map((data, index) => ({ key: String(index), data }) as RecordRow),
    );
    expect(summary.cells[0]?.currency).toEqual({ type: 'mixed', count: 2 });
    expect(summary.cells[0]?.value).toBeNull();
  });
});

describe('MetricCard target bar and useAnalysisResult with exact text (#9149, #9152)', () => {
  it('renders exact digits in headline and TargetBar at data.measured', () => {
    const data: MetricCardData = {
      type: 'metric',
      value: BIG_INT,
      measured: Number(BIG_INT),
      target: 18014398509481984,
    };
    render(
      <ViewSurface locale="en-US" messages={defaultMessages}>
        <MetricCard
          data={data}
          spec={{
            type: 'metric',
            metric: { metric: 'total', target: data.target },
          }}
          name="Total"
          label={(_alias, value) => String(value)}
          column={() => 'Total'}
        />
      </ViewSurface>,
    );
    expect(screen.getByText(BIG_INT)).toBeTruthy();
    const bar = screen.getByRole('progressbar');
    expect(bar.getAttribute('aria-valuetext')).toContain(BIG_INT);
  });

  it('draws no TargetBar for an unmeasured string headline', () => {
    const data: MetricCardData = {
      type: 'metric',
      value: BIG_INT,
      target: 100,
    };
    render(
      <ViewSurface locale="en-US" messages={defaultMessages}>
        <MetricCard
          data={data}
          spec={{ type: 'metric', metric: { metric: 'code', target: 100 } }}
          name="Code"
          label={(_alias, value) => String(value)}
          column={() => 'Code'}
        />
      </ViewSurface>,
    );
    expect(screen.getByText(BIG_INT)).toBeTruthy();
    expect(screen.queryByRole('progressbar')).toBeNull();
  });

  it("writes an exact-text headline by the card's own format, as its target (#9938)", () => {
    const data: MetricCardData = {
      type: 'metric',
      value: '12345678.90',
      measured: 12345678.9,
      target: 20000000,
    };
    render(
      <ViewSurface locale="en-US" messages={defaultMessages}>
        <MetricCard
          data={data}
          spec={{
            type: 'metric',
            metric: { metric: 'total', format: 'compact', target: 20000000 },
          }}
          name="Total"
          label={(_alias, value) => `column:${String(value)}`}
          column={() => 'Total'}
        />
      </ViewSurface>,
    );
    expect(screen.queryByText('column:12345678.90')).toBeNull();
    expect(screen.getByText('12.3M')).toBeTruthy();
    const bar = screen.getByRole('progressbar');
    expect(bar.getAttribute('aria-valuetext')).not.toContain('12345678.90');
  });

  it('writes a moment headline as its column reads it whatever the format', () => {
    render(
      <ViewSurface locale="en-US" messages={defaultMessages}>
        <MetricCard
          data={{ type: 'metric', value: '2026-09-18' }}
          spec={{
            type: 'metric',
            metric: { metric: 'latest', format: 'compact' },
          }}
          name="Latest"
          label={(_alias, value) => `column:${String(value)}`}
          column={() => 'Latest'}
        />
      </ViewSurface>,
    );
    expect(screen.getByText('column:2026-09-18')).toBeTruthy();
  });

  it('passes numericColumns from projected view into shapeChart and shareRefusals in useAnalysisResult', () => {
    const definition = moneyDefinition();
    const ran = sumConfig({
      metrics: [
        {
          alias: 'lastAmount',
          type: AggregationMetricType.LAST,
          field: 'amount',
        },
      ],
      sort: [],
      layout: 'table',
    });
    const view = projectAnalysis(definition, ran, [
      {
        region: 'A',
        lastAmount: BIG_INT,
        lastAmount__currencies: 1,
        lastAmount__currency: 'JPY',
      },
    ]);
    let captured: ReturnType<typeof useAnalysisResult> | undefined;
    function Probe() {
      captured = useAnalysisResult(
        {
          definition,
          environment: { timeZone: 'UTC', now: () => new Date(0) },
          fields: definition.fields,
        } as never,
        {
          analysis: {
            aliases: { groups: ['region'], metrics: ['lastAmount'] },
            chart: {
              type: 'bar',
              cartesian: { x: 'region', series: [{ metric: 'lastAmount' }] },
            },
            fields: [],
            groups: ran.groups,
            layout: 'chart',
            metrics: ran.metrics,
            moments: new Set<string>(),
            pending: false,
            setChartType: vi.fn(),
            setLayout: vi.fn(),
            submit: vi.fn(),
            updateChart: vi.fn(),
            windows: [],
          },
          workbench: {
            state: {
              applied: ran,
              result: {
                config: ran,
                data: { kind: 'analysis', view },
                receivedAt: 1000,
                elapsedMs: 10,
              },
            },
          } as never,
        },
      );
      return null;
    }
    render(<Probe />);
    expect(captured?.chartData?.type).toBe('cartesian');
    if (captured?.chartData?.type === 'cartesian') {
      expect(captured.chartData.points[0]?.values.lastAmount).toBe(
        Number(BIG_INT),
      );
    }
  });
});
