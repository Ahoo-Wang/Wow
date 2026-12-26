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
 * What a reader is told of a group the source may have hidden (#10806), from
 * the source through the engine, the runtime and the hook every surface
 * draws from to the words on screen: that it is not known, never that there
 * were no records. How each chart is shaped is test/hiddenGroups.test.ts.
 */

import {
  AggregationDateUnit,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import {
  cleanup,
  render,
  renderHook,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { shapeChart } from '../src/analysis/chart.js';
import {
  MemoryViewStore,
  ViewEngine,
  defaultRuntimeEnvironment,
  type AnalysisViewConfig,
  type CartesianData,
  type RecordData,
  type ViewRuntime,
} from '../src/index.js';
import {
  useAnalysisEditor,
  useAnalysisResult,
  useOpenView,
  useViewRuntime,
} from '../src/react/index.js';
import { AnalysisEmpty } from '../src/ui/analysis/EmptyResult.js';
import { useFilledNote, useValueLabel } from '../src/ui/charts/family.js';
import { gapNotes } from '../src/ui/charts/markWords.js';
import { readChart } from '../src/ui/charts/reading.js';
import { EmbeddedView, zhCN } from '../src/ui/index.js';
import { useViewMessages } from '../src/ui/kit/MessagesProvider.js';
import { defaultMessages, formatMessage } from '../src/ui/kit/messages.js';
import {
  analysisConfig,
  namedOrdersDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { mine } from './fixtures/ui.js';

afterEach(cleanup);

const month = (n: number) => Date.UTC(2026, n - 1, 1);

/** Orders by month: July's group did not come back, hidden or empty. */
const MONTHS: RecordData[] = [
  { month: month(6), orders: 9 },
  { month: month(8), orders: 7 },
];

const BY_MONTH: AnalysisViewConfig = analysisConfig({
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
    type: 'line',
    cartesian: { x: 'month', series: [{ metric: 'orders' }] },
  },
});

/** An engine over one saved view of a source that answers `rows`. */
function engineOf(
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  hidesGroups?: boolean,
): ViewEngine {
  const orders = namedOrdersDefinition();
  const source = testSource({
    aggregate: vi.fn(() =>
      Promise.resolve({ rows: rows.map(row => ({ ...row })) }),
    ),
  });
  return new ViewEngine({
    resources: resourcesOf(
      [{ ...orders, analysis: { ...orders.analysis!, hidesGroups } }],
      () => source,
    ),
    store: new MemoryViewStore({ instances: [{ ...mine, config }] }),
    environment: defaultRuntimeEnvironment({
      timeZone: 'UTC',
      now: () => new Date('2026-12-01T00:00:00.000Z'),
    }),
  });
}

describe('orders by month on screen, where the answer lacks July', () => {
  /** The view opened as every surface opens one, and its chart read out. */
  async function opened(hidesGroups?: boolean) {
    const engine = engineOf(BY_MONTH, MONTHS, hidesGroups);
    const { result } = renderHook(() => {
      const open = useOpenView(engine, mine.id);
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      const shown = useAnalysisResult(runtime, {
        analysis,
        workbench: { state, canDrill: true, drill: vi.fn(), follow: vi.fn() },
      });
      return {
        shown,
        messages: useViewMessages(undefined, 'en'),
        label: useValueLabel(shown.view?.columns),
        filled: useFilledNote(shown.view?.columns),
      };
    });
    await waitFor(() => expect(result.current.shown.chartData).toBeDefined());
    const { shown, ...words } = result.current;
    const data = shown.chartData as CartesianData;
    const reading = readChart(data, shown.chart, {
      ...words,
      column: alias => alias,
      locale: 'en',
    });
    return {
      view: shown.view!,
      data,
      said: reading.rows.map(([, orders]) => orders),
    };
  }

  it('says of July that it is not known, over a source that hides small groups', async () => {
    const { view, data, said } = await opened(true);
    expect(view.hidesGroups).toBe(true);
    // Nor of any month from September to the one under way.
    const points = [9, null, 7, null, null, null, null].map(
      (orders, index) => ({ x: month(6 + index), values: { orders } }),
    );
    // The runtime's projection, and the hook's own shaping of its rows.
    expect((view.chart as CartesianData).points).toEqual(points);
    expect(data.points).toEqual(points);
    expect(said).toEqual(['9', '—', '7', '—', '—', '—', '—']);
  });

  it.each([undefined, false])(
    'says that July had no records over one that hides none (%s)',
    async hidesGroups => {
      const { view, data, said } = await opened(hidesGroups);
      expect(view).not.toHaveProperty('hidesGroups');
      expect(data.points[1]).toEqual({
        x: month(7),
        values: { orders: 0 },
        filled: ['orders'],
      });
      expect(said).toEqual(['9', '0 (no records this month)', '7']);
    },
  );
});

describe('the words for what may be hidden', () => {
  it.each([
    {
      language: 'en',
      messages: defaultMessages,
      note: 'Running share (computed) is not drawn: the data source leaves out groups with too few records, so the line may be incomplete.',
    },
    {
      language: 'zh',
      messages: zhCN,
      note: '累计占比（算出的）没有画：数据源不给出记录太少的组，算出的线可能不完整。',
    },
  ])('say why a running line is not drawn ($language)', shown => {
    const config: AnalysisViewConfig = {
      ...BY_MONTH,
      chart: {
        type: 'line',
        cartesian: {
          x: 'month',
          series: [{ metric: 'orders' }],
          derived: [{ kind: 'cumulative-share', metric: 'orders' }],
        },
      },
    };
    const notes = (hidesGroups: boolean) =>
      gapNotes(
        {
          label: (key, params) => formatMessage(shown.messages, key, params),
          say: value => value,
          issue: () => '',
          issues: () => '',
        },
        shapeChart(config, MONTHS, undefined, {
          timeZone: 'UTC',
          hidesGroups,
        }) as CartesianData,
        alias => alias,
      );
    expect(notes(true)).toEqual([shown.note]);
    expect(notes(false)).toEqual([]);
  });

  it('say that small groups are left out where no group came back', () => {
    const { rerender } = render(<AnalysisEmpty hidesGroups />);
    const state = () =>
      document.querySelector('[data-slot="analysis-empty"]')?.textContent;
    expect(state()).toBe(defaultMessages['label.analysis.empty-hidden']);
    rerender(<AnalysisEmpty />);
    expect(state()).toBe(defaultMessages['label.analysis.empty']);
  });

  it.each<[AnalysisViewConfig['layout'], boolean]>([
    ['chart', true],
    ['table', true],
    ['chart', false],
    ['table', false],
  ])(
    'say so in an embedded view as well (as a %s, hiding: %s)',
    async (layout, hidesGroups) => {
      const engine = engineOf({ ...BY_MONTH, layout }, [], hidesGroups);
      render(<EmbeddedView engine={engine} instanceId={mine.id} />);

      const hidden = defaultMessages['label.analysis.empty-hidden'];
      const none = defaultMessages['label.analysis.empty'];
      const [title, other] = hidesGroups ? [hidden, none] : [none, hidden];
      await waitFor(() => expect(screen.getByText(title)).toBeTruthy());
      expect(screen.queryByText(other)).toBeNull();
    },
  );
});
