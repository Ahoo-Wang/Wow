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
 * A listing that misses an upstream (#10374) says so to the program and to
 * the reader, all the way from the BFF's answer: what is held of it stays,
 * the pages over the listing name it, and what shows its data, a panel, a
 * view on its own or a widget, does not say that it is gone — nor does the
 * view a press on a panel opens (#10821), and a widget that resolves a name
 * from an incomplete listing names the missing upstreams (#10822).
 */

import {
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  act,
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  type DashboardRuntime,
  type DashboardPanel,
  type DataViewDefinition,
  defaultRecordConfig,
  listDatasetsCached,
  resolveDatasetEntry,
} from '../src/index.js';
import {
  type SurfaceHostContextData,
  useDatasets,
  ViewSurfaceHostContext,
} from '../src/react/index.js';
import { QuickAnalysis, QuickTable } from '../src/ui/embed.js';
import {
  createWowViewApp,
  DashboardWorkbench,
  DatasetPlaza,
  DatasetWorkbench,
  EmbeddedDashboard,
  EmbeddedView,
  zhCN,
  type WowViewApp,
} from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  overviewDefinition,
  savedInstance,
} from './fixtures.js';
import { datasetBff } from './fixtures/datasetBff.js';

afterEach(cleanup);

const ID = 'shop.orders';
const at = (upstream: string, id = ID) =>
  `/api/datasets/${upstream}/wow/dataset/${id.replace('.', '/')}/query`;

const appOf = ({ fetcher }: ReturnType<typeof datasetBff>) =>
  createWowViewApp({ fetcher, datasets: true, store: 'ephemeral' });

/** The column a dataset was described with, which names its upstream. */
const columnOf = (app: WowViewApp, id = ID) =>
  (app.engine.definitions.get(id) as DataViewDefinition).fields[1]?.name;

/** Opens a view of the dataset, and answers where its rows were read. */
async function queried(
  app: WowViewApp,
  { requests }: ReturnType<typeof datasetBff>,
): Promise<string[]> {
  requests.length = 0;
  const definition = app.engine.definitions.get(ID) as DataViewDefinition;
  app.engine.create(ID, {
    title: 'New',
    audience: 'personal',
    config: defaultRecordConfig(definition),
  });
  await nextTask();
  return requests.filter(request => request.startsWith('POST'));
}

describe('a dataset held from an upstream the listing misses', () => {
  it('stays, and is queried on its own path, while another upstream lists its name', async () => {
    const bff = datasetBff({
      ordering: [ID, 'shop.carts'],
      catalog: [ID, 'crm.members'],
    });
    const app = appOf(bff);
    await app.refreshDatasets();
    expect(columnOf(app)).toBe('ordering_column');

    bff.down.add('ordering');
    const { datasets } = await app.refreshDatasets();
    expect(datasets.map(({ id, entry }) => [id, entry.title])).toEqual([
      [ID, 'orders of ordering'],
      ['crm.members', 'members of catalog'],
      ['shop.carts', 'carts of ordering'],
    ]);
    expect(columnOf(app)).toBe('ordering_column');
    expect(await queried(app, bff)).toEqual([`POST ${at('ordering')}`]);

    // Its upstream lists again, without it: the other one's takes the name.
    bff.down.clear();
    bff.upstreams.ordering = [];
    await app.refreshDatasets();
    expect(columnOf(app)).toBe('catalog_column');
    expect(app.engine.definitions.has('shop.carts')).toBe(false);
  });

  it.each([
    ['whatever else lists', []],
    ['and it goes down itself, as in a rolling restart', ['catalog']],
  ])(
    'gives its name back to the upstream listed first, once that one lists %s',
    async (_when, down) => {
      const bff = datasetBff({ ordering: [ID], catalog: [ID] });
      bff.down.add('ordering');
      const app = appOf(bff);
      await app.refreshDatasets();
      expect(columnOf(app)).toBe('catalog_column');

      bff.down.clear();
      for (const upstream of down) bff.down.add(upstream);
      await app.refreshDatasets();
      expect(columnOf(app)).toBe('ordering_column');
      expect(await queried(app, bff)).toEqual([`POST ${at('ordering')}`]);
    },
  );

  it.each([
    ['though the other was down in between', [[], ['catalog'], ['ordering']]],
    ['though the other was down at first', [['catalog'], [], ['ordering']]],
  ])('stays once both have listed, %s', async (_when, refreshes) => {
    const bff = datasetBff({ ordering: [ID], catalog: [ID] });
    const app = appOf(bff);
    for (const down of refreshes) {
      bff.down.clear();
      for (const upstream of down) bff.down.add(upstream);
      await app.refreshDatasets();
      expect(columnOf(app)).toBe('ordering_column');
    }
  });

  it('stays when no upstream lists at all, and the refresh fails', async () => {
    const bff = datasetBff({ ordering: [ID] });
    const app = appOf(bff);
    await app.refreshDatasets();
    bff.down.add('ordering');
    await expect(app.refreshDatasets()).rejects.toThrow();
    expect(columnOf(app)).toBe('ordering_column');
  });
});

describe('what a refresh misses', () => {
  it('names the upstream and its catalog, and nothing once the listing is whole', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    const app = appOf(bff);
    expect((await app.refreshDatasets()).missing).toEqual([
      { kind: 'upstream', catalog: 0, upstream: 'ordering' },
    ]);
    bff.down.clear();
    expect((await app.refreshDatasets()).missing).toEqual([]);
  });

  it('ready() names a 500 descriptor, a failed catalog of three, a duplicate id, and unread wordings (#10476)', async () => {
    const bff = datasetBff({
      ordering: [ID, 'shop.broken'],
    });
    const baseFetcher = bff.fetcher;
    const catalogErr = new Error('extra catalog down');
    const wordingErr = new Error('wordings unavailable');

    const fetcher = {
      fetch: vi.fn((url: string, init?: RequestInit) => {
        if (url.includes('/shop/broken/query'))
          return Promise.resolve(
            new Response(
              JSON.stringify({ title: 'Internal Server Error', status: 500 }),
              { status: 500, headers: { 'Content-Type': 'application/json' } },
            ),
          );
        return baseFetcher.fetch(url, init as never);
      }),
    } as unknown as typeof baseFetcher;

    const app = createWowViewApp({
      fetcher,
      store: 'ephemeral',
      datasets: {
        wordings: {
          list: vi.fn(() => Promise.reject(wordingErr)),
          set: vi.fn(() => Promise.resolve('1')),
        },
        extraCatalogs: [
          {
            list: () => Promise.reject(catalogErr),
            source: () => {
              throw new Error('unused');
            },
          },
          {
            list: () =>
              Promise.resolve({
                datasets: [
                  {
                    context: 'shop',
                    dataset: 'orders',
                    title: 'Duplicate orders',
                  },
                ],
              }),
            source: () => {
              throw new Error('unused');
            },
          },
        ],
      },
    });

    const ready = await app.ready();
    expect(ready.datasets.map(d => d.id)).toEqual([ID]);
    expect(ready.duplicates).toEqual([
      {
        id: ID,
        entry: {
          context: 'shop',
          dataset: 'orders',
          title: 'Duplicate orders',
        },
        dropped: 2,
        kept: 0,
      },
    ]);
    expect(ready.missing).toEqual(
      expect.arrayContaining([
        { kind: 'catalog', catalog: 1, reason: catalogErr },
        { kind: 'wordings', catalog: 0, reason: wordingErr },
        expect.objectContaining({
          kind: 'dataset',
          catalog: 0,
          id: 'shop.broken',
        }),
      ]),
    );
    expect(ready.missing).toHaveLength(3);
  });
});

describe('the screen over a listing that misses an upstream', () => {
  function Page({ app, plaza }: { app: WowViewApp; plaza: boolean }) {
    const datasets = useDatasets(app.datasets!);
    return plaza ? (
      <DatasetPlaza
        engine={app.engine}
        datasets={datasets}
        onSelect={() => {}}
      />
    ) : (
      <DatasetWorkbench engine={app.engine} datasets={datasets} />
    );
  }

  it.each([
    ['the Data Plaza', true],
    ['the workbench', false],
  ])('%s names it', async (_what, plaza) => {
    const bff = datasetBff({
      ordering: [ID],
      billing: ['pay.bills'],
      catalog: ['crm.members'],
    });
    bff.down.add('ordering').add('billing');
    render(<Page app={appOf(bff)} plaza={plaza} />);
    const said = await screen.findByRole('alert');
    expect(said.textContent).toBe(
      'Datasets may be missing here: ordering and billing gave no listing.',
    );

    bff.down.clear();
    act(() => screen.getByLabelText('Read the datasets again').click());
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
  });

  it.each([
    ['the Data Plaza', true],
    ['the workbench', false],
  ])('%s names it beside "No dataset yet"', async (_what, plaza) => {
    const bff = datasetBff({ ordering: [ID], catalog: [] });
    bff.down.add('ordering');
    render(<Page app={appOf(bff)} plaza={plaza} />);
    expect(await screen.findByText('No dataset yet')).toBeTruthy();
    expect(screen.getByRole('alert').textContent).toContain('ordering');
  });

  it('hands its names to the page’s assistant with the datasets', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    let told: SurfaceHostContextData = {};
    const host = {
      setHostContext: (context: SurfaceHostContextData) => {
        told = { ...told, ...context };
      },
      registerSurface: () => () => {},
      updateSurface: () => {},
    };
    render(
      <ViewSurfaceHostContext.Provider value={host}>
        <Page app={appOf(bff)} plaza={false} />
      </ViewSurfaceHostContext.Provider>,
    );
    await screen.findByRole('alert');
    // Handed on in an effect, which may run after the alert is drawn.
    await waitFor(async () =>
      expect(await told.listDatasets!()).toEqual({
        datasets: [{ id: 'crm.members', title: 'members of catalog' }],
        missing: ['ordering'],
      }),
    );
  });
});

