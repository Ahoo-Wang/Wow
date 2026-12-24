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
  render,
  renderHook,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { DescriptorResult } from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  type DatasetResource,
  DatasetResources,
  type DataViewDefinition,
  type DashboardPanel,
  defaultRecordConfig,
  issue,
  MemoryViewStore,
  ViewEngine,
} from '../src/index.js';
import { useDatasets, type DatasetsState } from '../src/react/index.js';
import {
  DatasetWorkbench,
  datasetBindings,
  EmbeddedDashboard,
} from '../src/ui/index.js';
import {
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { ordersDescriptor } from './fixtures/descriptor.js';

afterEach(cleanup);

/** A dataset served from catalog `catalog`, as `DatasetResources` answers it. */
function served(id: string, title?: string, catalog = 0): DatasetResource {
  const [context, dataset] = id.split('.');
  return {
    id,
    entry: {
      context,
      dataset,
      ...(title === undefined ? {} : { title }),
      version: 'sha256:1',
    },
    catalog,
  };
}

const ORDERS = served('shop.orders', 'Orders');
const MEMBERS = served('crm.members', undefined, 1);

function engineOf() {
  return new ViewEngine({
    resources: resourcesOf(
      [
        { ...ordersDefinition(), id: ORDERS.id, title: 'Orders' },
        { ...ordersDefinition(), id: MEMBERS.id, title: 'Members' },
      ],
      () => testSource(),
    ),
    store: new MemoryViewStore(),
  });
}

describe('useDatasets (D93)', () => {
  function resourcesOf2(answers: (() => Promise<DatasetResource[]>)[]) {
    let call = 0;
    return {
      refresh: vi.fn(() =>
        answers[Math.min(call++, answers.length - 1)]().then(datasets => ({
          datasets,
          duplicates: [],
          missing: [],
        })),
      ),
    };
  }

  it('reads when it mounts and when the key changes, and reads nothing while paused', async () => {
    const resources = resourcesOf2([() => Promise.resolve([ORDERS])]);
    const { result, rerender } = renderHook(
      ({ key }: { key: string | null }) =>
        useDatasets(resources, { key: key ?? undefined, paused: key === null }),
      { initialProps: { key: null as string | null } },
    );
    expect(result.current.status).toBe('idle');
    expect(resources.refresh).not.toHaveBeenCalled();

    rerender({ key: 'alice' });
    expect(result.current.status).toBe('loading');
    await waitFor(() => expect(result.current.datasets).toEqual([ORDERS]));
    expect(result.current.status).toBe('success');

    rerender({ key: 'bob' });
    await waitFor(() => expect(resources.refresh).toHaveBeenCalledTimes(2));
    act(() => result.current.refresh());
    await waitFor(() => expect(resources.refresh).toHaveBeenCalledTimes(3));
  });

  it('shows the read a cleared pause starts as under way, under the same key', async () => {
    const resources = resourcesOf2([
      () => Promise.resolve([ORDERS]),
      () => Promise.resolve([ORDERS, MEMBERS]),
    ]);
    const { result, rerender } = renderHook(
      ({ paused }: { paused: boolean }) =>
        useDatasets(resources, { key: 'alice', paused }),
      { initialProps: { paused: false } },
    );
    await waitFor(() => expect(result.current.status).toBe('success'));

    rerender({ paused: true });
    expect(result.current.status).toBe('success');
    rerender({ paused: false });
    expect(result.current.status).toBe('loading');
    await waitFor(() =>
      expect(result.current.datasets).toEqual([ORDERS, MEMBERS]),
    );
    expect(result.current.status).toBe('success');
    expect(resources.refresh).toHaveBeenCalledTimes(2);
  });

  it('calls off the read it no longer wants: on a new key, and when it is unmounted', async () => {
    const asked: AbortSignal[] = [];
    const resources = new DatasetResources(engineOf(), {
      catalogs: {
        list: options => {
          asked.push(options!.signal!);
          return new Promise(() => {});
        },
        source: () => testSource(),
      },
    });
    const { rerender, unmount } = renderHook(
      ({ key }: { key: string }) => useDatasets(resources, { key }),
      { initialProps: { key: 'alice' } },
    );
    await waitFor(() => expect(asked).toHaveLength(1));

    rerender({ key: 'bob' });
    await waitFor(() => expect(asked).toHaveLength(2));
    expect(asked.map(signal => signal.aborted)).toEqual([true, false]);

    unmount();
    expect(asked.map(signal => signal.aborted)).toEqual([true, true]);
  });

  it('shows one key’s datasets under no other: not while it reads, nor when the read fails, nor while paused', async () => {
    const answers = new Map<string, () => Promise<DatasetResource[]>>([
      ['alice', () => Promise.resolve([ORDERS, MEMBERS])],
      ['bob', () => Promise.reject(new Error('forbidden'))],
      ['carol', () => Promise.resolve([ORDERS])],
    ]);
    let caller = 'alice';
    const resources = {
      refresh: vi.fn(async () => ({
        datasets: await answers.get(caller)!(),
        duplicates: [],
        missing: [],
      })),
    };
    const { result, rerender } = renderHook(
      ({ key }: { key: string | null }) =>
        useDatasets(resources, key === null ? { paused: true } : { key }),
      { initialProps: { key: 'alice' as string | null } },
    );
    await waitFor(() =>
      expect(result.current.datasets).toEqual([ORDERS, MEMBERS]),
    );

    // Signed out, then someone else signs in and their read fails.
    rerender({ key: null });
    expect(result.current).toMatchObject({ datasets: [], status: 'idle' });
    caller = 'bob';
    rerender({ key: 'bob' });
    expect(result.current).toMatchObject({ datasets: [], status: 'loading' });
    await waitFor(() => expect(result.current.status).toBe('error'));
    expect(result.current.datasets).toEqual([]);
    caller = 'carol';
    rerender({ key: 'carol' });
    expect(result.current).toMatchObject({
      datasets: [],
      error: null,
      status: 'loading',
    });
    await waitFor(() => expect(result.current.datasets).toEqual([ORDERS]));
  });

  it('keeps what it read when a read fails, and says why', async () => {
    const resources = resourcesOf2([
      () => Promise.resolve([ORDERS]),
      () => Promise.reject(new Error('no catalog')),
    ]);
    const { result } = renderHook(() => useDatasets(resources));
    await waitFor(() => expect(result.current.datasets).toEqual([ORDERS]));
    act(() => result.current.refresh());
    await waitFor(() => expect(result.current.status).toBe('error'));
    expect(result.current.error).toEqual(
      issue('dataset.read.failed', [], { reason: 'no catalog' }),
    );
    expect(result.current.datasets).toEqual([ORDERS]);
    expect(result.current.duplicates).toEqual([]);
  });
});

describe('datasetBindings (D93)', () => {
  it("binds each dataset served at the host's route, with the options it asks for", () => {
    const actions = { actions: [] };
    const bindings = datasetBindings([ORDERS, MEMBERS], {
      route: (dataset, view) => `/rows/${dataset.id}${view ? `/${view}` : ''}`,
      binding: dataset => (dataset.catalog === 1 ? actions : undefined),
    });
    expect(bindings.map(binding => binding.definitionId)).toEqual([
      ORDERS.id,
      MEMBERS.id,
    ]);
    expect(bindings[0].route?.(null)).toBe('/rows/shop.orders');
    expect(bindings[1].route?.('v-1')).toBe('/rows/crm.members/v-1');
    expect(bindings[0].actions).toBeUndefined();
    expect(bindings[1].actions).toBe(actions.actions);
  });
});

/** What `useDatasets` answers, as a host hands it to the workbench. */
function datasetsState(
  datasets: readonly DatasetResource[],
  overrides: Partial<DatasetsState> = {},
): DatasetsState {
  return {
    datasets,
    duplicates: [],
    missing: [],
    status: 'success',
    error: null,
    refresh: () => {},
    ...overrides,
  };
}

describe('DatasetWorkbench (D93)', () => {
  it('opens the Data Plaza for multiple datasets, enters the chosen dataset, and switches cleanly without developer ids', async () => {
    const user = userEvent.setup();
    const onDatasetChange = vi.fn();
    render(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([ORDERS, MEMBERS])}
        onDatasetChange={onDatasetChange}
      />,
    );
    // Multi-dataset workbench opens on Data Plaza by default.
    expect(
      await screen.findByRole('heading', { name: 'Data Plaza' }),
    ).toBeTruthy();
    expect(document.body.textContent).not.toContain('(shop.orders)');
    expect(document.body.textContent).not.toContain('(crm.members)');

    // Click "Explore" on Orders card.
    const ordersCard = document.querySelector(
      '[data-dataset-id="shop.orders"]',
    ) as HTMLElement;
    expect(ordersCard).not.toBeNull();
    await user.click(
      within(ordersCard).getByRole('button', { name: /Explore/ }),
    );
    expect(onDatasetChange).toHaveBeenCalledWith(ORDERS.id);
    expect(await screen.findByRole('heading', { name: 'Orders' })).toBeTruthy();

    // Switch via searchable popover switcher to Members (clean title, no raw id).
    const picker = await screen.findByRole('button', { name: /^Dataset / });
    expect(picker.textContent).toContain('Orders');
    expect(picker.textContent).not.toContain('shop.orders');

    await user.click(picker);
    await user.click(await screen.findByRole('option', { name: /Members/ }));
    expect(onDatasetChange).toHaveBeenCalledWith(MEMBERS.id);
    expect(
      await screen.findByRole('heading', { name: 'Members' }),
    ).toBeTruthy();
  });

  it("follows a host's route when it holds the dataset open, and falls back to first dataset under defaultView='dataset'", async () => {
    const engine = engineOf();
    const { rerender } = render(
      <DatasetWorkbench
        engine={engine}
        datasets={datasetsState([ORDERS, MEMBERS])}
        datasetId={MEMBERS.id}
        defaultView="dataset"
      />,
    );
    expect(
      await screen.findByRole('heading', { name: 'Members' }),
    ).toBeTruthy();
    rerender(
      <DatasetWorkbench
        engine={engine}
        datasets={datasetsState([ORDERS, MEMBERS])}
        datasetId="shop.gone"
        defaultView="dataset"
      />,
    );
    expect(await screen.findByRole('heading', { name: 'Orders' })).toBeTruthy();
    expect(
      screen.getByText('No definition named shop.gone is served here now.'),
    ).toBeTruthy();
  });

  it('says when a controlled datasetId is not served under defaultView="plaza" too (#9930)', async () => {
    const engine = engineOf();
    const { rerender } = render(
      <DatasetWorkbench
        engine={engine}
        datasets={datasetsState([ORDERS, MEMBERS])}
        datasetId="shop.gone"
        defaultView="plaza"
      />,
    );
    expect(
      await screen.findByText(
        'No definition named shop.gone is served here now.',
      ),
    ).toBeTruthy();
    rerender(
      <DatasetWorkbench
        engine={engine}
        datasets={datasetsState([ORDERS, MEMBERS])}
        datasetId={ORDERS.id}
        defaultView="plaza"
      />,
    );
    expect(
      screen.queryByText('No definition named shop.gone is served here now.'),
    ).toBeNull();
  });

  it('offers to read the datasets again', async () => {
    const refresh = vi.fn();
    render(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([ORDERS], { refresh })}
      />,
    );
    await userEvent.click(screen.getByLabelText('Read the datasets again'));
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it('says so while no dataset is served, and while the datasets are read', async () => {
    const { rerender } = render(
      <DatasetWorkbench engine={engineOf()} datasets={datasetsState([])} />,
    );
    expect(await screen.findByText('No dataset yet')).toBeTruthy();
    rerender(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([], { status: 'loading' })}
      />,
    );
    expect(screen.queryByText('No dataset yet')).toBeNull();
    expect(screen.getByLabelText('Reading the datasets…')).toBeTruthy();
  });

  it('names once a service two catalogs miss, and keeps it said when the next read fails', () => {
    const missing = [0, 1].map(catalog => ({
      kind: 'upstream' as const,
      catalog,
      upstream: 'ordering',
    }));
    const error = issue('dataset.read.failed', [], { reason: 'no catalog' });
    render(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([ORDERS], { status: 'error', error, missing })}
      />,
    );
    expect(screen.getAllByRole('alert').map(each => each.textContent)).toEqual([
      'The datasets served could not be read: no catalog',
      'Datasets may be missing here: ordering gave no listing.',
    ]);
  });

  it('names missing datasets, catalogs, and wordings in the alert beside served datasets and with none left (#10476)', () => {
    const missing: DatasetsState['missing'] = [
      {
        kind: 'dataset',
        catalog: 0,
        id: 'shop.broken',
        entry: {
          context: 'shop',
          dataset: 'broken',
          title: 'Broken Orders',
        },
        reason: new Error('500'),
      },
      {
        kind: 'dataset',
        catalog: 0,
        id: 'shop.untitled',
        entry: { context: 'shop', dataset: 'untitled' },
        reason: new Error('500'),
      },
      { kind: 'catalog', catalog: 1, reason: new Error('down') },
      { kind: 'wordings', catalog: 0, reason: new Error('down') },
    ];

    const { rerender } = render(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([ORDERS], { missing })}
      />,
    );
    const beside = screen.getByRole('alert').textContent ?? '';
    expect(beside).toContain('Broken Orders');
    expect(beside).toContain('shop.untitled');
    expect(beside).toContain('1 dataset catalog could not be listed');
    expect(beside).toContain('wordings could not be read');

    rerender(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([], { missing })}
      />,
    );
    expect(screen.getByText('No dataset yet')).toBeTruthy();
    const empty = screen.getByRole('alert').textContent ?? '';
    expect(empty).toContain('Broken Orders');
    expect(empty).toContain('1 dataset catalog could not be listed');
    expect(empty).toContain('wordings could not be read');
  });

  it('says why the datasets could not be read, over what was read before', async () => {
    const error = issue('dataset.read.failed', [], { reason: 'no catalog' });
    const { rerender } = render(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([], { status: 'error', error })}
      />,
    );
    expect(screen.getByRole('alert').textContent).toBe(
      'The datasets served could not be read: no catalog',
    );
    expect(screen.queryByText('No dataset yet')).toBeNull();
    rerender(
      <DatasetWorkbench
        engine={engineOf()}
        datasets={datasetsState([ORDERS], { status: 'error', error })}
      />,
    );
    expect(screen.getByRole('alert')).toBeTruthy();
    expect(await screen.findByRole('heading', { name: 'Orders' })).toBeTruthy();
  });
});

