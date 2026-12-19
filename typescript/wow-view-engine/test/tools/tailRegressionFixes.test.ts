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
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  DateDiffUnit,
  DerivedExpressionType,
  FilterOperator,
  WindowFunction,
  type ToolCallContext,
  type ToolJsonObject,
  type ToolJsonValue,
  type ToolSchemaObject,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import { isBlankDuration } from '../../src/filter/kinds/duration.js';
import {
  MemoryViewStore,
  text,
  ViewEngine,
  type DataViewDefinition,
} from '../../src/index.js';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
} from '../../src/runtime/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormFieldDescriptor,
  type FormSnapshot,
  type FormToolHandle,
} from '../../src/tools/index.js';
import { waitForRuntimeQuery } from '../../src/tools/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return { signal: new AbortController().signal, ...extra };
}

function makeRichDefinition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'ID', kind: 'string', sortable: true },
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      {
        name: 'status',
        label: 'Status',
        kind: 'enum',
        options: [
          { value: 'PROCESSING', label: 'Processing' },
          { value: 'COMPLETED', label: text('status.completed') },
        ],
      },
      {
        name: 'tags',
        label: 'Tags',
        kind: 'array',
        options: [
          { value: 'PROCESSING', label: 'Processing' },
          { value: 'COMPLETED', label: text('status.completed') },
        ],
      },
      { name: 'expedited', label: 'Expedited', kind: 'boolean' },
      {
        name: 'vip',
        label: 'VIP',
        kind: 'boolean',
        options: [
          { value: 'true', label: text('vip.yes') },
          { value: 'false', label: text('vip.no') },
        ],
      },
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      { name: 'note', label: 'Note', kind: 'string' },
      { name: 'meta', label: 'Meta', kind: 'string' },
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      { name: 'paidAt', label: 'Paid At', kind: 'datetime' },
      { name: 'shippedAt', label: 'Shipped At', kind: 'datetime' },
      {
        name: 'phone',
        label: 'Phone',
        kind: 'string',
        sortable: true,
        sensitivity: { level: 'confidential', comparable: false },
      },
      {
        name: 'secretScore',
        label: 'Secret Score',
        kind: 'number',
        sensitivity: { level: 'confidential', comparable: false },
      },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          {
            name: 'buyerEmail',
            label: 'Buyer Email',
            kind: 'string',
            sensitivity: { level: 'pii', comparable: false },
          },
        ],
      },
    ],
    analysis: {
      count: true,
      expressions: true,
      having: true,
      windows: [WindowFunction.TOTAL, WindowFunction.RANK],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
            {
              field: 'buyerEmail',
              groups: [AggregationGroupType.TERMS],
              functions: [],
              any: true,
            },
          ],
        },
      ],
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          firstLast: true,
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          firstLast: true,
        },
        {
          field: 'expedited',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'phone',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          firstLast: true,
        },
        {
          field: 'secretScore',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'createdAt',
          groups: [],
          functions: [],
        },
      ],
    },
    views: [
      {
        id: 'all',
        title: 'All Orders',
        config: recordConfig({
          table: {
            columns: [
              { field: 'id' },
              { field: 'status' },
              { field: 'tags' },
              { field: 'expedited' },
              { field: 'vip' },
              { field: 'amount' },
              { field: 'note' },
              { field: 'meta' },
              { field: 'phone' },
            ],
          },
        }),
      },
      {
        id: 'by-status',
        title: 'By Status',
        config: analysisConfig({
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'status',
              alias: 'g0',
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'm0' }],
          sort: [],
          chart: {
            type: 'bar',
            cartesian: { x: 'g0', series: [{ metric: 'm0' }] },
          },
        }),
      },
    ],
  });
}

