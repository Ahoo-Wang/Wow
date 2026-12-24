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
 * After a view's next question fails or while it is still loading, the
 * rows of the previous answer remain on hand. Drilling from one of those
 * rows (`drill_records`, `focus_group`, `split_by`, `cross_dataset_drill`)
 * must read the row by the question that ran (`questionsOf(snap)[0]`),
 * not by the new `applied` question (#10872).
 */

import {
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DataViewDefinition,
  type FilterNode,
  type RecordData,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import {
  analysisConfig,
  ordersDefinition,
  testEnvironment,
  testSource,
} from '../fixtures.js';

const LEFT = [
  ['error', () => Promise.reject(new Error('down'))],
  ['loading', () => new Promise<never>(() => {})],
] as const;

const termsGroup = (
  field: string,
  alias = 'g',
): Partial<AnalysisViewConfig> => ({
  groups: [{ alias, field, type: AggregationGroupType.TERMS }],
  chart: {
    type: 'bar',
    cartesian: { x: alias, series: [{ metric: 'orders' }] },
  },
});

function drillDefinition(
  config: AnalysisViewConfig,
  extraFields: DataViewDefinition['fields'] = [],
): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [...base.fields, ...extraFields],
    analysis: {
      count: true,
      fields: [
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        ...extraFields.map(field => ({
          field: field.name,
          groups: [AggregationGroupType.TERMS],
          functions: [],
        })),
      ],
    },
    views: [{ id: 'asked', title: 'Asked', config }],
  } as DataViewDefinition;
}

async function setupAnsweredAnalysis(options: {
  readonly initial: Partial<AnalysisViewConfig>;
  readonly rows: readonly RecordData[];
  readonly extraFields?: DataViewDefinition['fields'];
  readonly scopeFilter?: AnalysisViewConfig['filter'];
  readonly surfaceRole?: 'workbench' | 'embed';
}) {
  let aggregateImpl: ViewSource['aggregate'] = async () =>
    ({ rows: options.rows }) as never;
  const targetDef: DataViewDefinition = {
    ...ordersDefinition(),
    id: 'shipments',
    title: 'Shipments',
  };
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [
      {
        definition: drillDefinition(
          analysisConfig(options.initial),
          options.extraFields,
        ),
        source: testSource({
          aggregate: ((...args) =>
            aggregateImpl(...args)) as ViewSource['aggregate'],
        }),
      },
      {
        definition: targetDef,
        source: testSource({}),
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:asked', {
    ...(options.scopeFilter ? { scopeFilter: options.scopeFilter } : {}),
  })) as AnalysisViewRuntime;
  await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');

  const drill = vi.fn();
  const follow = vi.fn();
  const navigate = vi.fn();
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'ana',
    surfaceRole: options.surfaceRole ?? 'workbench',
    engine,
    runtime,
    explore: {
      canBack: false,
      canReturnToDashboard: false,
      drill,
      follow,
      navigate,
    },
  });
  const tools = createViewEngineTools({ registry, profile: 'operator' });
  const explore = tools.find(tool => tool.name === 'view_explore')!;
  const signal = new AbortController().signal;

  return {
    engine,
    runtime,
    drill,
    follow,
    navigate,
    async askNext(
      patch: Partial<AnalysisViewConfig>,
      status: 'error' | 'loading',
      nextSource: () => Promise<never>,
    ) {
      aggregateImpl = nextSource as ViewSource['aggregate'];
      runtime.edit(patch);
      runtime.apply();
      await expect.poll(() => runtime.getSnapshot().query.status).toBe(status);
    },
    async explore(args: ToolJsonObject): Promise<ToolJsonObject> {
      return (await explore.execute(
        { targetId: 'ana', ...args },
        { signal },
      )) as ToolJsonObject;
    },
  };
}

