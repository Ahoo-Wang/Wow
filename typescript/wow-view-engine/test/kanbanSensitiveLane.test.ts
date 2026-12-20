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
 * No kanban groups by a field whose values are withheld from the assistant:
 * a board's lanes show each record's value, and their order and counts
 * would tell it where the value itself is masked.
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import {
  emptyDashboardConfig,
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordViewConfig,
} from '../src/index.js';
import { switchLayout } from '../src/react/recordLayout.js';
import type { RecordViewRuntime } from '../src/runtime/index.js';
import {
  defaultKanbanSpec,
  isLaneField,
  laneFields,
  validateKanban,
} from '../src/record/kanban.js';
import { memorySource } from '../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../src/tools/index.js';
import { ordersDefinition, recordConfig } from './fixtures.js';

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

function definition(fields: readonly FieldDefinition[]): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'kanban'] },
    fields: [...base.fields, ...fields],
  };
}

const TIER = laneField('tier', { level: 'confidential', comparable: true });
const MASKED = laneField('code', {
  level: 'internal',
  comparable: true,
  mask: '***',
});
const STAGE = laneField('stage');

describe('a field withheld from the assistant is no lane field', () => {
  it.each([
    ['a confidential level', TIER, false],
    ['a mask', MASKED, false],
    ['no sensitivity', STAGE, true],
  ])('a field with %s', (_n, field, lane) => {
    expect(isLaneField(field)).toBe(lane);
  });

  it('offers only the others as lane fields, and lays the default kanban out by the first of them', () => {
    const def = definition([TIER, STAGE]);
    expect(laneFields(def).map(field => field.name)).toEqual(['stage']);
    expect(defaultKanbanSpec(def)?.lane).toBe('stage');
  });

  it('lays out no default kanban where the only lane field is withheld', () => {
    expect(defaultKanbanSpec(definition([TIER]))).toBeUndefined();
  });

  it('refuses a kanban that names a withheld field, saying why', () => {
    const issues = validateKanban(
      definition([TIER, STAGE]),
      recordConfig({ layout: 'kanban', kanban: { lane: 'tier' } }),
    );
    expect(issues).toEqual([
      expect.objectContaining({
        code: 'record.kanban.lane-sensitive',
        severity: 'error',
        params: { field: 'tier' },
      }),
    ]);
  });

  it('refuses at admission a definition whose view lays a kanban out by one', () => {
    const def: DataViewDefinition = {
      ...definition([TIER, STAGE]),
      views: [
        {
          id: 'board',
          title: 'Board',
          config: recordConfig({ layout: 'kanban', kanban: { lane: 'tier' } }),
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    expect(engine.definitionIssues('orders')).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ code: 'record.kanban.lane-sensitive' }),
      ]),
    );
    engine.dispose();
  });
});

describe('the doors a kanban over a withheld field had to the assistant are closed by admission', () => {
  it('dashboard_control adds no owned panel laid out by one', async () => {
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

  it('a drill into such a definition lays out its default kanban by a lane field that is not withheld', () => {
    const def = definition([TIER, STAGE]);
    expect(defaultKanbanSpec(def)).toEqual({ lane: 'stage' });
  });
});

describe('a definition whose every lane field is withheld', () => {
  function engineOf(
    layouts: readonly ('table' | 'kanban')[],
    layout?: 'table' | 'kanban',
  ) {
    const def: DataViewDefinition = {
      ...definition([TIER]),
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: [...layouts],
        ...(layout ? { defaults: { layout } } : {}),
      },
    };
    return new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
  }

  it('is admitted with a warning where its default layout is not the kanban', () => {
    const engine = engineOf(['table', 'kanban']);
    const issues = engine.definitionIssues('orders');
    expect(issues).toEqual([
      expect.objectContaining({
        code: 'definition.record.kanban-lane-withheld',
        severity: 'warning',
        params: { fields: 'tier' },
      }),
    ]);
    engine.dispose();
  });

  it.each([
    ['first layout', ['kanban', 'table'] as const, undefined],
    ['declared default', ['table', 'kanban'] as const, 'kanban' as const],
  ])(
    'is refused where the kanban is its default layout (%s)',
    (_n, layouts, layout) => {
      const engine = engineOf(layouts, layout);
      expect(engine.definitionIssues('orders')).toEqual(
        expect.arrayContaining([
          expect.objectContaining({
            code: 'definition.record.kanban-lane-withheld',
            severity: 'error',
          }),
        ]),
      );
      engine.dispose();
    },
  );
});

describe('switching a view to the kanban', () => {
  it('replaces a stored lane that is withheld by the default lane', async () => {
    const def: DataViewDefinition = {
      ...definition([TIER, STAGE]),
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({ layout: 'table', kanban: { lane: 'tier' } }),
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    const patches: Partial<RecordViewConfig>[] = [];
    switchLayout(runtime, 'kanban', patch => patches.push(patch));
    expect(patches[0]?.kanban?.lane).toBe('stage');
    engine.dispose();
  });
});
