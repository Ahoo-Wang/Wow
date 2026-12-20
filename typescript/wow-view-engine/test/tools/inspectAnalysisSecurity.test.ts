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
import {
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  FilterOperator,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DataViewDefinition,
} from '../../src/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import { buildAnalysisInspect } from '../../src/tools/inspectAnalysis.js';
import { REDACTED_VALUE } from '../../src/tools/redact.js';
import { buildTextResolver } from '../../src/tools/text.js';
import { waitForRuntimeQuery } from '../../src/tools/wait.js';
import { analysisConfig, ordersDefinition } from '../fixtures.js';

function makeBaseDefinition(
  analysisOverride?: Partial<NonNullable<DataViewDefinition['analysis']>>,
): DataViewDefinition {
  return ordersDefinition({
    id: 'customers',
    title: 'Customers',
    fields: [
      ...ordersDefinition().fields,
      { name: 'region', label: 'Region', kind: 'string' },
      {
        name: 'phone',
        label: 'Phone',
        kind: 'string',
        sensitivity: { level: 'confidential', comparable: false },
      },
      {
        name: 'salary',
        label: 'Salary',
        kind: 'number',
        sensitivity: { level: 'display', comparable: false, mask: '***' },
      },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          {
            name: 'holderPin',
            label: 'Holder PIN',
            kind: 'string',
            sensitivity: { level: 'confidential', comparable: false },
          },
          { name: 'sku', label: 'SKU', kind: 'string' },
        ],
      },
    ],
    analysis: {
      count: true,
      having: true,
      windows: [WindowFunction.RANK],
      fields: [
        {
          field: 'region',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
        },
        {
          field: 'phone',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
        },
        {
          field: 'salary',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
      ],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'holderPin',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
          ],
        },
      ],
      ...analysisOverride,
    },
    views: [],
  });
}

