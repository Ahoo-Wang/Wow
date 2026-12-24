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
  render,
  renderHook,
  screen,
  waitFor,
} from '@testing-library/react';
import type { ReactElement } from 'react';
import { afterEach, describe, expect, it } from 'vitest';
import {
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationMetricType,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type ViewConfig,
  type ViewInstance,
} from '../src/index.js';
import { useAnalysisEditor } from '../src/react/index.js';
import {
  DashboardWorkbench,
  DataWorkbench,
  EmbeddedView,
} from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  ANALYSIS_BASE,
  RECORD_BASE,
  WRONG,
  withMember,
} from './fixtures/storedShapes.js';
import { openTray } from './fixtures/workbench.js';

/**
 * A stored config that admission refused for its shape (#9068) is never
 * read as a config while the view is drawn (#9145): the surface shows the
 * refusal that names the view — what the store holds is data, not a typed
 * config — and nothing throws on the way.
 */

afterEach(cleanup);

const REFUSED_ANALYSIS = 'This analysis has no usable shape.';
const REFUSED_BOARD =
  'This part of the dashboard is not in the expected shape.';
const NOT_DRAWN = 'This part could not be drawn';

/** The analysis configs whose shape the editor's reads threw on. */
const ANALYSES: [string, unknown][] = [
  ['table', null],
  ['elements', WRONG.string],
  ['elements', WRONG.number],
  ['elements', WRONG.object],
  ['groups', WRONG.string],
  ['groups', WRONG.number],
  ['groups', WRONG.object],
  ['metrics', WRONG.string],
  ['metrics', WRONG.number],
  ['metrics', WRONG.null],
  ['metrics', WRONG.object],
];
const ENTRIES: [string, number][] = [
  ['groups', 0],
  ['metrics', 0],
];
const REFUSED: [string, unknown][] = [
  ...ANALYSES.map(([member, value]): [string, unknown] => [
    `${member} ${JSON.stringify(value)}`,
    withMember(ANALYSIS_BASE, [member], value),
  ]),
  ...ENTRIES.map(([member, index]): [string, unknown] => [
    `${member}[${index}] null`,
    withMember(ANALYSIS_BASE, [member, index], null),
  ]),
];

function stored(id: string, definitionId: string, config: unknown) {
  return {
    id,
    definitionId,
    title: id === 'stored' ? 'Stored analysis' : 'Stored board',
    scope: 'shared',
    revision: '1',
    config: config as ViewConfig,
  } satisfies ViewInstance;
}

function engineOver(instances: ViewInstance[]): ViewEngine {
  return new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store: new MemoryViewStore({ instances }),
    environment: testEnvironment().environment,
  });
}

/**
 * What the reader sees once the view has opened, and whatever was thrown
 * on the way: an uncaught render error, or one an error boundary caught
 * and logged.
 */
async function drawn(element: ReactElement): Promise<{
  text: string;
  alerts: string[];
  thrown: string[];
}> {
  const thrown: string[] = [];
  const logged = console.error;
  const onError = (event: ErrorEvent) => {
    thrown.push(String(event.message));
    event.preventDefault();
  };
  window.addEventListener('error', onError);
  console.error = (...args: unknown[]) => {
    const error = args.find(arg => arg instanceof Error);
    if (error) thrown.push((error as Error).message);
  };
  try {
    render(element);
    for (let tick = 0; tick < 8; tick++) await act(() => nextTask());
  } catch (error) {
    thrown.push((error as Error).message);
  } finally {
    console.error = logged;
    window.removeEventListener('error', onError);
  }
  return {
    text: document.body.textContent ?? '',
    alerts: screen
      .queryAllByRole('alert')
      .map(alert => alert.textContent ?? ''),
    thrown,
  };
}

describe('a stored analysis refused for its shape', () => {
  describe.each(REFUSED)('%s', (_, config) => {
    it('says so in an embed, naming the view, and throws nothing', async () => {
      const seen = await drawn(
        <EmbeddedView
          engine={engineOver([stored('stored', 'orders', config)])}
          instanceId="stored"
          interaction="interactive"
          withTitle
        />,
      );
      expect(seen.thrown).toEqual([]);
      expect(seen.text).toContain('Stored analysis');
      expect(seen.alerts.some(alert => alert.includes(REFUSED_ANALYSIS))).toBe(
        true,
      );
      expect(seen.text).not.toContain(NOT_DRAWN);
    });

    it('says so in the workbench, naming the view, and throws nothing', async () => {
      const seen = await drawn(
        <DataWorkbench
          engine={engineOver([stored('stored', 'orders', config)])}
          definitionId="orders"
          instanceId="stored"
        />,
      );
      expect(seen.thrown).toEqual([]);
      expect(seen.text).toContain('Stored analysis');
      expect(seen.text).toContain(REFUSED_ANALYSIS);
      expect(seen.text).not.toContain(NOT_DRAWN);
    });
  });

  it('is edited again as an analysis once its draft is one again', async () => {
    const valid = analysisConfig();
    const engine = engineOver([
      stored('stored', 'orders', withMember(ANALYSIS_BASE, ['groups'], 7)),
    ]);
    const runtime = (await engine.open('stored')) as AnalysisViewRuntime;
    const { result } = renderHook(() => useAnalysisEditor(runtime));
    expect(result.current.aliases.groups).toEqual([]);
    expect(result.current.issues.map(found => found.code)).toContain(
      'analysis.config.malformed',
    );

    // The reader repairs it.
    act(() => runtime.edit({ groups: valid.groups }));
    await waitFor(() =>
      expect(result.current.aliases.groups).toEqual(['warehouse']),
    );

    // Refused again, then an adopt brings a valid one back.
    act(() => runtime.edit({ metrics: null as never }));
    await waitFor(() => expect(result.current.aliases.metrics).toEqual([]));
    act(() =>
      (
        runtime as unknown as { adoptSaved(instance: ViewInstance): void }
      ).adoptSaved({
        ...stored('stored', 'orders', {
          ...valid,
          table: { columns: [], totals: true },
        } satisfies AnalysisViewConfig),
        revision: '2',
      }),
    );
    await waitFor(() => {
      expect(result.current.aliases.metrics).toEqual(['orders']);
      expect(result.current.totals).toBe(true);
    });
  });
});

