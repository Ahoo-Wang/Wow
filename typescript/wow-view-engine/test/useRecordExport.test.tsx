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
import type { PagedQuery, PagedList } from '@ahoo-wang/wow-client/dsl';
import {
  DEFAULT_RUNTIME_LIMITS,
  MemoryViewStore,
  ViewEngine,
  type RecordData,
  type RecordViewRuntime,
  type RuntimeLimits,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import {
  useOpenView,
  useRecordExport,
  useRecordTable,
  type RecordExportExtent,
} from '../src/react/index.js';
import {
  deferred,
  ordersDefinition,
  recordConfig,
  ROWS,
  testSource,
  resourcesOf,
} from './fixtures.js';

afterEach(cleanup);

const mine: ViewInstance = {
  id: 'orders-1',
  definitionId: 'orders',
  title: 'Mine',
  scope: 'personal',
  revision: '1',
  // Two rows a page, so a test may hold `maxPageSize` low enough to make an
  // export take several requests without the config itself being refused.
  config: recordConfig({ pageSize: 2 }),
};

/**
 * A source that answers the view's own first query at once and holds every
 * request after it, which are the export's.
 *
 * The alternative — one deferred promise for everything — never lets the view
 * open, and an export cannot run on a view with no result.
 */
function gatedSource(): { source: ViewSource; held: (() => void)[] } {
  const held: (() => void)[] = [];
  let opened = false;
  const answer = { total: 2, exact: true, list: [...ROWS] };
  const source = testSource({
    paged: vi.fn(() => {
      if (!opened) {
        opened = true;
        return Promise.resolve(answer);
      }
      return new Promise<PagedList<RecordData>>(resolve =>
        held.push(() => resolve(answer)),
      );
    }),
  });
  return { source, held };
}

/**
 * Like `gatedSource`, but each export read held rejects with its signal's
 * reason when the signal aborts, as `fetch` does; `aborted` settles once
 * that rejection is out.
 */
function abortRejectingSource(): {
  source: ViewSource;
  held: (() => void)[];
  aborted: Promise<void>[];
} {
  const held: (() => void)[] = [];
  const aborted: Promise<void>[] = [];
  let opened = false;
  const answer = { total: 2, exact: true, list: [...ROWS] };
  const source = testSource({
    paged: vi.fn((_query: PagedQuery, options?: { signal?: AbortSignal }) => {
      if (!opened) {
        opened = true;
        return Promise.resolve(answer);
      }
      const signal = options!.signal!;
      let rejected!: () => void;
      aborted.push(new Promise<void>(resolve => (rejected = resolve)));
      return new Promise<PagedList<RecordData>>((resolve, reject) => {
        held.push(() => resolve(answer));
        signal.addEventListener(
          'abort',
          () => {
            reject(signal.reason);
            rejected();
          },
          { once: true },
        );
      });
    }),
  });
  return { source, held, aborted };
}

/** What the delivery was handed, in the order it was handed over. */
interface Delivered {
  rows: readonly RecordData[];
  scope: RecordExportExtent;
  /** The name the run was started under, carried through untouched. */
  fileName: string;
}

/** The name the window has already promised by the time `run` is called. */
const FILE = 'Mine-2026-09-21.csv';

function orders(count: number, from = 1): RecordData[] {
  return Array.from({ length: count }, (_row, index) => ({
    id: `o-${from + index}`,
    amount: (from + index) * 10,
  }));
}

async function openExport(
  options: {
    source?: ViewSource;
    limits?: Partial<RuntimeLimits>;
    deliver?(
      rows: readonly RecordData[],
      scope: RecordExportExtent,
    ): void | Promise<void>;
  } = {},
) {
  const delivered: Delivered[] = [];
  const engine = new ViewEngine({
    // The definition's own system view is admitted under the same limits, so
    // it pages small too — a `maxPageSize` below its size would refuse the
    // whole definition and nothing would open at all.
    resources: resourcesOf(
      [
        ordersDefinition({
          views: [
            {
              id: 'all',
              title: 'All orders',
              config: recordConfig({ pageSize: 2 }),
            },
          ],
        }),
      ],
      () => options.source ?? testSource(),
    ),
    store: new MemoryViewStore({ instances: [mine] }),
    ...(options.limits
      ? { limits: { ...DEFAULT_RUNTIME_LIMITS, ...options.limits } }
      : {}),
  });
  const { result, unmount } = renderHook(() => {
    const opened = useOpenView(engine, 'orders-1');
    const runtime = opened.runtime as RecordViewRuntime | null;
    const table = useRecordTable(runtime);
    return {
      runtime,
      table,
      exporter: useRecordExport(runtime, {
        table,
        deliver: (rows, scope, fileName) => {
          delivered.push({ rows, scope, fileName });
          return options.deliver?.(rows, scope);
        },
      }),
    };
  });
  await waitFor(() => expect(result.current.table.status).toBe('success'));
  return { result, delivered, unmount };
}

describe('useRecordExport scopes', () => {
  it('counts the whole result, and offers no selection', async () => {
    const { result } = await openExport();

    // Two scopes, not three: "this page" was an artefact of paging and is
    // gone with D14 — a sample is select-all plus "selected".
    expect(result.current.exporter.extents).toEqual({ all: 2 });
    expect(result.current.exporter.extents.selected).toBeUndefined();
  });

  it('offers the selection once there is one', async () => {
    const { result } = await openExport();

    act(() => result.current.table.toggle('o-1'));

    expect(result.current.exporter.extents.selected).toBe(1);
  });

  it('has no count for a result whose total nobody reports', async () => {
    const { result } = await openExport({
      source: testSource({
        // A route asked to count nothing (`TotalMode.NONE`) answers no
        // total, and the count is then nobody's to claim.
        paged: vi.fn(() =>
          Promise.resolve({ total: null, exact: false, list: [...ROWS] }),
        ),
      }),
    });

    expect(result.current.exporter.extents.all).toBeNull();
  });

  it('claims no count for "all" where the total is a lower bound', async () => {
    const { result } = await openExport({
      source: testSource({
        // `BOUNDED` past its budget: at least 1000 match, not 1000.
        paged: vi.fn(() =>
          Promise.resolve({ total: 1000, exact: false, list: [...ROWS] }),
        ),
      }),
    });

    expect(result.current.table.paging).toMatchObject({
      total: 1000,
      exact: false,
    });
    expect(result.current.exporter.extents.all).toBeNull();
  });
});

describe('useRecordExport runs', () => {
  it('hands over the picked rows, in result order', async () => {
    const { result, delivered } = await openExport();

    act(() => result.current.table.toggle('o-2'));
    act(() => result.current.exporter.run('selected', FILE));

    await waitFor(() => expect(delivered).toHaveLength(1));
    expect(delivered[0].scope).toBe('selected');
    expect(delivered[0].rows).toEqual([ROWS[1]]);
    // The name the run was started under reaches the delivery as it was
    // given: the hook carries it and never works one out itself.
    expect(delivered[0].fileName).toBe(FILE);
    expect(result.current.exporter.error).toBeNull();
    // The rows were already in hand, so what it produced is reported with
    // no fetching in between. `delivered` is filled inside `deliver`, which
    // runs one microtask before the state settles, so the outcome is waited
    // for rather than read off the render that handed the rows over.
    await waitFor(() =>
      expect(result.current.exporter.outcome).toEqual({
        extent: 'selected',
        rows: 1,
        capped: false,
        // As fresh as the result the rows were picked from.
        freshness: 'current',
      }),
    );
  });

  it('pages the source for everything, and reports as it goes', async () => {
    const rows = orders(5);
    const source = testSource({
      paged: vi.fn((query: PagedQuery) => {
        const { index, size } = query.pagination ?? { index: 1, size: 20 };
        return Promise.resolve({
          total: rows.length,
          exact: true,
          list: rows.slice((index - 1) * size, index * size),
        });
      }),
    });
    const { result, delivered } = await openExport({
      source,
      limits: { maxPageSize: 3 },
    });

    act(() => result.current.exporter.run('all', FILE));

    await waitFor(() => expect(delivered).toHaveLength(1));
    expect(delivered[0].scope).toBe('all');
    expect(delivered[0].rows).toHaveLength(5);
    await waitFor(() =>
      expect(result.current.exporter.outcome).toEqual({
        extent: 'all',
        rows: 5,
        capped: false,
        total: 5,
        // This source says nothing of how fresh its pages are.
        freshness: 'unknown',
      }),
    );
    expect(result.current.exporter.running).toBeNull();
    expect(result.current.exporter.progress).toBeNull();
  });

  it('says it is running while the pages come in', async () => {
    const { source, held } = gatedSource();
    const { result, delivered } = await openExport({ source });

    act(() => result.current.exporter.run('all', FILE));

    await waitFor(() => expect(result.current.exporter.running).toBe('all'));
    expect(result.current.exporter.progress).toEqual({
      extent: 'all',
      fetched: 0,
      total: 2,
    });
    await act(async () => {
      held[0]();
    });
    await waitFor(() => expect(delivered).toHaveLength(1));
    expect(result.current.exporter.running).toBeNull();
  });

  it('refuses a second run while one is in flight', async () => {
    const { source, held } = gatedSource();
    const { result, delivered } = await openExport({ source });

    act(() => result.current.exporter.run('all', FILE));
    await waitFor(() => expect(result.current.exporter.running).toBe('all'));
    act(() => result.current.exporter.run('selected', FILE));

    expect(result.current.exporter.running).toBe('all');
    await act(async () => {
      held[0]();
    });
    await waitFor(() => expect(delivered).toHaveLength(1));
    expect(delivered[0].scope).toBe('all');
  });
});

describe('useRecordExport limits and failures', () => {
  it('exports the first rows and says the ceiling cut the file short', async () => {
    const rows = orders(40);
    const source = testSource({
      paged: vi.fn((query: PagedQuery) => {
        const { index, size } = query.pagination ?? { index: 1, size: 20 };
        return Promise.resolve({
          total: rows.length,
          exact: true,
          list: rows.slice((index - 1) * size, index * size),
        });
      }),
    });
    const { result, delivered } = await openExport({
      source,
      limits: { maxExportRows: 10, maxPageSize: 10 },
    });

    // No question to answer first: the window put the count and the ceiling
    // on screen, so pressing Export was the consent (D14).
    act(() => result.current.exporter.run('all', FILE));

    await waitFor(() => expect(delivered).toHaveLength(1));
    expect(delivered[0].rows).toHaveLength(10);
    // The file is short, and what it produced says so rather than passing it
    // off as everything the conditions match.
    await waitFor(() =>
      expect(result.current.exporter.outcome).toEqual({
        extent: 'all',
        rows: 10,
        capped: true,
        total: 40,
        freshness: 'unknown',
      }),
    );
    expect(result.current.exporter.error).toBeNull();
  });

  it('forgets the last outcome when it is reset, and keeps a run', async () => {
    const { result } = await openExport();

    act(() => result.current.table.toggle('o-1'));
    act(() => result.current.exporter.run('selected', FILE));
    await waitFor(() => expect(result.current.exporter.outcome).not.toBeNull());
    act(() => result.current.exporter.reset());

    expect(result.current.exporter.outcome).toBeNull();
    expect(result.current.exporter.error).toBeNull();
  });

  it('leaves a run in flight alone when it is reset', async () => {
    const { source, held } = gatedSource();
    const { result, delivered } = await openExport({ source });

    act(() => result.current.exporter.run('all', FILE));
    await waitFor(() => expect(result.current.exporter.running).toBe('all'));
    act(() => result.current.exporter.reset());

    // `reset` forgets what an export produced; stopping one is `cancel`.
    expect(result.current.exporter.running).toBe('all');
    await act(async () => {
      held[0]();
    });
    await waitFor(() => expect(delivered).toHaveLength(1));
  });

  it('stops a run that is cancelled, and says nothing about it', async () => {
    const { source, held } = gatedSource();
    const { result, delivered } = await openExport({ source });

    act(() => result.current.exporter.run('all', FILE));
    await waitFor(() => expect(result.current.exporter.running).toBe('all'));
    act(() => result.current.exporter.cancel());
    await act(async () => {
      held[0]();
    });

    expect(result.current.exporter.running).toBeNull();
    expect(result.current.exporter.error).toBeNull();
    expect(delivered).toHaveLength(0);
  });

  // #5502: a real client rejects the read the cancel aborted, after the
  // window already went back to idle — and maybe after a new run started.
  it('says nothing about a cancelled run whose read rejects on the abort', async () => {
    const { source, aborted } = abortRejectingSource();
    const { result, delivered } = await openExport({ source });

    act(() => result.current.exporter.run('all', FILE));
    await waitFor(() => expect(result.current.exporter.running).toBe('all'));
    act(() => result.current.exporter.cancel());
    await act(() => aborted[0]);

    expect(result.current.exporter.running).toBeNull();
    expect(result.current.exporter.error).toBeNull();
    expect(delivered).toHaveLength(0);
  });

  it('keeps a run started after a cancel when the cancelled one settles', async () => {
    const { source, aborted, held } = abortRejectingSource();
    const { result } = await openExport({ source });

    act(() => result.current.exporter.run('all', FILE));
    await waitFor(() => expect(result.current.exporter.running).toBe('all'));
    act(() => result.current.exporter.cancel());
    act(() => result.current.exporter.run('all', FILE));
    await act(() => aborted[0]);

    expect(result.current.exporter.running).toBe('all');
    expect(result.current.exporter.error).toBeNull();
    await act(async () => {
      held[1]();
    });
    await waitFor(() => expect(result.current.exporter.outcome).not.toBeNull());
  });

  /**
   * The file is made and handed over after the rows are in, and that takes
   * its time on a large file. A run cancelled then is over for the window
   * all the same: its delivery landing says nothing, and does not end a run
   * started since — the picked rows' as much as all of them.
   */
  describe.each(['all', 'selected'] as const)(
    'cancelled while its %s rows are being delivered',
    scope => {
      /** A delivery per run, each held until the case lets it land. */
      async function heldDeliveries() {
        const held: ReturnType<typeof deferred<void>>[] = [];
        const opened = await openExport({
          deliver: () => {
            const landing = deferred<void>();
            held.push(landing);
            return landing.promise;
          },
        });
        if (scope === 'selected')
          act(() => opened.result.current.table.toggle('o-1'));
        return { ...opened, held };
      }

      it('says nothing when the delivery lands', async () => {
        const { result, delivered, held } = await heldDeliveries();
        act(() => result.current.exporter.run(scope, FILE));
        await waitFor(() => expect(delivered).toHaveLength(1));
        act(() => result.current.exporter.cancel());

        await act(async () => held[0]!.resolve());

        expect(result.current.exporter).toMatchObject({
          running: null,
          outcome: null,
          error: null,
        });
      });

      it('lets a run started after it go on, and still refuses a third', async () => {
        const { result, delivered, held } = await heldDeliveries();
        act(() => result.current.exporter.run(scope, FILE));
        await waitFor(() => expect(delivered).toHaveLength(1));
        act(() => result.current.exporter.cancel());
        act(() => result.current.exporter.run(scope, FILE));
        await waitFor(() => expect(delivered).toHaveLength(2));

        await act(async () => held[0]!.resolve());

        expect(result.current.exporter.running).toBe(scope);
        expect(result.current.exporter.outcome).toBeNull();
        act(() => result.current.exporter.run(scope, FILE));
        await act(async () => held[1]!.resolve());
        expect(delivered).toHaveLength(2);
        expect(result.current.exporter.running).toBeNull();
        expect(result.current.exporter.outcome).toMatchObject({
          extent: scope,
        });
      });
    },
  );

  it('reports a failed fetch as one Issue', async () => {
    const { result } = await openExport({
      source: testSource({
        paged: vi
          .fn()
          .mockResolvedValueOnce({ total: 2, exact: true, list: [...ROWS] })
          .mockRejectedValue(new Error('gateway down')),
      }),
    });

    act(() => result.current.exporter.run('all', FILE));

    await waitFor(() =>
      expect(result.current.exporter.error).toMatchObject({
        code: 'export.failed',
        params: { reason: 'gateway down' },
      }),
    );
    expect(result.current.exporter.running).toBeNull();
  });

  it('reports a delivery that throws the same way', async () => {
    const { result } = await openExport({
      deliver: () => {
        throw new Error('no file system');
      },
    });

    act(() => result.current.table.toggle('o-1'));
    act(() => result.current.exporter.run('selected', FILE));

    await waitFor(() =>
      expect(result.current.exporter.error).toMatchObject({
        code: 'export.failed',
        params: { reason: 'no file system' },
      }),
    );
    expect(result.current.exporter.outcome).toBeNull();
  });

  it('is inert without a runtime', () => {
    const { result } = renderHook(() =>
      useRecordExport(null, { table: useRecordTable(null), deliver: () => {} }),
    );

    expect(result.current.extents).toEqual({ all: null });
    act(() => result.current.run('all', FILE));
    expect(result.current.running).toBeNull();
  });

  it('uses actual export totals when rows grow past the stale table total and respects cap', async () => {
    const rows = orders(1500);
    let opened = false;
    const source = testSource({
      paged: vi.fn((query: PagedQuery) => {
        if (!opened) {
          opened = true;
          return Promise.resolve({
            total: 800,
            exact: true,
            list: rows.slice(0, 2),
          });
        }
        const { index, size } = query.pagination ?? { index: 1, size: 200 };
        const start = (index - 1) * size;
        return Promise.resolve({
          total: 1500,
          exact: true,
          list: rows.slice(start, start + size),
        });
      }),
    });
    const { result } = await openExport({
      source,
      limits: { maxPageSize: 500, maxExportRows: 1000 },
    });
    expect(result.current.exporter.extents.all).toBe(800);

    act(() => result.current.exporter.run('all', FILE));

    await waitFor(() => expect(result.current.exporter.outcome).not.toBeNull());
    expect(result.current.exporter.outcome).toMatchObject({
      extent: 'all',
      rows: 1000,
      capped: true,
      total: 1500,
    });
  });

  it('degrades to unknown outcome total instead of reusing stale table total when export total becomes inexact or missing', async () => {
    for (const exportPage of [
      { total: 2, exact: false },
      { total: null, exact: false },
    ]) {
      let opened = false;
      const source = testSource({
        paged: vi.fn(() => {
          if (!opened) {
            opened = true;
            return Promise.resolve({
              total: 800,
              exact: true,
              list: orders(2),
            });
          }
          return Promise.resolve({
            ...exportPage,
            list: orders(5),
          });
        }),
      });
      const { result, unmount } = await openExport({
        source,
        limits: { maxPageSize: 10, maxExportRows: 1000 },
      });
      expect(result.current.exporter.extents.all).toBe(800);

      act(() => result.current.exporter.run('all', FILE));

      await waitFor(() =>
        expect(result.current.exporter.outcome).not.toBeNull(),
      );
      expect(result.current.exporter.outcome).toMatchObject({
        extent: 'all',
        rows: 5,
        capped: false,
      });
      expect(result.current.exporter.outcome?.total).toBeUndefined();
      unmount();
    }
  });
});
