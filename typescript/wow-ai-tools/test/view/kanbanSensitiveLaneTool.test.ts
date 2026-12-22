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
  emptyDashboardConfig,
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

const OPTIONS = [
  { value: 'A', label: 'A' },
  { value: 'B', label: 'B' },
];

function laneField(
  name: string,
  sensitivity?: FieldDefinition['sensitivity'],
): FieldDefinition {
  return {
    name,
    label: name,
    kind: 'enum',
    options: OPTIONS,
    ...(sensitivity ? { sensitivity } : {}),
  };
}

const TIER = laneField('tier', { level: 'confidential', comparable: true });
const STAGE = laneField('stage');

function definition(fields: readonly FieldDefinition[]): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'kanban'] },
    fields: [...base.fields, ...fields],
  };
}

describe('kanban over a withheld field via dashboard_control', () => {
  it('adds no owned panel laid out by a withheld lane field', async () => {
    const engine = new ViewEngine({
      resources: [
        { definition: definition([TIER, STAGE]), source: memorySource([]) },
        {
          definition: {
            id: 'board',
            title: 'Board',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const board = await engine.open('system:board:main');
    if (board.kind !== 'dashboard') throw new Error('expected a dashboard');
    board.setBuilding(true);
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board',
      surfaceRole: 'workbench',
      engine,
      runtime: board,
      editable: true,
    });
    const control = createViewEngineTools({
      registry,
      profile: 'full',
    }).find(tool => tool.name === 'dashboard_control')!;
    const out = (await control.execute(
      {
        targetId: 'board',
        action: 'add_panel',
        panelSpec: {
          kind: 'view',
          owned: {
            definitionId: 'orders',
            config: recordConfig({
              layout: 'kanban',
              kanban: { lane: 'tier' },
            }) as unknown as ToolJsonObject,
          },
        },
      },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
    expect(out.ok).toBe(false);
    expect(JSON.stringify(out)).toContain('lane-sensitive');
    expect(board.getSnapshot().draft.panels).toHaveLength(0);
    engine.dispose();
  });
});

describe('an embedded view the user edited into a kanban over a sensitive lane field', () => {
  async function embedded() {
    const engine = new ViewEngine({
      resources: [
        { definition: definition([TIER, STAGE]), source: memorySource([]) },
      ],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    runtime.edit({ layout: 'kanban', kanban: { lane: 'tier' } });
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders',
      surfaceRole: 'embed',
      engine,
      runtime,
    });
    const query = createViewEngineTools({ registry }).find(
      tool => tool.name === 'view_query',
    )!;
    const run = async (args: ToolJsonObject) =>
      (await query.execute(args, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
    return { runtime, run };
  }

  const PAID = {
    conditions: [{ field: 'status', operator: 'eq', value: 'PAID' }],
  };

  it('is reset, and filtered as it is saved', async () => {
    const { runtime, run } = await embedded();
    const out = await run({ reset: true, filter: PAID });
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(runtime.getSnapshot().draft.layout).toBe('table');
  });

  it('takes no filter without a reset', async () => {
    const { runtime, run } = await embedded();
    const before = runtime.getSnapshot().draft;
    expect(await run({ refresh: true, filter: PAID })).toMatchObject({
      ok: false,
      code: 'forbidden',
    });
    expect(runtime.getSnapshot().draft).toBe(before);
  });
});