const counted = analysisConfig({
  groups: [],
  metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }],
});
const saved = savedInstance({ id: 'saved', definitionId: ID, config: counted });

describe('a dashboard over a dataset of an upstream the listing misses', () => {
  const shown: readonly [string, Partial<DashboardPanel>][] = [
    [
      'an analysis the board owns',
      { owned: { definitionId: ID, config: counted } },
    ],
    ['a view the dataset declares', { instanceId: `system:${ID}:detail` }],
    ['a saved view', { instanceId: 'saved' }],
  ];

  /** A board of one panel, over a listing that misses the panel's upstream. */
  async function boardOf(shows: Partial<DashboardPanel>) {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    const board = savedInstance({
      id: 'board',
      definitionId: 'overview',
      config: dashboardConfig({
        panels: [
          {
            id: 'orders',
            kind: 'view',
            bindings: [],
            layout: { x: 0, y: 0, w: 12, h: 4 },
            ...shows,
          } as DashboardPanel,
        ],
      }),
    });
    const app = createWowViewApp({
      fetcher: bff.fetcher,
      datasets: true,
      resources: [{ definition: overviewDefinition() }],
      store: { kind: 'ephemeral', seed: [board, saved] },
    });
    await app.ready();
    return { app, bff };
  }

  const out = () =>
    document.querySelector<HTMLElement>('[data-slot="panel-unavailable"]');
  const saysWhatBringsItBack = () =>
    waitFor(() =>
      expect(out()?.textContent).toMatch(
        /reads is not served here now\.This panel runs again once that data is served and the datasets are read again, as reloading the page does\./,
      ),
    );

  it.each(shown)(
    'does not say that %s is gone, and runs it once listed',
    async (_what, shows) => {
      const { app, bff } = await boardOf(shows);
      render(<EmbeddedDashboard engine={app.engine} instanceId="board" />);
      await saysWhatBringsItBack();

      bff.down.clear();
      await act(() => app.refreshDatasets());
      await waitFor(() => expect(out()).toBeNull());
      await waitFor(() =>
        expect(bff.requests).toContain(`POST ${at('ordering')}`),
      );
    },
  );

  it.each(shown)(
    'does not tell whoever builds the board to take out %s',
    async (_what, shows) => {
      const { app } = await boardOf(shows);
      render(
        <DashboardWorkbench
          engine={app.engine}
          definitionId="overview"
          instanceId="board"
        />,
      );
      await saysWhatBringsItBack();

      const user = userEvent.setup();
      await user.click(await screen.findByRole('button', { name: 'Edit' }));
      expect(
        await within(out()!).findByRole('button', {
          name: 'Remove from dashboard',
        }),
      ).toBeTruthy();
      await saysWhatBringsItBack();
    },
  );
});