describe('a board over datasets of several services (D93)', () => {
  it("holds panels over datasets two catalogs serve, as any board's", async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([overviewDefinition({ id: 'boards' })], () =>
        testSource(),
      ),
      store: new MemoryViewStore(),
    });
    const sources: ReturnType<typeof testSource>[] = [];
    const catalog = (context: string, dataset: string) => ({
      list: () =>
        Promise.resolve({
          datasets: [{ context, dataset, version: 'sha256:1' }],
        }),
      source: () => {
        const result: DescriptorResult = {
          notModified: false,
          descriptor: ordersDescriptor(),
          version: 'sha256:1',
        };
        const source = testSource({
          describe: vi.fn(() => Promise.resolve(result)),
        });
        sources.push(source);
        return source;
      },
    });
    const served = await new DatasetResources(engine, {
      catalogs: [catalog('shop', 'orders'), catalog('crm', 'members')],
    }).refresh();
    expect(served.datasets.map(({ id }) => id)).toEqual([
      'shop.orders',
      'crm.members',
    ]);

    const view = (id: string, title: string) =>
      engine.save(
        engine.create(id, {
          title,
          audience: 'shared',
          config: defaultRecordConfig(
            engine.definitions.get(id) as DataViewDefinition,
          ),
        }),
      );
    const orders = await view('shop.orders', 'Shop orders');
    const members = await view('crm.members', 'CRM members');
    const panel = (id: string, instanceId: string, x: number) =>
      ({
        id,
        kind: 'view',
        instanceId,
        bindings: [],
        layout: { x, y: 0, w: 12, h: 4 },
      }) as DashboardPanel;
    const board = await engine.save(
      engine.create('boards', {
        title: 'Across services',
        audience: 'shared',
        config: dashboardConfig({
          panels: [
            panel('orders', orders.id, 0),
            panel('members', members.id, 12),
          ],
        }),
      }),
    );

    render(<EmbeddedDashboard engine={engine} instanceId={board.id} />);
    expect(await screen.findByText('Shop orders')).toBeTruthy();
    expect(await screen.findByText('CRM members')).toBeTruthy();
    await waitFor(() =>
      sources.forEach(source => expect(source.paged).toHaveBeenCalled()),
    );
  });

  it('shows a panel whose dataset registers after the board opened', async () => {
    const store = new MemoryViewStore();
    const orders = { ...ordersDefinition(), id: ORDERS.id, title: 'Orders' };
    // A session that saved the board while the dataset was served.
    const before = new ViewEngine({
      resources: resourcesOf(
        [orders, overviewDefinition({ id: 'boards' })],
        () => testSource(),
      ),
      store,
    });
    const view = await before.save(
      before.create(ORDERS.id, {
        title: 'Shop orders',
        audience: 'shared',
        config: defaultRecordConfig(orders),
      }),
    );
    const board = await before.save(
      before.create('boards', {
        title: 'Across services',
        audience: 'shared',
        config: dashboardConfig({
          panels: [
            {
              id: 'orders',
              kind: 'view',
              instanceId: view.id,
              bindings: [],
              layout: { x: 0, y: 0, w: 12, h: 4 },
            } as DashboardPanel,
          ],
        }),
      }),
    );

    // The next session opens the board before the directory is read.
    const engine = new ViewEngine({
      resources: resourcesOf([overviewDefinition({ id: 'boards' })], () =>
        testSource(),
      ),
      store,
    });
    render(<EmbeddedDashboard engine={engine} instanceId={board.id} />);
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="panel-unavailable"]'),
      ).toBeTruthy(),
    );
    const source = testSource();
    act(() => engine.register({ definition: orders, source }));
    expect(await screen.findByText('Shop orders')).toBeTruthy();
    await waitFor(() => expect(source.paged).toHaveBeenCalled());
  });
});
