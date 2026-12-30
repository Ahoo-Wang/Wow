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

import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { PagedQuery } from '@ahoo-wang/wow-client/dsl';
import * as rootEntry from '../src/index.js';
import {
  DEFAULT_RUNTIME_LIMITS,
  MemoryViewStore,
  ViewEngine,
  isExportCancelledError,
  type ReadFreshness,
  type RecordViewRuntime,
  type SourceOptions,
} from '../src/index.js';
import type { RecordColumnView } from '../src/record/index.js';
import type { RecordExportController } from '../src/react/index.js';
import { ViewSurface } from '../src/ui/index.js';
import { ExportButton } from '../src/ui/kit/ExportDialog.js';
import {
  deferred,
  mine as saved,
  ordersDefinition as orders,
  recordConfig,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

/**
 * Two rows a page, the saved view and the definition's own alike, so that an
 * engine may hold `maxPageSize` at three, to make an export take two reads,
 * without refusing the config or the definition it opens on.
 */
const SMALL = recordConfig({ pageSize: 2 });
const mine = { ...saved, config: SMALL };
const ordersDefinition = () =>
  orders({ views: [{ id: 'all', title: 'All orders', config: SMALL }] });

describe('RT-01: freshness propagation for exportRows, fetchRecord, and ExportSteps', () => {
  it('merges freshness across export pages (behind wins, unreported becomes unknown, max:0 omits freshness)', async () => {
    const pages: ReadFreshness[] = ['current', 'behind'];
    const store = new MemoryViewStore({ instances: [mine] });
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: testSource({
            paged: vi.fn((query: PagedQuery, options?: SourceOptions) => {
              const index = query.pagination?.index ?? 1;
              options?.onFreshness?.(pages[index - 1] ?? 'current');
              return Promise.resolve({
                total: 5,
                exact: true,
                list:
                  index === 1
                    ? [{ id: '1' }, { id: '2' }, { id: '3' }]
                    : [{ id: '4' }, { id: '5' }],
              });
            }),
          }),
        },
      ],
      store,
      limits: { ...DEFAULT_RUNTIME_LIMITS, maxPageSize: 3 },
    });

    const view = (await engine.open(mine.id)) as RecordViewRuntime;
    const exported = (await view.exportRows()) as {
      freshness?: ReadFreshness;
    };
    expect(exported.freshness).toBe('behind');

    const empty = (await view.exportRows({ max: 0 })) as {
      freshness?: ReadFreshness;
    };
    expect('freshness' in empty).toBe(false);
    engine.dispose();
  });

  it('forwards onFreshness through RecordViewRuntime.fetchRecord', async () => {
    const store = new MemoryViewStore({ instances: [mine] });
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: testSource({
            paged: vi.fn((_query: PagedQuery, options?: SourceOptions) => {
              options?.onFreshness?.('behind');
              return Promise.resolve({
                total: 1,
                exact: true,
                list: [{ id: 'o-1' }],
              });
            }),
          }),
        },
      ],
      store,
    });
    const view = (await engine.open(mine.id)) as RecordViewRuntime;
    const onFreshness = vi.fn();
    await (
      view.fetchRecord as (
        key: string,
        options?: SourceOptions,
      ) => Promise<unknown>
    )('o-1', { onFreshness });
    expect(onFreshness).toHaveBeenCalledWith('behind');
    engine.dispose();
  });

  it('shows non-current export freshness in ExportSteps DoneStep', async () => {
    const user = userEvent.setup();
    const columns: readonly RecordColumnView[] = [
      {
        field: 'amount',
        label: 'Amount',
        kind: 'number',
        cell: 'number',
        sortable: true,
      },
    ];
    const control: RecordExportController = {
      extents: { all: 10 },
      running: null,
      progress: null,
      outcome: {
        extent: 'all',
        rows: 10,
        capped: false,
        freshness: 'behind',
      } as RecordExportController['outcome'],
      error: null,
      run: () => {},
      cancel: () => {},
      reset: () => {},
    };
    render(
      <ViewSurface>
        <ExportButton
          control={control}
          conditions={[]}
          nameFile={() => 'orders.csv'}
          columns={columns}
          max={10000}
        />
      </ViewSurface>,
    );
    await user.click(screen.getByRole('button', { name: 'Export' }));
    const dialog = await screen.findByRole('dialog');
    expect(
      dialog.querySelector('[data-slot="export-freshness"]'),
    ).not.toBeNull();
  });
});

describe('RT-02: exportRows cancelled on forgetCaller() / dispose() without external signal', () => {
  it('cancels an in-flight exportRows when engine.forgetCaller() runs', async () => {
    const page2 = deferred<{
      total: number;
      exact: boolean;
      list: Record<string, unknown>[];
    }>();
    const paged = vi.fn((query: PagedQuery) => {
      if ((query.pagination?.index ?? 1) === 1)
        return Promise.resolve({
          total: 6,
          exact: true,
          list: [{ id: '1' }, { id: '2' }, { id: '3' }],
        });
      return page2.promise;
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: testSource({ paged }),
        },
      ],
      store: new MemoryViewStore({ instances: [mine] }),
      limits: { ...DEFAULT_RUNTIME_LIMITS, maxPageSize: 3 },
    });
    const view = (await engine.open(mine.id)) as RecordViewRuntime;
    paged.mockClear();

    const exporting = view.exportRows();
    await vi.waitFor(() => expect(paged).toHaveBeenCalledTimes(2));
    engine.forgetCaller();
    page2.resolve({ total: 6, exact: true, list: [{ id: '4' }] });

    const caught = await exporting.catch((error: unknown) => error);
    expect(isExportCancelledError(caught)).toBe(true);
    engine.dispose();
  });
});

describe('GT-VE-03: public export of isBlankFilter', () => {
  it('exports isBlankFilter from @ahoo-wang/wow-view-engine root entry', () => {
    expect(typeof (rootEntry as Record<string, unknown>).isBlankFilter).toBe(
      'function',
    );
  });
});
