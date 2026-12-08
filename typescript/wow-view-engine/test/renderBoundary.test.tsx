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

import { createElement } from 'react';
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
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine } from '../src/index.js';
import type { DashboardRuntime, DashboardViewConfig } from '../src/index.js';
import { useDashboard } from '../src/react/index.js';
import type { RecordActionSlots } from '../src/react/index.js';
import {
  DashboardGrid,
  MessagesProvider,
  DataWorkbench,
  ViewSurface,
  zhCN,
} from '../src/ui/index.js';
import type { RenderFailure } from '../src/ui/index.js';
import type * as AnalysisChartModule from '../src/ui/analysis/AnalysisChart.js';
import type * as Panels from '../src/ui/dashboard/DashboardPanels.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { setup } from './fixtures/ui.js';
import { RenderBoundary } from '../src/ui/kit/RenderBoundary.js';

/**
 * One content panel made to throw on demand, so a dashboard can be shown a
 * body that fails to draw. Everything else in the module is the real thing.
 */
vi.mock('../src/ui/dashboard/DashboardPanels.js', async importOriginal => {
  const original = await importOriginal<typeof Panels>();
  return {
    ...original,
    ContentPanel(props: Parameters<typeof original.ContentPanel>[0]) {
      if (
        (props.panel.kind === 'markdown' &&
          props.panel.content.startsWith('BOOM')) ||
        (props.panel.kind === 'image' && props.panel.alt === 'BOOM')
      )
        throw new Error('markdown exploded');
      return createElement(original.ContentPanel, props);
    },
  };
});

vi.mock('../src/ui/analysis/AnalysisChart.js', async importOriginal => {
  const original = await importOriginal<typeof AnalysisChartModule>();
  return {
    ...original,
    AnalysisChart(props: Parameters<typeof original.AnalysisChart>[0]) {
      if (props.spec?.type === 'line') throw new Error('line chart exploded');
      return createElement('div', {
        'data-slot': 'drawn-chart',
        'data-chart': props.spec?.type ?? 'bar',
      });
    },
  };
});

afterEach(cleanup);

// React reports every caught error to the console as well; the assertions
// below are about what the user sees, so that noise stays out of the run.
beforeEach(() => {
  vi.spyOn(console, 'error').mockImplementation(() => {});
});

/** A child that throws while a switch is on, and draws once it is off. */
function Fuse({ blown, label = 'drawn' }: { blown: boolean; label?: string }) {
  if (blown) throw new Error('blown');
  return <p>{label}</p>;
}