describe('a saved view embedded over a dataset of an upstream the listing misses', () => {
  it('does not say that its data is gone, and opens on a retry once listed', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    const app = createWowViewApp({
      fetcher: bff.fetcher,
      datasets: true,
      store: { kind: 'ephemeral', seed: [saved] },
    });
    await app.ready();
    render(<EmbeddedView engine={app.engine} instanceId="saved" />);
    const said = await screen.findByRole('alert');
    expect(said.textContent).toContain(
      'No definition named shop.orders is served here now.',
    );

    bff.down.clear();
    await app.refreshDatasets();
    act(() => screen.getByRole('button', { name: 'Try again' }).click());
    await waitFor(() =>
      expect(bff.requests).toContain(`POST ${at('ordering')}`),
    );
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('the directory shared by the widgets of a page', () => {
  it('names what is missing, and lets an incomplete listing go', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    const [first, second] = await Promise.all([
      listDatasetsCached(bff.fetcher),
      listDatasetsCached(bff.fetcher),
    ]);
    expect(first.datasets.map(({ name }) => name)).toEqual(['crm.members']);
    expect(first.missing).toEqual(['ordering']);
    expect(second).toBe(first);
    expect(bff.requests).toHaveLength(1);

    bff.down.clear();
    const whole = await listDatasetsCached(bff.fetcher);
    expect(whole.datasets).toHaveLength(2);
    expect(whole.missing).toEqual([]);
    expect(await listDatasetsCached(bff.fetcher)).toBe(whole);
    expect(bff.requests).toHaveLength(2);
  });

  it('resolves a dataset to none only when the listing is whole', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    await expect(resolveDatasetEntry(bff.fetcher, ID)).rejects.toThrow(
      'Dataset [shop.orders] is not listed, but ordering gave no listing: it may be one of theirs.',
    );
    expect((await resolveDatasetEntry(bff.fetcher, 'crm.members'))?.path).toBe(
      at('catalog', 'crm.members'),
    );

    bff.down.clear();
    expect(await resolveDatasetEntry(bff.fetcher, 'shop.gone')).toBeNull();
  });

  it('shows a widget why its dataset is not there, and the dataset once it is', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    render(<QuickTable fetcher={bff.fetcher} dataset={ID} />);
    const said = await screen.findByRole('alert');
    expect(said.getAttribute('data-issue')).toBe('view.definition.unlisted');
    expect(said.textContent).toContain(
      'No dataset named shop.orders is listed, but ordering gave no listing',
    );

    bff.down.clear();
    act(() =>
      document
        .querySelector<HTMLElement>('[data-slot="view-open-retry"]')!
        .click(),
    );
    await vi.waitFor(() =>
      expect(bff.requests).toContain(`POST ${at('ordering')}`),
    );
  });
});