describe('a stored board whose panels are no list', () => {
  it.each([WRONG.number, WRONG.null, WRONG.object])(
    'says so in the board workbench, and throws nothing (%j)',
    async panels => {
      const seen = await drawn(
        <DashboardWorkbench
          engine={engineOver([
            stored(
              'board',
              'overview',
              dashboardConfig({
                fields: [{ name: 'w', label: 'W', kind: 'string' }] as never,
                panels: panels as never,
              }),
            ),
          ])}
          definitionId="overview"
          instanceId="board"
        />,
      );
      expect(seen.thrown).toEqual([]);
      expect(seen.text).toContain('Stored board');
      expect(seen.text).toContain(REFUSED_BOARD);
      expect(seen.text).not.toContain(NOT_DRAWN);
    },
  );
});

describe('a stored config whose shape holds', () => {
  it.each([
    ['an analysis', ANALYSIS_BASE],
    ['a record view', RECORD_BASE],
  ])('draws %s as ever', async (_, config) => {
    const embed = await drawn(
      <EmbeddedView
        engine={engineOver([stored('stored', 'orders', config)])}
        instanceId="stored"
        withTitle
      />,
    );
    expect(embed.thrown).toEqual([]);
    expect(embed.alerts).toEqual([]);
    const workbench = await drawn(
      <DataWorkbench
        engine={engineOver([stored('stored', 'orders', config)])}
        definitionId="orders"
        instanceId="stored"
      />,
    );
    expect(workbench.thrown).toEqual([]);
    expect(workbench.text).not.toContain(REFUSED_ANALYSIS);
    cleanup();
  });
});

describe('a stored metric with a malformed expression (#10543)', () => {
  const brokenMetrics: [string, string, Record<string, unknown>][] = [
    [
      'DERIVED missing expression with currency format',
      AggregationMetricType.DERIVED,
      {
        type: AggregationMetricType.DERIVED,
        alias: 'broken',
        format: { style: 'currency' },
      },
    ],
    [
      'DERIVED missing right side with currency format',
      AggregationMetricType.DERIVED,
      {
        type: AggregationMetricType.DERIVED,
        alias: 'broken',
        format: { style: 'currency' },
        expression: {
          type: DerivedExpressionType.BINARY,
          operator: AggregationExpressionOperator.ADD,
          left: { type: DerivedExpressionType.METRIC_REF, metric: 'orders' },
        },
      },
    ],
    [
      'NUMERIC missing expression',
      AggregationMetricType.NUMERIC,
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'broken',
        function: AggregationFunction.SUM,
      },
    ],
    [
      'DERIVED CONSTANT with unstringifiable value',
      AggregationMetricType.DERIVED,
      {
        type: AggregationMetricType.DERIVED,
        alias: 'broken',
        expression: {
          type: DerivedExpressionType.CONSTANT,
          value: Object.create(null),
        },
      },
    ],
    [
      'NUMERIC CONSTANT with unstringifiable value',
      AggregationMetricType.NUMERIC,
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'broken',
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.CONSTANT,
          value: Object.create(null),
        },
      },
    ],
  ];

  it.each(brokenMetrics)(
    'reports %s and draws its card in the workbench without throwing',
    async (_, metricType, broken) => {
      const cfg = {
        ...ANALYSIS_BASE,
        metrics: [
          { type: AggregationMetricType.COUNT, alias: 'orders' },
          broken,
        ],
      };
      const seen = await drawn(
        <DataWorkbench
          engine={engineOver([stored('stored', 'orders', cfg)])}
          definitionId="orders"
          instanceId="stored"
        />,
      );
      expect(seen.thrown).toEqual([]);
      expect(seen.text).toContain('Stored analysis');
      expect(seen.text).not.toContain(NOT_DRAWN);
      const tray = await openTray();
      expect(
        tray.querySelector(
          `[data-slot="metric-card"][data-metric="${metricType}"]`,
        ),
      ).not.toBeNull();
    },
  );
});
