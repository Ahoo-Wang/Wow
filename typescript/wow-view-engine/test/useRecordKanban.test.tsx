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

import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type RecordData,
  type RecordViewRuntime,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import { MAX_KANBAN_LANES } from '../src/model/record.js';
import type { CursorPage } from '@ahoo-wang/wow-client/dsl';
import {
  useOpenView,
  useRecordKanban,
  useRecordTable,
} from '../src/react/index.js';
import { memorySource } from '../src/testing/index.js';
import { deferred, resourcesOf } from './fixtures.js';
import {
  DEALS,
  STAGES,
  dealsDefinition,
  dealsKanban,
  kanbanConfig,
  pagedDealsDefinition,
} from './fixtures/kanban.js';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

const PRIORITIES = [
  { value: 'P1', label: 'Urgent' },
  { value: 'P2', label: 'Normal' },
];

function definition() {
  return dealsDefinition({
    fields: [
      { name: 'id', label: 'Deal', kind: 'string', sortable: true },
      { name: 'stage', label: 'Stage', kind: 'enum', options: STAGES },
      {
        name: 'priority',
        label: 'Priority',
        kind: 'enum',
        options: PRIORITIES,
      },
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
    ],
  });
}

async function openHook(
  instance: ViewInstance = dealsKanban,
  source: ViewSource = memorySource(DEALS),
  deals: DataViewDefinition = definition(),
) {
  const engine = new ViewEngine({
    resources: resourcesOf([deals], () => source),
    store: new MemoryViewStore({ instances: [instance] }),
  });
  const { result } = renderHook(() => {
    const opened = useOpenView(engine, instance.id);
    const runtime = opened.runtime as RecordViewRuntime | null;
    return {
      runtime,
      table: useRecordTable(runtime),
      kanban: useRecordKanban(runtime),
    };
  });
  await waitFor(() => expect(result.current.table.status).toBe('success'));
  return result;
}