describe('#10872: analysis drills read rows by the question that ran', () => {
  it.each<[string, Partial<AnalysisViewConfig>]>([
    ['same alias (warehouse as g)', termsGroup('warehouse', 'g')],
    ['another alias (warehouse as w)', termsGroup('warehouse', 'w')],
  ])(
    'reads row by ran question on drill_records, focus_group, and split_by after next question fails or loads (%s)',
    async (_label, nextGroups) => {
      for (const [status, nextSource] of LEFT) {
        const ctx = await setupAnsweredAnalysis({
          initial: {
            ...termsGroup('status', 'g'),
            filter: {
              op: FilterOperator.AND,
              children: [
                {
                  field: 'warehouse',
                  operator: FilterOperator.EQ,
                  value: 'CN',
                },
              ],
            },
          },
          rows: [{ g: 'A', orders: 5 }],
        });

        await ctx.askNext(
          {
            ...nextGroups,
            filter: {
              op: FilterOperator.AND,
              children: [
                {
                  field: 'warehouse',
                  operator: FilterOperator.EQ,
                  value: 'EU',
                },
              ],
            },
          },
          status,
          nextSource,
        );

        // 1. drill_records opens records where status = 'A' (never warehouse = 'A' or warehouse IS NULL)
        const drilled = await ctx.explore({
          action: 'drill_records',
          row: { g: 'A' },
        });
        expect(drilled).toMatchObject({
          ok: true,
          action: 'drill_records',
          conditionCount: 1,
        });
        expect(ctx.drill).toHaveBeenCalledTimes(1);
        const drillConditions = ctx.drill.mock.calls[0][0] as FilterNode[];
        expect(drillConditions).toEqual([
          { field: 'status', operator: FilterOperator.EQ, value: 'A' },
        ]);

        // 2. focus_group narrows by status = 'A' on top of the ran question (filter: CN, group: status as g)
        const focused = await ctx.explore({
          action: 'focus_group',
          row: { g: 'A' },
        });
        expect(focused).toMatchObject({
          ok: true,
          action: 'focus_group',
          conditionCount: 1,
        });
        expect(ctx.follow).toHaveBeenCalledTimes(1);
        const [focusedConfig, , focusConditions] = ctx.follow.mock.calls[0] as [
          AnalysisViewConfig,
          string,
          FilterNode[],
        ];
        expect(focusConditions).toEqual([
          { field: 'status', operator: FilterOperator.EQ, value: 'A' },
        ]);
        expect(focusedConfig.groups).toEqual([
          expect.objectContaining({ field: 'status', alias: 'g' }),
        ]);
        expect(JSON.stringify(focusedConfig.filter)).toContain('"CN"');
        expect(JSON.stringify(focusedConfig.filter)).not.toContain('"EU"');

        // 3. split_by splits the ran question by warehouse with condition status = 'A' and ran filter CN
        const split = await ctx.explore({
          action: 'split_by',
          row: { g: 'A' },
          splitField: 'warehouse',
        });
        expect(split).toMatchObject({
          ok: true,
          action: 'split_by',
          splitField: 'warehouse',
        });
        expect(ctx.follow).toHaveBeenCalledTimes(2);
        const [splitConfig, , splitConditions] = ctx.follow.mock.calls[1] as [
          AnalysisViewConfig,
          string,
          FilterNode[],
        ];
        expect(splitConditions).toEqual([
          { field: 'status', operator: FilterOperator.EQ, value: 'A' },
        ]);
        expect(splitConfig.groups).toEqual([
          expect.objectContaining({ field: 'warehouse' }),
        ]);
        expect(JSON.stringify(splitConfig.filter)).toContain('"CN"');
        expect(JSON.stringify(splitConfig.filter)).not.toContain('"EU"');
      }
    },
  );

  it.each<[string, Partial<AnalysisViewConfig>]>([
    ['same alias (warehouse as g)', termsGroup('warehouse', 'g')],
    ['another alias (warehouse as w)', termsGroup('warehouse', 'w')],
  ])(
    'reads row and carries ran filter on cross_dataset_drill after next question fails (%s)',
    async (_label, nextGroups) => {
      const ctx = await setupAnsweredAnalysis({
        surfaceRole: 'embed',
        initial: {
          ...termsGroup('status', 'g'),
          filter: {
            op: FilterOperator.AND,
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
            ],
          },
        },
        rows: [{ g: 'PAID', orders: 3 }],
      });

      await ctx.askNext(
        {
          ...nextGroups,
          filter: {
            op: FilterOperator.AND,
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'EU' },
            ],
          },
        },
        'error',
        () => Promise.reject(new Error('down')),
      );

      const out = await ctx.explore({
        action: 'cross_dataset_drill',
        targetDefinitionId: 'shipments',
        row: { g: 'PAID' },
      });
      expect(out).toMatchObject({
        ok: true,
        action: 'cross_dataset_drill',
        targetDefinitionId: 'shipments',
        matched: [
          expect.objectContaining({
            sourceField: 'status',
            targetField: 'status',
          }),
        ],
      });
      expect(ctx.navigate).toHaveBeenCalledTimes(1);
      const navTarget = ctx.navigate.mock.calls[0][0] as {
        config: { filter: unknown };
      };
      const serialized = JSON.stringify(navTarget.config.filter);
      expect(serialized).toContain('"status"');
      expect(serialized).toContain('"PAID"');
      expect(serialized).toContain('"CN"');
      expect(serialized).not.toContain('"EU"');
    },
  );

  it('still refuses drilling a withheld group from the ran answer even after a failed switch to a public group', async () => {
    const ctx = await setupAnsweredAnalysis({
      initial: termsGroup('buyer', 'g'),
      rows: [{ g: 'Ada', orders: 2 }],
      extraFields: [
        {
          name: 'buyer',
          label: 'Buyer',
          kind: 'string',
          sensitivity: { level: 'pii', comparable: true },
        },
      ],
    });

    await ctx.askNext(termsGroup('warehouse', 'g'), 'error', () =>
      Promise.reject(new Error('down')),
    );

    const out = await ctx.explore({
      action: 'drill_records',
      row: { g: REDACTED_VALUE },
    });
    expect(out).toMatchObject({ ok: false, code: 'forbidden' });
    expect(ctx.drill).not.toHaveBeenCalled();
  });

  it('does not duplicate injected scopeFilter into followed config filter on focus_group or split_by', async () => {
    const scopeFilter = {
      op: FilterOperator.AND,
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    };
    const ctx = await setupAnsweredAnalysis({
      initial: termsGroup('status', 'g'),
      rows: [{ g: 'PAID', orders: 4 }],
      scopeFilter,
    });

    await ctx.askNext(termsGroup('warehouse', 'w'), 'error', () =>
      Promise.reject(new Error('down')),
    );

    const focused = await ctx.explore({
      action: 'focus_group',
      row: { g: 'PAID' },
    });
    expect(focused).toMatchObject({ ok: true, action: 'focus_group' });
    const [focusedConfig] = ctx.follow.mock.calls[0] as [AnalysisViewConfig];
    // The view's own filter carries only the group condition (status = PAID),
    // not the injected scopeFilter (warehouse = CN), which workbench.follow hands on separately.
    expect(JSON.stringify(focusedConfig.filter)).toContain('"PAID"');
    expect(JSON.stringify(focusedConfig.filter)).not.toContain('"CN"');

    const split = await ctx.explore({
      action: 'split_by',
      row: { g: 'PAID' },
      splitField: 'warehouse',
    });
    expect(split).toMatchObject({ ok: true, action: 'split_by' });
    const [splitConfig] = ctx.follow.mock.calls[1] as [AnalysisViewConfig];
    expect(JSON.stringify(splitConfig.filter)).toContain('"PAID"');
    expect(JSON.stringify(splitConfig.filter)).not.toContain('"CN"');
  });
});