describe('RenderBoundary', () => {
  it('replaces the part that threw with a recoverable state, and reports it', async () => {
    const failures: RenderFailure[] = [];
    let blown = true;
    const { rerender } = render(
      <ViewSurface>
        <RenderBoundary name="result" onFailure={f => failures.push(f)}>
          <Fuse blown={blown} />
        </RenderBoundary>
      </ViewSurface>,
    );

    const alert = screen.getByRole('alert');
    expect(alert.getAttribute('data-boundary')).toBe('result');
    expect(
      within(alert).getByText('This part could not be drawn'),
    ).toBeTruthy();
    // The error's own words, so the host can tell which of its parts it was.
    expect(within(alert).getByText('blown')).toBeTruthy();
    expect(failures).toHaveLength(1);
    expect(failures[0].boundary).toBe('result');
    expect((failures[0].error as Error).message).toBe('blown');

    // Retry draws the children again; once the cause is gone, they stand.
    blown = false;
    rerender(
      <ViewSurface>
        <RenderBoundary name="result" onFailure={f => failures.push(f)}>
          <Fuse blown={blown} />
        </RenderBoundary>
      </ViewSurface>,
    );
    await userEvent.click(
      within(alert).getByRole('button', { name: 'Try again' }),
    );
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByText('drawn')).toBeTruthy();
  });

  it('draws the failure again when retried while the cause is still there', async () => {
    const failures: RenderFailure[] = [];
    render(
      <ViewSurface>
        <RenderBoundary name="editor" onFailure={f => failures.push(f)}>
          <Fuse blown />
        </RenderBoundary>
      </ViewSurface>,
    );
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(screen.getByRole('alert').getAttribute('data-boundary')).toBe(
      'editor',
    );
    expect(failures).toHaveLength(2);
  });

  it('lets go of a failure when its reset key changes', () => {
    const { rerender } = render(
      <ViewSurface>
        <RenderBoundary name="result" resetKeys={['view-a']}>
          <Fuse blown />
        </RenderBoundary>
      </ViewSurface>,
    );
    expect(screen.getByRole('alert')).toBeTruthy();
    rerender(
      <ViewSurface>
        <RenderBoundary name="result" resetKeys={['view-b']}>
          <Fuse blown={false} label="another view" />
        </RenderBoundary>
      </ViewSurface>,
    );
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByText('another view')).toBeTruthy();
  });

  it('keeps to one line where it stands in a row of controls', () => {
    render(
      <ViewSurface>
        <RenderBoundary name="actions" compact>
          <Fuse blown />
        </RenderBoundary>
      </ViewSurface>,
    );
    const alert = screen.getByRole('alert');
    // It is the package's one callout (`ui/kit/alerts.tsx`), which is the
    // registry's `Alert` and therefore a div; what keeps it on the line is
    // the frame it wears — no border, no block, and only as wide as what it
    // says, so the controls beside it stay where they were.
    // **Surviving class assertions**: layout at a call site, which is what
    // `className` is for — there is no state behind a length or a
    // direction, and jsdom lays nothing out. The pixels are the browser
    // stories’.
    expect(alert.className).toContain('fve:inline-flex');
    expect(alert.className).toContain('fve:w-auto');
    expect(alert.className).toContain('fve:border-0');
    expect(alert.getAttribute('data-boundary')).toBe('actions');
    // What went wrong has no room on one line, so it is one hover away —
    // a `Tooltip` rather than a native `title` (D16), which is the one
    // affordance a touch user never has.
    expect(alert.hasAttribute('data-base-ui-tooltip-trigger')).toBe(true);
    expect(
      within(alert).getByRole('button', { name: 'Try again' }),
    ).toBeTruthy();
  });

  it('speaks the host catalogue', () => {
    render(
      <MessagesProvider messages={zhCN}>
        <RenderBoundary name="result">
          <Fuse blown />
        </RenderBoundary>
      </MessagesProvider>,
    );
    expect(screen.getByText('这一块没能画出来')).toBeTruthy();
    expect(screen.getByRole('button', { name: '重新加载' })).toBeTruthy();
  });
});

describe('the workbench boundaries', () => {
  /**
   * The host's row slot runs inside the result block. When it throws, the
   * rows go and the rest of the workbench stays: the title bar, the editor
   * and whatever the user had typed into it.
   */
  it('holds a throwing row action to the result block', async () => {
    const { engine } = setup();
    const failures: RenderFailure[] = [];
    let broken = true;
    const actions: RecordActionSlots = {
      row: ({ row }) => {
        if (broken && row.key === 'o-1') throw new Error('row action failed');
        return <button type="button">act {String(row.key)}</button>;
      },
    };
    const { rerender } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        onRenderFailure={f => failures.push(f)}
        record={{ slots: actions }}
      />,
    );

    const alert = await screen.findByRole('alert');
    expect(alert.getAttribute('data-boundary')).toBe('result');
    expect(alert.closest('[data-slot="result-block"]')).not.toBeNull();
    expect(screen.queryByRole('table')).toBeNull();
    // Beyond the boundary, the view is still the view: its title bar, its
    // save commands and its editor are all still on screen.
    expect(
      document.querySelector('[data-slot="view-header-block"]'),
    ).not.toBeNull();
    expect(screen.getByRole('button', { name: /Save/ })).toBeTruthy();
    // A saved view opens with its editor folded, so what is asserted is the
    // fold's toggle rather than the panel inside it.
    expect(
      document.querySelector('[data-slot="editor-toggle"]'),
    ).not.toBeNull();
    expect(failures.map(f => f.boundary)).toEqual(['result']);
    expect((failures[0].error as Error).message).toBe('row action failed');

    broken = false;
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        onRenderFailure={f => failures.push(f)}
        record={{ slots: actions }}
      />,
    );
    await userEvent.click(
      within(alert).getByRole('button', { name: 'Try again' }),
    );
    await waitFor(() => expect(screen.getByRole('table')).toBeTruthy());
    expect(screen.getByRole('button', { name: 'act o-1' })).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('holds a throwing global action to its slot in the title bar', async () => {
    const { engine } = setup();
    const failures: RenderFailure[] = [];
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        onRenderFailure={f => failures.push(f)}
        record={{
          slots: {
            global: () => {
              throw new Error('global action failed');
            },
          },
        }}
      />,
    );

    const alert = await screen.findByRole('alert');
    expect(alert.getAttribute('data-boundary')).toBe('actions');
    expect(alert.closest('[data-slot="view-header-block"]')).not.toBeNull();
    // The rows are drawn regardless: the failure is the slot's alone.
    await waitFor(() => expect(screen.getByRole('table')).toBeTruthy());
    expect(screen.getByRole('button', { name: /Save/ })).toBeTruthy();
    expect(failures.map(f => f.boundary)).toEqual(['actions']);
  });
});