describe('a press on a panel whose view reads a dataset of an upstream that is down (#10821)', () => {
  const membersGrouped = analysisConfig({
    groups: [{ type: AggregationGroupType.TERMS, field: 'id', alias: 'id' }],
    metrics: [{ alias: 'members', type: AggregationMetricType.COUNT }],
  });

  const targets: readonly [string, string][] = [
    ['a saved view', 'saved'],
    ['a declared view', `system:${ID}:detail`],
  ];

  it.each(targets)(
    'says %s is not served now while down, and opens it after refreshDatasets()',
    async (_what, instanceId) => {
      const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
      bff.down.add('ordering');
      const board = savedInstance({
        id: 'board',
        definitionId: 'overview',
        config: dashboardConfig({
          panels: [
            {
              id: 'members',
              kind: 'view',
              owned: { definitionId: 'crm.members', config: membersGrouped },
              bindings: [],
              layout: { x: 0, y: 0, w: 12, h: 4 },
              click: { kind: 'view', instanceId },
            } as DashboardPanel,
          ],
        }),
      });
      const app = createWowViewApp({
        fetcher: bff.fetcher,
        datasets: true,
        resources: [{ definition: overviewDefinition() }],
        store: { kind: 'ephemeral', seed: [board, saved] },
      });
      await app.ready();
      const runtime = (await app.engine.open('board')) as DashboardRuntime;
      runtime.apply();
      await nextTask();
      await waitFor(() =>
        expect(
          runtime.panelRuntime('members')?.getSnapshot().result,
        ).toBeTruthy(),
      );

      // While ordering is down: neither "was deleted" nor "cannot be found in this application".
      const whileDown = await runtime.destination('members', {
        id: 'm1',
        members: 1,
      });
      expect(whileDown).toEqual({
        fallback: expect.objectContaining({
          code: 'dashboard.click.view-unknown',
        }),
      });
      expect(defaultMessages['dashboard.click.view-unknown']).toContain(
        'not served here now',
      );
      expect(zhCN['dashboard.click.view-unknown']).toContain('现在没有提供');
      expect(defaultMessages['dashboard.panel.opens-unknown']).toContain(
        'not served here now',
      );
      expect(zhCN['dashboard.panel.opens-unknown']).toContain('现在没有提供');

      // Once ordering is back and the datasets refresh, pressing opens the view.
      bff.down.clear();
      await app.refreshDatasets();
      const afterRefresh = await runtime.destination('members', {
        id: 'm1',
        members: 1,
      });
      expect(afterRefresh).toEqual({
        to: expect.objectContaining({
          kind: 'view',
          definitionId: ID,
          instanceId,
        }),
      });
    },
  );

  it('clears dashboard.panel.opens-unknown after refreshDatasets() registers the dataset', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: ['crm.members'] });
    bff.down.add('ordering');
    const board = savedInstance({
      id: 'board',
      definitionId: 'overview',
      config: dashboardConfig({
        panels: [
          {
            id: 'members',
            kind: 'view',
            owned: { definitionId: 'crm.members', config: membersGrouped },
            opens: `system:${ID}:detail`,
            bindings: [],
            layout: { x: 0, y: 0, w: 12, h: 4 },
          } as DashboardPanel,
        ],
      }),
    });
    const app = createWowViewApp({
      fetcher: bff.fetcher,
      datasets: true,
      resources: [{ definition: overviewDefinition() }],
      store: { kind: 'ephemeral', seed: [board] },
    });
    await app.ready();
    const runtime = (await app.engine.open('board')) as DashboardRuntime;
    expect(runtime.getSnapshot().issues.map(found => found.code)).toContain(
      'dashboard.panel.opens-unknown',
    );

    bff.down.clear();
    await app.refreshDatasets();
    expect(runtime.getSnapshot().issues.map(found => found.code)).not.toContain(
      'dashboard.panel.opens-unknown',
    );
  });
});

