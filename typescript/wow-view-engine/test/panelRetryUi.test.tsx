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
 * A panel whose view could not be read just now says so — not that the view
 * was deleted or not shared — and offers to try again; one that is gone
 * offers nothing a press could change (`PanelUnavailable`).
 */

import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { FrameworkErrorCodes } from '@ahoo-wang/wow-client';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type DashboardPanel,
} from '../src/index.js';
import { EmbeddedDashboard } from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';

afterEach(cleanup);

const list = {
  id: 'list',
  kind: 'view',
  title: 'Order list',
  instanceId: 'list',
  bindings: [],
  layout: { x: 0, y: 0, w: 12, h: 4 },
} as DashboardPanel;

function engineFailing(error: unknown) {
  const store = new MemoryViewStore({
    instances: [
      {
        id: 'list',
        definitionId: 'orders',
        title: 'Order list',
        scope: 'shared',
        revision: '1',
        config: recordConfig(),
      },
      {
        id: 'board',
        definitionId: 'overview',
        title: 'Operations',
        scope: 'shared',
        revision: '1',
        config: dashboardConfig({ panels: [list] }),
      },
    ],
  });
  const get = store.get.bind(store);
  vi.spyOn(store, 'get').mockImplementation(id =>
    id === 'list' ? Promise.reject(error) : get(id),
  );
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  /** The store answers from now on. */
  const heal = () => vi.mocked(store.get).mockImplementation(get);
  return { engine, heal };
}

