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
 * Ephemeral view state URL synchronization (UI-19 / #9286): syncing active
 * filter and sort diffs to `?views=` under `ViewHost.viewsInAddress` or
 * `DataWorkbench.stateInAddress`, share/bookmark/reload restoration, URL
 * length ceilings, graceful fallback on invalid or stale parameters, history
 * stack hygiene (`replace: true`), multi-workbench isolation, and graceful
 * no-op without a `ViewRouter`.
 */

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import {
  createMemoryRouter,
  RouterProvider,
  type InitialEntry,
} from 'react-router';
import { afterEach, describe, expect, expectTypeOf, it, vi } from 'vitest';
import {
  isRecordRuntime,
  MemoryViewStore,
  ViewEngine,
  systemInstanceId,
  type AnalysisViewConfig,
  type AnyViewRuntime,
  type FilterTree,
  type RecordViewConfig,
  type RecordViewRuntime,
  type ViewEphemeralState,
  type ViewLocation,
  type ViewRouter,
  type ViewRouteState,
} from '../src/index.js';
import { useState } from 'react';
import { FilterOperators, SortDirections } from '../src/model/wire.js';
import { useReactRouter } from '../src/react-router/index.js';
import {
  DataWorkbench,
  ViewHost,
  type DataWorkbenchProps,
  type ViewHostProps,
} from '../src/ui/index.js';
import {
  extractViewEphemeralState,
  readAddressViews,
  readHeldViewState,
  resolveViewEphemeralPatch,
  stripViewFromPath,
  VIEWS_PARAM,
  writeAddressViews,
} from '../src/ui/workbench/viewAddress.js';
import {
  analysisConfig,
  deferred,
  mine,
  ordersDefinition,
  recordConfig,
} from './fixtures.js';
import { memorySource } from '../src/testing/index.js';

afterEach(cleanup);

const ROWS = [
  { id: 'o-1', status: 'PAID', amount: 300, warehouse: 'CN' },
  { id: 'o-2', status: 'PENDING', amount: 100, warehouse: 'EU' },
  { id: 'o-3', status: 'PAID', amount: 200, warehouse: 'CN' },
];

const ORDERS_VIEW_1 = {
  ...mine,
  id: 'orders-1',
  title: 'All orders',
  config: recordConfig({
    sort: [{ field: 'amount', direction: SortDirections.ASC }],
  }),
};

const ORDERS_VIEW_2 = {
  ...mine,
  id: 'orders-2',
  title: 'High value',
  config: recordConfig({
    sort: [{ field: 'amount', direction: SortDirections.DESC }],
  }),
};

const ORDERS_ANALYSIS = {
  ...mine,
  id: 'orders-analysis',
  title: 'By warehouse',
  config: analysisConfig({
    sort: [{ alias: 'orders', direction: SortDirections.DESC }],
  }),
};

const CUSTOMERS_ALL = systemInstanceId('customers', 'all');

function createEngine() {
  const source = memorySource(ROWS);
  const customersDef = ordersDefinition({
    id: 'customers',
    title: 'Customers',
    source: 'customers',
    views: [
      {
        id: 'all',
        title: 'All customers',
        config: recordConfig({
          sort: [{ field: 'amount', direction: SortDirections.ASC }],
        }),
      },
    ],
  });
  const engine = new ViewEngine({
    resources: [
      { definition: ordersDefinition({ views: [] }), source },
      { definition: customersDef, source: memorySource(ROWS) },
    ],
    store: new MemoryViewStore({
      instances: [ORDERS_VIEW_1, ORDERS_VIEW_2, ORDERS_ANALYSIS],
    }),
  });
  const opened: AnyViewRuntime[] = [];
  const origOpen = engine.open.bind(engine);
  engine.open = async (...args) => {
    const rt = await origOpen(...args);
    opened.push(rt);
    return rt;
  };
  const live = () => opened.filter(rt => !rt.disposed);
  const liveRecord = (definitionId?: string): RecordViewRuntime => {
    const found = live().find(
      (rt): rt is RecordViewRuntime =>
        isRecordRuntime(rt) &&
        (definitionId === undefined || rt.definition.id === definitionId),
    );
    if (!found) throw new Error('Expected a live record runtime');
    return found;
  };
  return { engine, live, liveRecord };
}

function renderRouted(
  engine: ViewEngine,
  start: InitialEntry,
  options: {
    viewsInAddress?: boolean;
    stateInAddress?: boolean;
    element?: React.ReactNode;
    loader?: () => Promise<null> | null;
  } = {},
) {
  function Shell() {
    const router = useReactRouter();
    return (
      <ViewHost
        engine={engine}
        router={router}
        colorMode="host"
        {...(options.viewsInAddress === undefined
          ? {}
          : { viewsInAddress: options.viewsInAddress })}
      >
        {options.element ?? (
          <DataWorkbench
            definitionId="orders"
            {...(options.stateInAddress === undefined
              ? {}
              : { stateInAddress: options.stateInAddress })}
          />
        )}
      </ViewHost>
    );
  }
  const router = createMemoryRouter(
    [
      {
        path: '*',
        ...(options.loader
          ? { loader: options.loader, HydrateFallback: () => null }
          : {}),
        element: <Shell />,
      },
    ],
    {
      initialEntries: [start],
    },
  );
  const view = render(<RouterProvider router={router} />);
  return { router, view };
}

describe('viewAddress pure helpers', () => {
  it('reads `?views=` defensively and drops malformed or prototype-polluting entries', () => {
    expect(readAddressViews('')).toEqual({});
    expect(readAddressViews('?views=not-json')).toEqual({});
    expect(readAddressViews('?views=[1,2,3]')).toEqual({});
    expect(readAddressViews('?views="text"')).toEqual({});
    expect(readAddressViews('?views={"a":123,"b":{}}')).toEqual({});

    const polluted = `{"__proto__":{"sort":[{"field":"amount","direction":"${SortDirections.DESC}"}]},"constructor":{"sort":[]},"ok":{"sort":[{"field":"amount","direction":"${SortDirections.DESC}"}]}}`;
    const parsed = readAddressViews(`?views=${encodeURIComponent(polluted)}`);
    expect(Object.keys(parsed)).toEqual(['ok']);
    expect(parsed.ok?.sort).toEqual([
      { field: 'amount', direction: SortDirections.DESC },
    ]);
  });

  it('extracts only filter and sort diffs against the saved baseline', () => {
    const saved = ORDERS_VIEW_1.config;
    expect(extractViewEphemeralState(saved, saved)).toBeNull();

    const sorted: RecordViewConfig = {
      ...saved,
      sort: [{ field: 'amount', direction: SortDirections.DESC }],
    };
    expect(extractViewEphemeralState(sorted, saved)).toEqual({
      sort: [{ field: 'amount', direction: SortDirections.DESC }],
    });

    const filtered: RecordViewConfig = {
      ...saved,
      filter: {
        op: 'and',
        children: [
          { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
        ],
      },
    };
    expect(extractViewEphemeralState(filtered, saved)).toEqual({
      filter: filtered.filter,
    });

    // Presentation-only edits (e.g. layout) do not emit URL diffs.
    expect(
      extractViewEphemeralState({ ...saved, layout: 'card' }, saved),
    ).toBeNull();
  });

  it('validates filter and sort independently so stale members fall back gracefully', async () => {
    const { engine } = createEngine();
    const runtime = await engine.open('orders-1');
    const saved = ORDERS_VIEW_1.config;

    // Valid filter + stale/non-existent sort field: keeps valid filter, drops sort.
    const validFilter: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
      ],
    };
    const patch1 = resolveViewEphemeralPatch(
      {
        filter: validFilter,
        sort: [{ field: 'deleted_field', direction: SortDirections.DESC }],
      },
      runtime as never,
      saved,
    );
    expect(patch1).toEqual({ filter: validFilter, filterMode: 'simple' });

    // Stale filter field + valid sort: drops filter, keeps valid sort.
    const patch2 = resolveViewEphemeralPatch(
      {
        filter: {
          op: 'and',
          children: [
            {
              field: 'deleted_field',
              operator: FilterOperators.EQ,
              value: 'x',
            },
          ],
        },
        sort: [{ field: 'amount', direction: SortDirections.DESC }],
      },
      runtime as never,
      saved,
    );
    expect(patch2).toEqual({
      sort: [{ field: 'amount', direction: SortDirections.DESC }],
    });

    // Advanced OR filter promotes filterMode to 'advanced'.
    const orFilter: FilterTree = {
      op: 'or',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
        { field: 'amount', operator: FilterOperators.GT, value: 150 },
      ],
    };
    const patch3 = resolveViewEphemeralPatch(
      { filter: orFilter },
      runtime as never,
      saved,
    );
    expect(patch3).toEqual({ filter: orFilter, filterMode: 'advanced' });

    // Both invalid -> null (no-op fallback to saved view).
    const patch4 = resolveViewEphemeralPatch(
      {
        filter: { op: 'bogus' as 'and', children: [] },
        sort: [
          {
            field: 'amount',
            direction: 'sideways' as typeof SortDirections.ASC,
          },
        ],
      },
      runtime as never,
      saved,
    );
    expect(patch4).toBeNull();

    // Analysis view sort validation: valid alias kept, stale alias dropped.
    const analysisRuntime = await engine.open('orders-analysis');
    const savedAnalysis = ORDERS_ANALYSIS.config as AnalysisViewConfig;
    const analysisPatch = resolveViewEphemeralPatch(
      { sort: [{ alias: 'orders', direction: SortDirections.ASC }] },
      analysisRuntime as never,
      savedAnalysis,
    );
    expect(analysisPatch).toEqual({
      sort: [{ alias: 'orders', direction: SortDirections.ASC }],
    });
    const staleAnalysisSort = resolveViewEphemeralPatch(
      { sort: [{ alias: 'nonexistent', direction: SortDirections.ASC }] },
      analysisRuntime as never,
      savedAnalysis,
    );
    expect(staleAnalysisSort).toBeNull();

    engine.dispose();
  });

  it('enforces URL length limits without truncating JSON or leaving stale search entries', () => {
    const startSort: ViewEphemeralState = {
      sort: [{ field: 'amount', direction: SortDirections.DESC }],
    };
    const first = writeAddressViews(
      { pathname: '/orders', search: '?tab=open', state: { keep: 1 } },
      'orders-1',
      startSort,
    );
    expect(first.inSearch).toBe(true);
    expect(first.search).toContain('tab=open');
    expect(readAddressViews(first.search)['orders-1']).toEqual(startSort);
    expect(first.state).toMatchObject({
      keep: 1,
      views: { 'orders-1': startSort },
    });

    // Oversized update exceeds tight limit: drops orders-1 from `?views=` (so
    // the old shorter sort is NOT left lying in the URL), keeps `tab=open`,
    // and keeps the full state in `history.state.views` for same-tab reload.
    const hugeFilter: FilterTree = {
      op: 'and',
      children: Array.from({ length: 12 }, (_, index) => ({
        field: 'amount',
        operator: FilterOperators.GTE,
        value: index * 100,
      })),
    };
    const oversized = writeAddressViews(
      { pathname: '/orders', search: first.search, state: first.state },
      'orders-1',
      { filter: hugeFilter },
      { maxParamLength: 120 },
    );
    expect(oversized.inSearch).toBe(false);
    expect(oversized.search).toBe('?tab=open');
    expect(readAddressViews(oversized.search)).toEqual({});
    expect(
      readHeldViewState(
        {
          pathname: '/orders',
          search: oversized.search,
          state: oversized.state,
        },
        'orders-1',
      ),
    ).toEqual({ filter: hugeFilter });

    // Removing the entry cleans both search and state.views.
    const cleared = writeAddressViews(
      { pathname: '/orders', search: first.search, state: first.state },
      'orders-1',
      null,
    );
    expect(cleared.search).toBe('?tab=open');
    expect(cleared.state).toEqual({ keep: 1 });
  });

  it('strips only the specified view from `?views=` on view switches', () => {
    const encoded = encodeURIComponent(
      JSON.stringify({
        'orders-1': {
          sort: [{ field: 'amount', direction: SortDirections.DESC }],
        },
        [CUSTOMERS_ALL]: {
          sort: [{ field: 'amount', direction: SortDirections.DESC }],
        },
      }),
    );
    const stripped = stripViewFromPath(
      `/page?view=orders-2&views=${encoded}&keep=1`,
      'orders-1',
    );
    const params = new URLSearchParams(stripped.split('?')[1]);
    expect(params.get('view')).toBe('orders-2');
    expect(params.get('keep')).toBe('1');
    expect(readAddressViews(`?${params.toString()}`)).toEqual({
      [CUSTOMERS_ALL]: {
        sort: [{ field: 'amount', direction: SortDirections.DESC }],
      },
    });
  });
});