describe('a dataset resolved while another upstream is down (#10822)', () => {
  it('hands the missing upstreams back on resolveDatasetEntry, and omits them when whole or given a path', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: [ID] });
    bff.down.add('ordering');

    const partial = await resolveDatasetEntry(bff.fetcher, ID);
    expect(partial?.path).toBe(at('catalog'));
    expect(partial?.missing).toEqual(['ordering']);

    // An explicit entry with its path skips the listing and carries no missing upstreams.
    const explicit = await resolveDatasetEntry(bff.fetcher, {
      context: 'shop',
      dataset: 'orders',
      path: at('catalog'),
    });
    expect(explicit?.path).toBe(at('catalog'));
    expect(explicit?.missing).toBeUndefined();

    // Once the first upstream is back, the whole listing wins and omits missing.
    bff.down.clear();
    const whole = await resolveDatasetEntry(bff.fetcher, ID);
    expect(whole?.path).toBe(at('ordering'));
    expect(whole?.missing).toBeUndefined();
  });

  it('shows a warning notice naming the missing upstream on QuickTable, and none when given an explicit path', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: [ID] });
    bff.down.add('ordering');

    const { unmount } = render(
      <QuickTable fetcher={bff.fetcher} dataset={ID} />,
    );
    await waitFor(() =>
      expect(bff.requests).toContain(`POST ${at('catalog')}`),
    );
    const strip = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="dataset-missing-strip"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    expect(strip.textContent).toContain('ordering');
    unmount();

    // Chinese wording also names the missing upstream.
    const zh = render(
      <QuickTable fetcher={bff.fetcher} dataset={ID} messages={zhCN} />,
    );
    const zhStrip = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="dataset-missing-strip"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    expect(zhStrip.textContent).toContain('ordering');
    zh.unmount();

    // A host that gives the entry with its path avoids the notice.
    bff.requests.length = 0;
    render(
      <QuickTable
        fetcher={bff.fetcher}
        dataset={{ context: 'shop', dataset: 'orders', path: at('catalog') }}
      />,
    );
    await waitFor(() =>
      expect(bff.requests).toContain(`POST ${at('catalog')}`),
    );
    expect(
      document.querySelector('[data-slot="dataset-missing-strip"]'),
    ).toBeNull();
  });

  it('shows the missing-upstream notice on QuickAnalysis as well', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: [ID] });
    bff.down.add('ordering');

    render(<QuickAnalysis fetcher={bff.fetcher} dataset={ID} />);
    await waitFor(() =>
      expect(bff.requests).toContain(`POST ${at('catalog')}`),
    );
    const strip = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="dataset-missing-strip"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    expect(strip.textContent).toContain('ordering');
  });

  it('keeps the missing-upstream notice above Unopenable when opening the fallback dataset fails', async () => {
    const bff = datasetBff({ ordering: [ID], catalog: [ID] });
    bff.down.add('ordering');
    // Listing succeeds with missing: ['ordering'], but describing catalog's
    // fallback dataset fails with 403 so QuickTable lands on Unopenable.
    const baseFetch = (
      bff.fetcher as unknown as {
        fetch: (url: string, init?: RequestInit) => Promise<Response>;
      }
    ).fetch;
    const failingFetcher = {
      fetch: vi.fn((url: string, init?: RequestInit) => {
        if (url === at('catalog') && (init?.method ?? 'GET') === 'GET') {
          return Promise.resolve(
            new Response(JSON.stringify({ title: 'Forbidden', status: 403 }), {
              status: 403,
              headers: { 'Content-Type': 'application/problem+json' },
            }),
          );
        }
        return baseFetch(url, init);
      }),
    } as unknown as typeof bff.fetcher;

    render(<QuickTable fetcher={failingFetcher} dataset={ID} />);
    await waitFor(() => expect(screen.getByRole('alert')).toBeTruthy());
    const strip = document.querySelector<HTMLElement>(
      '[data-slot="dataset-missing-strip"]',
    );
    expect(strip).not.toBeNull();
    expect(strip!.textContent).toContain('ordering');
  });
});
