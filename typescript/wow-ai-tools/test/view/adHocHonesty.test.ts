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
 * An answer `open_ad_hoc` computes beside the page is open in no view, so what
 * it is not the whole or the exact answer of is said with it or never: a
 * limit, a cut, an estimate, a period under way, groups left out, a source
 * that did not say how fresh its rows are.
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  FilterOperator,
  HavingExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import {
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DataViewDefinition,
  MemoryViewStore,
  ViewEngine,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { GROUPS_HIDDEN } from '../../src/core/groupsHidden.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  analysisConfig,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import { describing } from './hidingFixture.js';

const JULY = Date.UTC(2026, 6, 1);
const AUGUST = Date.UTC(2026, 7, 1);
/** The month `testEnvironment` stands in. */
const SEPTEMBER = Date.UTC(2026, 8, 1);

const PII = { level: 'pii', comparable: true } as const;
const LIMIT = 3;

/** The orders, with dates and a cost, one of each withheld from an assistant. */
function definition(): DataViewDefinition {
  const base = ordersDefinition();
  const months = (field: string) => ({
    field,
    groups: [AggregationGroupType.DATE_HISTOGRAM],
    functions: [],
    dateUnits: [AggregationDateUnit.MONTH],
  });
  return {
    ...base,
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'born', label: 'Born', kind: 'datetime', sensitivity: PII },
      { name: 'cost', label: 'Cost', kind: 'number', sensitivity: PII },
    ],
    analysis: {
      ...base.analysis!,
      having: true,
      limits: { maxLimit: LIMIT },
      fields: [
        ...base.analysis!.fields.map(field =>
          field.field === 'amount' ? { ...field, percentile: true } : field,
        ),
        months('createdAt'),
        months('born'),
        {
          field: 'cost',
          groups: [],
          functions: [AggregationFunction.SUM],
          percentile: true,
        },
      ],
    },
    views: [
      { id: 'all', title: 'All', config: recordConfig() },
      { id: 'by-warehouse', title: 'By', config: analysisConfig({ limit: 1 }) },
    ],
  } as DataViewDefinition;
}

/** A source of these groups, which says that they are current. */
const answers = (
  rows: readonly Record<string, unknown>[],
): Partial<ViewSource> => ({
  aggregate: (_query, options) => {
    options?.onFreshness?.('current');
    return Promise.resolve({ rows: [...rows] });
  },
});

function toolsOver(source: Partial<ViewSource>) {
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [{ definition: definition(), source: testSource(source) }],
    store: new MemoryViewStore(),
  });
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  const tools = createViewEngineTools({ registry, profile: 'full' });
  return {
    engine,
    registry,
    async call(name: string, args: ToolJsonObject) {
      return (await tools
        .find(tool => tool.name === name)!
        .execute(args, {
          signal: new AbortController().signal,
        })) as ToolJsonObject;
    },
  };
}

/** What `open_ad_hoc` answers of `config` over `source`, beside the page. */
async function asked(
  config: object,
  source: Partial<ViewSource>,
): Promise<ToolJsonObject> {
  const out = await toolsOver(source).call('view_explore', {
    action: 'open_ad_hoc',
    targetDefinitionId: 'orders',
    adHoc: {
      kind: (config as AnalysisViewConfig).kind,
      showInWorkbench: false,
      config: config as ToolJsonObject,
    },
  });
  expect(out).toMatchObject({ ok: true, displayedInWorkbench: false });
  return out;
}

const byWarehouse = (count: number) =>
  Array.from({ length: count }, (_, at) => ({
    warehouse: `W${at}`,
    orders: count - at,
  }));

const byMonth = (field: string, over: Partial<AnalysisViewConfig> = {}) =>
  analysisConfig({
    groups: [
      {
        alias: `${field}_month`,
        field,
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit: AggregationDateUnit.MONTH,
      },
    ],
    filter: {
      op: 'and',
      children: [
        {
          field,
          operator: FilterOperator.GTE,
          value: { type: 'absolute', from: '2026-07-19' },
        },
      ],
    },
    chart: {
      type: 'bar',
      cartesian: { x: `${field}_month`, series: [{ metric: 'orders' }] },
    },
    limit: LIMIT,
    ...over,
  });

const months = (field: string) =>
  [JULY, AUGUST, SEPTEMBER].map((month, at) => ({
    [`${field}_month`]: month,
    orders: 40 + at,
  }));

const p95 = (field: string) => ({
  alias: `${field}_p95`,
  type: AggregationMetricType.PERCENTILE,
  expression: { type: AggregationExpressionType.FIELD, field },
  percentile: 95,
});

const COUNT = { alias: 'orders', type: AggregationMetricType.COUNT };

const ONE_ISSUE = 'Analysis result reported 1 issue(s) (see resultIssues).';

