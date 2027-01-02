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
 * RT-01: how fresh what is read beside a view is — one record read whole, a
 * file of the rows picked — said where that is shown, since the view's own
 * findings speak of its result alone. `freshness.test.tsx` holds what a view
 * says of itself, `exportFreshness.test.tsx` what a file of every row does.
 */

import {
  act,
  cleanup,
  fireEvent,
  render,
  renderHook,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import type { PagedQuery } from '@ahoo-wang/wow-client/dsl';
import { AggregationFunction } from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type ReadFreshness,
  type RecordData,
  type RecordViewConfig,
  type RecordViewRuntime,
  type SourceOptions,
} from '../src/index.js';
import {
  useOpenView,
  useRecordExport,
  useRecordTable,
} from '../src/react/index.js';
import { useRecordDetail } from '../src/react/useRecordDetail.js';
import type { RecordProjection } from '../src/record/index.js';
import { freshnessIssue, shownFreshness } from '../src/runtime/freshness.js';
import type { ProjectedView } from '../src/runtime/source.js';
import { DataWorkbench } from '../src/ui/index.js';
import { FreshnessNote } from '../src/ui/kit/FreshnessNote.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  ROWS,
  mine,
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const STALE = ['behind', 'rebuilding', 'unknown'] as const;
const slot = (name: string) =>
  document.querySelector<HTMLElement>(`[data-slot="${name}"]`);

/** What one read of a source says of itself: nothing, for `silent`. */
type Told = ReadFreshness | 'silent';

/**
 * The orders, whose page and whose one record read whole each say how fresh
 * they are; the summary row says `summary`.
 */
function toldSource({
  page = 'current',
  whole = 'current',
  summary = 'current',
  record = () => ROWS[0]!,
}: {
  page?: Told;
  whole?: Told;
  summary?: Told;
  record?: () => RecordData | null;
}) {
  const tell = (told: Told, options?: SourceOptions) => {
    if (told !== 'silent') options?.onFreshness?.(told);
  };
  return testSource({
    paged: vi.fn(async (query: PagedQuery, options?: SourceOptions) => {
      // A detail asks for one record by key.
      if (query.pagination?.size !== 1) {
        tell(page, options);
        return { total: ROWS.length, exact: true, list: [...ROWS] };
      }
      const found = record();
      tell(whole, options);
      return {
        total: found ? 1 : 0,
        exact: true,
        list: found ? [found] : [],
      };
    }),
    aggregate: vi.fn(async (_query, options) => {
      tell(summary, options);
      return { rows: [{ amount_sum: 30 }] };
    }),
  });
}

function engineOver(
  source: ReturnType<typeof toldSource>,
  config: RecordViewConfig = recordConfig(),
) {
  return new ViewEngine({
    resources: resourcesOf([ordersDefinition()], () => source),
    store: new MemoryViewStore({ instances: [{ ...mine, config }] }),
  });
}

describe('how fresh the result on screen is', () => {
  const record = (
    issues: ProjectedView['issues'] = [],
    pageFreshness?: ReadFreshness,
  ) =>
    ({
      kind: 'record',
      view: (pageFreshness ? { pageFreshness } : {}) as RecordProjection,
      issues,
    }) as Extract<ProjectedView, { kind: 'record' }>;

  it('is what the page query said, whatever its summary row found since, even after object spread', () => {
    const data = record([freshnessIssue('behind')!], 'current');
    const cloned = { ...data, view: { ...data.view } };
    expect(shownFreshness(cloned)).toBe('current');
  });

  it('is what the result says of itself where no one page made it', () => {
    expect(shownFreshness(record([freshnessIssue('rebuilding')!]))).toBe(
      'rebuilding',
    );
    expect(shownFreshness(record())).toBe('current');
  });

  const of = (kind: string, issues: ProjectedView['issues'] = []) =>
    ({ ...record(issues), kind }) as unknown as ProjectedView;

  it('is what an analysis says of itself', () => {
    expect(shownFreshness(of('analysis', [freshnessIssue('behind')!]))).toBe(
      'behind',
    );
    expect(shownFreshness(of('analysis'))).toBe('current');
  });

  it('is nobody’s to say where neither is shown', () => {
    expect(shownFreshness(undefined)).toBeUndefined();
    expect(shownFreshness(of('dashboard'))).toBeUndefined();
  });
});

describe('FreshnessNote', () => {
  it.each(STALE)('says that data is %s, in the view’s own words', level => {
    render(<FreshnessNote freshness={level} slot="some-freshness" />);
    const note = screen.getByRole('status');
    expect(note).toBe(slot('some-freshness'));
    expect(note.dataset.code).toBe(`runtime.freshness.${level}`);
    expect(note.textContent).toBe(
      defaultMessages[`runtime.freshness.${level}`],
    );
  });

  it.each(['current', undefined] as const)('says nothing of %s', level => {
    const { container } = render(
      <FreshnessNote freshness={level} slot="some-freshness" />,
    );
    expect(container.childElementCount).toBe(0);
  });
});

