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
 * One saved analysis over a source that hides the groups of few records, on
 * the three surfaces that draw one (#10806). A known total is shown on each
 * though no group came back, a share is said to be of the groups shown on
 * each, and none says that there were no records.
 */

import {
  AggregationDateUnit,
  AggregationGroupType,
  ComparisonOperator,
  HavingExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  defaultRuntimeEnvironment,
  type AnalysisViewConfig,
  type ChartData,
  type ChartSpec,
  type DashboardRuntime,
  type RecordData,
  type ViewSource,
} from '../src/index.js';
import { useDashboard } from '../src/react/index.js';
import {
  AnalysisChart,
  DashboardGrid,
  DataWorkbench,
  EmbeddedView,
  ViewSurface,
} from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  analysisConfig,
  dashboardConfig,
  namedOrdersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { panel } from './fixtures/dashboard.js';

afterEach(cleanup);

const EMPTY = defaultMessages['label.analysis.empty'];
const HIDDEN = defaultMessages['label.analysis.empty-hidden'];
const BASIS = defaultMessages['label.chart.share-basis'];

const slot = (name: string) =>
  document.querySelector<HTMLElement>(`[data-slot="${name}"]`);

function Board({ runtime }: { runtime: DashboardRuntime }) {
  return <DashboardGrid dashboard={useDashboard(runtime)} />;
}

const SURFACES = {
  workbench: (engine: ViewEngine) => (
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId="view"
      viewKinds={['analysis']}
    />
  ),
  panel: async (engine: ViewEngine) => (
    <Board runtime={(await engine.open('board')) as DashboardRuntime} />
  ),
  embed: (engine: ViewEngine) => (
    <EmbeddedView engine={engine} instanceId="view" />
  ),
};
const surfaces = Object.keys(SURFACES) as (keyof typeof SURFACES)[];

/** `config` on `surface`: the groups that came back, and the ungrouped answer. */
async function draw(
  surface: keyof typeof SURFACES,
  config: Partial<AnalysisViewConfig>,
  answer: {
    rows?: RecordData[];
    whole?: RecordData[];
    hidesGroups?: boolean;
  } = {},
): Promise<void> {
  const { rows = [], whole = [{ orders: 31 }], hidesGroups = true } = answer;
  const orders = namedOrdersDefinition();
  const source = testSource({
    aggregate: vi.fn((query: { groupBy?: unknown }) =>
      Promise.resolve({ rows: query.groupBy === undefined ? whole : rows }),
    ) as ViewSource['aggregate'],
  });
  const engine = new ViewEngine({
    resources: resourcesOf(
      [
        {
          ...orders,
          analysis: { ...orders.analysis!, having: true, hidesGroups },
        },
        overviewDefinition(),
      ],
      () => source,
    ),
    store: new MemoryViewStore({
      instances: [
        {
          id: 'view',
          definitionId: 'orders',
          title: 'Orders',
          scope: 'shared',
          revision: '1',
          config: analysisConfig(config),
        },
        {
          id: 'board',
          definitionId: 'overview',
          title: 'Board',
          scope: 'shared',
          revision: '1',
          config: dashboardConfig({ panels: [panel({ instanceId: 'view' })] }),
        },
      ],
    }),
    environment: defaultRuntimeEnvironment({
      timeZone: 'UTC',
      now: () => new Date('2026-12-01T00:00:00.000Z'),
    }),
  });
  render(await SURFACES[surface](engine));
}

const CARD: Partial<AnalysisViewConfig> = {
  groups: [
    {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'month',
      unit: AggregationDateUnit.MONTH,
      timeZone: 'UTC',
    },
  ],
  layout: 'chart',
  chart: {
    type: 'metric',
    metric: { metric: 'orders', trend: { x: 'month', headline: 'whole' } },
  },
};
const TOTALLED: Partial<AnalysisViewConfig> = {
  layout: 'table',
  table: { columns: [], totals: true },
};
const DONUT: Partial<AnalysisViewConfig> = {
  layout: 'chart',
  chart: {
    type: 'pie',
    pie: { category: 'warehouse', value: 'orders', donut: true },
  },
};
const SHOPS: RecordData[] = [
  { warehouse: 'CN', orders: 5 },
  { warehouse: 'US', orders: 3 },
];

describe.each(surfaces)('no group came back, on a %s', surface => {
  it('draws a card whose whole is known', async () => {
    await draw(surface, CARD);
    await waitFor(() => expect(slot('metric-value')?.textContent).toBe('31'));
    expect(slot('analysis-empty')).toBeNull();
  });

  it('says why where the card has no number either', async () => {
    await draw(surface, CARD, { whole: [] });
    await waitFor(() =>
      expect(slot('analysis-empty')?.textContent).toContain(HIDDEN),
    );
    expect(slot('metric-card')).toBeNull();
  });

  it('keeps a table for its totals, and says why it has no row', async () => {
    await draw(surface, TOTALLED);
    await waitFor(() => expect(slot('totals-row')).not.toBeNull());
    expect(slot('totals-row')!.textContent).toContain('31');
    expect(slot('totals-hidden')!.textContent).toBe(
      defaultMessages['label.analysis.totals-hidden.few'],
    );
    expect(slot('groups-hidden')!.textContent).toBe(HIDDEN);
    expect(slot('analysis-empty')).toBeNull();
  });

  it('is no records over a source that hides none', async () => {
    const answer = { whole: [{ orders: 0 }], hidesGroups: false };
    await draw(surface, CARD, answer);
    // A count of no records is an answer.
    await waitFor(() => expect(slot('metric-value')?.textContent).toBe('0'));

    cleanup();
    await draw(surface, TOTALLED, answer);
    await waitFor(() =>
      expect(slot('analysis-empty')?.textContent).toContain(EMPTY),
    );
    expect(slot('totals-row')).toBeNull();
  });
});

describe.each(surfaces)('groups that are not every group, on a %s', surface => {
  const said = () => document.body.textContent?.includes(BASIS);
  const drawn = () => waitFor(() => expect(slot('chart-plot')).not.toBeNull());

  it('says a share is of the groups shown where some may be hidden', async () => {
    await draw(surface, DONUT, { rows: SHOPS });
    await waitFor(() => expect(said()).toBe(true));
  });

  it('says it where 「只保留」 dropped some', async () => {
    const having: AnalysisViewConfig['having'] = {
      type: HavingExpressionType.CONDITION,
      metric: 'orders',
      operator: ComparisonOperator.GT,
      value: 1,
    };
    await draw(
      surface,
      { ...DONUT, having },
      { rows: SHOPS, hidesGroups: false },
    );
    await waitFor(() => expect(said()).toBe(true));
  });

  it('says nothing over every group there is', async () => {
    await draw(surface, DONUT, { rows: SHOPS, hidesGroups: false });
    await drawn();
    expect(said()).toBe(false);
  });
});

describe('AnalysisChart over a source that hides small groups', () => {
  function chart(data: ChartData, spec: ChartSpec, hidesGroups?: boolean) {
    cleanup();
    render(
      <ViewSurface>
        <AnalysisChart data={data} spec={spec} hidesGroups={hidesGroups} />
      </ViewSurface>,
    );
  }

  it('says of a pie of no slices that groups may be left out', () => {
    const spec: ChartSpec = {
      type: 'pie',
      pie: { category: 'warehouse', value: 'orders' },
    };
    chart({ type: 'pie', slices: [] }, spec, true);
    expect(slot('analysis-empty')?.textContent).toBe(HIDDEN);
    chart({ type: 'pie', slices: [] }, spec);
    expect(slot('analysis-empty')?.textContent).toBe(EMPTY);
  });

  it('says a waterfall’s total is of the groups shown, but for a known one', () => {
    const spec: ChartSpec = {
      type: 'waterfall',
      waterfall: { x: 'warehouse', value: 'orders' },
    };
    const data: ChartData = {
      type: 'waterfall',
      steps: [
        { x: 'CN', value: 5, start: 0, end: 5 },
        { x: 'US', value: 3, start: 5, end: 8 },
      ],
      total: 8,
    };
    const basis = () => slot('waterfall-total-basis');
    chart(data, spec, true);
    expect(basis()?.textContent).toContain(
      defaultMessages['label.chart.waterfall.total-basis'],
    );
    chart({ ...data, totalWhole: true }, spec, true);
    expect(basis()).toBeNull();
    chart(data, spec);
    expect(basis()).toBeNull();
  });
});