describe('useRecordKanban', () => {
  it('hands on the lanes that ran, the lane fields and the options of the one in use', async () => {
    const result = await openHook();
    const { kanban } = result.current;
    expect(kanban.lanes.map(lane => lane.label)).toEqual([
      'Lead',
      'Won',
      'Lost',
      '',
    ]);
    expect(kanban.laneFields.map(field => field.name)).toEqual([
      'stage',
      'priority',
    ]);
    expect(kanban.laneOptions).toBe(STAGES);
    expect(kanban.spec).toEqual({ lane: 'stage' });
    expect(kanban.maxLanes).toBe(MAX_KANBAN_LANES);
  });

  // Asked for the whole, a next page reads every lane from its first again.
  it.each([
    ['by number', pagedDealsDefinition()],
    ['by cursor', definition()],
  ])(
    'turns no page of the whole while a lane has more, over a source paged %s',
    async (_paged, deals) => {
      const won = ['w-1', 'w-2', 'w-3', 'w-4', 'w-5'];
      const result = await openHook(
        dealsKanban,
        memorySource([
          { id: 'l-1', stage: 'LEAD' },
          ...won.map(id => ({ id, stage: 'WON' })),
        ]),
        deals,
      );
      const { lanes } = result.current.kanban;
      act(() => result.current.kanban.loadLane(lanes[1]!.id));
      await waitFor(() => expect(result.current.table.rows).toHaveLength(5));
      act(() => result.current.table.select(['w-3']));
      expect(result.current.table.hasNext).toBe(true);

      act(() => result.current.table.next());

      const { status, rows, selection } = result.current.table;
      expect({ status, rows: rows.map(row => row.key), selection }).toEqual({
        status: 'success',
        rows: ['l-1', 'w-1', 'w-2', 'w-3', 'w-4'],
        selection: ['w-3'],
      });
    },
  );

  it('runs a lane folded away, and puts it back as the JSON it was', async () => {
    const result = await openHook();
    act(() => result.current.kanban.setKanban({ hidden: ['WON'] }));
    await waitFor(() =>
      expect(result.current.kanban.lanes.map(lane => lane.label)).toEqual([
        'Lead',
        'Lost',
        '',
      ]),
    );
    expect(result.current.kanban.folded).toBe(true);
    act(() => result.current.kanban.setKanban({ hidden: [] }));
    expect(result.current.runtime?.getSnapshot().draft.kanban).toEqual({
      lane: 'stage',
    });
    expect(result.current.runtime?.getSnapshot().dirty).toBe(false);
  });

  it("starts a new lane field with its own lanes, not the last one's folds", async () => {
    const result = await openHook({
      ...dealsKanban,
      config: kanbanConfig({ kanban: { lane: 'stage', hidden: ['WON'] } }),
    });
    act(() => result.current.kanban.setKanban({ lane: 'priority' }));
    expect(result.current.kanban.spec).toEqual({ lane: 'priority' });
    expect(result.current.kanban.laneOptions).toBe(PRIORITIES);
  });

  it('waits for Apply while a condition waits, like every one-press edit', async () => {
    const result = await openHook();
    const runtime = result.current.runtime!;
    act(() =>
      runtime.edit({
        filter: {
          op: 'and',
          children: [
            { field: 'amount', operator: FilterOperator.GT, value: 10 },
          ],
        },
      }),
    );
    act(() => result.current.kanban.setKanban({ hidden: ['LOST'] }));
    expect(runtime.getSnapshot().applied.kanban).toEqual({ lane: 'stage' });
  });

  it('spins the lane loading more until its cards land, and only that one', async () => {
    const memory = memorySource(DEALS);
    const held = deferred<CursorPage<RecordData>>();
    let holding = false;
    const result = await openHook(dealsKanban, {
      ...memory,
      cursor: (query, options) =>
        holding ? held.promise : memory.cursor(query, options),
    });
    const [lead, won] = result.current.kanban.lanes;
    holding = true;
    // A lane with nothing more asks nothing, and spins nothing.
    act(() => result.current.kanban.loadLane(won!.id));
    expect(result.current.kanban.loadingLane).toBeNull();
    act(() => result.current.kanban.loadLane(lead!.id));
    expect(result.current.kanban.loadingLane).toBe(lead!.id);
    await act(async () => {
      held.resolve({ list: [{ id: 'd-3', stage: 'LEAD' }], nextCursor: null });
      await held.promise;
    });
    await waitFor(() => expect(result.current.kanban.loadingLane).toBeNull());
    expect(result.current.kanban.lanes[0]?.rows).toHaveLength(3);
  });

  it('leaves loaded lane cards and selection intact on goTo(2) under a paged kanban (#10505)', async () => {
    const twoLaneDef: DataViewDefinition = {
      ...pagedDealsDefinition(),
      fields: [
        { name: 'id', label: 'Deal', kind: 'string', sortable: true },
        {
          name: 'stage',
          label: 'Stage',
          kind: 'enum',
          options: [
            { value: 'LEAD', label: 'Lead' },
            { value: 'WON', label: 'Won' },
          ],
        },
        { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      ],
    };
    const rows = [
      { id: 'l-1', stage: 'LEAD', amount: 10 },
      { id: 'w-1', stage: 'WON', amount: 20 },
      { id: 'w-2', stage: 'WON', amount: 30 },
      { id: 'w-3', stage: 'WON', amount: 40 },
    ];
    const source = memorySource(rows);
    const asked = vi.spyOn(source, 'paged');
    const result = await openHook(dealsKanban, source, twoLaneDef);
    const [, won] = result.current.kanban.lanes;
    expect(won?.rows.map(row => row.key)).toEqual(['w-1', 'w-2']);

    act(() => result.current.kanban.loadLane(won!.id));
    await waitFor(() =>
      expect(result.current.kanban.lanes[1]?.rows.map(row => row.key)).toEqual([
        'w-1',
        'w-2',
        'w-3',
      ]),
    );
    act(() => result.current.table.select(['w-3']));
    const callsBefore = asked.mock.calls.length;

    act(() => {
      result.current.table.goTo(2);
      result.current.table.previous();
    });

    expect(asked.mock.calls.length).toBe(callsBefore);
    expect(result.current.kanban.lanes[0]?.rows.map(row => row.key)).toEqual([
      'l-1',
    ]);
    expect(result.current.kanban.lanes[1]?.rows.map(row => row.key)).toEqual([
      'w-1',
      'w-2',
      'w-3',
    ]);
    expect(result.current.table.selection).toEqual(['w-3']);
  });
});

describe('useRecordKanban without a runtime', () => {
  it('has no lanes, and its commands do nothing', () => {
    const { result } = renderHook(() => useRecordKanban(null));
    expect(result.current).toMatchObject({
      lanes: [],
      folded: false,
      loadingLane: null,
      spec: null,
      laneFields: [],
      laneOptions: [],
    });
    act(() => result.current.loadLane('option:"LEAD"'));
    act(() => result.current.setKanban({ hidden: ['WON'] }));
    expect(result.current.spec).toBeNull();
  });

  it('writes nothing for a definition with no lane field', async () => {
    const none = {
      ...dealsKanban,
      config: kanbanConfig({ layout: 'table', kanban: undefined }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          dealsDefinition({
            fields: [
              { name: 'id', label: 'Deal', kind: 'string', sortable: true },
            ],
            record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
          }),
        ],
        () => memorySource(DEALS),
      ),
      store: new MemoryViewStore({ instances: [none] }),
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, none.id);
      const runtime = opened.runtime as RecordViewRuntime | null;
      return { runtime, kanban: useRecordKanban(runtime) };
    });
    await waitFor(() => expect(result.current.runtime).not.toBeNull());
    act(() => result.current.kanban.setKanban({ lane: 'stage' }));
    expect(result.current.runtime?.getSnapshot().draft.kanban).toBeUndefined();
  });
});

describe("useRecordTable's switch into a kanban", () => {
  it('writes the definition’s kanban half in and runs it', async () => {
    const result = await openHook({
      ...dealsKanban,
      config: kanbanConfig({ layout: 'table', kanban: undefined }),
    });
    act(() => result.current.table.setLayout('kanban'));
    expect(result.current.runtime?.getSnapshot().draft.kanban).toEqual({
      lane: 'stage',
    });
    await waitFor(() =>
      expect(result.current.kanban.lanes.length).toBeGreaterThan(0),
    );
  });

  it('runs a switch back out of it', async () => {
    const result = await openHook({
      ...dealsKanban,
      config: kanbanConfig({ kanban: { lane: 'stage', hidden: ['WON'] } }),
    });
    act(() => result.current.table.setLayout('card'));
    await waitFor(() =>
      expect(result.current.runtime?.getSnapshot().result?.own.layout).toBe(
        'card',
      ),
    );
    expect(result.current.kanban.lanes).toEqual([]);
    // The kanban half is kept for the way back; the cards leave nothing out.
    expect(result.current.kanban.folded).toBe(false);
  });
});