describe('a panel whose view could not be read', () => {
  it('says it could not be opened and tries again on a press', async () => {
    const { engine, heal } = engineFailing(
      new ViewStoreError('UNAVAILABLE', 'offline'),
    );
    const user = userEvent.setup();
    render(
      <EmbeddedDashboard
        engine={engine}
        instanceId="board"
        interaction="interactive"
      />,
    );

    const again = await screen.findByRole('button', {
      name: defaultMessages['label.panel.retry'],
    });
    expect(
      screen.getByText(defaultMessages['label.panel.out.failed']),
    ).toBeDefined();
    expect(
      screen.getByText(defaultMessages['label.panel.way-out.retry']),
    ).toBeDefined();
    expect(
      screen.queryByText(defaultMessages['label.panel.out.missing']),
    ).toBeNull();

    heal();
    await user.click(again);
    await waitFor(() =>
      expect(screen.getAllByRole('row').length).toBeGreaterThan(1),
    );
    expect(
      screen.queryByText(defaultMessages['label.panel.out.failed']),
    ).toBeNull();
  });

  it('offers no retry for a view that is gone', async () => {
    const { engine } = engineFailing(new ViewStoreError('NOT_FOUND', 'gone'));
    render(
      <EmbeddedDashboard
        engine={engine}
        instanceId="board"
        interaction="interactive"
      />,
    );

    await screen.findByText(defaultMessages['label.panel.out.missing']);
    expect(
      screen.queryByRole('button', {
        name: defaultMessages['label.panel.retry'],
      }),
    ).toBeNull();
  });

  it('renders a compact per-panel alert error bar on view-read outage and marks the panel card (#9287)', async () => {
    const { engine } = engineFailing(
      new ViewStoreError('UNAVAILABLE', 'offline'),
    );
    const { container } = render(
      <EmbeddedDashboard
        engine={engine}
        instanceId="board"
        interaction="interactive"
      />,
    );

    const bar = await waitFor(() => {
      const found = container.querySelector<HTMLElement>(
        '[data-slot="panel-unavailable"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    expect(bar.getAttribute('role')).toBe('alert');
    expect(bar.dataset.tone).toBe('error');
    const card = bar.closest<HTMLElement>('[data-slot="dashboard-panel"]');
    expect(card?.hasAttribute('data-error')).toBe(true);
    expect(screen.queryByRole('dialog')).toBeNull();
  });
});

describe('per-panel query error bars in dashboards (UI-24, #9287)', () => {
  it('shows inline per-panel error bars with single-panel retry while healthy panels render and no dialog opens', async () => {
    const downState = { ordersDown: true };
    const ordersPaged = vi.fn(() =>
      downState.ordersDown
        ? Promise.reject(new Error('orders backend 503'))
        : Promise.resolve({
            total: 1,
            exact: true,
            list: [{ id: 'o-1', status: 'paid', amount: 100 }],
          }),
    );
    const healthySummary = vi.fn(() =>
      Promise.resolve({
        rows: [{ count: 7 }],
        total: 1,
        exact: true,
      }),
    );
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'orders-list',
          definitionId: 'orders',
          title: 'Order list',
          scope: 'shared',
          revision: '1',
          config: recordConfig(),
        },
        {
          id: 'orders-count',
          definitionId: 'healthy',
          title: 'Healthy count',
          scope: 'shared',
          revision: '1',
          config: analysisConfig({ layout: 'table' }),
        },
        {
          id: 'board',
          definitionId: 'overview',
          title: 'Operations',
          scope: 'shared',
          revision: '1',
          config: dashboardConfig({
            panels: [
              {
                id: 'p-orders',
                kind: 'view',
                title: 'Order list',
                instanceId: 'orders-list',
                bindings: [],
                layout: { x: 0, y: 0, w: 12, h: 4 },
              },
              {
                id: 'p-healthy',
                kind: 'view',
                title: 'Healthy count',
                instanceId: 'orders-count',
                bindings: [],
                layout: { x: 12, y: 0, w: 12, h: 4 },
              },
            ],
          }),
        },
      ],
    });
    const healthyDef = {
      ...ordersDefinition(),
      id: 'healthy',
      source: 'healthy',
      title: 'Healthy',
    };
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), healthyDef, overviewDefinition()],
        source =>
          source === 'orders'
            ? testSource({ paged: ordersPaged })
            : testSource({ aggregate: healthySummary }),
      ),
      store,
    });
    const user = userEvent.setup();
    const { container } = render(
      <EmbeddedDashboard
        engine={engine}
        instanceId="board"
        interaction="interactive"
      />,
    );

    const errorBar = await waitFor(() => {
      const found = container.querySelector<HTMLElement>(
        '[data-slot="panel-failed"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });

    // Per-panel alert bar with error tone, marked panel card, no global modal dialog.
    expect(errorBar.getAttribute('role')).toBe('alert');
    expect(errorBar.dataset.tone).toBe('error');
    expect(screen.queryByRole('dialog')).toBeNull();
    const failedCard = errorBar.closest<HTMLElement>(
      '[data-slot="dashboard-panel"]',
    )!;
    expect(failedCard.hasAttribute('data-error')).toBe(true);

    // Healthy sibling panel renders normally without error state.
    const cards = [
      ...container.querySelectorAll<HTMLElement>(
        '[data-slot="dashboard-panel"]',
      ),
    ];
    const healthyCard = cards.find(card => card !== failedCard)!;
    expect(healthyCard.hasAttribute('data-error')).toBe(false);
    await waitFor(() =>
      expect(within(healthyCard).getByRole('table')).toBeDefined(),
    );
    const healthyCallsBefore = healthySummary.mock.calls.length;

    // Retrying the failed panel re-runs only that panel and clears its error bar.
    downState.ordersDown = false;
    await user.click(
      within(errorBar).getByRole('button', {
        name: defaultMessages['label.query.retry'],
      }),
    );
    await waitFor(() =>
      expect(container.querySelector('[data-slot="panel-failed"]')).toBeNull(),
    );
    expect(failedCard.hasAttribute('data-error')).toBe(false);
    expect(healthySummary.mock.calls.length).toBe(healthyCallsBefore);
  });

  it('renders a warning-toned bar with no retry button when a panel query is forbidden', async () => {
    const code = FrameworkErrorCodes.AGGREGATE_FORBIDDEN;
    const forbidden = Object.assign(
      new Error('Request failed with status 403'),
      {
        exchange: {
          response: { status: 403 },
          extractResult: () =>
            Promise.resolve({
              type: `urn:wow:error:${code}`,
              title: 'Forbidden',
              status: 403,
              code,
              detail: 'Access denied',
            }),
        },
      },
    );
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'list',
          definitionId: 'orders',
          title: 'Order list',
          scope: 'shared',
          revision: '1',
          config: recordConfig(),
        },
        {
          id: 'board',
          definitionId: 'overview',
          title: 'Operations',
          scope: 'shared',
          revision: '1',
          config: dashboardConfig({ panels: [list] }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource({ paged: () => Promise.reject(forbidden) }),
      ),
      store,
    });
    const { container } = render(
      <EmbeddedDashboard
        engine={engine}
        instanceId="board"
        interaction="interactive"
      />,
    );

    const bar = await waitFor(() => {
      const found = container.querySelector<HTMLElement>(
        '[data-slot="panel-failed"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    expect(bar.getAttribute('role')).toBe('status');
    expect(bar.dataset.tone).toBe('warning');
    expect(bar.hasAttribute('data-forbidden')).toBe(true);
    expect(
      within(bar).queryByRole('button', {
        name: defaultMessages['label.query.retry'],
      }),
    ).toBeNull();
    const card = bar.closest<HTMLElement>('[data-slot="dashboard-panel"]');
    expect(card?.hasAttribute('data-error')).toBe(false);
  });
});
