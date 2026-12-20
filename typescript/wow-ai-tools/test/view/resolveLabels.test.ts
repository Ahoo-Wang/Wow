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

import { describe, expect, it, vi } from 'vitest';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  text,
  type DataViewDefinition,
  type OptionSource,
} from '@ahoo-wang/wow-view-engine';
import type { AnalysisViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { applyOutputBudget } from '../../src/core/budget.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import {
  DEFAULT_MAX_RESOLVED_KEYS_PER_GROUP,
  RESOLVED_LABELS_SHRINK_STEPS,
  resolveGroupLabelsForDefinition,
} from '../../src/view/resolveLabels.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(signal?: AbortSignal): ToolCallContext {
  return { signal: signal ?? new AbortController().signal };
}

function makeCrmOrdersDef(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'ID', kind: 'string', sortable: true },
      {
        name: 'sales_owner_id',
        label: 'Sales Owner',
        kind: 'reference',
        remote: 'users',
      },
      {
        name: 'status',
        label: 'Status',
        kind: 'enum',
        options: [
          { value: 'NEW', label: text('status.new') },
          { value: 'PAID', label: 'Paid' },
        ],
      },
      {
        name: 'channel_id',
        label: 'Channel',
        kind: 'reference',
        remote: 'channels',
      },
      {
        name: 'secret_owner_id',
        label: 'Secret Owner',
        kind: 'reference',
        remote: 'users',
        sensitivity: { level: 'pii', comparable: false },
      },
      {
        name: 'masked_owner_id',
        label: 'Masked Owner',
        kind: 'reference',
        remote: 'users',
      },
      {
        name: 'join_masked_owner_id',
        label: 'Join Masked Owner',
        kind: 'reference',
        remote: 'users',
      },
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          {
            name: 'category',
            label: 'Category',
            kind: 'enum',
            options: [{ value: 'HW', label: 'Hardware' }],
          },
        ],
      },
    ],
    access: {
      scoped: false,
      maskedColumns: ['masked_owner_id'],
      joinMasks: [{ source: 'crm.team', columns: ['join_masked_owner_id'] }],
    },
    analysis: {
      count: true,
      fields: [
        {
          field: 'sales_owner_id',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'channel_id',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'secret_owner_id',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'masked_owner_id',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          dateUnits: [AggregationDateUnit.DAY],
          functions: [],
        },
      ],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'category',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
          ],
        },
      ],
    },
    views: [
      { id: 'all', title: 'All orders', config: recordConfig() },
      {
        id: 'by-owner',
        title: 'By Owner',
        config: analysisConfig({
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'sales_owner_id',
              alias: 'owner',
            },
            {
              type: AggregationGroupType.TERMS,
              field: 'status',
              alias: 'st',
            },
          ],
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              function: AggregationFunction.SUM,
              expression: {
                type: AggregationExpressionType.FIELD,
                field: 'amount',
              },
              alias: 'total',
            },
          ],
        }),
      },
    ],
    ...overrides,
  });
}

const CRM_ROWS = [
  {
    id: 'o1',
    sales_owner_id: 'AZV',
    status: 'NEW',
    channel_id: 'CH1',
    secret_owner_id: 'SEC1',
    masked_owner_id: 'MSK1',
    join_masked_owner_id: 'JMSK1',
    amount: 500,
    createdAt: Date.UTC(2026, 8, 17, 12, 0, 0),
    items: [{ category: 'HW' }],
  },
  {
    id: 'o2',
    sales_owner_id: '1ZD',
    status: 'PAID',
    channel_id: 'CH2',
    secret_owner_id: 'SEC2',
    masked_owner_id: 'MSK2',
    join_masked_owner_id: 'JMSK2',
    amount: 300,
    createdAt: Date.UTC(2026, 8, 18, 12, 0, 0),
    items: [{ category: 'HW' }],
  },
];