describe('the dashboard panel boundaries', () => {
  async function openDashboard(config: DashboardViewConfig) {
    const store = new MemoryViewStore({ instances: [] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource(),
      ),
      store,
      environment: testEnvironment().environment,
    });
    const instance = await store.create(
      {
        definitionId: 'overview',
        title: 'Overview',
        scope: 'personal',
        config,
      },
      { requestId: 'r' },
    );
    const runtime = (await engine.open(instance.id)) as DashboardRuntime;
    const view = renderHook(() => useDashboard(runtime));
    await act(async () => {
      await Promise.resolve();
    });
    return Object.assign(() => view.result.current, { runtime });
  }

  it('keeps a panel that fails to draw from taking the others with it', async () => {
    const controller = await openDashboard(
      dashboardConfig({
        panels: [
          {
            id: 'boom',
            kind: 'markdown',
            content: 'BOOM',
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
          {
            id: 'fine',
            kind: 'markdown',
            content: '# Weekly review',
            layout: { x: 6, y: 0, w: 6, h: 4 },
          },
        ],
      }),
    );
    const failures: RenderFailure[] = [];
    render(
      <ViewSurface>
        <DashboardGrid
          dashboard={controller()}
          onRenderFailure={f => failures.push(f)}
        />
      </ViewSurface>,
    );

    // The other panel is on screen; the failed one says so in its own body.
    expect(screen.getByRole('heading', { name: 'Weekly review' })).toBeTruthy();
    const alert = screen.getByRole('alert');
    expect(alert.getAttribute('data-boundary')).toBe('panel');
    expect(alert.closest('[data-slot="dashboard-panel"]')).not.toBeNull();
    expect(
      within(alert).getByRole('button', { name: 'Try again' }),
    ).toBeTruthy();
    expect(failures).toEqual([
      expect.objectContaining({ boundary: 'panel', panelId: 'boom' }),
    ]);
  });

  /**
   * A content panel's failure is its content's (#7921): 「改内容…」 puts
   * another content in the same panel, so in the same card and boundary,
   * and that content is drawn afresh. No shipped content is known to throw;
   * the panel part above is a test double that does.
   */
  describe('a content panel whose content threw', () => {
    const boom = {
      id: 'boom',
      kind: 'markdown' as const,
      content: 'BOOM',
      layout: { x: 0, y: 0, w: 6, h: 4 },
    };

    async function drawn() {
      const controller = await openDashboard(
        dashboardConfig({ panels: [boom] }),
      );
      const failures: RenderFailure[] = [];
      const grid = (dashboard = controller()) => (
        <ViewSurface>
          <DashboardGrid
            dashboard={dashboard}
            onRenderFailure={f => failures.push(f)}
          />
        </ViewSurface>
      );
      const view = render(grid());
      const redraw = (dashboard = controller()) =>
        view.rerender(grid(dashboard));
      act(() => controller.runtime.setBuilding(true));
      redraw();
      return { controller, failures, redraw };
    }

    it('draws a replaced content, and leaves the failure behind', async () => {
      const { controller, failures, redraw } = await drawn();
      expect(screen.getByRole('alert')).toBeTruthy();

      act(() =>
        controller.runtime.editPanelContent('boom', { content: '# Fixed' }),
      );
      redraw();

      expect(screen.getByRole('heading', { name: 'Fixed' })).toBeTruthy();
      expect(screen.queryByRole('alert')).toBeNull();
      expect(failures).toHaveLength(1);
    });

    it('says the failure again when the replaced content throws too', async () => {
      const { controller, failures, redraw } = await drawn();

      act(() =>
        controller.runtime.editPanelContent('boom', { content: 'BOOM again' }),
      );
      redraw();

      expect(screen.getByRole('alert').getAttribute('data-boundary')).toBe(
        'panel',
      );
      expect(failures).toHaveLength(2);
    });

    it('does not draw the same content again at a render of the board, a move, a rename or an equal panel', async () => {
      const { controller, failures, redraw } = await drawn();

      redraw();
      act(() => controller.runtime.place('boom', { x: 6, y: 0, w: 6, h: 4 }));
      redraw();
      // A note's title is its card's header, not what the note draws.
      act(() => controller.runtime.renamePanel('boom', 'Renamed'));
      redraw();
      // The board handing over an equal panel anew, its keys in another
      // order (a store may give them back so), is not a new content.
      const now = controller();
      redraw({
        ...now,
        panels: now.panels.map(entry => ({
          ...entry,
          panel: Object.fromEntries(
            Object.entries(entry.panel).reverse(),
          ) as typeof entry.panel,
        })),
      });

      expect(screen.getByRole('alert')).toBeTruthy();
      expect(failures).toHaveLength(1);
    });

    it('draws a picture again for each field it draws, its title included', async () => {
      const controller = await openDashboard(
        dashboardConfig({
          panels: [
            {
              id: 'picture',
              kind: 'image',
              src: '/a.png',
              alt: 'BOOM',
              layout: { x: 0, y: 0, w: 6, h: 4 },
            },
          ],
        }),
      );
      const failures: RenderFailure[] = [];
      const grid = () => (
        <ViewSurface>
          <DashboardGrid
            dashboard={controller()}
            onRenderFailure={f => failures.push(f)}
          />
        </ViewSurface>
      );
      const view = render(grid());
      act(() => controller.runtime.setBuilding(true));
      view.rerender(grid());
      expect(failures).toHaveLength(1);

      const edits = [
        () => controller.runtime.editPanelContent('picture', { fit: 'cover' }),
        () =>
          controller.runtime.editPanelContent('picture', {
            href: 'https://example.com',
          }),
        // A picture's title names its link.
        () => controller.runtime.renamePanel('picture', 'Floor plan'),
      ];
      for (const [done, edit] of edits.entries()) {
        act(edit);
        view.rerender(grid());
        expect(failures).toHaveLength(done + 2);
      }

      act(() =>
        controller.runtime.editPanelContent('picture', { alt: 'Plan' }),
      );
      view.rerender(grid());
      expect(screen.getByRole('img', { name: 'Plan' })).toBeTruthy();
      expect(failures).toHaveLength(4);
    });

    it('tries the replaced address of an image panel through the grid', async () => {
      const controller = await openDashboard(
        dashboardConfig({
          panels: [
            {
              id: 'picture',
              kind: 'image',
              src: 'https://example.com/missing.png',
              alt: 'Floor plan',
              layout: { x: 0, y: 0, w: 6, h: 4 },
            },
          ],
        }),
      );
      const grid = () => (
        <ViewSurface>
          <DashboardGrid dashboard={controller()} />
        </ViewSurface>
      );
      const view = render(grid());
      fireEvent.error(screen.getByRole('img', { name: 'Floor plan' }));
      expect(screen.queryByRole('img', { name: 'Floor plan' })).toBeNull();

      act(() => controller.runtime.setBuilding(true));
      act(() =>
        controller.runtime.editPanelContent('picture', {
          src: 'https://example.com/found.png',
        }),
      );
      view.rerender(grid());

      expect(
        screen.getByRole('img', { name: 'Floor plan' }).getAttribute('src'),
      ).toBe('https://example.com/found.png');
    });
  });

  /**
   * A view panel whose chart threw keeps the same child runtime when its
   * chart or layout changes (`ChildRuntimes.sync`), so its boundary resets
   * on the child draft's presentation members (#8111), and never on board
   * re-renders or re-runs.
   */
  describe('a view panel whose chart threw (#8111)', () => {
    async function openChartPanel() {
      const store = new MemoryViewStore({ instances: [] });
      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
          testSource({
            aggregate: vi.fn(() =>
              Promise.resolve({
                rows: [
                  { warehouse: 'CN', orders: 12 },
                  { warehouse: 'US', orders: 3 },
                ],
              }),
            ),
          }),
        ),
        store,
        environment: testEnvironment().environment,
      });
      const instance = await store.create(
        {
          definitionId: 'overview',
          title: 'Overview',
          scope: 'personal',
          config: dashboardConfig({
            panels: [
              {
                id: 'chart-panel',
                kind: 'view',
                owned: {
                  definitionId: 'orders',
                  config: analysisConfig({
                    layout: 'chart',
                    chart: {
                      type: 'line',
                      cartesian: {
                        x: 'warehouse',
                        series: [{ metric: 'orders' }],
                      },
                    },
                  }),
                },
                bindings: [],
                layout: { x: 0, y: 0, w: 6, h: 4 },
              },
            ],
          }),
        },
        { requestId: 'r' },
      );
      const runtime = (await engine.open(instance.id)) as DashboardRuntime;
      const hook = renderHook(() => useDashboard(runtime));
      await waitFor(() =>
        expect(
          hook.result.current.panels[0]?.runtime?.getSnapshot().result,
        ).toBeTruthy(),
      );
      const failures: RenderFailure[] = [];
      const grid = () => (
        <ViewSurface>
          <DashboardGrid
            dashboard={hook.result.current}
            onRenderFailure={f => failures.push(f)}
          />
        </ViewSurface>
      );
      const view = render(grid());
      const redraw = () => view.rerender(grid());
      const childId = hook.result.current.panels[0]?.runtime?.id;
      expect(childId).toBeTruthy();
      expect(screen.getByRole('alert').getAttribute('data-boundary')).toBe(
        'panel',
      );
      expect(failures).toHaveLength(1);
      return { runtime, hook, failures, redraw, childId };
    }

    it('draws afresh on the same child runtime when its chart changes, and does not re-throw on re-render or refresh', async () => {
      const { runtime, hook, failures, redraw, childId } =
        await openChartPanel();

      // Re-rendering, moving, renaming or refreshing keeps the fallback without drawing again.
      redraw();
      act(() => runtime.setBuilding(true));
      redraw();
      act(() => runtime.place('chart-panel', { x: 6, y: 0, w: 6, h: 4 }));
      redraw();
      act(() => runtime.renamePanel('chart-panel', 'By warehouse'));
      redraw();
      await act(async () => {
        runtime.refresh();
        await Promise.resolve();
      });
      redraw();
      expect(screen.getByRole('alert')).toBeTruthy();
      expect(failures).toHaveLength(1);

      // Switching the chart keeps the same child runtime and clears the caught failure.
      act(() =>
        runtime.setPresentation('chart-panel', {
          chart: {
            type: 'bar',
            cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
          },
        }),
      );
      redraw();
      expect(hook.result.current.panels[0]?.runtime?.id).toBe(childId);
      expect(screen.queryByRole('alert')).toBeNull();
      expect(
        document
          .querySelector('[data-slot="drawn-chart"]')
          ?.getAttribute('data-chart'),
      ).toBe('bar');
      expect(failures).toHaveLength(1);
    });

    it('draws afresh on the same child runtime when switched from chart to table', async () => {
      const { runtime, hook, failures, redraw, childId } =
        await openChartPanel();

      act(() => runtime.setBuilding(true));
      act(() => runtime.setPresentation('chart-panel', { layout: 'table' }));
      redraw();
      expect(hook.result.current.panels[0]?.runtime?.id).toBe(childId);
      expect(screen.queryByRole('alert')).toBeNull();
      expect(screen.getByRole('table')).toBeTruthy();
      expect(failures).toHaveLength(1);
    });
  });
});