describe('one record read whole', () => {
  async function open(source: ReturnType<typeof toldSource>) {
    render(
      <DataWorkbench
        engine={engineOver(source)}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
    fireEvent.keyDown(screen.getAllByRole('row')[1]!, { key: 'Enter' });
    return screen.findByRole('dialog');
  }

  it.each([
    ['behind', 'behind'],
    ['rebuilding', 'rebuilding'],
    // A source that says nothing has confirmed nothing.
    ['silent', 'unknown'],
  ] as const)(
    'says in its panel that a source %s is not confirmed current',
    async (whole, level) => {
      const panel = await open(toldSource({ whole }));
      await waitFor(() => expect(slot('detail-freshness')).not.toBeNull());
      const note = slot('detail-freshness')!;
      expect(panel.contains(note)).toBe(true);
      expect(note.dataset.code).toBe(`runtime.freshness.${level}`);
      // The record is drawn all the same.
      expect(within(panel).getByText('Warehouse')).toBeTruthy();
    },
  );

  it('says beside a record not found that the data was behind', async () => {
    const panel = await open(
      toldSource({ whole: 'behind', record: () => null }),
    );
    expect(await within(panel).findByText(/no longer there/)).toBeTruthy();
    expect(slot('detail-freshness')?.dataset.code).toBe(
      'runtime.freshness.behind',
    );
  });

  it('says nothing of a record the source confirmed', async () => {
    const source = toldSource({ whole: 'current', page: 'behind' });
    const panel = await open(source);
    await waitFor(() =>
      expect(
        vi
          .mocked(source.paged)
          .mock.calls.some(([query]) => query.pagination?.size === 1),
      ).toBe(true),
    );
    await waitFor(() =>
      expect(panel.querySelector('[aria-busy="true"]')).toBeNull(),
    );
    expect(slot('detail-freshness')).toBeNull();
  });

  it('keeps with the record what was said of it, when a later read fails', async () => {
    let fails = false;
    const engine = engineOver(
      toldSource({
        whole: 'behind',
        record: () => {
          if (fails) throw new Error('offline');
          return ROWS[0]!;
        },
      }),
    );
    const { result, unmount } = renderHook(() => {
      const { runtime } = useOpenView(engine, 'orders-1');
      return useRecordDetail(runtime?.kind === 'record' ? runtime : null, {
        open: 'o-1',
      });
    });
    // Not known before a read has answered.
    expect('freshness' in result.current).toBe(false);
    await waitFor(() => expect(result.current.freshness).toBe('behind'));

    fails = true;
    act(() => result.current.reload());
    await waitFor(() => expect(result.current.status).toBe('error'));
    expect(result.current.record).toEqual(ROWS[0]);
    expect(result.current.freshness).toBe('behind');
    unmount();
  });

  it('says nothing of a read that failed with no record before it', async () => {
    const engine = engineOver(
      toldSource({
        whole: 'behind',
        record: () => {
          throw new Error('offline');
        },
      }),
    );
    const { result, unmount } = renderHook(() => {
      const { runtime } = useOpenView(engine, 'orders-1');
      return useRecordDetail(runtime?.kind === 'record' ? runtime : null, {
        open: 'o-1',
      });
    });
    await waitFor(() => expect(result.current.status).toBe('error'));
    expect('freshness' in result.current).toBe(false);
    unmount();
  });
});

describe('a file of the rows picked', () => {
  async function exportPicked(
    source: ReturnType<typeof toldSource>,
    config?: RecordViewConfig,
  ) {
    const engine = engineOver(source, config);
    const { result, unmount } = renderHook(() => {
      const runtime = useOpenView(engine, 'orders-1')
        .runtime as RecordViewRuntime | null;
      const table = useRecordTable(runtime);
      return {
        table,
        exporter: useRecordExport(runtime, { table, deliver: () => {} }),
      };
    });
    await waitFor(() => expect(result.current.table.status).toBe('success'));
    act(() => result.current.table.toggle('o-1'));
    act(() => result.current.exporter.run('selected', 'orders.csv'));
    await waitFor(() => expect(result.current.exporter.outcome).not.toBeNull());
    const { outcome } = result.current.exporter;
    unmount();
    return outcome;
  }

  it.each([
    ['behind', 'behind'],
    ['silent', 'unknown'],
    ['current', 'current'],
  ] as const)(
    'is as fresh as the page they were picked from: %s',
    async (page, freshness) => {
      expect(await exportPicked(toldSource({ page }))).toEqual({
        extent: 'selected',
        rows: 1,
        capped: false,
        freshness,
      });
    },
  );

  it('is not made older by a summary row, which is not in it', async () => {
    const outcome = await exportPicked(
      toldSource({ summary: 'behind' }),
      recordConfig({
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
      }),
    );
    expect(outcome?.freshness).toBe('current');
  });
});
