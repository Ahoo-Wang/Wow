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
import {
  closedKanbanRefusal,
  isClosedKanban,
  isClosedKanbanEntry,
  isSensitiveKanban,
  recordPagingOf,
} from '../../src/view/inspectRecord.js';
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

describe('kanban guard on partial runtime snapshot without applied', () => {
  it('returns false without throwing TypeError when config or snapshot.applied is missing', async () => {
    expect(isSensitiveKanban(undefined, () => true)).toBe(false);
    expect(isSensitiveKanban(null, () => true)).toBe(false);

    const partialRuntime = {
      kind: 'record',
      definition: definition([TIER, STAGE]),
      getSnapshot: () => ({
        result: null,
        draft: recordConfig(),
      }),
    } as unknown as RecordViewRuntime;

    expect(isClosedKanban(partialRuntime)).toBe(false);
    expect(
      closedKanbanRefusal({
        kind: 'record',
        targetId: 'orders',
        surfaceRole: 'workbench',
        runtime: partialRuntime,
        editable: false,
      } as never),
    ).toBeUndefined();

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders',
      surfaceRole: 'workbench',
      runtime: partialRuntime,
      editable: false,
    } as never);
    const entry = registry.getSnapshot().surfaces[0]!;
    expect(isClosedKanbanEntry(entry, undefined)).toBe(false);

    const explore = createViewEngineTools({
      registry,
      profile: 'full',
    }).find(tool => tool.name === 'view_explore')!;
    const out = (await explore.execute(
      { targetId: 'orders', action: 'export_csv' },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
    expect(out.ok).toBe(false);
    expect(out.code).not.toBe('forbidden');
  });

  it('stays closed on a partial snapshot missing applied when draft is a sensitive kanban or result carries unverified lanes', () => {
    const sensitiveDraftRuntime = {
      kind: 'record',
      definition: definition([TIER, STAGE]),
      getSnapshot: () => ({
        result: {
          data: {
            kind: 'record',
            view: {
              rows: [],
              lanes: [{ id: 'A', label: 'A', total: 7, rows: [], next: null }],
              paging: {
                mode: 'paged',
                index: 1,
                size: 20,
                total: 7,
                hasNext: true,
              },
            },
          },
        },
        draft: recordConfig({ layout: 'kanban', kanban: { lane: 'tier' } }),
      }),
    } as unknown as RecordViewRuntime;

    expect(isClosedKanban(sensitiveDraftRuntime)).toBe(true);
    expect(
      closedKanbanRefusal({
        kind: 'record',
        targetId: 'orders',
        surfaceRole: 'workbench',
        runtime: sensitiveDraftRuntime,
        editable: false,
      } as never),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(recordPagingOf(sensitiveDraftRuntime)).toBeNull();

    const unverifiedLanesRuntime = {
      kind: 'record',
      definition: definition([TIER, STAGE]),
      getSnapshot: () => ({
        result: {
          data: {
            kind: 'record',
            view: {
              rows: [],
              lanes: [{ id: 'A', label: 'A', total: 7, rows: [], next: null }],
              paging: {
                mode: 'paged',
                index: 1,
                size: 20,
                total: 7,
                hasNext: true,
              },
            },
          },
        },
      }),
    } as unknown as RecordViewRuntime;

    expect(isClosedKanban(unverifiedLanesRuntime)).toBe(true);
    expect(recordPagingOf(unverifiedLanesRuntime)).toBeNull();
  });

  it('stays closed when only a table draft stands beside lanes of an unknown question', () => {
    const tableDraftRuntime = {
      kind: 'record',
      definition: definition([TIER, STAGE]),
      getSnapshot: () => ({
        result: {
          data: {
            kind: 'record',
            view: {
              rows: [],
              lanes: [{ id: 'A', label: 'A', total: 7, rows: [], next: null }],
              paging: {
                mode: 'paged',
                index: 1,
                size: 20,
                total: 7,
                hasNext: true,
              },
            },
          },
        },
        draft: recordConfig({ layout: 'table' }),
      }),
    } as unknown as RecordViewRuntime;

    expect(isClosedKanban(tableDraftRuntime)).toBe(true);
    expect(
      closedKanbanRefusal({
        kind: 'record',
        targetId: 'orders',
        surfaceRole: 'workbench',
        runtime: tableDraftRuntime,
        editable: false,
      } as never),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(recordPagingOf(tableDraftRuntime)).toBeNull();
  });
});