describe('an analysis computed beside the page', () => {
  it('says that there may be more groups than its limit, where that is the most there may be', async () => {
    const out = await asked(
      analysisConfig({ limit: LIMIT }),
      answers(byWarehouse(LIMIT)),
    );
    expect(out).toMatchObject({
      rowCount: LIMIT,
      atLimit: LIMIT,
      truncated: false,
      resultIssues: [{ code: 'analysis.result.at-limit' }],
    });
    expect(out.warnings).toEqual([
      expect.stringMatching(/group limit \(3 groups\); there may be more/),
      ONE_ISSUE,
    ]);
  });

  it('says that groups were cut', async () => {
    const out = await asked(
      analysisConfig({ limit: 1 }),
      answers(byWarehouse(2)),
    );
    expect(out).toMatchObject({ rowCount: 1, atLimit: null, truncated: true });
    expect(out.warnings).toEqual([
      expect.stringContaining('groups were truncated'),
      ONE_ISSUE,
    ]);
  });

  it('says that its groups were narrowed, and which metric is estimated', async () => {
    const out = await asked(
      analysisConfig({
        limit: LIMIT,
        metrics: [COUNT, p95('amount')],
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 1,
        },
      } as Partial<AnalysisViewConfig>),
      answers([{ warehouse: 'CN', orders: 2, amount_p95: 20 }]),
    );
    expect(out).toMatchObject({ narrowed: true, approximate: ['amount_p95'] });
    expect(out.warnings).toEqual([expect.stringMatching(/approximate/)]);
  });

  it('names the month under way and the one its filter cuts', async () => {
    const out = await asked(byMonth('createdAt'), answers(months('createdAt')));
    expect(out).toMatchObject({
      unfinished: { createdAt_month: SEPTEMBER },
      cutPeriods: { createdAt_month: [JULY] },
    });
  });

  it('says that its source leaves groups out, and that it said nothing of how fresh they are', async () => {
    const out = await asked(analysisConfig({ limit: LIMIT }), {
      ...describing(true),
      aggregate: () => Promise.resolve({ rows: byWarehouse(1) }),
    });
    expect(out).toMatchObject({
      hidesGroups: true,
      resultIssues: [
        { severity: 'warning', code: 'runtime.freshness.unknown' },
      ],
    });
    expect(out.warnings).toEqual([GROUPS_HIDDEN, ONE_ISSUE]);
  });

  it('says nothing of what does not hold', async () => {
    const out = await asked(
      analysisConfig({ limit: LIMIT }),
      answers(byWarehouse(1)),
    );
    expect(out).toMatchObject({
      rowCount: 1,
      truncated: false,
      atLimit: null,
      resultIssues: [],
    });
    for (const mark of [
      'narrowed',
      'approximate',
      'unfinished',
      'cutPeriods',
      'hidesGroups',
      'warnings',
    ])
      expect(out).not.toHaveProperty(mark);
  });

  it('names neither a group nor a metric withheld from an assistant', async () => {
    const out = await asked(
      byMonth('born', {
        metrics: [COUNT, p95('cost')],
      } as Partial<AnalysisViewConfig>),
      answers(
        months('born').map((row, at) => ({ ...row, cost_p95: 7100 + at })),
      ),
    );
    expect(out.rowCount).toBe(3);
    for (const mark of ['approximate', 'unfinished', 'cutPeriods'])
      expect(out).not.toHaveProperty(mark);
    const said = JSON.stringify(out);
    for (const told of [
      'born_month',
      'cost_p95',
      '710',
      '2026-0',
      ...[JULY, AUGUST, SEPTEMBER].map(String),
    ])
      expect(said).not.toContain(told);
  });
});

describe('records read beside the page', () => {
  it('says that their total is not exact, and that nothing was said of how fresh they are', async () => {
    const row = { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 10 };
    const out = await asked(recordConfig(), {
      paged: () => Promise.resolve({ total: 100, exact: false, list: [row] }),
    });
    expect(out).toMatchObject({
      rowCount: 1,
      paging: { total: 100, exact: false },
      resultIssues: [{ code: 'runtime.freshness.unknown' }],
    });
    expect(out.warnings).toEqual([
      'Total row count is approximate (exact: false).',
      'Record result reported 1 issue(s) (see resultIssues).',
    ]);
  });

  it('says nothing of what does not hold', async () => {
    const out = await asked(recordConfig(), {
      paged: (_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ total: 0, exact: true, list: [] });
      },
    });
    expect(out).toMatchObject({ rowCount: 0, resultIssues: [] });
    expect(out).not.toHaveProperty('warnings');
  });
});

describe('an analysis changed on the page', () => {
  /** What `view_query` answers of `analysis` over the view on screen. */
  async function changed(
    source: Partial<ViewSource>,
    analysis: ToolJsonObject,
  ): Promise<ToolJsonObject> {
    const { engine, registry, call } = toolsOver(source);
    const runtime = (await engine.open(
      'system:orders:by-warehouse',
    )) as AnalysisViewRuntime;
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'an',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    return call('view_query', { analysis });
  }

  it.each([true, false])(
    'is answered with whether its source leaves groups out: %s',
    async hides => {
      const out = await changed(
        { ...describing(hides), ...answers(byWarehouse(1)) },
        { limit: 2 },
      );
      expect(out).toMatchObject({ ok: true, rowCount: 1 });
      expect(out.hidesGroups).toBe(hides ? true : undefined);
      expect(out.warnings).toEqual(hides ? [GROUPS_HIDDEN] : undefined);
    },
  );

  it('says that there may be more groups than its limit, and that a metric is estimated', async () => {
    const out = await changed(
      answers(byWarehouse(LIMIT).map(row => ({ ...row, amount_p95: 20 }))),
      {
        limit: LIMIT,
        metrics: [COUNT, p95('amount')] as unknown as ToolJsonObject[],
      },
    );
    expect(out).toMatchObject({
      ok: true,
      atLimit: LIMIT,
      approximate: ['amount_p95'],
    });
    expect(out.warnings).toEqual([
      expect.stringMatching(
        /group limit \(3 groups\); there may be more.*via view_query/,
      ),
      expect.stringMatching(/approximate/),
    ]);
  });
});
