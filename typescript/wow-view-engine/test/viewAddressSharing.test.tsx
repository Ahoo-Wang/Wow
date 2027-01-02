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

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { useState } from 'react';
import {
  createMemoryRouter,
  HashRouter,
  MemoryRouter,
  RouterProvider,
  type InitialEntry,
} from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  isRecordRuntime,
  MemoryViewStore,
  ViewEngine,
  type AnyViewRuntime,
  type FilterTree,
  type RecordViewRuntime,
  type ViewLocation,
  type ViewRouter,
} from '../src/index.js';
import { FilterOperators, SortDirections } from '../src/model/wire.js';
import { useReactRouter } from '../src/react-router/index.js';
import { DataWorkbench, ViewHost } from '../src/ui/index.js';
import {
  readAddressViews,
  stripViewFromPath,
  VIEWS_PARAM,
} from '../src/ui/workbench/viewAddress.js';
import { memorySource } from '../src/testing/index.js';
import { deferred, mine, ordersDefinition, recordConfig } from './fixtures.js';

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

function createEngine() {
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition({ views: [] }),
        source: memorySource(ROWS),
      },
    ],
    store: new MemoryViewStore({ instances: [ORDERS_VIEW_1] }),
  });
  const opened: AnyViewRuntime[] = [];
  const origOpen = engine.open.bind(engine);
  engine.open = async (...args) => {
    const rt = await origOpen(...args);
    opened.push(rt);
    return rt;
  };
  const liveRecord = (): RecordViewRuntime => {
    const found = opened.find(
      (rt): rt is RecordViewRuntime => !rt.disposed && isRecordRuntime(rt),
    );
    if (!found) throw new Error('Expected a live record runtime');
    return found;
  };
  return { engine, liveRecord };
}

function renderRouted(
  engine: ViewEngine,
  start: InitialEntry,
  options: {
    viewsInAddress?: boolean;
    basename?: string;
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
        <DataWorkbench definitionId="orders" />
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
      ...(options.basename ? { basename: options.basename } : {}),
      initialEntries: [start],
    },
  );
  const view = render(<RouterProvider router={router} />);
  return { router, view };
}