describe('DataWorkbench URL state sync (UI-19 / #9286)', () => {
  it('syncs sort and filter changes to `?views=` using REPLACE and restores on fresh reload', async () => {
    const { engine, liveRecord } = createEngine();
    const { router } = renderRouted(engine, '/orders?tab=mine', {
      viewsInAddress: true,
    });

    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    expect(
      new URLSearchParams(router.state.location.search).get(VIEWS_PARAM),
    ).toBeNull();

    // Sort by amount descending by clicking the Amount column header.
    const amountHeader = screen.getByRole('button', {
      name: /Sort by Amount/i,
    });
    fireEvent.click(amountHeader);

    await waitFor(() => {
      const views = readAddressViews(router.state.location.search);
      expect(views['orders-1']?.sort).toEqual([
        { field: 'amount', direction: SortDirections.DESC },
      ]);
    });
    // Must not pollute browser history stack, and must keep host params.
    expect(router.state.historyAction).toBe('REPLACE');
    expect(new URLSearchParams(router.state.location.search).get('tab')).toBe(
      'mine',
    );

    // Apply a filter through the open runtime (simulating FilterPanel Apply).
    const openRuntime = liveRecord('orders');
    const paidFilter: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
      ],
    };
    act(() => {
      openRuntime.edit({ filter: paidFilter });
    });
    // Unapplied draft edit must NOT change the URL yet.
    expect(
      readAddressViews(router.state.location.search)['orders-1']?.filter,
    ).toBeUndefined();

    act(() => {
      openRuntime.apply();
    });
    await waitFor(() => {
      const views = readAddressViews(router.state.location.search);
      expect(views['orders-1']).toEqual({
        filter: paidFilter,
        sort: [{ field: 'amount', direction: SortDirections.DESC }],
      });
    });
    expect(router.state.historyAction).toBe('REPLACE');

    // Share / bookmark / reload: open the exact search string in a brand-new
    // router with NO history state and a fresh engine!
    const sharedSearch = router.state.location.search;
    cleanup();
    engine.dispose();

    const fresh = createEngine();
    const reloaded = renderRouted(
      fresh.engine,
      { pathname: '/orders', search: sharedSearch },
      { viewsInAddress: true },
    );

    // Only the 2 PAID rows should appear, ordered by amount desc (o-1: 300, o-3: 200).
    await waitFor(() => {
      const rows = screen.getAllByRole('row');
      expect(rows).toHaveLength(3); // 1 header + 2 PAID rows
      expect(rows[1]!.textContent).toContain('300');
      expect(rows[2]!.textContent).toContain('200');
    });

    // Reverting removes `?views=` cleanly from the URL.
    const restoredRuntime = fresh.live()[0];
    act(() => {
      restoredRuntime!.revert();
    });
    await waitFor(() => {
      expect(screen.getAllByRole('row')).toHaveLength(4);
      expect(
        new URLSearchParams(reloaded.router.state.location.search).get(
          VIEWS_PARAM,
        ),
      ).toBeNull();
    });
    fresh.engine.dispose();
  });

  it('cleans `?views=` when reverting and preserves history entry on view switch + Back', async () => {
    const { engine, liveRecord } = createEngine();
    const { router } = renderRouted(engine, '/orders', {
      viewsInAddress: true,
    });

    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));

    const paidFilter: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
      ],
    };
    act(() => {
      const rt = liveRecord('orders');
      rt.edit({ filter: paidFilter });
      rt.apply();
    });
    await waitFor(() =>
      expect(
        readAddressViews(router.state.location.search)['orders-1']?.filter,
      ).toEqual(paidFilter),
    );

    // Switch to orders-2 via the view switcher (pushes a new history entry).
    fireEvent.click(screen.getByRole('button', { name: /All orders/i }));
    const highValueItem = await screen.findByRole('menuitemradio', {
      name: /High value/i,
    });
    fireEvent.click(highValueItem);

    // Leave guard asks because the personal view is dirty; leave without saving to switch.
    fireEvent.click(await screen.findByRole('button', { name: /^Leave$/ }));

    await waitFor(() =>
      expect(
        new URLSearchParams(router.state.location.search).get('view'),
      ).toBe('orders-2'),
    );
    // The new view's URL must not carry orders-1's stale ephemeral filter.
    expect(
      new URLSearchParams(router.state.location.search).get(VIEWS_PARAM),
    ).toBeNull();

    // Browser Back returns to orders-1 WITH its filter restored!
    await act(async () => {
      await router.navigate(-1);
    });
    await waitFor(() => {
      expect(
        readAddressViews(router.state.location.search)['orders-1']?.filter,
      ).toEqual(paidFilter);
      expect(screen.getAllByRole('row')).toHaveLength(3);
    });

    // External navigation on the SAME view clearing `?views=` resets filter & sort.
    await act(async () => {
      await router.navigate('/orders');
    });
    await waitFor(() => {
      expect(screen.getAllByRole('row')).toHaveLength(4);
      expect(
        new URLSearchParams(router.state.location.search).get(VIEWS_PARAM),
      ).toBeNull();
    });

    engine.dispose();
  });

  it('restores Back into what is in force only, keeping the edits still pending (#9949)', async () => {
    const { engine, liveRecord } = createEngine();
    const { router } = renderRouted(engine, '/orders', {
      viewsInAddress: true,
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    const only = (status: string): FilterTree => ({
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: [status] },
      ],
    });
    const rt = liveRecord('orders');
    const inAddress = () =>
      readAddressViews(router.state.location.search)['orders-1']?.filter;

    act(() => {
      rt.edit({ filter: only('PAID') });
      rt.apply();
    });
    await waitFor(() => expect(inAddress()).toEqual(only('PAID')));
    // An entry of its own, which Back returns to.
    await act(async () => {
      const { pathname, search } = router.state.location;
      await router.navigate(`${pathname}${search}&step=1`);
    });
    act(() => {
      rt.edit({ filter: only('PENDING') });
      rt.apply();
    });
    await waitFor(() => expect(inAddress()).toEqual(only('PENDING')));
    // Edits not applied yet: a condition, and the page size.
    act(() => rt.edit({ filter: only('REFUNDED'), pageSize: 50 }));
    const pageSize = rt.getSnapshot().applied.pageSize;

    await act(async () => {
      await router.navigate(-1);
    });
    await waitFor(() =>
      expect(rt.getSnapshot().applied.filter).toEqual(only('PAID')),
    );
    const { applied, draft, dirty } = rt.getSnapshot();
    // Only what the address holds is put in force…
    expect(applied.pageSize).toBe(pageSize);
    // …and what was still pending stays pending, marked as such.
    expect(draft.filter).toEqual(only('REFUNDED'));
    expect(draft.pageSize).toBe(50);
    expect(dirty).toBe(true);

    engine.dispose();
  });

  it('gracefully falls back when opening a URL with malformed or stale `?views=`', async () => {
    const { engine } = createEngine();
    renderRouted(engine, '/orders?views=%7Bbroken-json', {
      viewsInAddress: true,
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    cleanup();

    // Stale filter field + valid sort: ignores stale filter, applies valid sort!
    const partial = encodeURIComponent(
      JSON.stringify({
        'orders-1': {
          filter: {
            op: 'and',
            children: [
              {
                field: 'removed_field',
                operator: FilterOperators.EQ,
                value: 'x',
              },
            ],
          },
          sort: [{ field: 'amount', direction: SortDirections.DESC }],
        },
      }),
    );
    renderRouted(engine, `/orders?views=${partial}`, { viewsInAddress: true });
    await waitFor(() => {
      const rows = screen.getAllByRole('row');
      expect(rows).toHaveLength(4);
      expect(rows[1]!.textContent).toContain('300');
      expect(rows[3]!.textContent).toContain('100');
    });

    engine.dispose();
  });

  it('stays off by default, honors `stateInAddress` override, and is a no-op without a router', async () => {
    const { engine } = createEngine();

    // Default (viewsInAddress omitted): sorting does NOT write `?views=`.
    const { router } = renderRouted(engine, '/orders');
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    fireEvent.click(screen.getByRole('button', { name: /Sort by Amount/i }));
    await waitFor(() => {
      const rows = screen.getAllByRole('row');
      expect(rows[1]!.textContent).toContain('300');
    });
    expect(
      new URLSearchParams(router.state.location.search).get(VIEWS_PARAM),
    ).toBeNull();
    cleanup();

    // Per-workbench opt-in (`stateInAddress={true}`) works even when host leaves it off.
    const opted = renderRouted(engine, '/orders', { stateInAddress: true });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    fireEvent.click(screen.getByRole('button', { name: /Sort by Amount/i }));
    await waitFor(() =>
      expect(
        readAddressViews(opted.router.state.location.search)['orders-1']?.sort,
      ).toEqual([{ field: 'amount', direction: SortDirections.DESC }]),
    );
    cleanup();

    // Per-workbench opt-out (`stateInAddress={false}`) overrides `ViewHost.viewsInAddress`.
    const optedOut = renderRouted(engine, '/orders', {
      viewsInAddress: true,
      stateInAddress: false,
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    fireEvent.click(screen.getByRole('button', { name: /Sort by Amount/i }));
    await waitFor(() => {
      const rows = screen.getAllByRole('row');
      expect(rows[1]!.textContent).toContain('300');
    });
    expect(
      new URLSearchParams(optedOut.router.state.location.search).get(
        VIEWS_PARAM,
      ),
    ).toBeNull();
    cleanup();

    // No ViewRouter at all: renders and sorts cleanly with zero errors or side effects.
    render(
      <ViewHost engine={engine} colorMode="host" viewsInAddress>
        <DataWorkbench definitionId="orders" stateInAddress />
      </ViewHost>,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    fireEvent.click(screen.getByRole('button', { name: /Sort by Amount/i }));
    await waitFor(() => {
      const rows = screen.getAllByRole('row');
      expect(rows[1]!.textContent).toContain('300');
    });

    engine.dispose();
  });

  it('isolates two workbenches on the same page without clobbering each other', async () => {
    const { engine, live, liveRecord } = createEngine();
    const { router } = renderRouted(engine, '/dual', {
      viewsInAddress: true,
      element: (
        <div>
          <DataWorkbench definitionId="orders" landmark="region" />
          <DataWorkbench definitionId="customers" landmark="region" />
        </div>
      ),
    });

    await waitFor(() => expect(live().length).toBe(2));
    const ordersRt = liveRecord('orders');
    const customersRt = liveRecord('customers');

    act(() => {
      ordersRt.edit({
        sort: [{ field: 'amount', direction: SortDirections.DESC }],
      });
      ordersRt.apply();
    });
    await waitFor(() =>
      expect(
        readAddressViews(router.state.location.search)['orders-1']?.sort,
      ).toEqual([{ field: 'amount', direction: SortDirections.DESC }]),
    );

    const customerFilter: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PENDING'] },
      ],
    };
    act(() => {
      customersRt.edit({ filter: customerFilter });
      customersRt.apply();
    });
    await waitFor(() => {
      const views = readAddressViews(router.state.location.search);
      expect(views['orders-1']?.sort).toEqual([
        { field: 'amount', direction: SortDirections.DESC },
      ]);
      expect(views[CUSTOMERS_ALL]?.filter).toEqual(customerFilter);
    });

    engine.dispose();
  });

  it('exposes accurate public TypeScript contracts', () => {
    expectTypeOf<ViewHostProps['viewsInAddress']>().toEqualTypeOf<
      boolean | undefined
    >();
    expectTypeOf<DataWorkbenchProps['stateInAddress']>().toEqualTypeOf<
      boolean | undefined
    >();
    expectTypeOf<ViewRouteState['views']>().toEqualTypeOf<
      Record<string, ViewEphemeralState> | undefined
    >();
  });

  it('restores a link carrying a "has a value" filter on an emptyIsMissing field alongside other conditions (#10677)', async () => {
    const base = ordersDefinition({ views: [] });
    const withEmptyIsMissing = {
      ...base,
      fields: [
        ...base.fields,
        {
          name: 'memberId',
          label: 'Member',
          kind: 'string' as const,
          emptyIsMissing: true,
        },
      ],
    };
    const rows = [
      {
        id: 'o-1',
        status: 'PAID',
        amount: 300,
        warehouse: 'CN',
        memberId: 'm-1',
      },
      {
        id: 'o-2',
        status: 'PAID',
        amount: 100,
        warehouse: 'EU',
        memberId: null,
      },
      {
        id: 'o-3',
        status: 'PENDING',
        amount: 200,
        warehouse: 'CN',
        memberId: 'm-2',
      },
    ];
    const engine = new ViewEngine({
      resources: [
        { definition: withEmptyIsMissing, source: memorySource(rows) },
      ],
      store: new MemoryViewStore({ instances: [ORDERS_VIEW_1] }),
    });

    const filter: FilterTree = {
      op: 'and',
      children: [
        {
          field: 'memberId',
          operator: FilterOperators.IS_NOT_NULL,
          value: null,
        },
        { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
      ],
    };
    const encoded = encodeURIComponent(
      JSON.stringify({ 'orders-1': { filter } }),
    );
    renderRouted(engine, `/orders?views=${encoded}`, { viewsInAddress: true });

    // Only o-1 matches both `memberId IS_NOT_NULL` and `status IN ['PAID']`.
    await waitFor(() => {
      const shown = screen.getAllByRole('row');
      expect(shown).toHaveLength(2); // 1 header + o-1
      expect(shown[1]!.textContent).toContain('300');
    });

    // Direct validation check: IS_NULL and IS_EMPTY_STRING notes also pass,
    // while a real error on another condition still drops the filter.
    const rt = await engine.open('orders-1');
    for (const operator of [
      FilterOperators.IS_NOT_NULL,
      FilterOperators.IS_NULL,
      FilterOperators.IS_EMPTY_STRING,
    ]) {
      const noteFilter: FilterTree = {
        op: 'and',
        children: [{ field: 'memberId', operator, value: null }],
      };
      expect(
        resolveViewEphemeralPatch(
          { filter: noteFilter },
          rt as never,
          ORDERS_VIEW_1.config,
        ),
      ).toEqual({ filter: noteFilter, filterMode: 'simple' });
    }
    expect(
      resolveViewEphemeralPatch(
        {
          filter: {
            op: 'and',
            children: [
              {
                field: 'memberId',
                operator: FilterOperators.IS_NOT_NULL,
                value: null,
              },
              {
                field: 'removed_field',
                operator: FilterOperators.EQ,
                value: 'x',
              },
            ],
          },
        },
        rt as never,
        ORDERS_VIEW_1.config,
      ),
    ).toBeNull();

    engine.dispose();
  });

  it('keeps both a filter and a quick sort when the data router loader is held back (#10677)', async () => {
    const { engine, liveRecord } = createEngine();
    let gate: ReturnType<typeof deferred<null>> | null = null;
    const loader = () => (gate ? gate.promise : null);
    const { router } = renderRouted(engine, '/orders', {
      viewsInAddress: true,
      loader,
    });

    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    const rt = liveRecord('orders');

    // Hold back the route loader so router.location stays at `/orders` while
    // two rapid changes (filter, then sort) are applied.
    gate = deferred<null>();

    const paidFilter: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
      ],
    };
    act(() => {
      rt.edit({ filter: paidFilter });
      rt.apply();
    });
    // Router has not committed the first navigation yet.
    expect(router.state.location.search).toBe('');

    // Apply a sort immediately while the first loader is still held back.
    fireEvent.click(screen.getByRole('button', { name: /Sort by Amount/i }));

    // Both filter and sort must stay in force while the loader is held back.
    expect(rt.getSnapshot().applied.filter).toEqual(paidFilter);
    expect(rt.getSnapshot().applied.sort).toEqual([
      { field: 'amount', direction: SortDirections.DESC },
    ]);
    await waitFor(() => {
      const shown = screen.getAllByRole('row');
      expect(shown).toHaveLength(3); // 1 header + 2 PAID rows
      expect(shown[1]!.textContent).toContain('300');
      expect(shown[2]!.textContent).toContain('200');
    });

    // Release the loader: both filter and sort must stand in the address.
    const release = gate;
    gate = null;
    await act(async () => {
      release.resolve(null);
      await Promise.resolve();
    });

    await waitFor(() => {
      expect(
        readAddressViews(router.state.location.search)['orders-1'],
      ).toEqual({
        filter: paidFilter,
        sort: [{ field: 'amount', direction: SortDirections.DESC }],
      });
    });
    expect(rt.getSnapshot().applied.filter).toEqual(paidFilter);
    expect(rt.getSnapshot().applied.sort).toEqual([
      { field: 'amount', direction: SortDirections.DESC },
    ]);

    // Starting from clean `/orders`, apply a filter then revert before the
    // loader settles: search stays `''`, and once the loader commits the
    // revert, navigating externally to the aborted filter's URL must restore it.
    await act(async () => {
      await router.navigate('/orders');
    });
    await waitFor(() => {
      expect(router.state.location.search).toBe('');
      expect(screen.getAllByRole('row')).toHaveLength(4);
    });

    gate = deferred<null>();
    const pendingFilter: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PENDING'] },
      ],
    };
    act(() => {
      rt.edit({ filter: pendingFilter });
      rt.apply();
    });
    act(() => {
      rt.revert();
    });
    const release2 = gate;
    gate = null;
    await act(async () => {
      release2.resolve(null);
      await Promise.resolve();
    });
    await waitFor(() => {
      expect(
        new URLSearchParams(router.state.location.search).get(VIEWS_PARAM),
      ).toBeNull();
      expect(screen.getAllByRole('row')).toHaveLength(4);
    });

    // After the revert settles, navigating externally to the aborted filter's
    // URL must restore it rather than ignoring it as a still-pending write.
    const pendingSearch = `?views=${encodeURIComponent(
      JSON.stringify({ 'orders-1': { filter: pendingFilter } }),
    )}`;
    await act(async () => {
      await router.navigate(`/orders${pendingSearch}`);
    });
    await waitFor(() => {
      expect(rt.getSnapshot().applied.filter).toEqual(pendingFilter);
      expect(screen.getAllByRole('row')).toHaveLength(2); // 1 header + 1 PENDING row
    });

    // A subsequent change still syncs to `?views=`.
    act(() => {
      rt.edit({ filter: paidFilter });
      rt.apply();
    });
    await waitFor(() =>
      expect(
        readAddressViews(router.state.location.search)['orders-1']?.filter,
      ).toEqual(paidFilter),
    );

    engine.dispose();
  });

  it('ignores an intermediate router address while a newer write is still in flight (#10677)', async () => {
    const { engine, liveRecord } = createEngine();
    const sent: { path: string; state?: unknown }[] = [];
    let pushLocation!: (next: ViewLocation) => void;

    function DeferredRouterHost() {
      const [location, setLocation] = useState<ViewLocation>({
        pathname: '/orders',
        search: '',
        state: undefined,
      });
      pushLocation = setLocation;
      const router: ViewRouter = {
        location,
        go(path, options) {
          sent.push({ path, state: options?.state });
        },
      };
      return (
        <ViewHost
          engine={engine}
          router={router}
          colorMode="host"
          viewsInAddress
        >
          <DataWorkbench definitionId="orders" />
        </ViewHost>
      );
    }

    render(<DeferredRouterHost />);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
    const rt = liveRecord('orders');

    const paidFilter: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
      ],
    };
    act(() => {
      rt.edit({ filter: paidFilter });
      rt.apply();
    });
    expect(sent).toHaveLength(1);

    act(() => {
      rt.edit({ sort: [{ field: 'amount', direction: SortDirections.DESC }] });
      rt.apply();
    });
    expect(sent).toHaveLength(2);

    // Router commits the first (intermediate) address while the second is still pending.
    const toLocation = (entry: {
      path: string;
      state?: unknown;
    }): ViewLocation => {
      const q = entry.path.indexOf('?');
      return {
        pathname: q < 0 ? entry.path : entry.path.slice(0, q),
        search: q < 0 ? '' : entry.path.slice(q),
        state: entry.state,
      };
    };
    act(() => pushLocation(toLocation(sent[0]!)));

    // Neither filter nor sort is reverted, and the second write is not re-sent.
    expect(rt.getSnapshot().applied.filter).toEqual(paidFilter);
    expect(rt.getSnapshot().applied.sort).toEqual([
      { field: 'amount', direction: SortDirections.DESC },
    ]);
    expect(sent).toHaveLength(2);

    // Once the router commits the second address, Back to '' resets to saved.
    act(() => pushLocation(toLocation(sent[1]!)));
    act(() =>
      pushLocation({ pathname: '/orders', search: '', state: undefined }),
    );
    await waitFor(() => {
      expect(rt.getSnapshot().applied.filter).toEqual(
        ORDERS_VIEW_1.config.filter,
      );
      expect(rt.getSnapshot().applied.sort).toEqual(ORDERS_VIEW_1.config.sort);
    });

    engine.dispose();
  });

  it('refuses misleading copy and surfaces a warning when oversized filters are omitted from the URL', async () => {
    const { engine, liveRecord } = createEngine();
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    const { router } = renderRouted(engine, '/orders', {
      viewsInAddress: true,
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));

    const hugeFilter: FilterTree = {
      op: 'and',
      children: [
        {
          field: 'status',
          operator: FilterOperators.IN,
          value: Array.from(
            { length: 220 },
            (_, i) => `STATUS_${String(i).padStart(4, '0')}`,
          ),
        },
      ],
    };
    act(() => {
      const rt = liveRecord('orders');
      rt.edit({ filter: hugeFilter });
      rt.apply();
    });

    await waitFor(() => {
      expect(
        new URLSearchParams(router.state.location.search).get(VIEWS_PARAM),
      ).toBeNull();
      expect(
        document.querySelector('[data-slot="address-filter-omitted"]'),
      ).not.toBeNull();
    });

    fireEvent.click(screen.getByRole('button', { name: 'More view actions' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Copy link' }));

    // Must not silently copy an unfiltered URL or report "Link copied".
    expect(writeText).not.toHaveBeenCalled();
    expect(screen.queryByText('Link copied')).toBeNull();
    await waitFor(() => {
      const status = document.querySelector('[data-slot="more-said"]');
      expect(status?.textContent).toMatch(/Link not copied/i);
    });

    engine.dispose();
  });

  it('copies the active filter URL and reproduces identical rows when opened in a fresh tab', async () => {
    const { engine, liveRecord } = createEngine();
    const copied: string[] = [];
    const originalHref = window.location.href;
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {
        writeText: vi.fn((text: string) => {
          copied.push(text);
          return Promise.resolve();
        }),
      },
    });

    try {
      function BrowserSyncedHost() {
        const [location, setLocation] = useState<ViewLocation>({
          pathname: '/orders',
          search: '',
          state: undefined,
        });
        const router: ViewRouter = {
          location,
          go(path, options) {
            window.history.replaceState(options?.state ?? null, '', path);
            const q = path.indexOf('?');
            setLocation({
              pathname: q < 0 ? path : path.slice(0, q),
              search: q < 0 ? '' : path.slice(q),
              state: options?.state,
            });
          },
        };
        return (
          <ViewHost
            engine={engine}
            router={router}
            colorMode="host"
            viewsInAddress
          >
            <DataWorkbench definitionId="orders" />
          </ViewHost>
        );
      }

      render(<BrowserSyncedHost />);
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));

      const paidFilter: FilterTree = {
        op: 'and',
        children: [
          { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
        ],
      };
      act(() => {
        const rt = liveRecord('orders');
        rt.edit({ filter: paidFilter });
        rt.apply();
      });
      await waitFor(() => {
        expect(
          readAddressViews(window.location.search)['orders-1']?.filter,
        ).toEqual(paidFilter);
        expect(screen.getAllByRole('row')).toHaveLength(3);
      });

      fireEvent.click(
        screen.getByRole('button', { name: 'More view actions' }),
      );
      fireEvent.click(
        await screen.findByRole('menuitem', { name: 'Copy link' }),
      );

      await waitFor(() => expect(screen.getByText('Link copied')).toBeTruthy());
      expect(copied).toHaveLength(1);
      const parsed = new URL(copied[0]!);
      expect(readAddressViews(parsed.search)['orders-1']?.filter).toEqual(
        paidFilter,
      );

      // Open the exact copied URL in a fresh tab (new router, no history state, new engine).
      cleanup();
      engine.dispose();

      const fresh = createEngine();
      renderRouted(
        fresh.engine,
        { pathname: parsed.pathname, search: parsed.search },
        { viewsInAddress: true },
      );
      await waitFor(() => {
        const rows = screen.getAllByRole('row');
        expect(rows).toHaveLength(3);
        expect(rows[1]!.textContent).toContain('200');
        expect(rows[2]!.textContent).toContain('300');
      });
      fresh.engine.dispose();
    } finally {
      window.history.replaceState(null, '', originalHref);
    }
  });

  it('surfaces a warning when a shared URL carries unusable or malformed `?views=` filters', async () => {
    const { engine } = createEngine();
    renderRouted(engine, '/orders?views=%7Bbroken-json', {
      viewsInAddress: true,
    });
    await waitFor(() => {
      expect(screen.getAllByRole('row')).toHaveLength(4);
      expect(
        document.querySelector('[data-slot="address-filter-ignored"]'),
      ).not.toBeNull();
    });
    engine.dispose();
  });
});
