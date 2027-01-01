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
  FilterOperator,
  type CursorQuery,
  type PagedQuery,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  isRecordRuntime,
  DEFAULT_RUNTIME_LIMITS,
  isExportCancelledError,
  type DataViewDefinition,
  type RecordData,
  type RecordViewConfig,
  type RecordViewRuntime,
  type RuntimeLimits,
  type ViewSource,
} from '../src/index.js';
import {
  RecordDataViewRuntime,
  dataViewRuntime,
} from '../src/runtime/recordRuntime.js';
import { exportPlan } from '../src/runtime/exportRows.js';
import { RequestRunner } from '../src/runtime/requestRunner.js';
import { recordSource } from '../src/runtime/source.js';
import {
  analysisConfig,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testLabels,
  testSource,
} from './fixtures.js';

/** As many orders as asked for, `o-1` … `o-n`. */
function orders(count: number, from = 1): RecordData[] {
  return Array.from({ length: count }, (_row, index) => ({
    id: `o-${from + index}`,
    amount: (from + index) * 10,
  }));
}

/**
 * A paged source over `rows`, answering each request the way a service does.
 * Every call is recorded, so a test can say how the pages were asked for.
 */
function pagedSource(rows: RecordData[], total = rows.length): ViewSource {
  return testSource({
    paged: vi.fn((query: PagedQuery) => {
      const { index, size } = query.pagination ?? { index: 1, size: 20 };
      const start = (index - 1) * size;
      return Promise.resolve({
        total,
        exact: true,
        list: rows.slice(start, start + size),
      });
    }),
  });
}

function limits(overrides: Partial<RuntimeLimits> = {}): RuntimeLimits {
  return { ...DEFAULT_RUNTIME_LIMITS, ...overrides };
}

function openRecord(options: {
  source: ViewSource;
  definition?: DataViewDefinition;
  config?: RecordViewConfig;
  limits?: RuntimeLimits;
}): RecordViewRuntime {
  return new RecordDataViewRuntime({
    id: 'runtime-1',
    definition: options.definition ?? ordersDefinition(),
    config: options.config ?? recordConfig({ pageSize: 2 }),
    title: 'Mine',
    scope: 'personal',
    kinds: builtinFieldKindRegistry,
    limits: options.limits ?? limits({ maxPageSize: 3 }),
    environment: testEnvironment().environment,
    source: recordSource(options.source),
    runner: new RequestRunner(),
    labels: testLabels(),
  }) as unknown as RecordViewRuntime;
}