describe('inspectAnalysis alias redaction & topAllowed (#9663 #3, #9664 #4a)', () => {
  it('redacts aliased sensitive group, value-metric, expression-metric, derived-metric, element-field, and heuristic columns', () => {
    const def = makeBaseDefinition();
    const appliedConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      filter: { op: FilterOperator.AND, children: [] },
      elements: [{ path: 'items' }],
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'phone',
          alias: 'g0',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'region',
          alias: 'g1',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'items.holderPin',
          alias: 'g_el',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'apiToken',
          alias: 'g_heur',
        },
      ],
      metrics: [
        { type: AggregationMetricType.COUNT, alias: 'cnt' },
        {
          type: AggregationMetricType.ANY,
          field: 'phone',
          alias: 'm_any',
        },
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'salary',
          },
          alias: 'm_sal',
        },
        {
          type: AggregationMetricType.DERIVED,
          alias: 'm_derived_sensitive',
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: {
              type: DerivedExpressionType.METRIC_REF,
              metric: 'm_sal',
            },
            right: {
              type: DerivedExpressionType.METRIC_REF,
              metric: 'cnt',
            },
          },
        },
        {
          type: AggregationMetricType.DERIVED,
          alias: 'm_derived_safe',
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.ADD,
            left: {
              type: DerivedExpressionType.METRIC_REF,
              metric: 'cnt',
            },
            right: {
              type: DerivedExpressionType.CONSTANT,
              value: 1,
            },
          },
        },
      ],
      sort: [],
      limit: 20,
      layout: 'table',
      table: { columns: [], totals: true },
      chart: { type: 'bar' },
    };

    const fakeRuntime = {
      definition: def,
      limits: {},
      kinds: new Map(),
      scopeFilter: undefined,
      unavailable: () => [],
      subscribe: () => () => {},
      getSnapshot: () => ({
        draft: appliedConfig,
        applied: appliedConfig,
        issues: [],
        query: { status: 'ready' },
        result: {
          data: {
            kind: 'analysis',
            view: {
              columns: [
                {
                  alias: 'g0',
                  label: 'Phone',
                  role: 'group',
                  approximate: false,
                },
                {
                  alias: 'g1',
                  label: 'Region',
                  role: 'group',
                  approximate: false,
                },
                {
                  alias: 'g_el',
                  label: 'PIN',
                  role: 'group',
                  approximate: false,
                },
                {
                  alias: 'g_heur',
                  label: 'Token',
                  role: 'group',
                  approximate: false,
                },
                {
                  alias: 'cnt',
                  label: 'Count',
                  role: 'metric',
                  approximate: false,
                },
                {
                  alias: 'm_any',
                  label: 'Any Phone',
                  role: 'metric',
                  approximate: false,
                },
                {
                  alias: 'm_sal',
                  label: 'Salary Sum',
                  role: 'metric',
                  approximate: false,
                },
                {
                  alias: 'm_derived_sensitive',
                  label: 'Avg Salary',
                  role: 'metric',
                  approximate: false,
                },
                {
                  alias: 'm_derived_safe',
                  label: 'Count Plus 1',
                  role: 'metric',
                  approximate: false,
                },
              ],
              rows: [
                {
                  g0: '13800138000',
                  g1: 'APAC',
                  g_el: '998877',
                  g_heur: 'tok_live_123',
                  cnt: 2,
                  m_any: '13800138000',
                  m_sal: 250000,
                  m_derived_sensitive: 125000,
                  m_derived_safe: 3,
                },
                {
                  g0: null,
                  g1: 'EMEA',
                  g_el: '',
                  g_heur: 'tok_live_456',
                  cnt: 1,
                  m_any: '',
                  m_sal: 100000,
                  m_derived_sensitive: 100000,
                  m_derived_safe: 2,
                },
              ],
              totals: {
                cnt: 3,
                m_sal: 350000,
                m_derived_sensitive: 116666,
                m_derived_safe: 4,
              },
              overall: {
                cnt: 3,
                m_sal: 350000,
                m_derived_sensitive: 116666,
                m_derived_safe: 4,
              },
              truncated: false,
              atLimit: null,
              narrowed: false,
              chart: null,
            },
          },
        },
      }),
    } as unknown as AnalysisViewRuntime;

    const inspected = buildAnalysisInspect({
      base: {
        ok: true,
        targets: [],
        target: {
          targetId: 'ana-sec',
          kind: 'analysis',
          runtimeId: 'rt-1',
          definitionId: 'customers',
          title: 'Customers',
          surfaceRole: 'workbench',
          instanceId: null,
          dirty: false,
        },
        outputTruncated: false,
      },
      runtime: fakeRuntime,
      include: new Set(['schema', 'data']),
      rowLimit: 20,
      resolver: buildTextResolver(),
    });

    expect(inspected.result).toBeDefined();
    expect(inspected.result!.rows[0]).toEqual({
      g0: REDACTED_VALUE,
      g1: 'APAC',
      g_el: REDACTED_VALUE,
      g_heur: REDACTED_VALUE,
      cnt: 2,
      m_any: REDACTED_VALUE,
      m_sal: REDACTED_VALUE,
      m_derived_sensitive: REDACTED_VALUE,
      m_derived_safe: 3,
    });
    expect(inspected.result!.rows[1]).toEqual({
      g0: null,
      g1: 'EMEA',
      g_el: null,
      g_heur: REDACTED_VALUE,
      cnt: 1,
      m_any: null,
      m_sal: REDACTED_VALUE,
      m_derived_sensitive: REDACTED_VALUE,
      m_derived_safe: 2,
    });
    expect(inspected.result!.totals).toEqual({
      cnt: 3,
      m_sal: REDACTED_VALUE,
      m_derived_sensitive: REDACTED_VALUE,
      m_derived_safe: 4,
    });
    expect(inspected.result!.overall).toEqual({
      cnt: 3,
      m_sal: REDACTED_VALUE,
      m_derived_sensitive: REDACTED_VALUE,
      m_derived_safe: 4,
    });
  });

  it('computes topAllowed strictly from having === true && windows.includes(RANK)', async () => {
    const cases: Array<{
      readonly label: string;
      readonly analysis: Partial<NonNullable<DataViewDefinition['analysis']>>;
      readonly expected: boolean;
    }> = [
      {
        label: 'having + RANK -> true',
        analysis: { having: true, windows: [WindowFunction.RANK] },
        expected: true,
      },
      {
        label: 'no having + RANK -> false',
        analysis: { having: false, windows: [WindowFunction.RANK] },
        expected: false,
      },
      {
        label: 'having + TOTAL only (no RANK) -> false',
        analysis: { having: true, windows: [WindowFunction.TOTAL] },
        expected: false,
      },
      {
        label: 'having + undefined windows -> false',
        analysis: { having: true, windows: undefined },
        expected: false,
      },
    ];

    for (const tc of cases) {
      const def = ordersDefinition({
        analysis: {
          count: true,
          fields: [
            {
              field: 'warehouse',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
            {
              field: 'amount',
              groups: [],
              functions: [AggregationFunction.SUM],
            },
          ],
          ...tc.analysis,
        },
        views: [{ id: 'v1', title: 'V1', config: analysisConfig() }],
      });

      const engine = new ViewEngine({
        resources: [
          {
            definition: def,
            source: memorySource([
              { id: '1', warehouse: 'WH-1', status: 'NEW', amount: 100 },
            ]),
          },
        ],
        store: new MemoryViewStore(),
      });
      const rt = (await engine.open('system:orders:v1')) as AnalysisViewRuntime;
      await waitForRuntimeQuery(rt, () => rt.apply(), {
        signal: new AbortController().signal,
      });

      const registry = createViewToolRegistry();
      const unreg = registry.registerSurface({
        kind: 'analysis',
        targetId: `ana-${tc.label}`,
        surfaceRole: 'workbench',
        engine,
        runtime: rt,
      });
      const tools = createViewEngineTools({ registry });
      const inspect = tools.find(t => t.name === 'view_inspect')!;
      const res = (await inspect.execute(
        { targetId: `ana-${tc.label}`, include: ['schema'] },
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      unreg();

      expect(res.ok).toBe(true);
      const capability = res.capability as Record<string, unknown>;
      expect(capability.topAllowed, tc.label).toBe(tc.expected);
    }
  });
});