describe('resolveGroupLabelsForDefinition helper', () => {
  it('resolves static options, marked text, nested elements, and remote OptionSource labels while skipping sensitive and masked fields', async () => {
    const def = makeCrmOrdersDef();
    const resolveSpy = vi.fn(async (ids: (string | number)[]) => {
      const map: Record<string, string> = {
        AZV: '张三',
        '1ZD': '李四',
      };
      return ids
        .filter(id => map[String(id)] !== undefined)
        .map(id => ({ value: id, label: map[String(id)] }));
    });
    const usersSource: OptionSource = {
      search: vi.fn(async () => ({ items: [], nextCursor: null })),
      resolve: resolveSpy,
    };
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'users') return usersSource;
        throw new Error(`unknown remote ${key}`);
      },
      text: key => (key === 'status.new' ? '新建' : undefined),
    });

    // 1. With explicit groups (including non-TERMS, duplicate alias, unsafe alias, sensitive, masked, nested element)
    const withGroups = await resolveGroupLabelsForDefinition(
      def,
      [
        {
          owner: 'AZV',
          st: 'NEW',
          cat: 'HW',
          sec: 'SEC1',
          msk: 'MSK1',
          jmsk: 'JMSK1',
          password: 'AZV',
          day: '2026-09-17',
          __proto__: 'NEW',
        },
        {
          owner: '1ZD',
          st: 'PAID',
          cat: 'UNKNOWN',
          sec: 'SEC2',
          msk: 'MSK2',
          jmsk: 'JMSK2',
          password: '1ZD',
          day: '2026-09-18',
        },
        {
          owner: '',
          st: null,
          cat: REDACTED_VALUE,
        },
        {
          owner: Number.NaN,
          st: 'constructor',
        },
      ],
      {
        engine,
        groups: [
          {
            type: AggregationGroupType.TERMS,
            field: 'sales_owner_id',
            alias: 'owner',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'sales_owner_id',
            alias: 'owner',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'status',
            alias: 'st',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'items.category',
            alias: 'cat',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'secret_owner_id',
            alias: 'sec',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'masked_owner_id',
            alias: 'msk',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'join_masked_owner_id',
            alias: 'jmsk',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'sales_owner_id',
            alias: 'password',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'status',
            alias: '__proto__',
          },
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
        ],
      },
    );

    expect(withGroups.warnings).toEqual([]);
    expect(withGroups.resolvedLabels).toEqual({
      owner: { AZV: '张三', '1ZD': '李四' },
      st: { NEW: '新建', PAID: 'Paid' },
      cat: { HW: 'Hardware' },
    });
    expect(resolveSpy).toHaveBeenCalledTimes(1);
    expect(resolveSpy).toHaveBeenCalledWith(
      ['AZV', '1ZD'],
      expect.objectContaining({ signal: undefined }),
    );

    // 2. Without groups (matches row keys directly against definition fields — reusable by wow_aggregate)
    resolveSpy.mockClear();
    const withoutGroups = await resolveGroupLabelsForDefinition(
      def,
      [
        {
          sales_owner_id: 'AZV',
          status: 'PAID',
          secret_owner_id: 'SEC1',
          masked_owner_id: 'MSK1',
          unknown_col: 'X',
        },
      ],
      {
        engine,
        reachable: new Map([
          [
            'extra_ref',
            {
              name: 'extra_ref',
              label: 'Extra',
              kind: 'enum',
              options: [{ value: 1, label: 'One' }],
            },
          ],
        ]),
      },
    );
    expect(withoutGroups.resolvedLabels).toEqual({
      sales_owner_id: { AZV: '张三' },
      status: { PAID: 'Paid' },
    });
    expect(withoutGroups.warnings).toEqual([]);

    // 3. Reachable numeric option match + empty/aborted short-circuits
    const reachableMatch = await resolveGroupLabelsForDefinition(
      def,
      [{ extra_ref: 1 }],
      {
        reachable: new Map([
          [
            'extra_ref',
            {
              name: 'extra_ref',
              label: 'Extra',
              kind: 'enum',
              options: [{ value: 1, label: 'One' }],
            },
          ],
        ]),
      },
    );
    expect(reachableMatch.resolvedLabels).toEqual({
      extra_ref: { '1': 'One' },
    });

    expect(await resolveGroupLabelsForDefinition(def, [])).toEqual({
      resolvedLabels: {},
      warnings: [],
    });

    const abortedController = new AbortController();
    abortedController.abort();
    expect(
      await resolveGroupLabelsForDefinition(def, [{ status: 'NEW' }], {
        signal: abortedController.signal,
      }),
    ).toEqual({ resolvedLabels: {}, warnings: [] });

    // No resolvable columns in rows
    expect(
      await resolveGroupLabelsForDefinition(def, [{ amount: 42 }]),
    ).toEqual({ resolvedLabels: {}, warnings: [] });

    // Unregistered remote with neither runtime nor engine returns warning cleanly
    const noEngineRes = await resolveGroupLabelsForDefinition(def, [
      { sales_owner_id: 'AZV' },
    ]);
    expect(noEngineRes.resolvedLabels).toEqual({});
    expect(noEngineRes.warnings).toEqual([
      expect.stringContaining('no OptionSource is registered'),
    ]);

    engine.dispose();
  });

  it('handles search-only OptionSource, cached labels fallback, resolver errors, unregistered remotes, mid-flight abort, and key caps', async () => {
    const def = makeCrmOrdersDef();

    // 1. Search-only OptionSource (no resolve function)
    const searchOnlySource = {
      search: vi.fn(async () => ({
        items: [{ value: 'CH1', label: '华东渠道' }],
        nextCursor: null,
      })),
    } as unknown as OptionSource;

    const failingUsersSource: OptionSource = {
      search: vi.fn(async () => ({ items: [], nextCursor: null })),
      resolve: vi.fn(async () => {
        throw new Error('users service unavailable');
      }),
    };

    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'channels') return searchOnlySource;
        if (key === 'users') return failingUsersSource;
        throw new Error(`unknown remote ${key}`);
      },
    });

    // Cached label reader fallback when remote resolver throws
    const fakeRuntime = {
      optionSource: () => null,
      labels: {
        label: (remote: string, id: string | number) =>
          remote === 'users' && id === 'AZV'
            ? {
                status: 'resolved' as const,
                option: { value: 'AZV', label: '缓存张三' },
              }
            : { status: 'idle' as const },
      },
    } as unknown as AnalysisViewRuntime;

    const resWithFailure = await resolveGroupLabelsForDefinition(
      def,
      [
        { owner: 'AZV', ch: 'CH1' },
        { owner: '1ZD', ch: 'CH2' },
      ],
      {
        engine,
        runtime: fakeRuntime,
        groups: [
          {
            type: AggregationGroupType.TERMS,
            field: 'sales_owner_id',
            alias: 'owner',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'channel_id',
            alias: 'ch',
          },
        ],
      },
    );
    expect(resWithFailure.resolvedLabels).toEqual({
      owner: { AZV: '缓存张三' },
      ch: { CH1: '华东渠道' },
    });
    expect(resWithFailure.warnings).toEqual([
      expect.stringContaining('users service unavailable'),
    ]);

    // 2. Non-Error string thrown & unknown non-string thrown + unregistered remote
    const defWithMissingRemote = makeCrmOrdersDef({
      fields: [
        ...makeCrmOrdersDef().fields,
        {
          name: 'missing_remote_id',
          label: 'Missing Remote',
          kind: 'reference',
          remote: 'unregistered_remote',
        },
        {
          name: 'string_throw_id',
          label: 'String Throw',
          kind: 'reference',
          remote: 'str_throw',
        },
        {
          name: 'obj_throw_id',
          label: 'Obj Throw',
          kind: 'reference',
          remote: 'obj_throw',
        },
      ],
    });
    const engineErr = new ViewEngine({
      resources: [
        { definition: defWithMissingRemote, source: memorySource(CRM_ROWS) },
      ],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'str_throw') {
          return {
            search: vi.fn(async () => ({ items: [], nextCursor: null })),
            resolve: vi.fn(async () => {
              throw 'string failure';
            }),
          };
        }
        if (key === 'obj_throw') {
          return {
            search: vi.fn(async () => ({ items: [], nextCursor: null })),
            resolve: vi.fn(async () => {
              throw 42;
            }),
          };
        }
        throw new Error(`unknown remote ${key}`);
      },
    });
    const errRes = await resolveGroupLabelsForDefinition(
      defWithMissingRemote,
      [
        {
          missing_remote_id: 'X1',
          string_throw_id: 'S1',
          obj_throw_id: 'O1',
          status: '',
        },
      ],
      { engine: engineErr },
    );
    expect(errRes.resolvedLabels).toEqual({});
    expect(errRes.warnings).toEqual([
      expect.stringContaining('no OptionSource is registered'),
      expect.stringContaining('string failure'),
      expect.stringContaining('resolver threw an error'),
    ]);

    // 3. Key cap warning (maxKeysPerGroup)
    const manyRows = Array.from({ length: 5 }, (_, idx) => ({
      sales_owner_id: `U${idx}`,
    }));
    const cappedResolve = vi.fn(async (ids: (string | number)[]) =>
      ids.map(id => ({ value: id, label: `User ${id}` })),
    );
    const engineCap = new ViewEngine({
      resources: [{ definition: def, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: vi.fn(async () => ({ items: [], nextCursor: null })),
        resolve: cappedResolve,
      }),
    });
    const capRes = await resolveGroupLabelsForDefinition(def, manyRows, {
      engine: engineCap,
      maxKeysPerGroup: 2,
    });
    expect(DEFAULT_MAX_RESOLVED_KEYS_PER_GROUP).toBe(50);
    expect(cappedResolve).toHaveBeenCalledWith(['U0', 'U1'], expect.anything());
    expect(capRes.resolvedLabels).toEqual({
      sales_owner_id: { U0: 'User U0', U1: 'User U1' },
    });
    expect(capRes.warnings).toEqual([
      'Label resolution for group "sales_owner_id" was capped at 2 unique keys.',
    ]);

    // 4. Mid-flight abort inside optionSource.resolve stops cleanly
    const abortCtrl = new AbortController();
    const abortingEngine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'users') {
          return {
            search: vi.fn(async () => ({ items: [], nextCursor: null })),
            resolve: vi.fn(async () => {
              abortCtrl.abort();
              throw new Error('aborted');
            }),
          };
        }
        return searchOnlySource;
      },
    });
    const abortRes = await resolveGroupLabelsForDefinition(
      def,
      [{ sales_owner_id: 'AZV', channel_id: 'CH1' }],
      { engine: abortingEngine, signal: abortCtrl.signal },
    );
    expect(abortRes.resolvedLabels).toEqual({});
    expect(abortRes.warnings).toEqual([]);

    // 5. Mid-loop abort after first target finishes
    const abortAfterFirst = new AbortController();
    const secondTargetEngine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'users') {
          return {
            search: vi.fn(async () => ({ items: [], nextCursor: null })),
            resolve: vi.fn(async () => {
              abortAfterFirst.abort();
              return [{ value: 'AZV', label: '张三' }];
            }),
          };
        }
        return searchOnlySource;
      },
    });
    (searchOnlySource.search as ReturnType<typeof vi.fn>).mockClear();
    const afterFirstRes = await resolveGroupLabelsForDefinition(
      def,
      [{ sales_owner_id: 'AZV', channel_id: 'CH1' }],
      { engine: secondTargetEngine, signal: abortAfterFirst.signal },
    );
    expect(afterFirstRes.resolvedLabels).toEqual({
      sales_owner_id: { AZV: '张三' },
    });
    expect(searchOnlySource.search).not.toHaveBeenCalled();

    engine.dispose();
    engineErr.dispose();
    engineCap.dispose();
    abortingEngine.dispose();
    secondTargetEngine.dispose();
  });

  it('shrinks and drops resolvedLabels progressively within budget', () => {
    const bigMap = Object.fromEntries(
      Array.from({ length: 30 }, (_, idx) => [
        `ID_${idx}`,
        `很长的中文显示名称_${idx}_${'甲乙丙丁'.repeat(6)}`,
      ]),
    );
    const smallMap = { A: 'Alpha' };

    // Top-level shrink trims bigMap to 15 entries while keeping smallMap untouched
    const trimmedTop = applyOutputBudget(
      {
        ok: true,
        resolvedLabels: { owner: bigMap, status: smallMap, invalid: 'skip' },
      },
      2200,
      RESOLVED_LABELS_SHRINK_STEPS,
    );
    expect(trimmedTop.outputTruncated).toBe(true);
    expect(
      Object.keys(
        (trimmedTop.resolvedLabels as Record<string, Record<string, string>>)
          .owner,
      ).length,
    ).toBeLessThan(30);

    // Extremely tight budget drops top-level resolvedLabels completely
    const droppedTop = applyOutputBudget(
      { ok: true, resolvedLabels: { owner: bigMap } },
      512,
      RESOLVED_LABELS_SHRINK_STEPS,
    );
    expect(droppedTop.outputTruncated).toBe(true);
    expect(droppedTop.resolvedLabels).toBeUndefined();

    // panelDetail shrink trims and drops panelDetail.resolvedLabels
    const trimmedPanel = applyOutputBudget(
      {
        ok: true,
        panelDetail: { ok: true, resolvedLabels: { owner: bigMap } },
      },
      2200,
      RESOLVED_LABELS_SHRINK_STEPS,
    );
    expect(trimmedPanel.outputTruncated).toBe(true);
    expect(
      Object.keys(
        (
          (trimmedPanel.panelDetail as ToolJsonObject).resolvedLabels as Record<
            string,
            Record<string, string>
          >
        ).owner,
      ).length,
    ).toBeLessThan(30);

    const droppedPanel = applyOutputBudget(
      {
        ok: true,
        panelDetail: { ok: true, resolvedLabels: { owner: bigMap } },
      },
      512,
      RESOLVED_LABELS_SHRINK_STEPS,
    );
    expect(droppedPanel.outputTruncated).toBe(true);
    expect(
      (droppedPanel.panelDetail as ToolJsonObject).resolvedLabels,
    ).toBeUndefined();

    // No-op when panelDetail is absent or non-object
    expect(
      RESOLVED_LABELS_SHRINK_STEPS.map(step => step({ ok: true })),
    ).toEqual([null, null, null, null]);
  });
});

