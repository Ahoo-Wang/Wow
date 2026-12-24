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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type RecordViewConfig,
  type ViewInstance,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { createViewQueryTool } from '../../src/view/queryView.js';
import { createViewToolRegistry } from '../../src/view/index.js';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

const CTX: ToolCallContext = { signal: new AbortController().signal };

async function runQuery(
  tool: ReturnType<typeof createViewQueryTool>,
  args: ToolJsonObject,
): Promise<ToolJsonObject> {
  return (await tool.execute(args, CTX)) as ToolJsonObject;
}

function definition(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: [
      ...base.fields,
      { name: 'phone', label: 'Phone', kind: 'string' },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    access: { scoped: false, maskedColumns: ['phone'] },
    ...overrides,
  });
}

function recordInstance(
  id: string,
  overrides: Partial<RecordViewConfig> = {},
): ViewInstance {
  return {
    id,
    definitionId: 'orders',
    title: 'All orders',
    scope: 'personal',
    revision: '1',
    config: recordConfig(overrides),
  };
}

function analysisInstance(
  id: string,
  overrides: Partial<AnalysisViewConfig> = {},
): ViewInstance {
  return {
    id,
    definitionId: 'orders',
    title: 'By warehouse',
    scope: 'personal',
    revision: '1',
    config: analysisConfig({
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'warehouse',
          alias: 'warehouse',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'orders' }],
      ...overrides,
    }),
  };
}

function makeSource(): ViewSource {
  return {
    paged: vi.fn(async () => ({
      total: 1,
      exact: true,
      list: [{ id: 'o-1', warehouse: 'CN', phone: '138', amount: 10 }],
    })),
    cursor: vi.fn(async () => ({
      nextCursor: null,
      list: [{ id: 'o-1', warehouse: 'CN', phone: '138', amount: 10 }],
    })),
    aggregate: vi.fn(async () => ({
      rows: [{ warehouse: 'CN', orders: 1, total: 10 }],
    })),
  };
}

async function openEmbed(instance = recordInstance('v-embed')) {
  const source = makeSource();
  const def = definition();
  const store = new MemoryViewStore({ instances: [instance] });
  const engine = new ViewEngine({
    resources: [{ definition: def, source }],
    store,
  });
  const runtime = await engine.open(instance.id);
  if (runtime.kind !== 'record') throw new Error('expected record runtime');
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().query.status).toBe('success'),
  );
  const registry = createViewToolRegistry();
  // Embedded surface: no unsaved-work gate (`surfaceRole: 'embed'`)
  registry.registerSurface({
    targetId: 'embed-1',
    kind: 'record',
    surfaceRole: 'embed',
    engine,
    runtime,
  });
  const tool = createViewQueryTool({ registry });
  return { tool, runtime, source };
}

