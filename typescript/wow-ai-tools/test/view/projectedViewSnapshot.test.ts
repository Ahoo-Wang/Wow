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
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  AggregationExpressionOperator,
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
  isWithheldToken,
  projectForAssistant,
  withheldSafeError,
} from '../../src/view/index.js';
import { createWithheldEngine, toolCtx } from './withheldFixture.js';

describe('projectForAssistant & ProjectedViewSnapshot', () => {
  it('projects record views with masked filters, scope, search, and safe unsaved/saved titles', async () => {
    const { engine, store, ordersDef } = createWithheldEngine();
    const base = defaultRecordConfig(ordersDef);
    const runtime = engine.create(ordersDef.id, {
      title: 'Orders · Executive VIP',
      audience: 'personal',
      config: {
        ...base,
        filter: {
          op: FilterOperators.AND,
          children: [
            { field: 'region', operator: FilterOperators.EQ, value: 'north' },
            { field: 'ssn', operator: FilterOperators.EQ, value: 'ssn-vip' },
            { field: 'q', operator: FilterOperators.SEARCH, value: 'vip-key' },
          ],
        },
      },
      scopeFilter: {
        op: FilterOperators.AND,
        children: [
          { field: 'cost', operator: FilterOperators.GT, value: 4000 },
        ],
      },
    }) as RecordViewRuntime;

    const binding = {
      kind: 'record' as const,
      targetId: 'rec-1',
      surfaceRole: 'workbench' as const,
      engine,
      runtime,
    };
    const projected = projectForAssistant(binding);
    expect(projected.kind).toBe('record');
    if (projected.kind !== 'record') throw new Error('expected record');
    expect(projected.title).toBe('Orders');
    expect(projected.search).toBe('[REDACTED]');
    expect(projected.appliedFilterSummary.join(' ')).toContain('North');
    expect(projected.appliedFilterSummary.join(' ')).toContain('[REDACTED]');
    expect(projected.appliedFilterSummary.join(' ')).not.toContain('ssn-vip');
    expect(projected.appliedFilterSummary.join(' ')).not.toContain('vip-key');
    expect(projected.lockedScopeFilterSummary.join(' ')).toContain(
      '[REDACTED]',
    );
    expect(projected.lockedScopeFilterSummary.join(' ')).not.toContain('4000');

    // Saved view whose title repeats a held option label or grouped number falls back to definition.title
    const saved = await store.create(
      {
        definitionId: ordersDef.id,
        title: 'VIP Orders (Cost > 4,000)',
        scope: 'personal',
        config: runtime.getSnapshot().draft,
      },
      { requestId: 'req-saved-title' },
    );
    const savedRuntime = (await engine.open(saved.id, {
      scopeFilter: runtime.scopeFilter,
    })) as RecordViewRuntime;
    const savedProj = projectForAssistant({
      ...binding,
      runtime: savedRuntime,
    });
    expect(savedProj.title).toBe('Orders');

    // View inspection returns the same projected values
    const registry = createViewToolRegistry();
    registry.registerSurface(binding);
    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const inspect = tools.find(tool => tool.name === 'view_inspect')!;
    const out = (await inspect.execute(
      { targetId: 'rec-1' },
      toolCtx(),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect((out.target as ToolJsonObject).title).toBe('Orders');
    const query = out.query as ToolJsonObject;
    expect(query.search).toBe('[REDACTED]');
    expect(JSON.stringify(query)).not.toContain('ssn-vip');
    expect(JSON.stringify(query)).not.toContain('vip-key');
    expect(JSON.stringify(query)).not.toContain('4000');
  });

  it('projects analysis metrics, having, element filters, derived labels, and catalog schema metrics', async () => {
    const { engine, ordersDef } = createWithheldEngine();
    const base = defaultAnalysisConfig(ordersDef);
    const runtime = engine.create(ordersDef.id, {
      title: 'Analysis',
      audience: 'personal',
      config: {
        ...base,
        elements: [
          {
            path: 'items',
            filter: {
              op: FilterOperators.AND,
              children: [
                {
                  field: 'items.unitCost',
                  operator: FilterOperators.GT,
                  value: 555,
                },
              ],
            },
          },
        ],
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
            alias: 'secretCost',
            function: AggregationFunction.SUM,
            expression: { type: 'field', field: 'cost' },
            filter: {
              op: FilterOperators.AND,
              children: [
                {
                  field: 'ssn',
                  operator: FilterOperators.EQ,
                  value: 'ssn-hidden-99',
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
          {
            type: AggregationMetricType.DERIVED,
            alias: 'costRatio',
            expression: {
              type: DerivedExpressionType.BINARY,
              operator: AggregationExpressionOperator.DIVIDE,
              left: {
                type: DerivedExpressionType.METRIC_REF,
                metric: 'secretCost',
              },
              right: {
                type: DerivedExpressionType.METRIC_REF,
                metric: 'totalAmount',
              },
            },
          },
        ],
        having: {
          type: 'and',
          operands: [
            {
              type: 'condition',
              metric: 'costRatio',
              operator: 'gt',
              value: 0.77,
            },
            {
              type: 'condition',
              metric: 'totalAmount',
              operator: 'gt',
              value: 500,
            },
          ],
        },
      },
    }) as AnalysisViewRuntime;

    const projected = projectForAssistant({
      kind: 'analysis',
      targetId: 'ana-1',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    expect(projected.kind).toBe('analysis');
    if (projected.kind !== 'analysis') throw new Error('expected analysis');
    expect(projected.elements[0].filterSummary.join(' ')).toContain(
      '[REDACTED]',
    );
    expect(projected.elements[0].filterSummary.join(' ')).not.toContain('555');

    const metricFilter = projected.metrics[0].filter as ToolJsonObject;
    const firstLeaf = (metricFilter.children as ToolJsonObject[])[0];
    expect(isWithheldToken(firstLeaf)).toBe(true);
    expect('value' in firstLeaf).toBe(false);

    const havingOperands = (projected.having as ToolJsonObject)
      .operands as ToolJsonObject[];
    expect(isWithheldToken(havingOperands[0])).toBe(true);
    expect('value' in havingOperands[0]).toBe(false);
    expect(havingOperands[1]).toEqual({
      type: 'condition',
      metric: 'totalAmount',
      operator: 'gt',
      value: 500,
    });

    // catalog_discover(view_schema) masks definition metric filter operands
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const catalog = tools.find(tool => tool.name === 'catalog_discover')!;
    const schema = (await catalog.execute(
      { action: 'view_schema', definitionId: ordersDef.id },
      toolCtx(),
    )) as ToolJsonObject;
    expect(schema.ok).toBe(true);
    expect(JSON.stringify(schema.metrics)).not.toContain('999-secret-000');
    expect(JSON.stringify(schema.metrics)).toContain('"withheld":true');
  });

  it('sanitizes source errors via withheldSafeError only when withheld conditions are held and not aborted', async () => {
    const { engine, ordersDef, billingDef } = createWithheldEngine();
    const withheldRt = engine.create(ordersDef.id, {
      title: 'Orders',
      audience: 'personal',
      config: {
        ...defaultRecordConfig(ordersDef),
        filter: {
          op: FilterOperators.AND,
          children: [
            { field: 'ssn', operator: FilterOperators.EQ, value: 'secret-999' },
          ],
        },
      },
    }) as RecordViewRuntime;

    const sanitized = await withheldSafeError(
      () => Promise.reject(new Error('DB rejected ssn=secret-999')),
      { view: withheldRt },
      toolCtx().signal,
    );
    expect('error' in sanitized).toBe(true);
    if ('error' in sanitized) {
      expect(JSON.stringify(sanitized.error)).not.toContain('secret-999');
      expect(sanitized.error.code).toBe('failed');
    }

    // Aborted signal rethrows
    await expect(
      withheldSafeError(
        () => Promise.reject(new Error('aborted-err')),
        { view: withheldRt },
        toolCtx(true).signal,
      ),
    ).rejects.toThrow('aborted-err');

    // View without withheld conditions rethrows original error
    const publicRt = engine.create(billingDef.id, {
      title: 'Billing',
      audience: 'personal',
      config: defaultRecordConfig(billingDef),
    }) as RecordViewRuntime;
    await expect(
      withheldSafeError(
        () => Promise.reject(new Error('plain-failure')),
        { view: publicRt },
        toolCtx().signal,
      ),
    ).rejects.toThrow('plain-failure');
  });
});