describe('view_explore(open_ad_hoc) and view_inspect resolveLabels integration', () => {
  it('supports resolveLabels on view_explore(open_ad_hoc) headless and workbench modes without breaking defaults', async () => {
    const def = makeCrmOrdersDef();
    const resolveSpy = vi.fn(async (ids: (string | number)[]) => {
      const names: Record<string, string> = { AZV: '张三', '1ZD': '李四' };
      return ids
        .filter(id => names[String(id)] !== undefined)
        .map(id => ({ value: id, label: names[String(id)] }));
    });
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: vi.fn(async () => ({ items: [], nextCursor: null })),
        resolve: resolveSpy,
      }),
      text: key => (key === 'status.new' ? '新建' : undefined),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const explore = tools.find(t => t.name === 'view_explore')!;

    // Verify JSON Schema exposes resolveLabels clearly
    const props = (
      explore.parameters as {
        properties: Record<
          string,
          {
            description?: string;
            properties?: Record<string, { description?: string }>;
          }
        >;
      }
    ).properties;
    expect(props.resolveLabels?.description).toContain('resolvedLabels');
    expect(props.adHoc.properties?.resolveLabels?.description).toContain(
      'resolvedLabels',
    );

    const adHocAnalysisConfig = {
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'sales_owner_id',
          alias: 'owner',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'status',
          alias: 'st',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          alias: 'total',
        },
      ],
    };

    // 1. Default (omitted resolveLabels) -> no resolvedLabels returned
    const defaultRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: adHocAnalysisConfig,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defaultRes.ok).toBe(true);
    expect(defaultRes.resolvedLabels).toBeUndefined();

    // 2. adHoc.resolveLabels: true -> resolves remote and static labels in 1 step
    resolveSpy.mockClear();
    const adHocResolved = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          resolveLabels: true,
          config: adHocAnalysisConfig,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocResolved.ok).toBe(true);
    expect(adHocResolved.rowCount).toBe(2);
    expect(adHocResolved.resolvedLabels).toEqual({
      owner: { AZV: '张三', '1ZD': '李四' },
      st: { NEW: '新建', PAID: 'Paid' },
    });
    expect(adHocResolved.warnings).toBeUndefined();

    // 3. Top-level resolveLabels: true also works
    resolveSpy.mockClear();
    const topResolved = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        resolveLabels: true,
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: adHocAnalysisConfig,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(topResolved.ok).toBe(true);
    expect(topResolved.resolvedLabels).toEqual({
      owner: { AZV: '张三', '1ZD': '李四' },
      st: { NEW: '新建', PAID: 'Paid' },
    });

    // 4. Remote failure attaches non-fatal warning while returning query result
    const failingDef = makeCrmOrdersDef({
      id: 'orders-fail',
      source: 'orders-fail',
    });
    const failingEngine = new ViewEngine({
      resources: [{ definition: failingDef, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: vi.fn(async () => ({ items: [], nextCursor: null })),
        resolve: vi.fn(async () => {
          throw new Error('CRM user lookup timeout');
        }),
      }),
    });
    const failingRegistry = createViewToolRegistry();
    failingRegistry.setHostContext({ engine: failingEngine });
    const failingExplore = createViewEngineTools({
      registry: failingRegistry,
      profile: 'analyst',
    }).find(t => t.name === 'view_explore')!;
    const warnRes = (await failingExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders-fail',
        resolveLabels: true,
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'sales_owner_id',
                alias: 'owner',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(warnRes.ok).toBe(true);
    expect(warnRes.rowCount).toBe(2);
    expect(warnRes.resolvedLabels).toBeUndefined();
    expect(warnRes.warnings).toEqual([
      expect.stringContaining('CRM user lookup timeout'),
    ]);
    failingEngine.dispose();

    // 5. showInWorkbench: true with resolveLabels: true returns guidance warning
    const anaRt = (await engine.open(
      'system:orders:by-owner',
    )) as AnalysisViewRuntime;
    const followSpy = vi.fn();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'wb-ana',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        follow: followSpy,
      },
    });
    const wbRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        resolveLabels: true,
        adHoc: {
          kind: 'analysis',
          showInWorkbench: true,
          config: adHocAnalysisConfig,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(wbRes.ok).toBe(true);
    expect(wbRes.displayedInWorkbench).toBe(true);
    expect(wbRes.warnings).toEqual([
      expect.stringContaining('view_inspect(resolveLabels: true)'),
    ]);

    // 6. kind: 'record' with resolveLabels: true is a safe no-op
    const recRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        resolveLabels: true,
        adHoc: {
          kind: 'record',
          showInWorkbench: false,
          config: {},
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(recRes.ok).toBe(true);
    expect(recRes.resolvedLabels).toBeUndefined();

    engine.dispose();
  });

  it('supports resolveLabels on view_inspect for analysis surfaces and dashboard analysis panelId', async () => {
    const def = makeCrmOrdersDef();
    const boardDef = {
      id: 'crm-board',
      title: 'CRM Board',
      kind: 'dashboard' as const,
      views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
    };
    const resolveSpy = vi.fn(async (ids: (string | number)[]) => {
      const names: Record<string, string> = { AZV: '张三', '1ZD': '李四' };
      return ids
        .filter(id => names[String(id)] !== undefined)
        .map(id => ({ value: id, label: names[String(id)] }));
    });
    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource(CRM_ROWS) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: vi.fn(async () => ({ items: [], nextCursor: null })),
        resolve: resolveSpy,
      }),
      text: key => (key === 'status.new' ? '新建' : undefined),
    });

    const anaRt = (await engine.open(
      'system:orders:by-owner',
    )) as AnalysisViewRuntime;
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-crm',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const inspect = tools.find(t => t.name === 'view_inspect')!;
    const query = tools.find(t => t.name === 'view_query')!;

    // Verify JSON Schema exposes resolveLabels
    const inspectProps = (
      inspect.parameters as {
        properties: Record<string, { description?: string }>;
      }
    ).properties;
    expect(inspectProps.resolveLabels?.description).toContain('resolvedLabels');

    // Unexecuted analysis runtime (no result rows yet): resolveLabels: true is a safe no-op
    const emptyRt = engine.create('orders', {
      title: 'Empty',
      audience: 'personal',
      config: def.views![1].config,
    }) as AnalysisViewRuntime;
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-empty',
      surfaceRole: 'embed',
      engine,
      runtime: emptyRt,
    });
    const emptyInspect = (await inspect.execute(
      { targetId: 'ana-empty', resolveLabels: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyInspect.ok).toBe(true);
    expect(emptyInspect.resolvedLabels).toBeUndefined();

    // Run analysis query on ana-crm
    await query.execute({ targetId: 'ana-crm', refresh: true }, callCtx());

    // Default (omitted resolveLabels) -> no resolvedLabels key
    resolveSpy.mockClear();
    const defaultInspect = (await inspect.execute(
      { targetId: 'ana-crm' },
      callCtx(),
    )) as ToolJsonObject;
    expect(defaultInspect.ok).toBe(true);
    expect(defaultInspect.resolvedLabels).toBeUndefined();
    expect(resolveSpy).not.toHaveBeenCalled();

    // resolveLabels: true on analysis surface
    const resolvedInspect = (await inspect.execute(
      { targetId: 'ana-crm', resolveLabels: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(resolvedInspect.ok).toBe(true);
    expect(resolvedInspect.resolvedLabels).toEqual({
      owner: { AZV: '张三', '1ZD': '李四' },
      st: { NEW: '新建', PAID: 'Paid' },
    });

    // resolveLabels: true with include: ['insights'] (omitting 'data') still resolves labels
    const insightsOnlyInspect = (await inspect.execute(
      {
        targetId: 'ana-crm',
        include: ['insights'],
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(insightsOnlyInspect.ok).toBe(true);
    expect(insightsOnlyInspect.resolvedLabels).toEqual({
      owner: { AZV: '张三', '1ZD': '李四' },
      st: { NEW: '新建', PAID: 'Paid' },
    });

    // When remote resolver fails during view_inspect on an uncached remote, appends warning alongside rowLimit warning
    const failInspectEngine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(CRM_ROWS) }],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: vi.fn(async () => ({ items: [], nextCursor: null })),
        resolve: vi.fn(async () => {
          throw new Error('users lookup failed');
        }),
      }),
    });
    const failAnaRt = (await failInspectEngine.open(
      'system:orders:by-owner',
    )) as AnalysisViewRuntime;
    const failReg = createViewToolRegistry();
    failReg.registerSurface({
      kind: 'analysis',
      targetId: 'ana-fail',
      surfaceRole: 'workbench',
      engine: failInspectEngine,
      runtime: failAnaRt,
    });
    const failTools = createViewEngineTools({
      registry: failReg,
      profile: 'readonly',
    });
    const failQueryTool = failTools.find(t => t.name === 'view_query')!;
    const failInspectTool = failTools.find(t => t.name === 'view_inspect')!;
    await failQueryTool.execute(
      { targetId: 'ana-fail', refresh: true },
      callCtx(),
    );
    const failedInspect = (await failInspectTool.execute(
      { targetId: 'ana-fail', resolveLabels: true, rowLimit: 1 },
      callCtx(),
    )) as ToolJsonObject;
    expect(failedInspect.ok).toBe(true);
    expect(failedInspect.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('rowLimit'),
        expect.stringContaining('users lookup failed'),
      ]),
    );
    failInspectEngine.dispose();

    // Dashboard panelId pointing to analysis panel resolves labels on panelDetail
    const boardRt = await engine.open('system:crm-board:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const analysisPanelId = boardRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:by-owner',
      title: 'By Owner Panel',
    })!;
    const recordPanelId = boardRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'All Orders Panel',
    })!;
    const firstTabId = boardRt.getSnapshot().draft.tabs[0]?.id ?? null;
    boardRt.showTab(firstTabId);
    for (
      let i = 0;
      i < 40 &&
      (boardRt.panelRuntime(analysisPanelId)?.getSnapshot().query.status !==
        'success' ||
        boardRt.panelRuntime(recordPanelId)?.getSnapshot().query.status !==
          'success');
      i += 1
    ) {
      await new Promise(resolve => setTimeout(resolve, 10));
    }

    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-crm',
      surfaceRole: 'workbench',
      engine,
      runtime: boardRt,
    });

    resolveSpy.mockClear();
    const dashPanelInspect = (await inspect.execute(
      {
        targetId: 'dash-crm',
        panelId: analysisPanelId,
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashPanelInspect.ok).toBe(true);
    expect(
      (dashPanelInspect.panelDetail as ToolJsonObject).resolvedLabels,
    ).toEqual({
      owner: { AZV: '张三', '1ZD': '李四' },
      st: { NEW: '新建', PAID: 'Paid' },
    });

    // Dashboard panelId pointing to record panel with resolveLabels: true is a safe no-op
    resolveSpy.mockClear();
    const dashRecInspect = (await inspect.execute(
      {
        targetId: 'dash-crm',
        panelId: recordPanelId,
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRecInspect.ok).toBe(true);
    expect(
      (dashRecInspect.panelDetail as ToolJsonObject).resolvedLabels,
    ).toBeUndefined();
    expect(resolveSpy).not.toHaveBeenCalled();

    // Analysis surface with no resolvable fields returns unchanged output
    const plainDef = ordersDefinition({
      id: 'plain-orders',
      source: 'plain-orders',
      views: [
        {
          id: 'by-wh',
          title: 'By WH',
          config: analysisConfig({
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'warehouse',
                alias: 'wh',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          }),
        },
      ],
    });
    const plainEngine = new ViewEngine({
      resources: [
        {
          definition: plainDef,
          source: memorySource([{ id: 'p1', warehouse: 'CN', amount: 10 }]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const plainRt = (await plainEngine.open(
      'system:plain-orders:by-wh',
    )) as AnalysisViewRuntime;
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-plain',
      surfaceRole: 'embed',
      engine: plainEngine,
      runtime: plainRt,
    });
    await query.execute({ targetId: 'ana-plain', refresh: true }, callCtx());
    const plainInspect = (await inspect.execute(
      { targetId: 'ana-plain', resolveLabels: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(plainInspect.ok).toBe(true);
    expect(plainInspect.resolvedLabels).toBeUndefined();

    engine.dispose();
    plainEngine.dispose();
  });
});