describe('shared URL filter warnings and copy-link safety', () => {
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
      const rt = liveRecord();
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
          href: path => path,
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
        const rt = liveRecord();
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

  it('keeps the ignored-filter warning visible after normalizing a partially valid shared link', async () => {
    const { engine, liveRecord } = createEngine();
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
    const { router } = renderRouted(engine, `/orders?views=${partial}`, {
      viewsInAddress: true,
    });

    await waitFor(() => {
      expect(
        readAddressViews(router.state.location.search)['orders-1'],
      ).toEqual({
        sort: [{ field: 'amount', direction: SortDirections.DESC }],
      });
    });
    expect(
      document.querySelector('[data-slot="address-filter-ignored"]'),
    ).not.toBeNull();

    act(() => {
      const rt = liveRecord();
      rt.edit({
        filter: {
          op: 'and',
          children: [
            { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
          ],
        },
      });
      rt.apply();
    });
    await waitFor(() => {
      expect(
        document.querySelector('[data-slot="address-filter-ignored"]'),
      ).toBeNull();
    });
    engine.dispose();
  });

  it('refuses Copy link while a deferred router loader has not yet committed, then copies router.href under basename and hash routers', async () => {
    const { engine, liveRecord } = createEngine();
    const copied: string[] = [];
    const originalHref = window.location.href;
    const writeText = vi.fn((text: string) => {
      copied.push(text);
      return Promise.resolve();
    });
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    try {
      let gate: ReturnType<typeof deferred<null>> | null = null;
      const loader = () => (gate ? gate.promise : null);
      const { router } = renderRouted(engine, '/console/orders', {
        basename: '/console',
        viewsInAddress: true,
        loader,
      });

      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
      gate = deferred<null>();

      const paidFilter: FilterTree = {
        op: 'and',
        children: [
          { field: 'status', operator: FilterOperators.IN, value: ['PAID'] },
        ],
      };
      act(() => {
        const rt = liveRecord();
        rt.edit({ filter: paidFilter });
        rt.apply();
      });
      expect(router.state.location.search).toBe('');

      // Held back in deferred loader: Copy link refuses to copy stale unfiltered location.
      fireEvent.click(
        screen.getByRole('button', { name: 'More view actions' }),
      );
      fireEvent.click(
        await screen.findByRole('menuitem', { name: 'Copy link' }),
      );
      await waitFor(() =>
        expect(
          document.querySelector('[data-slot="more-said"]')?.textContent,
        ).toMatch(/could not be copied/i),
      );
      expect(writeText).not.toHaveBeenCalled();

      // Release loader: router.href('/orders?views=...') resolves directly with
      // the mounted `/console` basename even while window.location.href is at `/`.
      const release = gate;
      gate = null;
      await act(async () => {
        release.resolve(null);
        await Promise.resolve();
      });
      await waitFor(() =>
        expect(
          readAddressViews(router.state.location.search)['orders-1']?.filter,
        ).toEqual(paidFilter),
      );

      fireEvent.click(
        screen.getByRole('button', { name: 'More view actions' }),
      );
      fireEvent.click(
        await screen.findByRole('menuitem', { name: 'Copy link' }),
      );
      await waitFor(() => expect(screen.getByText('Link copied')).toBeTruthy());
      expect(copied).toHaveLength(1);
      const parsed = new URL(copied[0]!);
      expect(parsed.pathname).toBe('/console/orders');
      expect(readAddressViews(parsed.search)['orders-1']?.filter).toEqual(
        paidFilter,
      );

      // Reopening the copied basename link in a fresh router reproduces the filtered rows.
      cleanup();
      engine.dispose();
      const fresh = createEngine();
      renderRouted(
        fresh.engine,
        { pathname: parsed.pathname, search: parsed.search },
        { basename: '/console', viewsInAddress: true },
      );
      await waitFor(() => {
        expect(screen.getAllByRole('row')).toHaveLength(3);
      });
      cleanup();
      fresh.engine.dispose();

      // Under a HashRouter with basename, outer document query string, and an
      // inner route fragment, router.href preserves both `?lang=en` and `#details`.
      copied.length = 0;
      window.history.replaceState(
        null,
        '',
        '/portal?lang=en#/console/orders#details',
      );
      const hashed = createEngine();
      function HashShell() {
        const hashRouter = useReactRouter();
        return (
          <ViewHost
            engine={hashed.engine}
            router={hashRouter}
            colorMode="host"
            viewsInAddress
          >
            <DataWorkbench definitionId="orders" />
          </ViewHost>
        );
      }
      render(
        <HashRouter basename="/console">
          <HashShell />
        </HashRouter>,
      );
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
      act(() => {
        const rt = hashed.liveRecord();
        rt.edit({ filter: paidFilter });
        rt.apply();
      });
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

      fireEvent.click(
        screen.getByRole('button', { name: 'More view actions' }),
      );
      fireEvent.click(
        await screen.findByRole('menuitem', { name: 'Copy link' }),
      );
      await waitFor(() => expect(screen.getByText('Link copied')).toBeTruthy());
      expect(copied).toHaveLength(1);
      const hashedUrl = new URL(copied[0]!);
      expect(hashedUrl.pathname).toBe('/portal');
      expect(hashedUrl.search).toBe('?lang=en');
      expect(hashedUrl.hash.startsWith('#/console/orders?views=')).toBe(true);
      expect(hashedUrl.hash.endsWith('#details')).toBe(true);
      const hashQueryEnd = hashedUrl.hash.lastIndexOf('#details');
      const hashSearch = hashedUrl.hash.slice(
        hashedUrl.hash.indexOf('?'),
        hashQueryEnd,
      );
      expect(readAddressViews(hashSearch)['orders-1']?.filter).toEqual(
        paidFilter,
      );
      cleanup();
      hashed.engine.dispose();

      // A path router with a fragment keeps `#panel` across address sync and Copy link.
      copied.length = 0;
      const fragmented = createEngine();
      const { router: fragmentedRouter } = renderRouted(
        fragmented.engine,
        { pathname: '/console/orders', search: '', hash: '#panel' },
        { basename: '/console', viewsInAddress: true },
      );
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
      act(() => {
        const rt = fragmented.liveRecord();
        rt.edit({ filter: paidFilter });
        rt.apply();
      });
      await waitFor(() =>
        expect(fragmentedRouter.state.location.hash).toBe('#panel'),
      );
      fireEvent.click(
        screen.getByRole('button', { name: 'More view actions' }),
      );
      fireEvent.click(
        await screen.findByRole('menuitem', { name: 'Copy link' }),
      );
      await waitFor(() => expect(screen.getByText('Link copied')).toBeTruthy());
      expect(copied).toHaveLength(1);
      const fragmentedUrl = new URL(copied[0]!);
      expect(fragmentedUrl.pathname).toBe('/console/orders');
      expect(fragmentedUrl.hash).toBe('#panel');
      expect(
        readAddressViews(fragmentedUrl.search)['orders-1']?.filter,
      ).toEqual(paidFilter);
      expect(
        stripViewFromPath(
          `${fragmentedUrl.pathname}${fragmentedUrl.search}${fragmentedUrl.hash}`,
          'orders-1',
        ),
      ).toBe('/console/orders#panel');
      cleanup();
      fragmented.engine.dispose();

      // An in-memory router with no shareable document URL (`href` returning `null`)
      // withholds Copy link rather than copying a non-restorable page URL.
      const memoryOnly = createEngine();
      const memoryOnlyRouter: ViewRouter = {
        location: { pathname: '/orders', search: '', state: null },
        go: () => {},
        href: () => null,
      };
      render(
        <ViewHost
          engine={memoryOnly.engine}
          router={memoryOnlyRouter}
          colorMode="host"
        >
          <DataWorkbench definitionId="orders" />
        </ViewHost>,
      );
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
      const moreTrigger = screen.queryByRole('button', {
        name: 'More view actions',
      });
      if (moreTrigger) {
        fireEvent.click(moreTrigger);
        await screen.findByRole('menu');
        expect(
          screen.queryByRole('menuitem', { name: 'Copy link' }),
        ).toBeNull();
      }
      cleanup();
      memoryOnly.engine.dispose();

      // The React Router adapter itself withholds Copy link when declared
      // memory-only (`useReactRouter({ shareable: false })`).
      const embeddedMemory = createEngine();
      function EmbeddedMemoryShell() {
        const memoryRouter = useReactRouter({ shareable: false });
        return (
          <ViewHost
            engine={embeddedMemory.engine}
            router={memoryRouter}
            colorMode="host"
          >
            <DataWorkbench definitionId="orders" />
          </ViewHost>
        );
      }
      render(
        <MemoryRouter initialEntries={['/orders']}>
          <EmbeddedMemoryShell />
        </MemoryRouter>,
      );
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
      const embeddedMore = screen.queryByRole('button', {
        name: 'More view actions',
      });
      if (embeddedMore) {
        fireEvent.click(embeddedMore);
        await screen.findByRole('menu');
        expect(
          screen.queryByRole('menuitem', { name: 'Copy link' }),
        ).toBeNull();
      }
      cleanup();
      embeddedMemory.engine.dispose();

      // A custom router whose `href` throws during render (e.g. decodeURIComponent
      // on `#50%`) never unmounts the workbench or discards an unsaved draft.
      const throwing = createEngine();
      let setBadHash!: () => void;
      function ThrowingRouterHost() {
        const [hash, setHash] = useState('');
        setBadHash = () => setHash('#50%');
        const customRouter: ViewRouter = {
          location: { pathname: '/orders', search: '', hash, state: null },
          go: () => {},
          href: path => {
            decodeURIComponent(path);
            return path;
          },
        };
        return (
          <ViewHost
            engine={throwing.engine}
            router={customRouter}
            colorMode="host"
          >
            <DataWorkbench definitionId="orders" />
          </ViewHost>
        );
      }
      render(<ThrowingRouterHost />);
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
      const draftRuntime = throwing.liveRecord();
      act(() => {
        draftRuntime.edit({ filter: paidFilter });
      });
      expect(draftRuntime.getSnapshot().dirty).toBe(true);
      expect(draftRuntime.getSnapshot().draft.filter).toEqual(paidFilter);
      act(() => {
        setBadHash();
      });
      expect(screen.getAllByRole('row')).toHaveLength(4);
      expect(throwing.liveRecord()).toBe(draftRuntime);
      expect(draftRuntime.disposed).toBe(false);
      expect(draftRuntime.getSnapshot().dirty).toBe(true);
      expect(draftRuntime.getSnapshot().draft.filter).toEqual(paidFilter);
      const throwingMore = screen.queryByRole('button', {
        name: 'More view actions',
      });
      if (throwingMore) {
        fireEvent.click(throwingMore);
        await screen.findByRole('menu');
        expect(
          screen.queryByRole('menuitem', { name: 'Copy link' }),
        ).toBeNull();
      }
      cleanup();
      throwing.engine.dispose();

      // A custom router returning a malformed URL fails gracefully without throwing.
      const broken = createEngine();
      const brokenRouter: ViewRouter = {
        location: { pathname: '/orders', search: '', state: null },
        go: () => {},
        href: () => 'http://[invalid',
      };
      render(
        <ViewHost engine={broken.engine} router={brokenRouter} colorMode="host">
          <DataWorkbench definitionId="orders" />
        </ViewHost>,
      );
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(4));
      copied.length = 0;
      fireEvent.click(
        screen.getByRole('button', { name: 'More view actions' }),
      );
      fireEvent.click(
        await screen.findByRole('menuitem', { name: 'Copy link' }),
      );
      await waitFor(() =>
        expect(
          document.querySelector('[data-slot="more-said"]')?.textContent,
        ).toMatch(/could not be copied/i),
      );
      expect(copied).toHaveLength(0);
      broken.engine.dispose();
    } finally {
      window.history.replaceState(null, '', originalHref);
    }
  });
});
