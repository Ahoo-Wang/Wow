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
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  defaultAnalysisConfig,
  defaultRecordConfig,
  type AnalysisViewRuntime,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { FilterOperators } from '../../src/view/wire.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { createWithheldEngine, toolCtx } from './withheldFixture.js';

describe('withheld conditions: refusals, WithheldToken round-trip, cross-dataset carry, and safe save', () => {
  it('refuses [REDACTED] on withheld filters/search, preserves held leaves on merge, and warns when dropped', async () => {
    const { engine, ordersDef } = createWithheldEngine();
    const runtime = engine.create(ordersDef.id, {
      title: 'Orders',
      audience: 'personal',
      config: {
        ...defaultRecordConfig(ordersDef),
        filter: {
          op: FilterOperators.AND,
          children: [
            { field: 'ssn', operator: FilterOperators.EQ, value: 'ssn-vip' },
          ],
        },
      },
    }) as RecordViewRuntime;

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    const query = tools.find(tool => tool.name === 'view_query')!;

    // Refuses [REDACTED] on withheld field
    const refusedFilter = (await query.execute(
      {
        targetId: 'rec-1',
        filter: {
          mode: 'merge',
          conditions: [{ field: 'ssn', operator: 'eq', value: '[REDACTED]' }],
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(refusedFilter.ok).toBe(false);
    expect(refusedFilter.code).toBe('invalid_arguments');

    // Refuses [REDACTED] on search targeting withheld field
    const refusedSearch = (await query.execute(
      { targetId: 'rec-1', search: '[REDACTED]' },
      toolCtx(),
    )) as ToolJsonObject;
    expect(refusedSearch.ok).toBe(false);
    expect(refusedSearch.code).toBe('invalid_arguments');

    // Allows merge on non-withheld field while keeping withheld ssn leaf intact
    const merged = (await query.execute(
      {
        targetId: 'rec-1',
        filter: {
          mode: 'merge',
          conditions: [{ field: 'region', operator: 'eq', value: 'north' }],
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(merged.ok).toBe(true);
    expect(JSON.stringify(runtime.getSnapshot().applied.filter)).toContain(
      'ssn-vip',
    );

    // Setting a new value on withheld field succeeds with a note
    const updated = (await query.execute(
      {
        targetId: 'rec-1',
        filter: {
          mode: 'merge',
          conditions: [{ field: 'ssn', operator: 'eq', value: 'ssn-std' }],
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(updated.ok).toBe(true);
    expect(typeof updated.note).toBe('string');
    expect(String(updated.note)).toContain('ssn');

    // Clearing filter warns that withheld condition was dropped
    const cleared = (await query.execute(
      { targetId: 'rec-1', clearFilter: true },
      toolCtx(),
    )) as ToolJsonObject;
    expect(cleared.ok).toBe(true);
    expect((cleared.warnings as string[]).some(w => w.includes('ssn'))).toBe(
      true,
    );
  });

  it('round-trips WithheldToken in analysis metrics/having and refuses unmasked having alias hijack', async () => {
    const { engine, ordersDef } = createWithheldEngine();
    const base = defaultAnalysisConfig(ordersDef);
    const runtime = engine.create(ordersDef.id, {
      title: 'Analysis',
      audience: 'personal',
      config: {
        ...base,
        groups: [
          {
            type: AggregationGroupType.TERMS,
            field: 'region',
            alias: 'region',
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'totalCost',
            function: AggregationFunction.SUM,
            expression: { type: 'field', field: 'cost' },
            filter: {
              op: FilterOperators.AND,
              children: [
                {
                  field: 'ssn',
                  operator: FilterOperators.EQ,
                  value: 'ssn-vip',
                },
              ],
            },
          },
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'totalAmount',
            function: AggregationFunction.SUM,
            expression: { type: 'field', field: 'amount' },
          },
        ],
        sort: [],
        having: {
          type: 'and',
          operands: [
            {
              type: 'condition',
              metric: 'totalCost',
              operator: 'gt',
              value: 2500,
            },
            {
              type: 'condition',
              metric: 'totalAmount',
              operator: 'gt',
              value: 1000,
            },
          ],
        },
      },
    }) as AnalysisViewRuntime;

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-1',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    const inspect = tools.find(tool => tool.name === 'view_inspect')!;
    const query = tools.find(tool => tool.name === 'view_query')!;

    const inspected = (await inspect.execute(
      { targetId: 'ana-1' },
      toolCtx(),
    )) as ToolJsonObject;
    const question = inspected.question as ToolJsonObject;

    // Round-trip projected metrics & having while modifying non-withheld having threshold
    const projectedHaving = question.having as {
      type: string;
      operands: ToolJsonObject[];
    };
    const roundTripped = (await query.execute(
      {
        targetId: 'ana-1',
        analysis: {
          metrics: question.metrics,
          sort: [],
          having: {
            type: 'and',
            operands: [
              projectedHaving.operands[0],
              {
                type: 'condition',
                metric: 'totalAmount',
                operator: 'gt',
                value: 2000,
              },
            ],
          },
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(roundTripped.ok).toBe(true);
    const applied = runtime.getSnapshot().applied;
    expect(JSON.stringify(applied.metrics[0])).toContain('ssn-vip');
    expect(JSON.stringify(applied.having)).toContain('2500');
    expect(JSON.stringify(applied.having)).toContain('2000');

    // Refuses reusing the withheld having alias for a non-withheld metric while keeping live having
    const hijacked = (await query.execute(
      {
        targetId: 'ana-1',
        analysis: {
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              alias: 'totalCost',
              function: AggregationFunction.SUM,
              expression: { type: 'field', field: 'amount' },
            },
            {
              type: AggregationMetricType.NUMERIC,
              alias: 'totalAmount',
              function: AggregationFunction.SUM,
              expression: { type: 'field', field: 'amount' },
            },
          ],
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(hijacked.ok).toBe(false);
    expect(hijacked.code).toBe('forbidden');
  });

  it('refuses masked group drill, prevents exposing withheld scope across definitions, and sanitizes first save title', async () => {
    const { engine, store, ordersDef, billingDef } = createWithheldEngine();
    const base = defaultAnalysisConfig(ordersDef);
    const analysisRt = engine.create(ordersDef.id, {
      title: 'Orders · Executive VIP',
      audience: 'personal',
      config: {
        ...base,
        groups: [
          {
            type: AggregationGroupType.TERMS,
            field: 'ssn',
            alias: 'ssn',
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.COUNT,
            alias: 'cnt',
          },
        ],
        sort: [],
        chart: {
          type: 'bar',
          cartesian: {
            x: 'ssn',
            series: [{ metric: 'cnt' }],
          },
        },
      },
      scopeFilter: {
        op: FilterOperators.AND,
        children: [
          { field: 'ssn', operator: FilterOperators.EQ, value: 'ssn-vip' },
        ],
      },
    }) as AnalysisViewRuntime;

    const navigate = vi.fn();
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-drill',
      surfaceRole: 'workbench',
      engine,
      runtime: analysisRt,
      explore: { navigate, canBack: false, canReturnToDashboard: false },
    });
    const tools = createViewEngineTools({
      registry,
      profile: 'operator',
      viewManagePolicy: { enabled: true, allowSavePersonal: true },
    });
    const explore = tools.find(tool => tool.name === 'view_explore')!;
    const manage = tools.find(tool => tool.name === 'view_manage')!;

    // Drilling a row with [REDACTED] withheld group value is refused
    const maskedDrill = (await explore.execute(
      {
        targetId: 'ana-drill',
        action: 'focus_group',
        row: { ssn: '[REDACTED]' },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(maskedDrill.ok).toBe(false);
    expect(maskedDrill.code).toBe('forbidden');

    // Carrying withheld scope onto public-billing (where ssn is NOT withheld) is refused
    const adHocRefused = (await explore.execute(
      {
        targetId: 'ana-drill',
        action: 'open_ad_hoc',
        targetDefinitionId: billingDef.id,
        adHoc: {
          kind: 'record',
          config: { kind: 'record' },
          showInWorkbench: false,
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(adHocRefused.ok).toBe(false);
    expect(JSON.stringify(adHocRefused)).toContain('withheld');

    // First save of unsaved view on a withheld definition uses definition.title, never leaking unsaved title
    const prompt = await manage.confirmation?.(
      { targetId: 'ana-drill', action: 'save' },
      { ...toolCtx(), callId: 'save-1' },
    );
    expect(JSON.stringify(prompt)).not.toContain('Executive VIP');
    const saved = (await manage.execute(
      { targetId: 'ana-drill', action: 'save' },
      { ...toolCtx(), callId: 'save-1', confirmedAt: Date.now() },
    )) as ToolJsonObject;
    expect(saved.ok).toBe(true);
    expect(saved.title).toBe('Orders');

    // cross_dataset_drill omits withheld group when target field is not withheld, refusing non-null withheld values
    const savedMixed = await store.create(
      {
        definitionId: ordersDef.id,
        title: 'Mixed',
        scope: 'personal',
        config: {
          ...base,
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'region',
              alias: 'region',
            },
            { type: AggregationGroupType.TERMS, field: 'ssn', alias: 'ssn' },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          sort: [],
          chart: {
            type: 'bar',
            cartesian: { x: 'region', series: [{ metric: 'cnt' }] },
          },
        },
      },
      { requestId: 'req-mixed' },
    );
    const mixedRt = (await engine.open(savedMixed.id)) as AnalysisViewRuntime;
    const crossNavigate = vi.fn();
    const crossRegistry = createViewToolRegistry();
    crossRegistry.setHostContext({ engine });
    crossRegistry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-mixed',
      surfaceRole: 'workbench',
      engine,
      runtime: mixedRt,
      explore: {
        navigate: crossNavigate,
        canBack: false,
        canReturnToDashboard: false,
      },
    });
    const crossExplore = createViewEngineTools({
      registry: crossRegistry,
      profile: 'operator',
    }).find(tool => tool.name === 'view_explore')!;

    const crossDrillRefused = (await crossExplore.execute(
      {
        targetId: 'ana-mixed',
        action: 'cross_dataset_drill',
        targetDefinitionId: billingDef.id,
        row: { region: 'north', ssn: 'ssn-vip' },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(crossDrillRefused.ok).toBe(false);
    expect(crossDrillRefused.code).toBe('unsupported');
    expect(crossNavigate).not.toHaveBeenCalled();

    const crossDrillNull = (await crossExplore.execute(
      {
        targetId: 'ana-mixed',
        action: 'cross_dataset_drill',
        targetDefinitionId: billingDef.id,
        row: { region: 'north', ssn: null },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(crossDrillNull.ok).toBe(true);
    expect(crossNavigate).toHaveBeenCalledTimes(1);
  });
});
