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
 * The record controller: the columns and rows it hands a table, the sort,
 * paging and layout commands it writes back, which rows are selected, and
 * the page sizes a runtime's limits leave on offer.
 */

import type { PagedList } from '@ahoo-wang/wow-client/dsl';
import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  DEFAULT_RUNTIME_LIMITS,
  MemoryViewStore,
  ViewEngine,
  type RecordViewRuntime,
  type ViewSource,
} from '../src/index.js';
import { comparePending } from '../src/runtime/pending.js';
import { useOpenView, useRecordTable } from '../src/react/index.js';
import {
  mine,
  ordersDefinition,
  recordConfig,
  ROWS,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { engineWith } from './fixtures/hooks.js';
import {
  AggregationFunction,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

describe('useRecordTable', () => {
  async function openTable(source?: ViewSource) {
    const { engine } = engineWith({ source });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return {
        opened,
        table: useRecordTable(opened.runtime as RecordViewRuntime | null),
      };
    });
    await waitFor(() => expect(result.current.table.status).toBe('success'));
    return result;
  }

  /** More rows than one page holds, so there is a next page to move to. */
  function manyPages(): ViewSource {
    return testSource({
      paged: vi.fn(() =>
        Promise.resolve({ total: 200, exact: true, list: [...ROWS] }),
      ),
    });
  }

  it('is inert without a runtime', () => {
    const { result } = renderHook(() => useRecordTable(null));

    expect(result.current).toMatchObject({
      columns: [],
      rows: [],
      paging: null,
      status: 'idle',
      pageSize: 0,
      layout: 'table',
      layouts: [],
      selectedRows: [],
    });
    expect(result.current.sortOf('id')).toBeNull();
    expect(result.current.pinnedOf('id')).toBe(false);
    expect(result.current.summaryOf('amount')).toBeNull();
    expect(result.current.isSelected('o-1')).toBe(false);
    expect(() => {
      result.current.toggleSort('id');
      result.current.setSort([
        { field: 'amount', direction: SortDirection.ASC },
      ]);
      result.current.toggle('o-1');
      result.current.toggleAll();
      result.current.clearSelection();
      result.current.setColumns(['id']);
      result.current.setColumnOrder(['id']);
      result.current.setPinned('id', true);
      result.current.setSummary('amount', AggregationFunction.SUM);
      result.current.setLayout('card');
      result.current.setPageSize(10);
      result.current.goTo(2);
      result.current.next();
      result.current.previous();
      result.current.refresh();
    }).not.toThrow();
  });

  /**
   * A size above `maxPageSize` is refused by `validateRecord`, so offering
   * one is offering a way to break the view: the user picks 100 from a list
   * the UI drew and the config stops running. The ladder is cut to what the
   * runtime was admitted under.
   */
  it('offers only the page sizes the limits admit', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: [mine] }),
      limits: { ...DEFAULT_RUNTIME_LIMITS, maxPageSize: 50 },
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));

    expect(result.current.pageSizes).toEqual([10, 20, 50]);
  });

  /** The ladder is the engine's: a product hands its own in with the budgets. */
  it('offers the page sizes the limits name', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: [mine] }),
      limits: { ...DEFAULT_RUNTIME_LIMITS, pageSizes: [15, 30, 60] },
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));

    // The saved size (20) is folded in beside the product's own rungs.
    expect(result.current.pageSizes).toEqual([15, 20, 30, 60]);
  });

  /** Whatever it is: a select whose value is not an item of it shows nothing. */
  it('folds the size in force into the ladder', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({
        instances: [{ ...mine, config: recordConfig({ pageSize: 25 }) }],
      }),
      limits: { ...DEFAULT_RUNTIME_LIMITS, maxPageSize: 50 },
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));

    expect(result.current.pageSizes).toEqual([10, 20, 25, 50]);
  });

  /**
   * A page of cards is read in rows: the card ladder is whole rows at every
   * width (multiples of 12), and a layout switch moves the size to the
   * nearest rung of the other ladder in the same edit — and back again.
   */
  it('offers whole rows of cards, and moves the size between ladders', async () => {
    const result = await openTable();
    expect(result.current.table.pageSizes).toEqual([10, 20, 50, 100]);

    act(() => result.current.table.setLayout('card'));
    await waitFor(() => expect(result.current.table.pageSize).toBe(24));
    expect(result.current.table.pageSizes).toEqual([12, 24, 48, 96]);

    act(() => result.current.table.setLayout('table'));
    await waitFor(() => expect(result.current.table.pageSize).toBe(20));
    expect(result.current.table.pageSizes).toEqual([10, 20, 50, 100]);
  });

  it('offers the layouts the definition allows', async () => {
    const result = await openTable();

    // A switcher offers these and nothing else — and nothing at all below two.
    expect(result.current.table.layouts).toEqual(['table', 'card']);
  });

  it('gives the selected rows in result order', async () => {
    const result = await openTable();

    act(() => result.current.table.toggle('o-2'));
    act(() => result.current.table.toggle('o-1'));

    // Clicked in reverse, listed as the table lists them: a bulk action names
    // what it is about to touch, and the list has to read like the rows above.
    expect(result.current.table.selection).toEqual(['o-2', 'o-1']);
    expect(result.current.table.selectedRows.map(row => row.key)).toEqual([
      'o-1',
      'o-2',
    ]);

    act(() => result.current.table.clearSelection());
    expect(result.current.table.selectedRows).toEqual([]);
  });

  it('keeps the priority of a column when its direction changes', async () => {
    const result = await openTable();

    act(() => result.current.table.toggleSort('amount'));
    act(() => result.current.table.toggleSort('id'));
    act(() => result.current.table.toggleSort('amount'));

    expect(result.current.table.sort).toEqual([
      { field: 'amount', direction: SortDirection.DESC },
      { field: 'id', direction: SortDirection.ASC },
    ]);
  });

  /**
   * A sort edits and applies in one go — unless the draft holds an error,
   * when `apply` does not land: the header then shows the draft's sort over
   * rows that were fetched under the old one. D17-6 makes that "changed,
   * not applied", the same credential the filter editor's Apply wears.
   */
  it('leaves a sort whose apply was refused pending', async () => {
    const result = await openTable();
    const runtime = () => result.current.opened.runtime as RecordViewRuntime;
    const snapshot = () => runtime().getSnapshot();
    const report = () =>
      comparePending(snapshot().draft, snapshot().applied, snapshot().issues);

    act(() =>
      runtime().edit({
        filter: {
          op: 'and',
          children: [
            { field: 'nowhere', operator: FilterOperator.EQ, value: 1 },
          ],
        },
      }),
    );
    expect(snapshot().issues.some(found => found.severity === 'error')).toBe(
      true,
    );

    act(() => result.current.table.toggleSort('amount'));

    // The draft moved, the applied config did not, and the report says so:
    // the refused condition and the sort, one each.
    expect(result.current.table.sortOf('amount')).toBe(SortDirection.ASC);
    expect(snapshot().applied.sort).toEqual([]);
    expect(report()).toEqual({ pending: true, count: 2, conditions: true });
  });

  /**
   * Table or cards draw the same rows, so switching is complete the moment
   * it is done: no dot, nothing to apply (D17-6 counts what the query sees).
   */
  it('does not count a layout switch as an edit waiting for apply', async () => {
    const result = await openTable();
    const runtime = () => result.current.opened.runtime as RecordViewRuntime;
    const snapshot = () => runtime().getSnapshot();

    act(() => result.current.table.setLayout('card'));

    expect(snapshot().draft.layout).toBe('card');
    expect(
      comparePending(snapshot().draft, snapshot().applied, snapshot().issues),
    ).toEqual({ pending: false, count: 0, conditions: false });
  });

  it('cycles a column through ascending, descending and off', async () => {
    const result = await openTable();

    act(() => result.current.table.toggleSort('amount'));
    expect(result.current.table.sortOf('amount')).toBe(SortDirection.ASC);

    act(() => result.current.table.toggleSort('amount'));
    expect(result.current.table.sortOf('amount')).toBe(SortDirection.DESC);

    act(() => result.current.table.toggleSort('amount'));
    expect(result.current.table.sort).toEqual([]);
  });

  it('selects rows of the current result and clears them', async () => {
    const result = await openTable();

    act(() => result.current.table.toggleAll());
    expect(result.current.table.selection).toEqual(['o-1', 'o-2']);

    act(() => result.current.table.toggle('o-1'));
    expect(result.current.table.isSelected('o-1')).toBe(false);

    act(() => result.current.table.toggleAll());
    expect(result.current.table.selection).toEqual(['o-1', 'o-2']);

    act(() => result.current.table.clearSelection());
    expect(result.current.table.selection).toEqual([]);
  });

  it('moves between pages and stops at the first', async () => {
    const result = await openTable(manyPages());

    act(() => result.current.table.previous());
    expect(result.current.table.paging).toMatchObject({ index: 1 });

    act(() => result.current.table.next());
    await waitFor(() =>
      expect(result.current.table.paging).toMatchObject({ index: 2 }),
    );

    act(() => result.current.table.previous());
    await waitFor(() =>
      expect(result.current.table.paging).toMatchObject({ index: 1 }),
    );

    act(() => result.current.table.goTo(4));
    await waitFor(() =>
      expect(result.current.table.paging).toMatchObject({ index: 4 }),
    );
  });

  /**
   * The paged source says how many rows there are, and Next asked for the
   * page after the last one anyway: an empty result that reads exactly like
   * a filter matching nothing.
   */
  it('stops at the last page rather than asking past it', async () => {
    const result = await openTable();

    expect(result.current.table.hasNext).toBe(false);
    act(() => result.current.table.next());

    expect(result.current.table.paging).toMatchObject({ index: 1 });
  });

  /**
   * Wow over Elasticsearch refuses a page whose `index × size` passes
   * 10 000, and the pager offered all 31 205 pages of 624 100 rows anyway:
   * page 600 came back a 400. With the window declared, the pages stop
   * inside it, and a jump past the last one lands on it instead.
   */
  it('stops at the source window, and a jump past it lands on its last page', async () => {
    const paged = vi.fn(() =>
      Promise.resolve({ total: 624_100, exact: true, list: [...ROWS] }),
    );
    const { engine } = engineWith({
      source: testSource({ paged }),
      definitions: [
        ordersDefinition({
          record: {
            rowKey: 'id',
            paging: 'paged',
            layouts: ['table', 'card'],
            maxWindow: 10_000,
          },
        }),
      ],
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));

    expect(result.current.paging).toMatchObject({
      mode: 'paged',
      size: 20,
      pages: 500,
      reachable: 10_000,
    });

    act(() => result.current.goTo(600));
    await waitFor(() =>
      expect(result.current.paging).toMatchObject({ index: 500 }),
    );
    expect(paged).toHaveBeenLastCalledWith(
      expect.objectContaining({ pagination: { index: 500, size: 20 } }),
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );

    // The last reachable page is the last page: Next asks nothing further.
    expect(result.current.hasNext).toBe(false);
    const asked = paged.mock.calls.length;
    act(() => result.current.next());
    expect(paged).toHaveBeenCalledTimes(asked);
  });

  /**
   * The pages are the result's, not the draft's: while a new page size is
   * on its way the rows, the page and the total on screen are all the old
   * size's, and dividing that total by the new size described a result
   * nobody had seen.
   */
  it('counts the pages by the size that ran, not the one on its way', async () => {
    let answer: (() => void) | undefined;
    const paged = vi.fn((query: { pagination?: { size: number } }) =>
      query.pagination?.size === 50
        ? new Promise<PagedList<object>>(resolve => {
            answer = () =>
              resolve({ total: 200, exact: true, list: [...ROWS] });
          })
        : Promise.resolve({ total: 200, exact: true, list: [...ROWS] }),
    );
    const result = await openTable(testSource({ paged }));
    expect(result.current.table.paging).toMatchObject({ size: 20, pages: 10 });

    act(() => result.current.table.setPageSize(50));
    await waitFor(() => expect(result.current.table.status).toBe('loading'));
    // The select says what was asked for; the pager, what ran.
    expect(result.current.table.pageSize).toBe(50);
    expect(result.current.table.paging).toMatchObject({ size: 20, pages: 10 });

    await act(async () => answer?.());
    await waitFor(() =>
      expect(result.current.table.paging).toMatchObject({ size: 50, pages: 4 }),
    );
  });

  it('follows a cursor when the definition declares one', async () => {
    const { engine } = engineWith();
    const definition = ordersDefinition({
      record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
    });
    const cursorEngine = new ViewEngine({
      resources: resourcesOf([definition], () => testSource()),
      store: new MemoryViewStore({ instances: [mine] }),
    });
    void engine;

    const { result } = renderHook(() => {
      const opened = useOpenView(cursorEngine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));

    expect(result.current.paging).toEqual({
      mode: 'cursor',
      nextCursor: 'cursor-2',
      hasNext: true,
    });
    act(() => result.current.previous());
    act(() => result.current.next());
    await waitFor(() => expect(result.current.status).toBe('success'));
  });

  /**
   * The card half of the config is what a card list renders. Without it the
   * UI fell back to the table's columns, so every card setting a user saved
   * was stored and then ignored.
   */
  it('projects the card the config saved, with its labels resolved', async () => {
    const result = await openTable();

    expect(result.current.table.card).toEqual({
      title: 'id',
      // The title and each field carry how their values show.
      titleField: {
        field: 'id',
        label: 'Order',
        kind: 'string',
        cell: 'string',
      },
      fields: [
        { field: 'amount', label: 'Amount', kind: 'number', cell: 'number' },
      ],
    });
  });

  /**
   * The column settings need the row key and the picker groups; the
   * controller hands them on, so the UI never reads the definition for them.
   */
  it('hands on the row key and the picker groups', async () => {
    const groups = [{ id: 'money', label: 'Money', fields: ['amount'] }];
    const { engine } = engineWith({
      definitions: [ordersDefinition({ fieldGroups: groups })],
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));

    expect(result.current.rowKey).toBe('id');
    expect(result.current.fieldGroups).toEqual(groups);
  });

  it('changes layout, columns and page size', async () => {
    const result = await openTable();

    act(() => result.current.table.setLayout('card'));
    expect(result.current.table.layout).toBe('card');

    act(() => result.current.table.setColumns(['id', 'warehouse']));
    await waitFor(() =>
      expect(result.current.table.columns.map(column => column.field)).toEqual([
        'id',
        'warehouse',
      ]),
    );
    // The columns of the draft are all of them, the switched-off one among
    // them: `amount` keeps its place so it can be switched back on there.
    expect(result.current.table.columnFields).toEqual([
      'id',
      'amount',
      'warehouse',
    ]);
    expect(result.current.table.hiddenOf('amount')).toBe(true);

    act(() => result.current.table.setPageSize(5));
    await waitFor(() => expect(result.current.table.pageSize).toBe(5));
  });

  it('keeps the width and pinning of a column it keeps', async () => {
    const { engine } = engineWith({
      instances: [
        {
          ...mine,
          config: recordConfig({
            table: {
              columns: [
                { field: 'id', width: 120, pinned: true },
                { field: 'amount' },
              ],
            },
          }),
        },
      ],
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));

    act(() => result.current.setColumns(['id', 'warehouse']));

    await waitFor(() =>
      expect(result.current.columns[0]).toMatchObject({
        field: 'id',
        width: 120,
        pinned: 'left',
      }),
    );
  });

  it('ignores a page number on a cursor source and a next with no cursor', async () => {
    const definition = ordersDefinition({
      record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
    });
    const source = testSource({
      cursor: vi.fn(() => Promise.resolve({ nextCursor: null, list: [] })),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition], () => source),
      store: new MemoryViewStore({ instances: [mine] }),
    });
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return useRecordTable(opened.runtime as RecordViewRuntime | null);
    });
    await waitFor(() => expect(result.current.status).toBe('success'));
    expect(source.cursor).toHaveBeenCalledTimes(1);

    act(() => result.current.goTo(3));
    act(() => result.current.next());

    // A page number means nothing here, and the sequence has ended.
    expect(source.cursor).toHaveBeenCalledTimes(1);
  });

  it('reports a failed query', async () => {
    const result = await openTable(
      testSource({
        paged: vi
          .fn()
          .mockResolvedValueOnce({ total: 0, exact: true, list: [] })
          .mockRejectedValue(new Error('gateway down')),
      }),
    );

    act(() => result.current.table.refresh());

    await waitFor(() => expect(result.current.table.status).toBe('error'));
    expect(result.current.table.error?.code).toBe('runtime.query.failed');
  });
});