describe('view_query refuses bad filters before reset, removeUnavailable, or refresh (#10527)', () => {
  const OFFSET_FILTER = {
    op: 'before-now',
    field: 'createdAt',
    offset: '-P7D',
  };
  const BLANK_FILTER = {
    conditions: [{ field: 'warehouse', operator: 'eq', value: '' }],
  };
  const MASKED_FILTER = {
    conditions: [{ field: 'phone', operator: 'eq', value: '[REDACTED]' }],
  };

  it.each<[string, ToolJsonObject, string]>([
    ['unheld member (offset)', OFFSET_FILTER, 'offset'],
    ['blank condition', BLANK_FILTER, 'no value'],
    ['[REDACTED] mask on withheld field', MASKED_FILTER, 'mask'],
  ])(
    'does not reset an embedded draft when refusing %s',
    async (_label, filter, expectedWord) => {
      const { tool, runtime, source } = await openEmbed();
      const draftFilter = {
        op: 'and' as const,
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      };
      runtime.edit({ filter: draftFilter });
      runtime.apply();
      await vi.waitFor(() =>
        expect(runtime.getSnapshot().applied.filter).toEqual(draftFilter),
      );
      const callsBefore = (source.paged as ReturnType<typeof vi.fn>).mock.calls
        .length;

      const out = await runQuery(tool, {
        targetId: 'embed-1',
        reset: true,
        filter,
      });

      expect(out.ok).toBe(false);
      expect(out.code).toBe('invalid_arguments');
      expect(String(out.message)).toContain(expectedWord);
      expect(String(out.message)).toContain('Nothing was changed.');
      expect(runtime.getSnapshot().draft.filter).toEqual(draftFilter);
      expect((source.paged as ReturnType<typeof vi.fn>).mock.calls.length).toBe(
        callsBefore,
      );
      runtime.dispose();
    },
  );

  it('does not run removeUnavailable or apply when refusing the filter', async () => {
    const { tool, runtime, source } = await openEmbed();
    const removeSpy = vi.spyOn(runtime, 'removeUnavailable');
    const draftFilter = {
      op: 'and' as const,
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    };
    runtime.edit({ filter: draftFilter });
    const callsBefore = (source.paged as ReturnType<typeof vi.fn>).mock.calls
      .length;

    const out = await runQuery(tool, {
      targetId: 'embed-1',
      removeUnavailable: true,
      filter: OFFSET_FILTER,
    });

    expect(out.ok).toBe(false);
    expect(out.code).toBe('invalid_arguments');
    expect(String(out.message)).toContain('Nothing was changed.');
    expect(removeSpy).not.toHaveBeenCalled();
    expect(runtime.getSnapshot().applied.filter.children).toEqual([]);
    expect((source.paged as ReturnType<typeof vi.fn>).mock.calls.length).toBe(
      callsBefore,
    );
    runtime.dispose();
  });

  it('does not query the source for refresh when refusing the filter', async () => {
    const { tool, runtime, source } = await openEmbed();
    const callsBefore = (source.paged as ReturnType<typeof vi.fn>).mock.calls
      .length;

    const out = await runQuery(tool, {
      targetId: 'embed-1',
      refresh: true,
      filter: OFFSET_FILTER,
    });

    expect(out.ok).toBe(false);
    expect(out.code).toBe('invalid_arguments');
    expect(String(out.message)).toContain('Nothing was changed.');
    expect((source.paged as ReturnType<typeof vi.fn>).mock.calls.length).toBe(
      callsBefore,
    );
    runtime.dispose();
  });

  it('still allows reset + sort on an alias restored from the saved view', async () => {
    const source = makeSource();
    const def = definition();
    const inst = analysisInstance('a-1');
    const store = new MemoryViewStore({ instances: [inst] });
    const engine = new ViewEngine({
      resources: [{ definition: def, source }],
      store,
    });
    const runtime = await engine.open(inst.id);
    if (runtime.kind !== 'analysis') throw new Error('expected analysis');
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    // Replace the draft metric alias so 'orders' exists only on the saved view.
    runtime.edit({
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
    });
    const registry = createViewToolRegistry();
    registry.registerSurface({
      targetId: 'embed-a',
      kind: 'analysis',
      surfaceRole: 'embed',
      engine,
      runtime,
    });
    const tool = createViewQueryTool({ registry });

    const out = await runQuery(tool, {
      targetId: 'embed-a',
      reset: true,
      sort: [{ field: 'orders', direction: 'desc' }],
    });

    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(runtime.getSnapshot().applied.sort).toEqual([
      { alias: 'orders', direction: 'desc' },
    ]);
    runtime.dispose();
  });

  it('keeps concurrent filter + reset on a workbench returning blocked_dirty for the reset', async () => {
    const source = makeSource();
    const def = definition();
    const inst = recordInstance('wb-1');
    const store = new MemoryViewStore({ instances: [inst] });
    const engine = new ViewEngine({
      resources: [{ definition: def, source }],
      store,
    });
    const runtime = await engine.open(inst.id);
    if (runtime.kind !== 'record') throw new Error('expected record');
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    const registry = createViewToolRegistry();
    registry.registerSurface({
      targetId: 'wb-1',
      kind: 'record',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tool = createViewQueryTool({ registry });

    const [filterOut, resetOut] = await Promise.all([
      runQuery(tool, {
        targetId: 'wb-1',
        filter: {
          conditions: [{ field: 'warehouse', operator: 'eq', value: 'CN' }],
        },
      }),
      runQuery(tool, { targetId: 'wb-1', reset: true }),
    ]);

    expect(filterOut.ok, JSON.stringify(filterOut)).toBe(true);
    expect(resetOut.ok).toBe(false);
    expect(resetOut.code).toBe('blocked_dirty');
    expect(runtime.getSnapshot().draft.filter.children).toHaveLength(1);
    runtime.dispose();
  });
});