describe('#9667 #1: isBlankDuration rejects non-empty malformed objects and emits self-correcting hint', () => {
  it('treats only empty scalars and explicit from:"" duration drafts as blank', () => {
    // Legitimate UI blank / unfinished rows stay blank
    expect(isBlankDuration(null)).toBe(true);
    expect(isBlankDuration(undefined)).toBe(true);
    expect(isBlankDuration('')).toBe(true);
    expect(isBlankDuration({ from: '' })).toBe(true);
    expect(
      isBlankDuration({ from: '', comparison: ComparisonOperator.GT }),
    ).toBe(true);
    expect(
      isBlankDuration({
        from: '',
        comparison: ComparisonOperator.GT,
        value: 0,
        unit: DateDiffUnit.HOUR,
      }),
    ).toBe(true);

    // Malformed / non-blank duration values must NOT be treated as blank
    expect(isBlankDuration({ amount: 30, unit: 'day' })).toBe(false);
    expect(isBlankDuration({ type: 'relative', amount: 30, unit: 'day' })).toBe(
      false,
    );
    expect(
      isBlankDuration({
        comparison: ComparisonOperator.GT,
        value: 48,
        unit: DateDiffUnit.HOUR,
      }),
    ).toBe(false);
    expect(isBlankDuration({ from: '', amount: 30 })).toBe(false);
    expect(isBlankDuration({})).toBe(false);
    expect(isBlankDuration({ from: null })).toBe(false);
    expect(isBlankDuration('last 30 days')).toBe(false);
    expect(isBlankDuration(42)).toBe(false);
    expect(isBlankDuration([])).toBe(false);
  });

  it('fails view_query and open_ad_hoc with filter.value.expected-duration and hint for malformed expression filters', async () => {
    const def = makeRichDefinition();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              status: 'PROCESSING',
              createdAt: 1_700_000_000_000,
              paidAt: 1_700_000_000_000,
              shippedAt: 1_700_200_000_000,
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-dur',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });
    const tools = createViewEngineTools({ registry });
    const viewQuery = tools.find(t => t.name === 'view_query')!;
    const viewExplore = tools.find(t => t.name === 'view_explore')!;

    // Repro from #9667 #1: LLM passes { amount: 30, unit: 'day' } under expression operator
    const badRes = (await viewQuery.execute(
      {
        targetId: 'rec-dur',
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            {
              field: 'createdAt',
              operator: FilterOperator.EXPRESSION,
              value: { amount: 30, unit: 'day' },
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(badRes.ok).toBe(false);
    expect(badRes.code).toBe('validation_failed');
    const issues = badRes.issues as { code: string; hint?: string }[];
    expect(issues.some(i => i.code === 'filter.value.expected-duration')).toBe(
      true,
    );
    const durIssue = issues.find(
      i => i.code === 'filter.value.expected-duration',
    )!;
    expect(durIssue.hint).toContain('DurationFilterValue');
    expect(durIssue.hint).toContain('DateTimeFilterValue');
    expect(durIssue.hint).toContain('"from": "<timeField>"');

    // Also verified on open_ad_hoc
    const badAdHoc = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'record',
          showInWorkbench: false,
          config: {
            kind: 'record',
            filter: {
              op: FilterOperator.AND,
              children: [
                {
                  field: 'createdAt',
                  operator: FilterOperator.EXPRESSION,
                  value: { amount: 30, unit: 'day' },
                },
              ],
            },
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badAdHoc.ok).toBe(false);
    expect(badAdHoc.code).toBe('validation_failed');
    expect(
      (badAdHoc.issues as { code: string; hint?: string }[])[0].hint,
    ).toContain('DurationFilterValue');

    // Valid DurationFilterValue succeeds
    const goodRes = (await viewQuery.execute(
      {
        targetId: 'rec-dur',
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            {
              field: 'shippedAt',
              operator: FilterOperator.EXPRESSION,
              value: {
                from: 'paidAt',
                comparison: ComparisonOperator.GT,
                value: 24,
                unit: DateDiffUnit.HOUR,
              },
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(goodRes.ok).toBe(true);
    expect(goodRes.filterConditionCount).toBe(1);

    engine.dispose();
  });
});

describe('#9667 #2: view_query forwards forceDiscardDirty and emits query/scope warnings', () => {
  it('exposes forceDiscardDirty in schema, adds dirty hint, forwards option, and surfaces queryStatus/refusedScopeFilter warnings', async () => {
    const def = makeRichDefinition();
    const failOnApply = { shouldFail: false };
    const baseSource = memorySource([
      { id: 'o1', status: 'PROCESSING', amount: 10 },
    ]);
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: {
            ...baseSource,
            paged: (q, opts) =>
              failOnApply.shouldFail
                ? Promise.reject(new Error('backend exploded'))
                : baseSource.paged(q, opts),
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const switchView = vi
      .fn()
      .mockImplementation(
        async (
          instanceId: string,
          opts?: { readonly forceDiscardDirty?: boolean },
        ) => {
          if (!opts?.forceDiscardDirty) {
            return {
              ok: false as const,
              blockedBy: 'dirty' as const,
              message: 'Unsaved draft changes.',
            };
          }
          return {
            ok: true as const,
            instanceId,
            title: 'Switched View',
          };
        },
      );

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-qv-force',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      switchView,
    });
    const tools = createViewEngineTools({ registry });
    const viewQuery = tools.find(t => t.name === 'view_query')!;

    // Schema exposes forceDiscardDirty
    const schema = viewQuery.parameters as ToolSchemaObject;
    const schemaProps = schema.properties as Record<string, ToolSchemaObject>;
    expect(schemaProps.forceDiscardDirty).toMatchObject({
      type: 'boolean',
    });

    // Default forceDiscardDirty: false -> blocked_dirty with explicit 1-step hint
    const blocked = (await viewQuery.execute(
      { targetId: 'rec-qv-force', presetId: 'system:orders:by-status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(blocked.ok).toBe(false);
    expect(blocked.code).toBe('blocked_dirty');
    expect(blocked.hint).toBe(
      'Pass forceDiscardDirty: true to switch views and discard unsaved draft changes.',
    );
    expect(switchView).toHaveBeenCalledWith('system:orders:by-status', {
      forceDiscardDirty: false,
    });

    // Explicit forceDiscardDirty: true -> succeeds
    const forced = (await viewQuery.execute(
      {
        targetId: 'rec-qv-force',
        presetId: 'system:orders:by-status',
        forceDiscardDirty: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(forced.ok).toBe(true);
    expect(forced.switchedTo).toBe('system:orders:by-status');
    expect(switchView).toHaveBeenLastCalledWith('system:orders:by-status', {
      forceDiscardDirty: true,
    });

    // Trigger refusedScopeFilter + query error -> warnings emitted
    rt.setScopeFilter({
      op: FilterOperator.AND,
      children: [
        {
          field: 'nonExistentField',
          operator: FilterOperator.EQ,
          value: 'x',
        },
      ],
    });
    failOnApply.shouldFail = true;
    const withWarnings = (await viewQuery.execute(
      { targetId: 'rec-qv-force', refresh: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(withWarnings.ok).toBe(true);
    expect(withWarnings.queryStatus).toBe('error');
    const warnings = withWarnings.warnings as string[];
    expect(warnings.some(w => w.includes('status "error"'))).toBe(true);
    expect(warnings.some(w => w.includes('Host scopeFilter was refused'))).toBe(
      true,
    );

    engine.dispose();
  });
});

describe('#9667 #4 & #9663 #3b & #9664 #4b: export_csv localization, analysis alias redaction, and open_ad_hoc kind mismatch', () => {
  it('formats enum labels, array enums, localized booleans, and custom boolean options in record & analysis CSV', async () => {
    const def = makeRichDefinition();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              status: 'PROCESSING',
              tags: ['PROCESSING', 'COMPLETED', 'LEGACY_CODE'],
              expedited: true,
              vip: true,
              amount: 100,
              note: text('note.priority'),
              meta: ['raw1', 'raw2'],
              phone: '13800138000',
            },
            {
              id: 'o2',
              status: 'COMPLETED',
              tags: ['UNKNOWN_ONLY'],
              expedited: false,
              vip: false,
              amount: 200,
              note: null,
              meta: { k: 1 },
              phone: '13900139000',
            },
            {
              id: 'o3',
              status: 'UNLISTED_STATUS',
              tags: null,
              expedited: null,
              vip: null,
              amount: 300,
              note: 'plain',
              meta: null,
              phone: null,
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    await waitForRuntimeQuery(rt, () => rt.apply(), callCtx());

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-csv-i18n',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      textWords: {
        'status.completed': '已完成',
        'vip.yes': '尊享客户',
        'vip.no': '普通客户',
        'note.priority': '加急',
        'label.boolean.true': '是',
        'label.boolean.false': '否',
      },
    });
    const tools = createViewEngineTools({ registry });
    const explore = tools.find(t => t.name === 'view_explore')!;

    const recCsv = (await explore.execute(
      {
        targetId: 'rec-csv-i18n',
        action: 'export_csv',
        export: { previewLines: 10 },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(recCsv.ok).toBe(true);
    const preview = recCsv.preview as string[];
    const body = preview.slice(1).join('\n');
    expect(body).toContain('Processing');
    expect(body).toContain('已完成');
    expect(body).toContain('UNLISTED_STATUS');
    expect(body).toContain('"Processing, 已完成, LEGACY_CODE"');
    expect(body).toContain('是');
    expect(body).toContain('否');
    expect(body).toContain('尊享客户');
    expect(body).toContain('普通客户');
    expect(body).toContain('加急');
    expect(body).toContain('[REDACTED]');
    expect(body).not.toContain('13800138000');
    expect(body).not.toContain(',true,');
    expect(body).not.toContain(',false,');

    // Headless English default fallback for booleans (no label.boolean.* in textWords) -> Yes / No
    const registryEn = createViewToolRegistry();
    registryEn.registerSurface({
      kind: 'record',
      targetId: 'rec-csv-en',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });
    const exploreEn = createViewEngineTools({ registry: registryEn }).find(
      t => t.name === 'view_explore',
    )!;
    const enCsv = (await exploreEn.execute(
      {
        targetId: 'rec-csv-en',
        action: 'export_csv',
        export: { previewLines: 10 },
      },
      callCtx(),
    )) as ToolJsonObject;
    const enBody = (enCsv.preview as string[]).slice(1).join('\n');
    expect(enBody).toContain(',Yes,');
    expect(enBody).toContain(',No,');

    // Analysis CSV formats grouped enum alias (g0) and ANY boolean metric alias (m1)
    const anaRt = (await engine.open(
      'system:orders:by-status',
    )) as AnalysisViewRuntime;
    anaRt.edit({
      ...anaRt.getSnapshot().draft,
      metrics: [
        { type: AggregationMetricType.COUNT, alias: 'm0' },
        {
          type: AggregationMetricType.ANY,
          field: 'expedited',
          alias: 'm_flag',
        },
      ],
    });
    expect(anaRt.getSnapshot().issues).toEqual([]);
    await waitForRuntimeQuery(anaRt, () => anaRt.apply(), callCtx());
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-csv-i18n',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
      textWords: {
        'status.completed': '已完成',
        'label.boolean.true': '是',
        'label.boolean.false': '否',
      },
    });
    const anaCsv = (await explore.execute(
      {
        targetId: 'ana-csv-i18n',
        action: 'export_csv',
        export: { previewLines: 10 },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaCsv.ok).toBe(true);
    const anaBody = (anaCsv.preview as string[]).slice(1).join('\n');
    expect(anaBody).toContain('Processing');
    expect(anaBody).toContain('已完成');
    expect(anaBody).toContain('是');
    expect(anaBody).toContain('否');

    engine.dispose();
  });

  it('redacts aliased sensitive group, metric, expression, orderBy, element, and derived columns in analysis CSV export', async () => {
    const def = makeRichDefinition();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'WH-1',
              status: 'PROCESSING',
              phone: '13800138000',
              secretScore: 99,
              amount: 50,
              createdAt: 1_700_000_000_000,
              items: [{ sku: 'SKU-1', buyerEmail: 'alice@secret.test' }],
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });

    // 1. Sensitive group alias + sensitive ANY/FIRST(orderBy)/NUMERIC/DERIVED(binary + window) aliases
    const anaRt = (await engine.open(
      'system:orders:by-status',
    )) as AnalysisViewRuntime;
    anaRt.edit({
      ...anaRt.getSnapshot().draft,
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'phone',
          alias: 'g_alias',
        },
      ],
      metrics: [
        { type: AggregationMetricType.ANY, field: 'phone', alias: 'm_any' },
        {
          type: AggregationMetricType.FIRST,
          field: 'warehouse',
          orderBy: 'phone',
          alias: 'm_edge_ord',
        },
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'secretScore',
          },
          alias: 'm_num',
        },
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          alias: 'm_safe',
        },
        {
          type: AggregationMetricType.DERIVED,
          alias: 'm_derived_bin',
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.ADD,
            left: { type: DerivedExpressionType.METRIC_REF, metric: 'm_num' },
            right: { type: DerivedExpressionType.CONSTANT, value: 1 },
          },
        },
        {
          type: AggregationMetricType.DERIVED,
          alias: 'm_derived_ref',
          expression: {
            type: DerivedExpressionType.METRIC_REF,
            metric: 'm_derived_bin',
          },
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'g_alias', series: [{ metric: 'm_safe' }] },
      },
    });
    expect(anaRt.getSnapshot().issues).toEqual([]);
    await waitForRuntimeQuery(anaRt, () => anaRt.apply(), callCtx());

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-redact',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
    });
    const explore = createViewEngineTools({ registry }).find(
      t => t.name === 'view_explore',
    )!;
    const csvRes = (await explore.execute(
      {
        targetId: 'ana-redact',
        action: 'export_csv',
        export: { previewLines: 10 },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(csvRes.ok).toBe(true);
    const body = (csvRes.preview as string[]).slice(1).join('\n');
    expect(body).not.toContain('13800138000');
    expect(body).not.toContain('99');
    expect(body).not.toContain('100');
    expect(body).toContain('50');
    expect(body).toContain('[REDACTED]');

    // 2. Element-scoped sensitive field aliased under g_el
    const elRt = (await engine.open(
      'system:orders:by-status',
    )) as AnalysisViewRuntime;
    elRt.edit({
      ...elRt.getSnapshot().draft,
      elements: [{ path: 'items' }],
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'items.buyerEmail',
          alias: 'g_el',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'm_cnt' }],
      chart: {
        type: 'bar',
        cartesian: { x: 'g_el', series: [{ metric: 'm_cnt' }] },
      },
    });
    await waitForRuntimeQuery(elRt, () => elRt.apply(), callCtx());
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-el-redact',
      surfaceRole: 'workbench',
      engine,
      runtime: elRt,
    });
    const elCsv = (await explore.execute(
      {
        targetId: 'ana-el-redact',
        action: 'export_csv',
        export: { previewLines: 10 },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(elCsv.ok).toBe(true);
    const elBody = (elCsv.preview as string[]).slice(1).join('\n');
    expect(elBody).not.toContain('alice@secret.test');
    expect(elBody).toContain('[REDACTED]');

    engine.dispose();
  });

  it('rejects mismatched adHoc.kind vs adHoc.config.kind and invalid adHoc.kind in open_ad_hoc with self-correcting hint', async () => {
    const def = makeRichDefinition();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const explore = createViewEngineTools({ registry }).find(
      t => t.name === 'view_explore',
    )!;

    const mismatch = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'record',
          config: {
            kind: 'analysis',
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'c' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(mismatch.ok).toBe(false);
    expect(mismatch.code).toBe('invalid_arguments');
    expect(mismatch.adHocKind).toBe('record');
    expect(mismatch.configKind).toBe('analysis');
    expect(String(mismatch.hint)).toContain('record');
    expect(String(mismatch.hint)).toContain('analysis');

    const invalidKind = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'dashboard',
          config: { kind: 'record' },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(invalidKind.ok).toBe(false);
    expect(invalidKind.code).toBe('invalid_arguments');
    expect(String(invalidKind.hint)).toContain('"record" or "analysis"');

    engine.dispose();
  });
});

describe('#9664 #3 & #5: form_prefill label filtering & null enum clear, form_inspect canSubmit alignment, and maxOutputBytes forwarding', () => {
  function makeFormHandle(overrides: {
    fields?: readonly FormFieldDescriptor[];
    snapshot?: Partial<FormSnapshot>;
    onPrefill?: (patch: {
      readonly values: Record<string, unknown>;
      readonly labels?: Record<string, string | readonly string[]>;
    }) => void;
    submitData?: ToolJsonValue;
  }): FormToolHandle {
    const fields: readonly FormFieldDescriptor[] = overrides.fields ?? [
      {
        path: 'customerId',
        label: 'Customer',
        type: 'reference',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
      {
        path: 'optionalStatus',
        label: 'Optional Status',
        type: 'enum',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
        options: [
          { value: 'A', label: 'A' },
          { value: 'B', label: 'B' },
        ],
      },
      {
        path: 'requiredStatus',
        label: 'Required Status',
        type: 'enum',
        required: true,
        visible: true,
        readOnly: false,
        disabled: false,
        options: Array.from({ length: 18 }, (_, i) => ({
          value: `OPT_${i}`,
          label: `Option ${i}`,
        })),
      },
      {
        path: 'optionalMulti',
        label: 'Optional Multi',
        type: 'multi_enum',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
        options: [
          { value: 'X', label: 'X' },
          { value: 'Y', label: 'Y' },
        ],
      },
      {
        path: 'dirtyRef',
        label: 'Dirty Ref',
        type: 'reference',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
      {
        path: 'apiSecret',
        label: 'API Secret',
        type: 'secret',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
        sensitive: true,
      },
    ];
    let values: Record<string, unknown> = {
      optionalStatus: 'A',
      optionalMulti: ['X'],
      dirtyRef: 'old-ref',
    };
    const snap: FormSnapshot = {
      formId: 'f-tail',
      sessionId: 'sess-1',
      title: 'Order Form',
      mode: 'create',
      risk: 'safe',
      readOnly: false,
      submitting: false,
      dirty: false,
      dirtyFields: ['dirtyRef'],
      valid: true,
      fields,
      values,
      fieldErrors: {},
      formErrors: [],
      submitBlockedReason: null,
      ...overrides.snapshot,
    };
    return {
      formId: snap.formId,
      isOpen: () => true,
      snapshot: () => ({ ...snap, values }),
      validate: () => Promise.resolve([]),
      prefill: patch => {
        overrides.onPrefill?.(patch);
        values = { ...values, ...patch.values };
        return Promise.resolve({
          applied: Object.entries(patch.values).map(([path, value]) => ({
            path,
            value,
          })),
          skipped: [],
          rejected: [],
          valid: true,
          dirtyFields: [...snap.dirtyFields, ...Object.keys(patch.values)],
          fieldErrors: {},
          formErrors: [],
        });
      },
      submit: () =>
        Promise.resolve({
          ok: true as const,
          commandId: 'cmd-1',
          data: overrides.submitData ?? { ok: true },
        }),
    };
  }

  it('filters args.labels strictly against acceptedValues, allows null to clear optional enum/multi_enum, rejects null on required enum, and emits warnings/hints', async () => {
    const seenPatches: {
      values: Record<string, unknown>;
      labels?: Record<string, string | readonly string[]>;
    }[] = [];
    const handle = makeFormHandle({
      onPrefill: patch => {
        seenPatches.push({
          values: { ...patch.values },
          ...(patch.labels ? { labels: { ...patch.labels } } : {}),
        });
      },
    });
    const registry = createViewToolRegistry();
    registry.registerForm(handle);
    const prefill = createViewEngineTools({ registry }).find(
      t => t.name === 'form_prefill',
    )!;

    // 1. Mixed accepted + rejected + skipped + unmentioned labels
    const res = (await prefill.execute(
      {
        values: {
          customerId: 'cust-1',
          optionalStatus: null,
          optionalMulti: null,
          requiredStatus: null,
          dirtyRef: 'new-ref',
          apiSecret: 'top-secret',
        },
        labels: {
          customerId: 'Acme Corp',
          dirtyRef: 'Should Not Forward Dirty',
          apiSecret: 'Should Not Forward Secret',
          requiredStatus: 'Should Not Forward Invalid',
          unmentionedField: 'Should Not Forward Unmentioned',
        },
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(res.ok).toBe(true);
    expect(
      (res.applied as { path: string }[]).map(entry => entry.path),
    ).toEqual(['customerId', 'optionalStatus', 'optionalMulti']);
    expect(seenPatches).toHaveLength(1);
    expect(seenPatches[0].labels).toEqual({ customerId: 'Acme Corp' });
    expect(seenPatches[0].values).toEqual({
      customerId: 'cust-1',
      optionalStatus: null,
      optionalMulti: null,
    });

    const rejected = res.rejected as {
      path: string;
      reason: string;
      message: string;
    }[];
    const reqRej = rejected.find(r => r.path === 'requiredStatus')!;
    expect(reqRej.reason).toBe('invalid_option');
    expect(reqRej.message).toContain('cannot be cleared with null');
    expect(reqRej.message).toContain('...');
    expect(
      rejected.some(r => r.path === 'apiSecret' && r.reason === 'sensitive'),
    ).toBe(true);

    const warnings = res.warnings as string[];
    expect(warnings.some(w => w.includes('Rejected'))).toBe(true);
    expect(warnings.some(w => w.includes('Skipped'))).toBe(true);
    expect(String(res.hint)).toContain('form_inspect');
    expect(String(res.hint)).toContain('ask the user to change it in the form');

    // 2. When only labels for non-accepted fields are passed alongside an accepted value, labels is omitted
    const res2 = (await prefill.execute(
      {
        values: { customerId: 'cust-2', optionalStatus: 'NOPE' },
        labels: { optionalStatus: 'Dropped Label' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(seenPatches[1].labels).toBeUndefined();
    const optRej = (res2.rejected as { path: string; message: string }[])[0];
    expect(optRej.message).toContain('(or null to clear)');

    // 3. Clean prefill omits warnings & hint
    const clean = (await prefill.execute(
      { values: { customerId: 'cust-3' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(clean.warnings).toBeUndefined();
    expect(clean.hint).toBeUndefined();
  });

  it('aligns form_inspect canSubmit with form_submit for sensitive, readOnly, submitting, manual, invalid, and clean forms', async () => {
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({ registry });
    const inspect = tools.find(t => t.name === 'form_inspect')!;

    // 1. Sensitive field present -> canSubmit: false + submitBlockedReason + hint
    const unreg1 = registry.registerForm(makeFormHandle({}));
    const sensRes = (await inspect.execute({}, callCtx())) as ToolJsonObject;
    const sensForm = sensRes.form as ToolJsonObject;
    expect(sensForm.canSubmit).toBe(false);
    expect(sensForm.submitBlockReasons).toEqual(['sensitive_fields']);
    expect(String(sensForm.submitBlockedReason)).toContain('apiSecret');
    expect(String(sensForm.hint)).toContain('form_submit is blocked');
    unreg1();

    // 2. Multiple block reasons (readOnly, submitting, requiresManualHandling, submitBlockedReason, invalid)
    const cleanField: FormFieldDescriptor = {
      path: 'name',
      label: 'Name',
      type: 'text',
      required: true,
      visible: true,
      readOnly: false,
      disabled: false,
    };
    const unreg2 = registry.registerForm(
      makeFormHandle({
        fields: [cleanField],
        snapshot: {
          readOnly: true,
          submitting: true,
          requiresManualHandling: true,
          submitBlockedReason: 'Locked by workflow',
          valid: false,
          dirtyFields: [],
        },
      }),
    );
    const blockedRes = (await inspect.execute({}, callCtx())) as ToolJsonObject;
    const blockedForm = blockedRes.form as ToolJsonObject;
    expect(blockedForm.canSubmit).toBe(false);
    expect(blockedForm.submitBlockedReason).toBe('Locked by workflow');
    expect(blockedForm.submitBlockReasons).toEqual([
      'read_only',
      'submitting',
      'requires_manual_handling',
      'submit_blocked',
      'validation_errors',
    ]);
    expect(String(blockedForm.hint)).toContain('read-only');
    expect(String(blockedForm.hint)).toContain('manual operator handling');
    expect(String(blockedForm.hint)).toContain('in-flight submission');
    expect(String(blockedForm.hint)).toContain('fieldErrors/formErrors');
    unreg2();

    // 3. Clean submittable form -> canSubmit: true, no block reasons or hint
    const unreg3 = registry.registerForm(
      makeFormHandle({
        fields: [cleanField],
        snapshot: { dirtyFields: [] },
      }),
    );
    const okRes = (await inspect.execute({}, callCtx())) as ToolJsonObject;
    const okForm = okRes.form as ToolJsonObject;
    expect(okForm.canSubmit).toBe(true);
    expect(okForm.submitBlockedReason).toBeNull();
    expect(okForm.submitBlockReasons).toBeUndefined();
    expect(okForm.hint).toBeUndefined();
    unreg3();
  });

  it('forwards maxOutputBytes from createViewEngineTools to field_lookup_values, form_inspect, and form_submit', async () => {
    const bigOptions = Array.from({ length: 40 }, (_, idx) => ({
      value: `VAL_${idx}`,
      label: `Long Option Description Number ${idx} ${'x'.repeat(40)}`,
    }));
    const bigFields: FormFieldDescriptor[] = Array.from(
      { length: 25 },
      (_, idx) => ({
        path: `field_${idx}`,
        label: `Field Label ${idx} ${'y'.repeat(30)}`,
        type: 'enum',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
        options: idx === 0 ? bigOptions : undefined,
      }),
    );
    const handle = makeFormHandle({
      fields: bigFields,
      snapshot: { dirtyFields: [] },
      submitData: { payload: 'z'.repeat(2000) },
    });
    const registry = createViewToolRegistry();
    registry.registerForm(handle);
    const tools = createViewEngineTools({
      registry,
      maxOutputBytes: 600,
      submitPolicy: { enabled: true, allowedFormIds: ['f-tail'] },
    });
    const lookup = tools.find(t => t.name === 'field_lookup_values')!;
    const inspect = tools.find(t => t.name === 'form_inspect')!;
    const submit = tools.find(t => t.name === 'form_submit')!;

    const lookupRes = (await lookup.execute(
      { source: 'form', field: 'field_0', query: '' },
      callCtx(),
    )) as ToolJsonObject;
    expect(lookupRes.ok).toBe(true);
    expect(lookupRes.outputTruncated).toBe(true);

    const inspectRes = (await inspect.execute({}, callCtx())) as ToolJsonObject;
    expect(inspectRes.ok).toBe(true);
    expect(inspectRes.outputTruncated).toBe(true);

    // form_submit also respects forwarded maxOutputBytes
    submit.confirmation?.({}, callCtx({ callId: 'sub-budget' }));
    const submitRes = (await submit.execute(
      {},
      callCtx({ callId: 'sub-budget', confirmedAt: Date.now() + 1 }),
    )) as ToolJsonObject;
    expect(submitRes.ok).toBe(true);
    expect(submitRes.outputTruncated).toBe(true);
    expect(submitRes.data).toBe('[truncated]');
  });
});
