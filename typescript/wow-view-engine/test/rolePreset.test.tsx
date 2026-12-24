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
 * `ViewHostProps.rolePreset` (#10471): an upper bound on what the store grants
 * for controls drawn under its host — `viewer` removes every write and manage
 * affordance in both workbenches (even over `features.manage: true`), `analyst`
 * withholds `editSystem` and `editDatasetWording` while keeping the rest
 * (including `local` browser-store saves), `admin` narrows nothing and grants
 * nothing the store withholds, sibling hosts over one engine stay independent,
 * and changing the preset live keeps the open view's draft while re-asking
 * permissions.
 */

import {
  QueryModels,
  SortDirection,
  type DescriptorResult,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import * as rootExports from '../src/index.js';
import {
  DatasetResources,
  type DashboardRuntime,
  type DatasetOverrides,
  type DatasetWordingStore,
  isRecordRuntime,
  MemoryViewStore,
  ViewEngine,
  type ViewPermissions,
  type ViewRolePreset,
} from '../src/index.js';
import {
  useDashboard,
  useSaveCommands,
  type SaveCommands,
} from '../src/react/index.js';
import { useDashboardExtensions } from '../src/ui/dashboard/building.js';
import { useViewMessages } from '../src/ui/kit/MessagesProvider.js';
import {
  DashboardWorkbench,
  DataWorkbench,
  ViewHost,
} from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testSource,
} from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

afterEach(cleanup);

const FULL_PERMISSIONS: ViewPermissions = {
  createPersonal: true,
  createShared: true,
  reorder: true,
  setDefault: true,
  editSystem: true,
  editDatasetWording: true,
  instance: () => ({
    save: true,
    rename: true,
    delete: true,
    changeAudience: true,
  }),
};

const NO_PERMISSIONS: ViewPermissions = {
  createPersonal: false,
  createShared: false,
  reorder: false,
  setDefault: false,
  editSystem: false,
  editDatasetWording: false,
  instance: () => ({
    save: false,
    rename: false,
    delete: false,
    changeAudience: false,
  }),
};

function makeEngine(options: {
  permissions?: ViewPermissions;
  local?: boolean;
  seed?: ConstructorParameters<typeof MemoryViewStore>[0];
}) {
  const store = new MemoryViewStore({
    ...options.seed,
    ...(options.local ? { local: true } : {}),
    permissions: () => options.permissions ?? FULL_PERMISSIONS,
  });
  const engine = new ViewEngine({
    resources: [
      { definition: ordersDefinition(), source: testSource() },
      { definition: overviewDefinition() },
    ],
    store,
    onIssue: () => {},
  });
  return { engine, store };
}

async function seedDatasetWithWording(permissions: ViewPermissions) {
  const base = ordersDescriptor();
  const described: QueryModelDescriptor = {
    ...base,
    model: QueryModels.DATASET,
    version: 'sha256:1',
    record: { ...base.record, identity: 'order_id', rootOperators: [] },
    fields: [
      describedField('order_id'),
      describedField('city'),
      describedField('channel'),
    ],
    elements: [],
  };
  const descResult: DescriptorResult = {
    notModified: false,
    descriptor: described,
    version: described.version,
  };
  const store = new MemoryViewStore({ permissions: () => permissions });
  const engine = new ViewEngine({
    resources: [],
    store,
    onIssue: () => {},
  });
  const wordings: DatasetWordingStore = {
    list: () => Promise.resolve(new Map()),
    set: (_dataset: string, _wording: DatasetOverrides, revision: string) =>
      Promise.resolve(String(Number(revision) + 1)),
  };
  await new DatasetResources(engine, {
    catalogs: {
      list: () =>
        Promise.resolve({
          datasets: [
            {
              context: 'analytics',
              dataset: 'order_wide',
              title: 'Orders',
              version: 'sha256:1',
            },
          ],
        }),
      source: () =>
        testSource({ describe: vi.fn(() => Promise.resolve(descResult)) }),
      wordings,
    },
  }).refresh();
  const storedSystem = await store.create(
    {
      definitionId: 'analytics.order_wide',
      title: 'Stored System Orders',
      scope: 'system',
      config: recordConfig({
        table: {
          columns: [
            { field: 'order_id' },
            { field: 'city' },
            { field: 'channel' },
          ],
        },
        sort: [{ field: 'order_id', direction: SortDirection.ASC }],
      }),
    },
    { requestId: 'seed-sys' },
  );
  const personal = await store.create(
    {
      definitionId: 'analytics.order_wide',
      title: 'My Dataset View',
      scope: 'personal',
      config: recordConfig({
        table: {
          columns: [
            { field: 'order_id' },
            { field: 'city' },
            { field: 'channel' },
          ],
        },
        sort: [{ field: 'order_id', direction: SortDirection.ASC }],
      }),
    },
    { requestId: 'seed-pers' },
  );
  return { engine, store, storedSystem, personal };
}

describe('ViewHost rolePreset permission upper bound (#10471)', () => {
  it('removes permissionsForRolePreset from the root public export', () => {
    expect('permissionsForRolePreset' in rootExports).toBe(false);
  });

  it('hides every write and manage control in DataWorkbench for viewer, even with features.manage=true', async () => {
    const { engine, store } = makeEngine({});
    const saved = await store.create(
      {
        definitionId: 'orders',
        title: 'My Orders',
        scope: 'personal',
        config: recordConfig(),
      },
      { requestId: 'seed-personal' },
    );

    render(
      <ViewHost engine={engine} rolePreset="viewer">
        <DataWorkbench
          definitionId="orders"
          instanceId={saved.id}
          defaultSidebarOpen
          features={{ manage: true }}
        />
      </ViewHost>,
    );

    expect(
      await screen.findByRole('heading', { name: 'My Orders' }),
    ).toBeTruthy();

    // No Save, Save as, New view, Manage views, or More-actions (Rename/Delete/Add to dashboard)
    expect(screen.queryByRole('button', { name: /^save$/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /save as/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /new view/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /manage views/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /more actions/i })).toBeNull();
  });

  it('hides Edit, Save, Save as, New dashboard, and Manage in DashboardWorkbench for viewer, even with features.manage=true', async () => {
    const { engine, store } = makeEngine({});
    const board = await store.create(
      {
        definitionId: 'overview',
        title: 'My Board',
        scope: 'personal',
        config: dashboardConfig(),
      },
      { requestId: 'seed-board' },
    );

    render(
      <ViewHost engine={engine} rolePreset="viewer">
        <DashboardWorkbench
          definitionId="overview"
          instanceId={board.id}
          defaultSidebarOpen
          features={{ manage: true }}
        />
      </ViewHost>,
    );

    expect(
      await screen.findByRole('heading', { name: 'My Board' }),
    ).toBeTruthy();

    expect(screen.queryByRole('button', { name: /^edit$/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /^save$/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /save as/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /new dashboard/i })).toBeNull();
    expect(
      screen.queryByRole('button', { name: /manage dashboards/i }),
    ).toBeNull();
  });

  it('blocks stored system view editing and dataset wording for analyst, while admin keeps what the store grants', async () => {
    const { engine, storedSystem } =
      await seedDatasetWithWording(FULL_PERMISSIONS);

    const { rerender } = render(
      <ViewHost engine={engine} rolePreset="analyst">
        <DataWorkbench
          definitionId="analytics.order_wide"
          instanceId={storedSystem.id}
          defaultSidebarOpen
        />
      </ViewHost>,
    );

    expect(
      await screen.findByRole('heading', { name: 'Stored System Orders' }),
    ).toBeTruthy();

    // Analyst cannot save a stored system view in place, but CAN save a copy (Save as) and manage own views.
    expect(screen.queryByRole('button', { name: /^save$/i })).toBeNull();
    expect(screen.getByRole('button', { name: /save as/i })).toBeTruthy();

    // Open View Manager as analyst: no dataset wording tab and no "Publish as system" button.
    const manageBtn = screen.getByRole('button', { name: /manage views/i });
    fireEvent.click(manageBtn);
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).queryByRole('tab', { name: /wording/i })).toBeNull();
    expect(
      within(dialog).queryByRole('button', { name: /publish as system/i }),
    ).toBeNull();
    fireEvent.keyDown(dialog, { key: 'Escape' });

    // Switch to admin over the same permissive store: stored system view Save and wording tab appear.
    rerender(
      <ViewHost engine={engine} rolePreset="admin">
        <DataWorkbench
          definitionId="analytics.order_wide"
          instanceId={storedSystem.id}
          defaultSidebarOpen
        />
      </ViewHost>,
    );

    await waitFor(() =>
      expect(screen.getByRole('button', { name: /^save$/i })).toBeTruthy(),
    );
    fireEvent.click(screen.getByRole('button', { name: /manage views/i }));
    const adminDialog = await screen.findByRole('dialog');
    expect(
      within(adminDialog).getByRole('tab', { name: /wording/i }),
    ).toBeTruthy();
  });

  it('offers admin nothing more than no preset, including over a store that allows nothing', async () => {
    const { engine, store } = makeEngine({ permissions: NO_PERMISSIONS });
    const saved = await store.create(
      {
        definitionId: 'orders',
        title: 'Locked Orders',
        scope: 'personal',
        config: recordConfig(),
      },
      { requestId: 'seed-locked' },
    );

    render(
      <ViewHost engine={engine} rolePreset="admin">
        <DataWorkbench
          definitionId="orders"
          instanceId={saved.id}
          defaultSidebarOpen
        />
      </ViewHost>,
    );

    expect(
      await screen.findByRole('heading', { name: 'Locked Orders' }),
    ).toBeTruthy();
    expect(screen.queryByRole('button', { name: /^save$/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /save as/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /new view/i })).toBeNull();
    expect(screen.queryByRole('button', { name: /manage views/i })).toBeNull();
  });

  it('preserves local store flag under bothAllow so a shared view in a browser-local store can still be saved by analyst', async () => {
    const { engine, store } = makeEngine({ local: true });
    const sharedLocal = await store.create(
      {
        definitionId: 'orders',
        title: 'Local Shared View',
        scope: 'shared',
        config: recordConfig(),
      },
      { requestId: 'seed-local-shared' },
    );

    render(
      <ViewHost engine={engine} rolePreset="analyst">
        <DataWorkbench
          definitionId="orders"
          instanceId={sharedLocal.id}
          defaultSidebarOpen
        />
      </ViewHost>,
    );

    expect(
      await screen.findByRole('heading', { name: 'Local Shared View' }),
    ).toBeTruthy();
    expect(screen.getByRole('button', { name: /^save$/i })).toBeTruthy();
  });

  it('keeps sibling ViewHosts over one engine independent (viewer vs admin)', async () => {
    const { engine, store } = makeEngine({});
    const saved = await store.create(
      {
        definitionId: 'orders',
        title: 'Shared Engine View',
        scope: 'personal',
        config: recordConfig(),
      },
      { requestId: 'seed-sibling' },
    );

    render(
      <div>
        <div data-testid="host-viewer">
          <ViewHost engine={engine} rolePreset="viewer">
            <DataWorkbench
              definitionId="orders"
              instanceId={saved.id}
              defaultSidebarOpen
              landmark="region"
            />
          </ViewHost>
        </div>
        <div data-testid="host-admin">
          <ViewHost engine={engine} rolePreset="admin">
            <DataWorkbench
              definitionId="orders"
              instanceId={saved.id}
              defaultSidebarOpen
              landmark="region"
            />
          </ViewHost>
        </div>
      </div>,
    );

    const viewerBox = within(screen.getByTestId('host-viewer'));
    const adminBox = within(screen.getByTestId('host-admin'));

    expect(
      await viewerBox.findByRole('heading', { name: 'Shared Engine View' }),
    ).toBeTruthy();
    expect(
      await adminBox.findByRole('heading', { name: 'Shared Engine View' }),
    ).toBeTruthy();

    expect(viewerBox.queryByRole('button', { name: /^save$/i })).toBeNull();
    expect(viewerBox.queryByRole('button', { name: /save as/i })).toBeNull();
    expect(viewerBox.queryByRole('button', { name: /new view/i })).toBeNull();
    expect(
      viewerBox.queryByRole('button', { name: /manage views/i }),
    ).toBeNull();

    expect(adminBox.getByRole('button', { name: /^save$/i })).toBeTruthy();
    expect(
      adminBox.getByRole('button', { name: /more.*actions/i }),
    ).toBeTruthy();
    expect(adminBox.getByRole('button', { name: /new view/i })).toBeTruthy();
    expect(
      adminBox.getByRole('button', { name: /manage views/i }),
    ).toBeTruthy();
  });

  it('hides Save and Manage without dropping the open draft when rolePreset switches from analyst to viewer', async () => {
    const { engine, store } = makeEngine({});
    const saved = await store.create(
      {
        definitionId: 'orders',
        title: 'Live Switch View',
        scope: 'personal',
        config: recordConfig(),
      },
      { requestId: 'seed-live' },
    );

    const view = (preset: ViewRolePreset) => (
      <ViewHost engine={engine} rolePreset={preset}>
        <DataWorkbench
          definitionId="orders"
          instanceId={saved.id}
          defaultSidebarOpen
        />
      </ViewHost>
    );

    const { rerender } = render(view('analyst'));
    expect(
      await screen.findByRole('heading', { name: 'Live Switch View' }),
    ).toBeTruthy();
    expect(screen.getByRole('button', { name: /^save$/i })).toBeTruthy();
    expect(screen.getByRole('button', { name: /manage views/i })).toBeTruthy();

    // Dirty the open view's draft (change page size)
    const [runtime] = engine.openRuntimes();
    expect(runtime).toBeDefined();
    act(() => {
      if (runtime.kind === 'record') {
        runtime.edit({ pageSize: 50 });
      }
    });
    await waitFor(() => expect(runtime.getSnapshot().dirty).toBe(true));

    // Switch preset from analyst -> viewer: Save and Manage disappear, draft stays intact!
    rerender(view('viewer'));
    await waitFor(() => {
      expect(
        screen.queryByRole('button', { name: /^(apply and )?save$/i }),
      ).toBeNull();
      expect(
        screen.queryByRole('button', { name: /manage views/i }),
      ).toBeNull();
    });
    expect(engine.openRuntimes()).toEqual([runtime]);
    expect(runtime.getSnapshot().dirty).toBe(true);
    if (isRecordRuntime(runtime)) {
      expect(runtime.getSnapshot().draft.pageSize).toBe(50);
    }

    // Switch back to analyst: Save returns with the same dirty draft!
    rerender(view('analyst'));
    await waitFor(() => {
      expect(
        screen.getByRole('button', { name: /^(apply and )?save$/i }),
      ).toBeTruthy();
      expect(
        screen.getByRole('button', { name: /manage views/i }),
      ).toBeTruthy();
    });
    expect(runtime.getSnapshot().dirty).toBe(true);
  });

  it('hides dashboard Edit bar while keeping draft when switching analyst -> viewer', async () => {
    const { engine, store } = makeEngine({});
    const personalBoard = await store.create(
      {
        definitionId: 'overview',
        title: 'Analyst Board',
        scope: 'personal',
        config: dashboardConfig(),
      },
      { requestId: 'seed-analyst-board' },
    );

    const renderBoard = (preset: ViewRolePreset) => (
      <ViewHost engine={engine} rolePreset={preset}>
        <DashboardWorkbench
          definitionId="overview"
          instanceId={personalBoard.id}
          defaultSidebarOpen
        />
      </ViewHost>
    );

    const { rerender } = render(renderBoard('analyst'));
    expect(
      await screen.findByRole('heading', { name: 'Analyst Board' }),
    ).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /^edit$/i }));
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="dashboard-edit-bar"]'),
      ).not.toBeNull(),
    );
    const [boardRuntime] = engine.openRuntimes();
    act(() => {
      if (boardRuntime.kind === 'dashboard') {
        (boardRuntime as DashboardRuntime).addFilter({
          label: 'Region',
          type: 'text',
        });
      }
    });
    await waitFor(() => expect(boardRuntime.getSnapshot().dirty).toBe(true));

    rerender(renderBoard('viewer'));
    await waitFor(() => {
      expect(
        document.querySelector('[data-slot="dashboard-edit-bar"]'),
      ).toBeNull();
      expect(screen.queryByRole('button', { name: /^edit$/i })).toBeNull();
      expect(
        screen.queryByRole('button', { name: /manage dashboards/i }),
      ).toBeNull();
    });
    expect(boardRuntime.getSnapshot().dirty).toBe(true);
  });

  it('blocks analyst from editing stored system boards while admin keeps Edit', async () => {
    const { engine, store } = makeEngine({});
    const systemBoard = await store.create(
      {
        definitionId: 'overview',
        title: 'Stored System Board',
        scope: 'system',
        config: dashboardConfig(),
      },
      { requestId: 'seed-system-board' },
    );

    const renderBoard = (preset: ViewRolePreset) => (
      <ViewHost engine={engine} rolePreset={preset}>
        <DashboardWorkbench
          definitionId="overview"
          instanceId={systemBoard.id}
          defaultSidebarOpen
        />
      </ViewHost>
    );

    const { rerender } = render(renderBoard('analyst'));
    expect(
      await screen.findByRole('heading', { name: 'Stored System Board' }),
    ).toBeTruthy();
    expect(screen.queryByRole('button', { name: /^edit$/i })).toBeNull();

    rerender(renderBoard('admin'));
    await waitFor(() =>
      expect(screen.getByRole('button', { name: /^edit$/i })).toBeTruthy(),
    );
  });

  it('bounds useSaveCommands.dashboards and dashboard copyAsShared.offered by rolePreset', async () => {
    const { engine, store } = makeEngine({});
    const personalView = await store.create(
      {
        definitionId: 'orders',
        title: 'Personal Orders',
        scope: 'personal',
        config: recordConfig(),
      },
      { requestId: 'seed-p-view' },
    );
    const personalBoard = await store.create(
      {
        definitionId: 'overview',
        title: 'Personal Board',
        scope: 'personal',
        config: dashboardConfig({
          panels: [
            {
              id: 'owned-1',
              kind: 'view',
              title: 'Owned Analysis',
              owned: { definitionId: 'orders', config: analysisConfig() },
              bindings: [],
              layout: { x: 0, y: 0, w: 6, h: 4 },
            },
          ],
        }),
      },
      { requestId: 'seed-p-board' },
    );
    const systemBoard = await store.create(
      {
        definitionId: 'overview',
        title: 'System Board',
        scope: 'system',
        config: dashboardConfig(),
      },
      { requestId: 'seed-s-board' },
    );

    const recordRt = await engine.open(personalView.id);
    const sysOpened = await engine.open(systemBoard.id);
    const persOpened = await engine.open(personalBoard.id);
    if (sysOpened.kind !== 'dashboard' || persOpened.kind !== 'dashboard') {
      throw new Error('expected dashboard runtimes');
    }
    const sysBoardRt = sysOpened as DashboardRuntime;
    const persBoardRt = persOpened as DashboardRuntime;

    let capturedCommands: SaveCommands | null = null;
    let sysOffered: ((definitionId: string) => boolean) | undefined;
    let persOffered: ((definitionId: string) => boolean) | undefined;

    function Probe() {
      const messages = useViewMessages();
      capturedCommands = useSaveCommands(engine, recordRt);
      const sysDash = useDashboard(sysBoardRt);
      const persDash = useDashboard(persBoardRt);
      const sysExt = useDashboardExtensions({
        engine,
        runtime: sysBoardRt,
        dashboard: sysDash,
        messages,
        say: () => {},
      });
      const persExt = useDashboardExtensions({
        engine,
        runtime: persBoardRt,
        dashboard: persDash,
        messages,
        say: () => {},
      });
      sysOffered = sysExt.extensions.copyAsShared?.offered;
      persOffered = persExt.extensions.copyAsShared?.offered;
      return null;
    }

    const { rerender } = render(
      <ViewHost engine={engine} rolePreset="analyst">
        <Probe />
      </ViewHost>,
    );

    // Analyst cannot copy onto a system board, CAN copy onto a shared/personal board,
    // and boardsOf (`commands.dashboards()`) omits stored system boards.
    expect(sysOffered?.('orders')).toBe(false);
    expect(persOffered?.('orders')).toBe(true);
    const analystBoards = await capturedCommands!.dashboards!();
    expect(analystBoards.items.map(b => b.id)).toEqual([personalBoard.id]);

    // Viewer cannot copy onto any board and has no addToDashboard command.
    rerender(
      <ViewHost engine={engine} rolePreset="viewer">
        <Probe />
      </ViewHost>,
    );
    expect(sysOffered?.('orders')).toBe(false);
    expect(persOffered?.('orders')).toBe(false);
    expect(capturedCommands!.dashboards).toBeUndefined();

    // Admin keeps full store permissions: system board copy and both boards listed.
    rerender(
      <ViewHost engine={engine} rolePreset="admin">
        <Probe />
      </ViewHost>,
    );
    expect(sysOffered?.('orders')).toBe(true);
    expect(persOffered?.('orders')).toBe(true);
    const adminBoards = await capturedCommands!.dashboards!();
    expect(adminBoards.items.map(b => b.id)).toEqual([
      systemBoard.id,
      personalBoard.id,
    ]);
  });
});
