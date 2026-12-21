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
 * `view_query` given `having: null`, `top: null` or a summary taken off its
 * last field takes the member off the draft, where it said so (#10163).
 */

import { describe, expect, it } from 'vitest';
import {
  AggregationFunction,
  ComparisonOperator,
  HavingExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type RecordViewConfig,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

const ctx = () => ({ signal: new AbortController().signal });

async function opened(saved: Partial<RecordViewConfig> = {}) {
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition({
          analysis: { ...ordersDefinition().analysis!, having: true },
          views: [
            {
              id: 'all',
              title: 'All',
              config: recordConfig(saved),
            },
            { id: 'ana', title: 'Ana', config: analysisConfig() },
          ],
        }),
        source: memorySource([{ id: 'o1', warehouse: 'CN', amount: 10 }]),
      },
    ],
    store: new MemoryViewStore(),
  });
  const record = await engine.open('system:orders:all');
  const analysis = await engine.open('system:orders:ana');
  if (record.kind !== 'record' || analysis.kind !== 'analysis')
    throw new Error('expected a record and an analysis view');
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'rec',
    surfaceRole: 'embed',
    engine,
    runtime: record,
  });
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'ana',
    surfaceRole: 'embed',
    engine,
    runtime: analysis,
  });
  const query = createViewEngineTools({ registry, profile: 'readonly' }).find(
    tool => tool.name === 'view_query',
  )!;
  return { record, analysis, query };
}

describe('view_query taking a member off', () => {
  const having = {
    type: HavingExpressionType.CONDITION,
    metric: 'orders',
    operator: ComparisonOperator.GT,
    value: 3,
  };
  const top = { within: 'warehouse', metric: 'orders', count: 2 };

  it('takes the having off the draft and out of force', async () => {
    const { analysis, query } = await opened();
    analysis.edit({ having });
    analysis.apply();
    expect(analysis.getSnapshot().applied).toHaveProperty('having');

    const answer = (await query.execute(
      { targetId: 'ana', analysis: { having: null } },
      ctx(),
    )) as ToolJsonObject;

    expect(answer.ok).toBe(true);
    const { draft, applied } = analysis.getSnapshot();
    expect(draft).not.toHaveProperty('having');
    expect(applied).not.toHaveProperty('having');
  });

  it('takes the top off the draft', async () => {
    const { analysis, query } = await opened();
    // A top this source cannot rank is not put in force; the draft holds it.
    analysis.edit({ top });
    expect(analysis.getSnapshot().draft).toHaveProperty('top');

    const answer = (await query.execute(
      { targetId: 'ana', analysis: { top: null } },
      ctx(),
    )) as ToolJsonObject;

    expect(answer.ok).toBe(true);
    expect(analysis.getSnapshot().draft).not.toHaveProperty('top');
  });

  it('takes the summary row off with its last field', async () => {
    const { record, query } = await opened();
    record.edit({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    record.apply();

    const answer = (await query.execute(
      {
        targetId: 'rec',
        record: { summaries: [{ field: 'amount', function: null }] },
      },
      ctx(),
    )) as ToolJsonObject;

    expect(answer.ok).toBe(true);
    const { draft, applied } = record.getSnapshot();
    expect(draft).not.toHaveProperty('summaries');
    expect(applied).not.toHaveProperty('summaries');
  });

  it('spells no summaries as the saved view does, so it reads unchanged', async () => {
    const { record, query } = await opened({ summaries: [] });
    expect(record.getSnapshot().dirty).toBe(false);

    const answer = (await query.execute(
      { targetId: 'rec', record: { summaries: [] } },
      ctx(),
    )) as ToolJsonObject;

    expect(answer.ok).toBe(true);
    expect(record.getSnapshot().draft.summaries).toEqual([]);
    expect(record.getSnapshot().dirty).toBe(false);
  });
});
