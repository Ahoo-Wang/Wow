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

import { readdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it, vi } from 'vitest';
import {
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type DashboardDefinition,
  type DashboardRuntime,
  type DataViewDefinition,
  type FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import { validateDataConfig } from '@ahoo-wang/wow-view-engine/spi';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { normalizeAdHocConfig } from '../../src/view/normalizeConfig.js';
import { validationIssueHint } from '../../src/view/normalizeDateValue.js';
import {
  normalizeFilterInput,
  normalizeQueryCondition,
} from '../../src/view/normalizeFilter.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(overrides?: Partial<ToolCallContext>): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...overrides,
  };
}

function abortedCtx(): ToolCallContext {
  const ac = new AbortController();
  ac.abort();
  return { signal: ac.signal };
}

describe('wow-view-engine tools self-audit: hints, normalizers, validation, and edge hardening', () => {
  it('maps 100% of config.*, filter.*, record.*, analysis.*, and chart.* issue codes to actionable hints', () => {
    // Read directly from wow-view-engine's English message catalogues under
    // typescript/wow-view-engine (which selects wow-ai-tools in ci-scope.mjs).
    const messagesDir = resolve(
      __dirname,
      '../../../wow-view-engine/src/ui/messages',
    );
    const nonCatalogue = new Set([
      'en.ts',
      'types.ts',
      'wireKey.ts',
      'zh-CN.ts',
    ]);
    const files = readdirSync(messagesDir)
      .filter(file => file.endsWith('.ts') && !nonCatalogue.has(file))
      .sort();
    const rawKeys = new Set<string>();
    for (const file of files) {
      const source = readFileSync(resolve(messagesDir, file), 'utf8');
      for (const [, key] of source.matchAll(/^\s*'([^']+)':/gm)) {
        rawKeys.add(key);
      }
    }
    const plural = /^(.+)-(?:zero|one|two|few|many)$/;
    const codes = [...rawKeys].filter(key => {
      if (key.startsWith('label.') || key.startsWith('chart.fit.'))
        return false;
      const base = plural.exec(key)?.[1];
      return !(base !== undefined && rawKeys.has(base));
    });

    const validatedPrefixes = [
      'config.',
      'filter.',
      'record.',
      'analysis.',
      'chart.',
    ];
    const checked = codes.filter(code =>
      validatedPrefixes.some(prefix => code.startsWith(prefix)),
    );
    expect(checked.length).toBeGreaterThan(100);
    for (const control of [
      'config.requires.invalid',
      'config.requires.unsupported',
      'record.action.unfetched',
      'record.detail.failed',
      'record.detail.forbidden',
    ]) {
      expect(checked, `Control code "${control}" missing from audit`).toContain(
        control,
      );
    }
    for (const code of checked) {
      const hint = validationIssueHint(code);
      expect(hint, `Missing hint for issue code "${code}"`).toBeTruthy();
    }
    expect(validationIssueHint('unknown.code')).toBeUndefined();
  });

  it('normalizes FilterTree vs FilterExpression aliases and sort directions safely', () => {
    const fields: readonly FieldDefinition[] = [
      {
        name: 'status',
        label: 'Status',
        kind: 'enum',
        options: [{ value: 'PAID', label: 'Paid' }],
      },
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      { name: 'createdAt', label: 'Created', kind: 'datetime', sortable: true },
      {
        name: 'items',
        label: 'Items',
        kind: 'elementMatch',
        elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
      },
    ];

    // { kind: 'group', logic, children } with values & lowerBound/upperBound aliases
    const normalizedGroup = normalizeFilterInput(
      {
        kind: 'group',
        logic: FilterOperator.AND,
        children: [
          {
            kind: 'clause',
            field: 'status',
            operator: FilterOperator.IN,
            values: ['PAID'],
          },
          {
            kind: 'clause',
            field: 'amount',
            operator: FilterOperator.BETWEEN,
            lowerBound: 10,
            upperBound: 50,
          },
          {
            kind: 'group',
            logic: FilterOperator.OR,
            children: [
              { field: 'amount', operator: FilterOperator.GT, value: 100 },
            ],
          },
        ],
      },
      fields,
    );
    expect(normalizedGroup).toEqual({
      op: FilterOperator.AND,
      children: [
        { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
        { field: 'amount', operator: FilterOperator.BETWEEN, value: [10, 50] },
        {
          op: FilterOperator.OR,
          children: [
            { field: 'amount', operator: FilterOperator.GT, value: 100 },
          ],
        },
      ],
    });

    // Unknown field leaf in FilterTree stays intact for validation
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.AND,
          children: [
            { field: 'unknownField', operator: FilterOperator.EQ, value: 'x' },
          ],
        },
        fields,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        { field: 'unknownField', operator: FilterOperator.EQ, value: 'x' },
      ],
    });

    // normalizeQueryCondition handles values, lowerBound/upperBound, nested element-match, and nested logical group
    expect(
      normalizeQueryCondition(
        { field: 'status', operator: FilterOperator.IN, values: ['PAID'] },
        fields,
      ),
    ).toEqual([
      { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
    ]);
    expect(
      normalizeQueryCondition(
        {
          field: 'amount',
          operator: FilterOperator.BETWEEN,
          lowerBound: 5,
          upperBound: 25,
        },
        fields,
      ),
    ).toEqual([
      { field: 'amount', operator: FilterOperator.BETWEEN, value: [5, 25] },
    ]);
    expect(
      normalizeQueryCondition(
        {
          field: 'items',
          operator: FilterOperator.ELEMENT_MATCH,
          value: {
            op: FilterOperator.EQ,
            field: 'sku',
            value: 'SKU-1',
          },
        },
        fields,
      ),
    ).toEqual([
      {
        field: 'items',
        operator: FilterOperator.ELEMENT_MATCH,
        value: {
          op: FilterOperator.AND,
          children: [
            { field: 'sku', operator: FilterOperator.EQ, value: 'SKU-1' },
          ],
        },
      },
    ]);
    expect(
      normalizeQueryCondition(
        {
          logic: FilterOperator.OR,
          children: [
            { field: 'amount', operator: FilterOperator.GTE, value: 1 },
          ],
        },
        fields,
      ),
    ).toEqual([
      {
        op: FilterOperator.OR,
        children: [{ field: 'amount', operator: FilterOperator.GTE, value: 1 }],
      },
    ]);

    // normalizeAdHocConfig normalizes uppercase sort directions and preserves invalid entries for validation
    const def = ordersDefinition();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const recCfg = normalizeAdHocConfig(def, engine.limits, 'record', {
      sort: [
        { field: 'amount', direction: SortDirection.DESC.toUpperCase() },
        { field: 'id', direction: 'sideways' },
        'bad-entry',
      ],
    });
    expect(recCfg.sort).toEqual([
      { field: 'amount', direction: SortDirection.DESC },
      { field: 'id', direction: 'sideways' },
      'bad-entry',
    ]);
    const nonArraySort = normalizeAdHocConfig(def, engine.limits, 'record', {
      sort: 'not-an-array',
    });
    expect(nonArraySort.sort).toBe('not-an-array');

    // What a config requires of its reader is kept for admission to refuse,
    // never dropped with the rest read by today's meaning.
    for (const kind of ['record', 'analysis'] as const) {
      const config = normalizeAdHocConfig(def, engine.limits, kind, {
        requires: ['future-shape'],
      });
      expect(
        validateDataConfig(
          { definition: def, kinds: engine.kinds, limits: engine.limits },
          config,
        ).map(found => found.code),
      ).toEqual(['config.requires.unsupported']);
    }
  });

  it('hardens view_query across abort, switchView errors, record/analysis edge cases, and malformed inputs', async () => {
    const noSearchNoStringDef: DataViewDefinition = {
      id: 'nums',
      kind: 'data',
      source: 'nums',
      title: 'Numbers',
      fields: [
        { name: 'id', label: 'ID', kind: 'number', sortable: true },
        { name: 'amount', label: 'Amount', kind: 'number', sortable: false },
      ],
      record: { rowKey: 'id', paging: 'paged', layouts: ['table'] },
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({
            table: { columns: [{ field: 'id' }, { field: 'amount' }] },
            sort: [],
          }),
        },
      ],
    };
    const ordersDef = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'items',
          label: 'Items',
          kind: 'elementMatch',
          elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
        },
      ],
      analysis: {
        count: true,
        expressions: true,
        having: true,
        elements: [
          {
            path: 'items',
            aggregations: [
              {
                field: 'sku',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
            ],
          },
        ],
        fields: [
          {
            field: 'status',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
          {
            field: 'amount',
            groups: [AggregationGroupType.HISTOGRAM],
            functions: [AggregationFunction.SUM],
          },
        ],
      },
      views: [
        { id: 'all', title: 'All Orders', config: recordConfig() },
        {
          id: 'by-status',
          title: 'By Status',
          config: analysisConfig({
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'status',
                alias: 'status',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
            chart: {
              type: 'bar',
              cartesian: { x: 'status', series: [{ metric: 'cnt' }] },
            },
          }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDef,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'CN',
              status: 'paid',
              amount: 100,
              createdAt: '2026-09-17T00:00:00Z',
            },
          ]),
        },
        {
          definition: noSearchNoStringDef,
          source: memorySource([{ id: 1, amount: 10 }]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = await engine.open('system:orders:all');
    const anaRt = await engine.open('system:orders:by-status');
    const numRt = await engine.open('system:nums:all');
    if (
      recRt.kind !== 'record' ||
      anaRt.kind !== 'analysis' ||
      numRt.kind !== 'record'
    ) {
      throw new Error('unexpected runtime kinds');
    }
    await waitForRuntimeQueryOutcome(recRt, () => recRt.apply(), {
      signal: callCtx().signal,
    });
    await waitForRuntimeQueryOutcome(anaRt, () => anaRt.apply(), {
      signal: callCtx().signal,
    });

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-switch',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
      listViews: () => [
        {
          id: 'system:orders:all',
          definitionId: 'orders',
          title: 'All Orders',
          kind: 'record',
          scope: 'system',
          revision: 'code',
        },
      ],
      switchView: async id => {
        if (id === 'missing') {
          return { ok: false, blockedBy: 'not_found', message: 'Not found.' };
        }
        if (id === 'conflict') {
          return {
            ok: false,
            blockedBy: 'unknown_write',
            message: 'Pending write.',
          };
        }
        return {
          ok: false,
          blockedBy: 'unsupported',
          message: 'Unsupported.',
        };
      },
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-num',
      surfaceRole: 'embed',
      engine,
      runtime: numRt,
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-1',
      surfaceRole: 'embed',
      engine,
      runtime: anaRt,
    });

    const query = createViewEngineTools({ registry }).find(
      t => t.name === 'view_query',
    )!;

    // 1. Aborted -> hint present
    const aborted = (await query.execute({}, abortedCtx())) as ToolJsonObject;
    expect(aborted.code).toBe('aborted');
    expect(String(aborted.hint)).toContain('cancelled');

    // 2. switchView errors: unsupported surface, not_found (with listViews), unknown_write, unsupported
    const noSwitch = (await query.execute(
      { targetId: 'rec-num', presetId: 'x' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noSwitch.code).toBe('unsupported');
    expect(String(noSwitch.hint)).toContain('without presetId');

    const missingPreset = (await query.execute(
      { targetId: 'rec-switch', presetId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingPreset.code).toBe('not_found');
    expect(String(missingPreset.hint)).toContain('system:orders:all');

    const pendingWrite = (await query.execute(
      { targetId: 'rec-switch', presetId: 'conflict' },
      callCtx(),
    )) as ToolJsonObject;
    expect(pendingWrite.code).toBe('refused');
    expect(String(pendingWrite.hint)).toContain('resolve_conflict');
    expect(String(pendingWrite.hint)).toContain('retry');
    expect(String(pendingWrite.hint)).toContain('abandon');
    expect(String(pendingWrite.hint)).not.toContain('conflict is pending');

    const unsupportedPreset = (await query.execute(
      { targetId: 'rec-switch', presetId: 'other' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unsupportedPreset.code).toBe('refused');
    expect(String(unsupportedPreset.hint)).toContain('view_inspect');

    // 3. Record query: single-leaf filter, logic alias, page/pageSize aliases, search without string fields, sort without sortable fields
    const leafFilter = (await query.execute(
      {
        targetId: 'rec-switch',
        filter: {
          field: 'warehouse',
          operator: FilterOperator.EQ,
          value: 'CN',
        },
        record: { page: { page: 1, pageSize: 10 } },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(leafFilter.ok).toBe(true);
    expect(leafFilter.filterConditionCount).toBe(1);

    const logicFilter = (await query.execute(
      {
        targetId: 'rec-switch',
        filter: {
          logic: FilterOperator.OR,
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
            { field: 'amount', operator: FilterOperator.GTE, value: 50 },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(logicFilter.ok).toBe(true);
    expect(logicFilter.filterConditionCount).toBe(2);

    const searchWithStringFields = (await query.execute(
      { targetId: 'rec-switch', search: 'abc' },
      callCtx(),
    )) as ToolJsonObject;
    expect(searchWithStringFields.code).toBe('unsupported');
    expect(String(searchWithStringFields.hint)).toContain(
      FilterOperator.CONTAINS,
    );

    const searchWithoutStringFields = (await query.execute(
      { targetId: 'rec-num', search: 'abc' },
      callCtx(),
    )) as ToolJsonObject;
    expect(searchWithoutStringFields.code).toBe('unsupported');
    expect(String(searchWithoutStringFields.hint)).toContain('view_inspect');

    const noSortableSpy = vi
      .spyOn(numRt, 'definition', 'get')
      .mockReturnValueOnce({
        ...noSearchNoStringDef,
        fields: noSearchNoStringDef.fields.map(f => ({
          ...f,
          sortable: false,
        })),
      });
    const sortWithoutSortable = (await query.execute(
      {
        targetId: 'rec-num',
        sort: [{ field: 'id', direction: 'bogus' }],
      },
      callCtx(),
    )) as ToolJsonObject;
    noSortableSpy.mockRestore();
    expect(sortWithoutSortable.code).toBe('invalid_arguments');
    expect(String(sortWithoutSortable.hint)).toContain('fieldName');

    // 4. Analysis query: sort by alias fallback, element/metric filters, empty metrics, malformed groups/metrics/chart (no uncaught TypeError!)
    const sortByAlias = (await query.execute(
      {
        targetId: 'ana-1',
        sort: [{ alias: 'cnt', direction: SortDirection.DESC.toUpperCase() }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(sortByAlias.ok).toBe(true);

    const badAnaSortDir = (await query.execute(
      {
        targetId: 'ana-1',
        sort: [{ alias: 'cnt', direction: 'bogus' }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badAnaSortDir.code).toBe('invalid_arguments');
    expect(String(badAnaSortDir.hint)).toContain('cnt');

    const elemAndMetricFilter = (await query.execute(
      {
        targetId: 'ana-1',
        sort: [],
        analysis: {
          elements: [
            {
              path: 'items',
              filter: {
                op: FilterOperator.EQ,
                field: 'items.sku',
                value: 'A1',
              },
            },
          ],
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'items.sku',
              alias: 'sku',
            },
          ],
          metrics: [
            {
              type: AggregationMetricType.COUNT,
              alias: 'skuCnt',
              filter: {
                op: FilterOperator.EQ,
                field: 'items.sku',
                value: 'A1',
              },
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(elemAndMetricFilter.issues).toBeUndefined();
    expect(elemAndMetricFilter.ok).toBe(true);

    const emptyMetrics = (await query.execute(
      { targetId: 'ana-1', analysis: { metrics: [] } },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyMetrics.code).toBe('validation_failed');
    expect(String(emptyMetrics.hint)).toContain('metrics[]');

    const malformedAna = (await query.execute(
      {
        targetId: 'ana-1',
        analysis: {
          groups: [null as unknown as ToolJsonObject],
          metrics: ['bad' as unknown as ToolJsonObject],
          chart: { type: 'unknown-chart', options: { stacked: true } },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(malformedAna.code).toBe('validation_failed');
    expect(typeof malformedAna.hint).toBe('string');

    const badTopDir = (await query.execute(
      {
        targetId: 'ana-1',
        analysis: {
          top: { within: 'status', metric: 'cnt', count: 3, direction: 'up' },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badTopDir.code).toBe('invalid_arguments');
    expect(String(badTopDir.hint)).toContain('analysis.top');
  });

  it('hardens view_explore (unknown action, empty navigation, export scope/selected warnings, dashboard panel list)', async () => {
    const def = ordersDefinition();
    const boardDef: DashboardDefinition = {
      id: 'board',
      kind: 'dashboard',
      title: 'Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: {
            ...emptyDashboardConfig(),
            panels: [
              {
                id: 'p-orders',
                kind: 'view',
                title: 'Orders Panel',
                tab: 'overview',
                layout: { x: 0, y: 0, w: 12, h: 6 },
                instanceId: 'system:orders:all',
                bindings: [],
              },
              {
                id: 'p-md',
                kind: 'markdown',
                title: 'Notes',
                tab: 'overview',
                layout: { x: 12, y: 0, w: 12, h: 6 },
                content: 'Hello',
              },
            ],
          },
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'CN',
              status: 'paid',
              amount: 50,
              createdAt: '2026-09-17T00:00:00Z',
            },
          ]),
        },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = await engine.open('system:orders:all');
    const dashRt = (await engine.open('system:board:main')) as DashboardRuntime;
    if (recRt.kind !== 'record') throw new Error('expected record');
    await waitForRuntimeQueryOutcome(recRt, () => recRt.apply(), {
      signal: callCtx().signal,
    });

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-exp',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
      switchView: async () => ({
        ok: false,
        blockedBy: 'dirty',
        message: 'Unsaved edits.',
      }),
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-exp',
      surfaceRole: 'embed',
      engine,
      runtime: dashRt,
    });

    const explore = createViewEngineTools({ registry, profile: 'full' }).find(
      t => t.name === 'view_explore',
    )!;

    // 1. Unknown action on record surface -> invalid_arguments (NOT kind_mismatch)
    const bogus = (await explore.execute(
      { targetId: 'rec-exp', action: 'bogus_explore' },
      callCtx(),
    )) as ToolJsonObject;
    expect(bogus.code).toBe('invalid_arguments');
    expect(String(bogus.hint)).toContain('export_csv');

    // 2. Empty navigation object -> invalid_arguments
    const emptyNav = (await explore.execute(
      { targetId: 'rec-exp', action: 'navigate', navigation: {} },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyNav.code).toBe('invalid_arguments');
    expect(String(emptyNav.hint)).toContain('definitionId');

    // 3. switchView dirty hint asks the user and names no tool call that discards
    const dirtyNav = (await explore.execute(
      {
        targetId: 'rec-exp',
        action: 'open_view',
        navigation: { instanceId: 'v-2' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dirtyNav.code).toBe('blocked_dirty');
    expect(String(dirtyNav.hint)).toContain('save or discard');
    expect(String(dirtyNav.hint)).not.toContain('forceDiscardDirty');
    expect(String(dirtyNav.hint)).not.toContain('switch_view');

    // 4. export_csv invalid scope, empty selected warning, and dashboard missing panelId lists availablePanels
    const badScope = (await explore.execute(
      {
        targetId: 'rec-exp',
        action: 'export_csv',
        export: { scope: 'page_only' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badScope.code).toBe('invalid_arguments');
    expect(String(badScope.hint)).toContain('"selected"');

    const emptySelected = (await explore.execute(
      {
        targetId: 'rec-exp',
        action: 'export_csv',
        export: { scope: 'selected' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptySelected.ok).toBe(true);
    expect(emptySelected.downloaded).toBe(false);
    expect(emptySelected.rowCount).toBe(0);
    expect(String(emptySelected.note)).toContain('Preview only');
    expect(emptySelected.warnings).toEqual([
      expect.stringContaining('Preview only'),
      expect.stringContaining('No rows are currently selected'),
    ]);

    const dashNoPanel = (await explore.execute(
      { targetId: 'dash-exp', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashNoPanel.code).toBe('unsupported');
    expect(dashNoPanel.availablePanels).toContain('p-orders');
    expect(String(dashNoPanel.hint)).toContain('p-orders');
  });
});