describe('exporting every row the applied config matches', () => {
  it('pages the source at the runtime ceiling, not at the view page size', async () => {
    const source = pagedSource(orders(7));
    const runtime = openRecord({ source });

    const exported = await runtime.exportRows();

    expect(exported.rows).toHaveLength(7);
    expect(exported.total).toBe(7);
    expect(exported.capped).toBe(false);
    // Three requests of three, one of one: the view's own `pageSize: 2` has
    // nothing to do with how a file is fetched.
    expect(source.paged).toHaveBeenCalledTimes(3);
    const sizes = vi
      .mocked(source.paged)
      .mock.calls.map(([query]) => query.pagination);
    expect(sizes).toEqual([
      { index: 1, size: 3 },
      { index: 2, size: 3 },
      { index: 3, size: 3 },
    ]);
  });

  it('asks under the applied conditions, the scope filter included', async () => {
    const source = pagedSource(orders(2));
    const runtime = openRecord({ source });
    runtime.edit({
      filter: {
        op: 'and',
        children: [
          { field: 'status', operator: FilterOperator.EQ, value: 'PENDING' },
        ],
      },
    });
    runtime.apply();
    runtime.setScopeFilter({
      op: 'and',
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    });

    await runtime.exportRows();

    const calls = vi.mocked(source.paged).mock.calls;
    const [query] = calls[calls.length - 1];
    // Both halves of what the rows on screen were fetched under: the view's
    // own condition, and the one the host injected.
    expect(JSON.stringify(query.filter)).toContain('PENDING');
    expect(JSON.stringify(query.filter)).toContain('CN');
  });

  it('stops at the ceiling and says the file is short', async () => {
    const source = pagedSource(orders(9));
    const runtime = openRecord({ source });

    const exported = await runtime.exportRows({ max: 4 });

    expect(exported.rows.map(row => row.id)).toEqual([
      'o-1',
      'o-2',
      'o-3',
      'o-4',
    ]);
    expect(exported.capped).toBe(true);
    // Two pages of three reach the ceiling; nothing beyond it is asked for.
    expect(source.paged).toHaveBeenCalledTimes(2);
  });

  // #6912: `capped` is "the ceiling stopped it while the source still had
  // rows"; an exact count says it had none.
  it('is not capped when an exact count says every row is in, even at the ceiling', async () => {
    const source = pagedSource(orders(6));
    const runtime = openRecord({ source });

    const exported = await runtime.exportRows({ max: 6 });

    expect(exported.rows).toHaveLength(6);
    expect(exported.total).toBe(6);
    expect(exported.capped).toBe(false);
  });

  it('is capped at the ceiling when the count is only a lower bound', async () => {
    const source = testSource({
      paged: vi.fn((query: PagedQuery) => {
        const { index, size } = query.pagination ?? { index: 1, size: 20 };
        return Promise.resolve({
          total: 6,
          exact: false,
          list: orders(6).slice((index - 1) * size, index * size),
        });
      }),
    });
    const runtime = openRecord({ source });

    expect((await runtime.exportRows({ max: 6 })).capped).toBe(true);
  });

  it('never treats a paging lower bound as an exact export denominator', async () => {
    const rows = orders(5);
    const source = testSource({
      paged: vi.fn((query: PagedQuery) => {
        const { index, size } = query.pagination ?? { index: 1, size: 20 };
        return Promise.resolve({
          total: 2,
          exact: false,
          list: rows.slice((index - 1) * size, index * size),
        });
      }),
    });
    const runtime = openRecord({ source });
    const onProgress = vi.fn();

    const exported = await runtime.exportRows({ onProgress });

    expect(exported.rows).toHaveLength(5);
    expect(exported.total).toBeUndefined();
    expect(exported.capped).toBe(false);
    // Must never report (3, 2) or (5, 2) using a lower bound as denominator.
    expect(onProgress.mock.calls).toEqual([
      [3, undefined],
      [5, undefined],
    ]);
  });

  it('takes the ceiling from the limits when the caller names none', async () => {
    const source = pagedSource(orders(6));
    const runtime = openRecord({
      source,
      limits: limits({ maxPageSize: 3, maxExportRows: 3 }),
    });

    const exported = await runtime.exportRows();

    expect(exported.rows).toHaveLength(3);
    expect(exported.capped).toBe(true);
  });

  /**
   * A page past the source's paging window is refused outright, so an export
   * that went on asking would fail after fetching every row before it. It
   * stops at the last whole page inside the window instead, and says the
   * file is short.
   */
  it('stops at the source paging window, below the limits', async () => {
    const source = pagedSource(orders(9));
    const runtime = openRecord({
      source,
      definition: ordersDefinition({
        record: {
          rowKey: 'id',
          paging: 'paged',
          layouts: ['table'],
          maxWindow: 7,
        },
      }),
    });

    const exported = await runtime.exportRows();

    // Two pages of three stay inside a window of seven; the third would
    // reach row nine.
    expect(exported.rows).toHaveLength(6);
    expect(exported.capped).toBe(true);
    expect(
      vi.mocked(source.paged).mock.calls.map(([query]) => query.pagination),
    ).toEqual([
      { index: 1, size: 3 },
      { index: 2, size: 3 },
    ]);
  });

  it('shrinks its page to a window smaller than one page', async () => {
    expect(
      exportPlan({ maxExportRows: 100, maxPageSize: 200 }, { maxWindow: 50 }),
    ).toEqual({ size: 50, max: 50 });
    expect(exportPlan({ maxExportRows: 100, maxPageSize: 200 })).toEqual({
      size: 200,
      max: 100,
    });
  });

  it('stops inside the window a default Wow server serves (D42)', () => {
    // Raised past it, an export would fail on the page that reaches row
    // 10,001 (`HttpQueryGuard.maxPageWindow`), having fetched every row
    // before it.
    expect(
      exportPlan({ ...DEFAULT_RUNTIME_LIMITS, maxExportRows: 50_000 }),
    ).toEqual({ size: 100, max: 10_000 });
    // A cursor source has no window.
    expect(
      exportPlan(
        { ...DEFAULT_RUNTIME_LIMITS, maxExportRows: 50_000 },
        { paging: 'cursor' },
      ),
    ).toEqual({ size: 100, max: 50_000 });
  });

  it('reports what it has after every page', async () => {
    const source = pagedSource(orders(5));
    const runtime = openRecord({ source });
    const onProgress = vi.fn();

    await runtime.exportRows({ onProgress });

    expect(onProgress.mock.calls).toEqual([
      [3, 5],
      [5, 5],
    ]);
  });

  it('follows a cursor to the end of the result', async () => {
    const pages: Record<string, RecordData[]> = {
      '': orders(3),
      'c-2': orders(2, 4),
    };
    const source = testSource({
      cursor: vi.fn((query: CursorQuery) => {
        const list = pages[query.cursor ?? ''];
        return Promise.resolve({
          list,
          nextCursor: query.cursor ? null : 'c-2',
        });
      }),
    });
    const runtime = openRecord({
      source,
      definition: ordersDefinition({
        record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
      }),
    });

    const exported = await runtime.exportRows();

    expect(exported.rows.map(row => row.id)).toEqual([
      'o-1',
      'o-2',
      'o-3',
      'o-4',
      'o-5',
    ]);
    // A cursor source reports no total, so nobody claims one.
    expect(exported.total).toBeUndefined();
    expect(exported.capped).toBe(false);
  });

  it('stops where the signal is aborted, and says so', async () => {
    const controller = new AbortController();
    const asked: number[] = [];
    const source = testSource({
      paged: vi.fn((query: PagedQuery) => {
        asked.push(query.pagination?.index ?? 0);
        // Cancelled while the second page is in flight, which is the moment
        // a user presses the button.
        if (asked.length === 2) controller.abort();
        return Promise.resolve({ total: 99, exact: true, list: orders(3) });
      }),
    });
    const runtime = openRecord({ source });

    const caught = await runtime
      .exportRows({ signal: controller.signal })
      .catch((error: unknown) => error);

    expect(isExportCancelledError(caught)).toBe(true);
    expect(asked).toEqual([1, 2]);
  });

  // #5502: a real client rejects a read whose signal was aborted — fetch
  // rejects with the signal's reason. That is the cancel itself, not a
  // failure of the source, on a paged source and on a cursor one.
  it.each(['paged', 'cursor'] as const)(
    'says a %s read the signal called off was cancelled',
    async paging => {
      const controller = new AbortController();
      const rejectOnAbort = (
        _query: unknown,
        options?: { signal?: AbortSignal },
      ) =>
        new Promise<never>((_resolve, reject) => {
          const signal = options!.signal!;
          signal.addEventListener('abort', () => reject(signal.reason), {
            once: true,
          });
          controller.abort();
        });
      const runtime = openRecord({
        source: testSource({
          paged: vi.fn(rejectOnAbort),
          cursor: vi.fn(rejectOnAbort),
        }),
        definition: ordersDefinition({
          record: { rowKey: 'id', paging, layouts: ['table'] },
        }),
      });

      const caught = await runtime
        .exportRows({ signal: controller.signal })
        .catch((error: unknown) => error);

      expect(isExportCancelledError(caught)).toBe(true);
    },
  );

  it('still says a read that failed on its own failed', async () => {
    const runtime = openRecord({
      source: testSource({
        paged: vi.fn(() => Promise.reject(new Error('503'))),
      }),
    });

    const caught = await runtime
      .exportRows({ signal: new AbortController().signal })
      .catch((error: unknown) => error);

    expect(isExportCancelledError(caught)).toBe(false);
    expect(caught).toEqual(new Error('503'));
  });

  it('asks for nothing at all when it is cancelled before it starts', async () => {
    const source = pagedSource(orders(4));
    const runtime = openRecord({ source });

    const caught = await runtime
      .exportRows({ signal: AbortSignal.abort() })
      .catch((error: unknown) => error);

    expect(isExportCancelledError(caught)).toBe(true);
    expect(source.paged).not.toHaveBeenCalled();
  });

  it('leaves the view exactly as it was', async () => {
    const source = pagedSource(orders(7));
    const runtime = openRecord({ source });
    const before = runtime.getSnapshot();
    const seen = vi.fn();
    runtime.subscribe(seen);

    await runtime.exportRows();

    // No request of its own in the runner, no result, no notification: the
    // rows the user is reading are untouched by a file being built.
    expect(runtime.getSnapshot()).toBe(before);
    expect(seen).not.toHaveBeenCalled();
  });

  it('ends an empty page rather than asking for the next one', async () => {
    // A source that answers a full page and then nothing: without the empty
    // page ending it, a size it disagrees with would keep it going forever.
    const source = testSource({
      paged: vi.fn((query: PagedQuery) =>
        Promise.resolve({
          total: 3,
          exact: true,
          list: query.pagination?.index === 1 ? orders(3) : [],
        }),
      ),
    });
    const runtime = openRecord({ source });

    const exported = await runtime.exportRows();

    expect(exported.rows).toHaveLength(3);
    expect(source.paged).toHaveBeenCalledTimes(2);
  });

  /**
   * An analysis has no rows of its own to export, and its runtime carries
   * no export to refuse: the method is the Record runtime's alone.
   */
  it('gives a view with no rows of its own no export at all', () => {
    const runtime = dataViewRuntime({
      id: 'runtime-2',
      definition: ordersDefinition(),
      config: analysisConfig(),
      title: 'Mine',
      scope: 'personal',
      kinds: builtinFieldKindRegistry,
      limits: DEFAULT_RUNTIME_LIMITS,
      environment: testEnvironment().environment,
      source: recordSource(testSource()),
      runner: new RequestRunner(),
      labels: testLabels(),
    });

    expect(isRecordRuntime(runtime)).toBe(false);
    expect('exportRows' in runtime).toBe(false);
    runtime.dispose();
  });

  it('is a no-op once the view is closed', async () => {
    const source = pagedSource(orders(4));
    const runtime = openRecord({ source });
    runtime.dispose();

    await expect(runtime.exportRows()).rejects.toThrow(/closed/);
    expect(source.paged).not.toHaveBeenCalled();
  });

  it('refuses exportRows and fetchRecord when applied was not admitted (#9904)', async () => {
    const source = pagedSource(orders(4));
    const runtime = openRecord({
      source,
      config: recordConfig({
        filter: {
          op: 'and',
          children: [
            { field: 'unknownField', operator: 'eq' as never, value: 'x' },
          ],
        },
      }),
    });

    await expect(runtime.exportRows()).rejects.toMatchObject({
      name: 'ViewCommandError',
      issue: { code: 'filter.field.unknown' },
    });
    await expect(runtime.fetchRecord('o-1')).rejects.toMatchObject({
      name: 'ViewCommandError',
      issue: { code: 'filter.field.unknown' },
    });
    expect(source.paged).not.toHaveBeenCalled();
    runtime.dispose();
  });

  describe('when records change while pages are read (#10699)', () => {
    it('keeps each record once (first read wins) and marks changed when a record is inserted in front', async () => {
      const live = orders(5);
      const source = testSource({
        paged: vi.fn((query: PagedQuery) => {
          const { index, size } = query.pagination ?? { index: 1, size: 3 };
          if (index === 2) {
            // A new order lands at the front between page 1 and page 2,
            // pushing o-3 onto page 2 with a newer amount.
            live.unshift({ id: 'o-0', amount: 0 });
            live[3] = { id: 'o-3', amount: 999 };
          }
          const start = (index - 1) * size;
          return Promise.resolve({
            total: live.length,
            exact: true,
            list: live.slice(start, start + size),
          });
        }),
      });
      const runtime = openRecord({ source });

      const exported = await runtime.exportRows();

      expect(exported.rows.map(row => row.id)).toEqual([
        'o-1',
        'o-2',
        'o-3',
        'o-4',
        'o-5',
      ]);
      // First one read stays.
      expect(exported.rows.find(row => row.id === 'o-3')?.amount).toBe(30);
      expect(exported.changed).toBe(true);
      expect(exported.capped).toBe(false);
    });

    it('marks changed when a record is removed from an earlier page (exact total drops)', async () => {
      const live = orders(5);
      const source = testSource({
        paged: vi.fn((query: PagedQuery) => {
          const { index, size } = query.pagination ?? { index: 1, size: 3 };
          if (index === 2) {
            // o-1 leaves the filter between page 1 and page 2: page 2 shifts
            // up so o-4 is skipped and exact total drops from 5 to 4.
            live.shift();
          }
          const start = (index - 1) * size;
          return Promise.resolve({
            total: live.length,
            exact: true,
            list: live.slice(start, start + size),
          });
        }),
      });
      const runtime = openRecord({ source });

      const exported = await runtime.exportRows();

      expect(exported.rows.map(row => row.id)).toEqual([
        'o-1',
        'o-2',
        'o-3',
        'o-5',
      ]);
      expect(exported.changed).toBe(true);
      expect(exported.capped).toBe(false);
    });

    it('does not end on a page of repeats alone', async () => {
      const pages: Record<number, RecordData[]> = {
        1: orders(3, 1),
        2: orders(3, 1), // 3 records inserted in front: page 2 is all repeats
        3: orders(2, 4), // page 3 still holds unseen rows
      };
      const source = testSource({
        paged: vi.fn((query: PagedQuery) => {
          const index = query.pagination?.index ?? 1;
          return Promise.resolve({
            total: 8,
            exact: true,
            list: pages[index] ?? [],
          });
        }),
      });
      const runtime = openRecord({ source });

      const exported = await runtime.exportRows();

      expect(source.paged).toHaveBeenCalledTimes(3);
      expect(exported.rows.map(row => row.id)).toEqual([
        'o-1',
        'o-2',
        'o-3',
        'o-4',
        'o-5',
      ]);
      expect(exported.changed).toBe(true);
    });

    it('counts rows read against maxWindow so a repeat never asks past the window', async () => {
      const pages: Record<number, RecordData[]> = {
        1: orders(3, 1),
        2: [
          { id: 'o-3', amount: 30 },
          { id: 'o-4', amount: 40 },
          { id: 'o-5', amount: 50 },
        ],
      };
      const source = testSource({
        paged: vi.fn((query: PagedQuery) => {
          const index = query.pagination?.index ?? 1;
          if (index > 2) throw new Error('past maxWindow');
          return Promise.resolve({
            total: 7,
            exact: true,
            list: pages[index] ?? [],
          });
        }),
      });
      const runtime = openRecord({
        source,
        definition: ordersDefinition({
          record: {
            rowKey: 'id',
            paging: 'paged',
            layouts: ['table'],
            maxWindow: 6,
          },
        }),
      });

      const exported = await runtime.exportRows();

      expect(source.paged).toHaveBeenCalledTimes(2);
      expect(exported.rows.map(row => row.id)).toEqual([
        'o-1',
        'o-2',
        'o-3',
        'o-4',
        'o-5',
      ]);
      expect(exported.capped).toBe(true);
      expect(exported.changed).toBe(true);
    });

    it('leaves changed absent when rows stand still (paged, cursor, and capped)', async () => {
      const paged = await openRecord({
        source: pagedSource(orders(5)),
      }).exportRows();
      expect('changed' in paged).toBe(false);

      const capped = await openRecord({
        source: pagedSource(orders(9)),
      }).exportRows({
        max: 4,
      });
      expect(capped.capped).toBe(true);
      expect('changed' in capped).toBe(false);

      const cursorSource = testSource({
        cursor: vi.fn((query: CursorQuery) =>
          Promise.resolve({
            list: query.cursor ? orders(2, 4) : orders(3, 1),
            nextCursor: query.cursor ? null : 'c-2',
          }),
        ),
      });
      const cursor = await openRecord({
        source: cursorSource,
        definition: ordersDefinition({
          record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
        }),
      }).exportRows();
      expect('changed' in cursor).toBe(false);
    });

    it('snapshots a mutable host Date clock at export start so midnight drift cannot split pages across days', async () => {
      const sharedClock = new Date('2026-04-01T23:59:59Z');
      const env = testEnvironment(sharedClock);
      const seenFilters: unknown[] = [];
      const source = testSource({
        paged: vi.fn((query: PagedQuery) => {
          seenFilters.push(query.filter);
          const index = query.pagination?.index ?? 1;
          // Mutate the shared Date across midnight after page 1 is requested.
          if (index === 1) {
            sharedClock.setTime(new Date('2026-04-02T00:05:00Z').getTime());
            return Promise.resolve({
              total: 3,
              exact: true,
              list: orders(2, 1),
            });
          }
          return Promise.resolve({ total: 3, exact: true, list: orders(1, 3) });
        }),
      });
      const definition = ordersDefinition({
        fields: [
          ...ordersDefinition().fields,
          { name: 'createdAt', label: 'Created', kind: 'datetime' },
        ],
      });
      const runtime = new RecordDataViewRuntime({
        id: 'export-mutable-clock',
        definition,
        config: recordConfig({
          pageSize: 2,
          filter: {
            op: 'and',
            children: [
              {
                field: 'createdAt',
                operator: FilterOperator.BETWEEN,
                value: { type: 'preset', preset: 'today' },
              },
            ],
          },
        }),
        title: 'Today',
        scope: 'personal',
        kinds: builtinFieldKindRegistry,
        limits: { ...DEFAULT_RUNTIME_LIMITS, maxPageSize: 2 },
        environment: {
          ...env.environment,
          now: () => sharedClock,
          timeZone: 'UTC',
        },
        source: recordSource(source),
        runner: new RequestRunner(DEFAULT_RUNTIME_LIMITS),
        labels: testLabels(),
      });

      const exported = await runtime.exportRows();
      expect(seenFilters).toHaveLength(2);
      expect(seenFilters[1]).toEqual(seenFilters[0]);
      expect(exported.rows.map(r => r.id)).toEqual(['o-1', 'o-2', 'o-3']);
      expect(exported.total).toBe(3);
      runtime.dispose();
    });
  });
});
