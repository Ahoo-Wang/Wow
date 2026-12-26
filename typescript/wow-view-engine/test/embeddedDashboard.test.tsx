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
 * `EmbeddedDashboard` (D22, the embedding half): a board on a business page,
 * split from `EmbeddedView` by resource; its tier — static or interactive,
 * neither of which writes anything (D36); each filter adjustable, locked or
 * hidden, its values the host's address and followed; and the switches —
 * title, panel titles, export, filling the screen.
 */

import { BOARD_INSET } from '../src/ui/dashboard/gridBlocks.js';
import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type DashboardFilters,
  type DashboardPanel,
  type DashboardViewConfig,
  type ViewInstance,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import {
  EmbeddedDashboard,
  zhCN,
  type EmbeddedDashboardProps,
} from '../src/ui/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { mine } from './fixtures/ui.js';
import {
  AggregationDateUnit,
  FilterOperator,
  SearchMode,
} from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

const views: ViewInstance[] = [
  {
    id: 'by-warehouse',
    definitionId: 'orders',
    title: 'By warehouse',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({ layout: 'table' }),
  },
  {
    id: 'list',
    definitionId: 'orders',
    title: 'Order list',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  },
  mine,
];

function panel(
  id: string,
  instanceId: string,
  title: string,
  extra: Partial<DashboardPanel> = {},
  x = 0,
): DashboardPanel {
  return {
    id,
    kind: 'view',
    title,
    instanceId,
    bindings: [
      { dashboardField: 'region', panelField: 'warehouse' },
      { dashboardField: 'status', panelField: 'status' },
    ],
    layout: { x, y: 0, w: 12, h: 4 },
    ...extra,
  } as DashboardPanel;
}

/** Two text filters, a chart that cross-filters the region, and the list. */
function board(): DashboardViewConfig {
  return dashboardConfig({
    fields: [
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'status', label: 'State', kind: 'string' },
    ],
    panels: [
      panel('chart', 'by-warehouse', 'By warehouse', {
        click: { kind: 'filter', filter: 'region' },
      }),
      panel('list', 'list', 'Order list', {}, 12),
    ],
  });
}

function engineOf(
  config: DashboardViewConfig = board(),
  environment?: ReturnType<typeof testEnvironment>['environment'],
  title = 'Operations',
) {
  const store = new MemoryViewStore({
    instances: [
      ...views,
      {
        id: 'board',
        definitionId: 'overview',
        title,
        scope: 'shared',
        revision: '1',
        config,
      },
    ],
  });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource({
        aggregate: vi.fn(() =>
          Promise.resolve({
            rows: [
              { warehouse: 'CN', orders: 2 },
              { warehouse: 'EU', orders: 1 },
            ],
          }),
        ),
      }),
    ),
    store,
    ...(environment ? { environment } : {}),
  });
  return engine;
}

function embed(props: Partial<EmbeddedDashboardProps> = {}) {
  const engine = props.engine ?? engineOf();
  const view = render(
    <EmbeddedDashboard engine={engine} instanceId="board" {...props} />,
  );
  const runtime = () => {
    const found = engine
      .openRuntimes()
      .find(entry => entry instanceof DashboardViewRuntime);
    if (!(found instanceof DashboardViewRuntime))
      throw new Error('no board open');
    return found;
  };
  const rerender = (next: Partial<EmbeddedDashboardProps>) =>
    view.rerender(
      <EmbeddedDashboard
        engine={engine}
        instanceId="board"
        {...props}
        {...next}
      />,
    );
  return { engine, runtime, rerender };
}

/** A row of the chart panel's table, by the warehouse it is. */
async function chartRow(name: string): Promise<HTMLElement> {
  const frame = await screen.findByRole('group', { name: 'By warehouse' });
  return within(frame).findByRole('row', { name: new RegExp(name) });
}

function note(content: string, title = 'Note'): DashboardPanel {
  return {
    id: 'note',
    kind: 'markdown',
    title,
    content,
    layout: { x: 0, y: 0, w: 6, h: 2 },
  } as DashboardPanel;
}

describe('EmbeddedDashboard', () => {
  it('shows a board as its grid of panels', async () => {
    embed({
      engine: engineOf(dashboardConfig({ panels: [note('# Weekly review')] })),
    });

    expect(
      await screen.findByRole('heading', { name: 'Weekly review' }),
    ).toBeDefined();
  });

  /**
   * One panel's error stops that panel and nothing else — the runtime runs
   * the rest — but the embed read it as the board's own and drew an error
   * strip where the whole grid should have been (R3).
   */
  it('draws the grid around a panel that is out', async () => {
    embed({
      engine: engineOf(
        dashboardConfig({
          panels: [
            {
              id: 'private',
              kind: 'view',
              title: 'Mine only',
              instanceId: 'orders-1',
              bindings: [{ dashboardField: 'ghost', panelField: 'status' }],
              layout: { x: 0, y: 0, w: 6, h: 4 },
            },
            { ...note('# Weekly review'), layout: { x: 6, y: 0, w: 6, h: 2 } },
          ],
        }),
      ),
    });

    expect(
      await screen.findByRole('heading', { name: 'Weekly review' }),
    ).toBeDefined();
    const out = document.querySelector('[data-slot="panel-unavailable"]');
    expect(out?.textContent).toContain(
      "The dashboard's filters do not fit this panel",
    );
    expect(screen.queryByRole('alert')).toBeNull();
    // No title of its own, so its panels sit one under the host's `h1`.
    expect(
      screen.getByRole('heading', { level: 2, name: 'Note' }),
    ).toBeDefined();
  });

  /**
   * Every refused press (#10575) shows its sentence visibly on the panel
   * (never hidden behind `sr-only` or a hover) and says it once in the
   * board's live region — never twice.
   */
  describe('a refused press on a panel (#10575)', () => {
    const payments = ordersDefinition({
      id: 'payments',
      source: 'payments',
      fields: [
        { name: 'id', label: 'Payment', kind: 'string', sortable: true },
        { name: 'amount', label: 'Amount', kind: 'number' },
      ],
      analysis: { count: true, fields: [] },
      views: [],
    });

    function refusalEngine(
      click: NonNullable<Extract<DashboardPanel, { kind: 'view' }>['click']>,
    ) {
      const config = board();
      const store = new MemoryViewStore({
        instances: [
          ...views,
          {
            id: 'payments-list',
            definitionId: 'payments',
            title: 'Payments',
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
            config: {
              ...config,
              panels: [
                panel('chart', 'by-warehouse', 'By warehouse', { click }),
              ],
            },
          },
        ],
      });
      return new ViewEngine({
        resources: resourcesOf(
          [ordersDefinition(), payments, overviewDefinition()],
          () =>
            testSource({
              aggregate: vi.fn(() =>
                Promise.resolve({
                  rows: [
                    { warehouse: 'CN', orders: 2 },
                    { warehouse: null, orders: 7 },
                  ],
                }),
              ),
            }),
        ),
        store,
      });
    }

    type RefusalCase = {
      name: string;
      click: NonNullable<Extract<DashboardPanel, { kind: 'view' }>['click']>;
      row: RegExp;
      locked?: boolean;
      en: string;
      zh: string;
    };

    const cases: RefusalCase[] = [
      {
        name: 'scope-not-carried (dashboard)',
        click: { kind: 'dashboard', instanceId: 'board', values: {} },
        row: /CN/,
        locked: true,
        en: 'What a press opens cannot be limited by Region as this board is here, and may show more than the board does; it is not opened.',
        zh: '点击时要打开的内容无法像这块仪表盘这样按 Region 限定，可能看到比仪表盘更多的数据，所以不打开。',
      },
      {
        name: 'scope-not-carried (view)',
        click: { kind: 'view', instanceId: 'payments-list' },
        row: /CN/,
        locked: true,
        en: 'What a press opens cannot be limited by Warehouse as this board is here, and may show more than the board does; it is not opened.',
        zh: '点击时要打开的内容无法像这块仪表盘这样按 Warehouse 限定，可能看到比仪表盘更多的数据，所以不打开。',
      },
      {
        name: 'destination-unavailable',
        click: { kind: 'view', instanceId: 'gone' },
        row: /CN/,
        en: 'The view a press goes to was deleted, or you may not open it.',
        zh: '点击时要去的视图已被删除，或你没有权限打开它。',
      },
      {
        name: 'destination-unsupported',
        click: { kind: 'view', instanceId: 'board' },
        row: /CN/,
        en: 'A view destination is a record or an analysis view; for a dashboard, choose “Dashboard”.',
        zh: '去视图时只能选记录视图或分析视图；要去仪表盘，选「仪表盘」。',
      },
      {
        name: 'url-unsafe',
        click: { kind: 'url', url: '/{{warehouse}}/orders' },
        row: /\b7\b/,
        en: 'The click’s address is not http, https, mailto or inside this application; pressing it opens the follow-up menu.',
        zh: '点击时去的地址不是 http、https、mailto 或本应用内的地址，点一组会打开追问菜单。',
      },
      {
        name: 'no-value (cross-filter)',
        click: { kind: 'filter', filter: 'region' },
        row: /\b7\b/,
        en: 'This group has no value “Region” can take',
        zh: '这一组没有「Region」能用的值',
      },
    ];

    it.each(
      cases.flatMap(entry => [
        {
          ...entry,
          locale: 'en' as const,
          messages: undefined,
          said: entry.en,
        },
        { ...entry, locale: 'zh-CN' as const, messages: zhCN, said: entry.zh },
      ]),
    )(
      'shows $name visibly on the panel and says it once in the live region ($locale)',
      async ({ click, row, locked, locale, messages, said }) => {
        const onNavigate = vi.fn();
        const { runtime } = embed({
          engine: refusalEngine(click),
          interaction: 'interactive',
          ...(locked
            ? {
                filterModes: { filters: { region: 'locked' } },
                pageValues: { values: { region: ['CN'] } },
              }
            : {}),
          onNavigate,
          locale,
          ...(messages ? { messages } : {}),
        });
        const user = userEvent.setup({ pointerEventsCheck: 0 });
        const frame = await screen.findByRole('group', {
          name: 'By warehouse',
        });
        await user.click(await within(frame).findByRole('row', { name: row }));

        const notice = await waitFor(() => {
          const found = frame.querySelector<HTMLElement>(
            '[data-slot="panel-press-refusal"]',
          );
          expect(found).not.toBeNull();
          return found!;
        });
        expect(within(notice).getByText(said)).toBeDefined();
        expect(notice.className).not.toContain('sr-only');
        expect(notice.closest('.fve\\:sr-only')).toBeNull();
        expect(notice.getAttribute('role')).toBeNull();
        expect(notice.getAttribute('aria-live')).toBeNull();

        const live = [
          ...document.querySelectorAll(
            '[role="status"], [role="alert"], [aria-live]',
          ),
        ].filter(entry => entry.textContent?.includes(said));
        expect(live).toHaveLength(1);
        expect(live[0]?.getAttribute('data-slot')).toBe(
          'dashboard-announcement',
        );
        expect(onNavigate).not.toHaveBeenCalled();
        if (click.kind === 'filter') {
          expect(runtime().getSnapshot().filters.values.region).toBeUndefined();
        }
      },
    );

    it('clears the refusal on dismiss (landing focus on the panel) and on the next valid press', async () => {
      const { runtime } = embed({
        engine: refusalEngine({ kind: 'filter', filter: 'region' }),
        interaction: 'interactive',
      });
      const user = userEvent.setup({ pointerEventsCheck: 0 });
      const frame = await screen.findByRole('group', { name: 'By warehouse' });
      await user.click(
        await within(frame).findByRole('row', { name: /\b7\b/ }),
      );
      const notice = await waitFor(() => {
        const found = frame.querySelector<HTMLElement>(
          '[data-slot="panel-press-refusal"]',
        );
        expect(found).not.toBeNull();
        return found!;
      });
      await user.click(within(notice).getByRole('button', { name: 'Dismiss' }));
      await waitFor(() =>
        expect(
          frame.querySelector('[data-slot="panel-press-refusal"]'),
        ).toBeNull(),
      );
      expect(document.activeElement).toBe(frame);

      await user.click(
        await within(frame).findByRole('row', { name: /\b7\b/ }),
      );
      await waitFor(() =>
        expect(
          frame.querySelector('[data-slot="panel-press-refusal"]'),
        ).not.toBeNull(),
      );
      await user.click(await within(frame).findByRole('row', { name: /CN/ }));
      await waitFor(() =>
        expect(
          frame.querySelector('[data-slot="panel-press-refusal"]'),
        ).toBeNull(),
      );
      expect(runtime().getSnapshot().filters.values.region).toEqual(['CN']);
    });
  });

  it('puts the titles where the host outline wants them: the board’s, and its panels one under', async () => {
    const engine = engineOf(dashboardConfig({ panels: [note('# Hello')] }));
    const { rerender } = embed({ engine, headingLevel: 4 });
    expect(
      await screen.findByRole('heading', { level: 4, name: 'Note' }),
    ).toBeDefined();
    // And the note's own `#` one under its panel (U-12).
    expect(
      screen.getByRole('heading', { level: 5, name: 'Hello' }),
    ).toBeDefined();

    rerender({ headingLevel: 2, withTitle: true });
    expect(
      await screen.findByRole('heading', { level: 2, name: 'Operations' }),
    ).toBeDefined();
    expect(
      screen.getByRole('heading', { level: 3, name: 'Note' }),
    ).toBeDefined();
    expect(
      screen.getByRole('heading', { level: 4, name: 'Hello' }),
    ).toBeDefined();
  });

  /**
   * The rows outside the grid stand in line with the panels (2026-09-27
   * review, D59): the grid pads its panels by its gap, and the head and the
   * filter bar stood at the board's edge, the filter chip pinned to the frame.
   */
  it('stands its head and filter bar in line with the panels', async () => {
    embed({ interaction: 'interactive', withTitle: true });
    await screen.findByRole('heading', { name: 'Operations' });
    const inset = `${BOARD_INSET}px`;
    const head = document.querySelector<HTMLElement>(
      '[data-slot="embed-head"]',
    );
    expect(head?.style.paddingInline).toBe(inset);
    const bar = document.querySelector<HTMLElement>(
      '[data-slot="dashboard-filter-row"], [data-slot="dashboard-filter-bar"]',
    );
    expect(bar?.style.paddingInline).toBe(inset);
  });

  it('keeps a panel’s title for a screen reader alone when the host turns titles off', async () => {
    embed({
      engine: engineOf(dashboardConfig({ panels: [note('hello')] })),
      withPanelTitles: false,
    });

    const title = await screen.findByRole('heading', { name: 'Note' });
    expect(title.className).toContain('fve:sr-only');
    const head = title.closest('[data-slot="card-header"]');
    expect(head?.getAttribute('data-untitled')).toBe('true');
    // Nothing else stood in the header, so the row goes with the title
    // (surviving class assertion: `sr-only` is the whole of the contract).
    expect(head?.className).toContain('fve:sr-only');
  });

  it('names a record view as one it cannot show: that is EmbeddedView', async () => {
    render(<EmbeddedDashboard engine={engineOf()} instanceId="orders-1" />);

    // What this page opens is a dashboard (Q34): what it was handed is not.
    expect(
      await screen.findByText(
        'This is not a dashboard (Record view), so this page cannot show it.',
      ),
    ).toBeDefined();
    expect(
      screen.getByText('This dashboard could not be opened'),
    ).toBeDefined();
  });

  it('says a board it cannot open is a dashboard, in the host’s language (Q34)', async () => {
    render(
      <EmbeddedDashboard
        engine={engineOf()}
        instanceId="missing"
        messages={zhCN}
      />,
    );

    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('无法打开这个仪表盘');
    expect(alert.textContent).toContain('这个仪表盘已不存在。');
    expect(alert.textContent).not.toContain('视图');
  });

  /**
   * R2-80: a reader without access lands on a host's page with this board on
   * it. The workbenches' face for a view they cannot open — a lock, the
   * line, a reason that says who can change it — not a red strip whose two
   * lines said the same thing and read as a crash.
   */
  it('meets a board the reader may not open with a lock, not an error', async () => {
    const engine = engineOf();
    vi.spyOn(MemoryViewStore.prototype, 'get').mockRejectedValue(
      new ViewStoreError('FORBIDDEN', 'no', {}),
    );
    render(
      <EmbeddedDashboard engine={engine} instanceId="board" messages={zhCN} />,
    );

    const said = await screen.findByRole('alert');
    expect(said.dataset.slot).toBe('view-unopenable');
    expect(said.dataset.issue).toBe('view.open.failed.forbidden');
    // Not the destructive alert it was: neutral, with nothing to retry.
    expect(said.hasAttribute('data-tone')).toBe(false);
    expect(said.querySelector('[data-slot="alert"]')).toBeNull();
    expect(said.querySelector('[data-slot="view-open-retry"]')).toBeNull();
    expect(said.textContent).toContain('无法打开这个仪表盘');
    // The reason adds to the line rather than repeating it.
    expect(said.textContent).toContain(
      '你没有这个仪表盘的权限，请联系管理员开通。',
    );
    // Surviving class assertion: lucide names its glyph by class, the one
    // witness on the element of which picture is drawn.
    expect(said.querySelector('svg')?.classList.contains('lucide-lock')).toBe(
      true,
    );
  });

  it('answers no press and offers no way off the board in the static tier', async () => {
    const onNavigate = vi.fn();
    const { runtime } = embed({ onNavigate });

    const row = await chartRow('CN');
    expect(row.getAttribute('aria-haspopup')).toBeNull();
    expect(row.hasAttribute('data-pickable')).toBe(false);
    await userEvent.click(row);
    expect(runtime().getSnapshot().filters.values.region).toBeUndefined();
    expect(
      document.querySelector('[data-slot="panel-click-filter"]'),
    ).toBeNull();
    // No 「⋯」 either: nothing on a board being read answers.
    expect(document.querySelector('[data-slot="panel-menu"]')).toBeNull();
    expect(screen.queryByRole('button', { name: /^Edit$/ })).toBeNull();
    expect(onNavigate).not.toHaveBeenCalled();
  });

  /**
   * The tier is the ceiling and the export opts in within it (D36, amending
   * D24 Q24): switched on in the interactive tier, a record panel's 「⋯」
   * holds 导出数据… and so does an analysis panel's (D25 Q28); in the static
   * tier the switch has no effect and no panel has a 「⋯」 at all; switched
   * off (the default), there is no such item in any tier.
   */
  it('offers a panel’s export in the interactive tier where the host switched it on, and never in the static one', async () => {
    const user = userEvent.setup();
    embed({ withExport: true });
    await chartRow('CN');
    expect(document.querySelector('[data-slot="panel-menu"]')).toBeNull();
    cleanup();

    embed({ interaction: 'interactive', withExport: true });
    const menu = await screen.findByRole('button', {
      name: 'Actions for “Order list”',
    });
    await user.click(menu);
    await user.click(
      await screen.findByRole('menuitem', { name: 'Export data…' }),
    );
    const dialog = await screen.findByRole('dialog', { name: 'Export' });
    expect(dialog.textContent).toMatch(
      /File: Order list-\d{4}-\d{2}-\d{2}\.csv/,
    );
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    await user.click(
      screen.getByRole('button', { name: 'Actions for “By warehouse”' }),
    );
    expect(
      within(await screen.findByRole('menu')).getByRole('menuitem', {
        name: 'Export data…',
      }),
    ).toBeDefined();
    cleanup();

    embed({ interaction: 'interactive' });
    await user.click(
      await screen.findByRole('button', { name: 'Actions for “Order list”' }),
    );
    expect(
      within(await screen.findByRole('menu')).queryByRole('menuitem', {
        name: 'Export data…',
      }),
    ).toBeNull();
  });

  it('cross-filters on a press in the interactive tier', async () => {
    const { runtime } = embed({ interaction: 'interactive' });

    await userEvent.click(await chartRow('CN'));
    await waitFor(() =>
      expect(runtime().getSnapshot().filters.values.region).toEqual(['CN']),
    );
    expect(
      document.querySelector('[data-slot="dashboard-filter-from"]'),
    ).not.toBeNull();
  });

  it('draws a locked filter as what it holds, keeps a hidden one off the bar, and lets the reader change neither', async () => {
    const { runtime } = embed({
      interaction: 'interactive',
      filterModes: { filters: { region: 'locked', status: 'hidden' } },
      pageValues: { values: { region: ['CN'], status: ['PENDING'] } },
    });

    const locked = await screen.findByRole('group', {
      name: 'Region (set by this page)',
    });
    expect(locked.getAttribute('data-locked')).toBe('');
    expect(locked.textContent).toContain('CN');
    expect(within(locked).queryByRole('textbox')).toBeNull();
    expect(within(locked).queryByRole('combobox')).toBeNull();
    // The hidden one is not on the bar, and no panel names it either.
    expect(
      document.querySelector(
        '[data-slot="dashboard-filter"][data-filter="status"]',
      ),
    ).toBeNull();
    expect(screen.queryByText(/State/)).toBeNull();
    // Nothing the reader holds, so nothing to clear.
    expect(screen.queryByRole('button', { name: 'Clear' })).toBeNull();

    // A press on the chart would set the locked region: it is set aside,
    // and the press does what it does on a panel with no click — here,
    // without a route, nothing.
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="panel-click-filter"]'),
      ).toBeNull(),
    );
    await userEvent.click(await chartRow('EU'));
    expect(runtime().getSnapshot().filters.values).toEqual({
      region: ['CN'],
      status: ['PENDING'],
    });
    expect(runtime().setFilterValue('status', ['SHIPPED'])[0]?.code).toBe(
      'dashboard.filter.held',
    );
  });

  it('reads a locked time grouping as its unit, and draws a hidden one not at all', async () => {
    const grouped = board();
    grouped.timeGrouping = {
      units: [AggregationDateUnit.DAY, AggregationDateUnit.WEEK],
      default: AggregationDateUnit.DAY,
    };
    const engine = engineOf(grouped);
    const { runtime, rerender } = embed({
      engine,
      interaction: 'interactive',
      filterModes: { grouping: 'locked' },
      pageValues: { values: {}, unit: AggregationDateUnit.WEEK },
    });

    const locked = await screen.findByRole('group', {
      name: 'Time grouping (set by this page)',
    });
    expect(locked.textContent).toContain('By week');
    expect(screen.queryByRole('group', { name: 'Time grouping' })).toBeNull();
    runtime().setGroupingUnit(AggregationDateUnit.DAY);
    expect(runtime().getSnapshot().filters.unit).toBe(AggregationDateUnit.WEEK);
    // The reader's filters are still theirs to clear.
    expect(screen.getByRole('button', { name: 'Clear' })).toBeDefined();

    rerender({ filterModes: { grouping: 'hidden' } });
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="dashboard-grouping"]'),
      ).toBeNull(),
    );
  });

  it('reads a locked filter that holds nothing as any value', async () => {
    embed({ filterModes: { filters: { region: 'locked' } } });

    const locked = await screen.findByRole('group', {
      name: 'Region (set by this page)',
    });
    expect(locked.textContent).toContain('Any');
  });

  it('follows what the page holds as it changes, and never tells the address a held value', async () => {
    const onFiltersChange = vi.fn();
    const { runtime, rerender } = embed({
      filterModes: { filters: { region: 'locked' } },
      pageValues: { values: { region: ['CN'] } },
      defaultFilters: { values: { status: ['SHIPPED'] } },
      onFiltersChange,
    });

    // The reader's filter goes out to the address; the locked one does not.
    await waitFor(() =>
      expect(onFiltersChange).toHaveBeenLastCalledWith({
        values: { status: ['SHIPPED'] },
      }),
    );
    expect(runtime().getSnapshot().filters.values.region).toEqual(['CN']);
    // The same thing said again in a new object changes nothing.
    rerender({ pageValues: { values: { region: ['CN'] } } });
    // Another customer: the locked filter follows the page …
    rerender({ pageValues: { values: { region: ['EU'] } } });
    await waitFor(() =>
      expect(runtime().getSnapshot().filters.values.region).toEqual(['EU']),
    );
    expect(
      (await screen.findByRole('group', { name: 'Region (set by this page)' }))
        .textContent,
    ).toContain('EU');
    // … and the address still hears nothing of it.
    for (const [told] of onFiltersChange.mock.calls as [DashboardFilters][])
      expect(told.values).not.toHaveProperty('region');
  });

  it('ignores an address that names a held filter: the page’s value wins', async () => {
    const onFiltersChange = vi.fn();
    const grouped = board();
    grouped.timeGrouping = {
      units: [AggregationDateUnit.DAY, AggregationDateUnit.WEEK],
      default: AggregationDateUnit.DAY,
    };
    const { runtime } = embed({
      engine: engineOf(grouped),
      filterModes: {
        filters: { region: 'locked', status: 'hidden' },
        grouping: 'locked',
      },
      pageValues: {
        values: { region: ['CN'] },
        unit: AggregationDateUnit.WEEK,
      },
      // A reader who edited the address to another customer, a hidden value
      // and another unit.
      defaultFilters: {
        values: { region: ['EU'], status: ['SHIPPED'] },
        unit: AggregationDateUnit.DAY,
      },
      onFiltersChange,
    });

    await waitFor(() =>
      expect(runtime().getSnapshot().filters).toEqual({
        values: { region: ['CN'] },
        unit: AggregationDateUnit.WEEK,
      }),
    );
    await waitFor(() =>
      expect(onFiltersChange).toHaveBeenLastCalledWith({ values: {} }),
    );
  });

  it('opens the reader’s filters at their defaults when the address names none of them', async () => {
    const withDefault = board();
    withDefault.fields = withDefault.fields.map(field =>
      field.name === 'status' ? { ...field, default: ['PENDING'] } : field,
    );
    const { runtime } = embed({
      engine: engineOf(withDefault),
      filterModes: { filters: { region: 'locked' } },
      pageValues: { values: { region: ['CN'] } },
      defaultFilters: { values: { region: ['EU'] } },
    });

    await waitFor(() =>
      expect(runtime().getSnapshot().filters.values).toEqual({
        region: ['CN'],
        status: ['PENDING'],
      }),
    );
  });

  it('says what the board refuses of the page’s values, as a refused narrowing', async () => {
    embed({
      filterModes: { filters: { ghost: 'locked', region: 'locked' } },
      pageValues: { values: { ghost: ['x'], region: ['CN'] } },
    });

    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain(
      'This page could not narrow this dashboard',
    );
    expect(alert.textContent).toContain('This dashboard has no filter ghost.');
    // What it could take, it took.
    expect(
      (await screen.findByRole('group', { name: 'Region (set by this page)' }))
        .textContent,
    ).toContain('CN');
    // Said once, as the page's: not again over the bar as the link's.
    expect(
      document.querySelector('[data-slot="dashboard-filters-refused"]'),
    ).toBeNull();
  });

  it('opens on what it takes of an address gone partly stale: one stale name or bad value costs only itself', async () => {
    const onFiltersChange = vi.fn();
    const { runtime } = embed({
      // A filter renamed since the address was written, and two values on a
      // filter that takes one — beside a region the board still has.
      defaultFilters: {
        values: { region: ['EU'], gone: ['x'], status: ['A', 'B'] },
      },
      onFiltersChange,
    });

    await waitFor(() =>
      expect(onFiltersChange).toHaveBeenLastCalledWith({
        values: { region: ['EU'] },
      }),
    );
    expect(runtime().getSnapshot().filters.values).toEqual({ region: ['EU'] });
    expect(runtime().refusedFilters.map(found => found.code)).toEqual([
      'dashboard.filter.unknown',
      'dashboard.field.not-multiple',
    ]);
    // And said over the bar, the reader's link being the reader's to fix.
    const notice = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="dashboard-filters-refused"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    expect(notice.textContent).toContain(
      'Some of the filters in the link could not be used',
    );
    expect(notice.textContent).toContain('This dashboard has no filter gone.');
    await userEvent.click(
      within(notice).getByRole('button', { name: 'Dismiss' }),
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="dashboard-filters-refused"]'),
      ).toBeNull(),
    );
  });

  /**
   * The static tier is view only (D36): the reader changes none of the
   * filters — each one the page left editable reads as what it holds, as a
   * locked one does — and there is nothing to clear, group or fill the
   * screen with, whatever the host switched on.
   */
  it('reads every filter as what it holds in the static tier, with no control on the bar', async () => {
    const grouped = board();
    grouped.timeGrouping = {
      units: [AggregationDateUnit.DAY, AggregationDateUnit.WEEK],
      default: AggregationDateUnit.DAY,
    };
    const { runtime } = embed({
      engine: engineOf(grouped),
      defaultFilters: { values: { status: ['SHIPPED'] } },
      expandable: true,
      openInWorkbench: true,
      onNavigate: vi.fn(),
    });

    const status = await screen.findByRole('group', {
      name: 'State (set by this page)',
    });
    expect(status.textContent).toContain('SHIPPED');
    expect(
      screen.getByRole('group', { name: 'Region (set by this page)' })
        .textContent,
    ).toContain('Any');
    expect(
      screen.getByRole('group', { name: 'Time grouping (set by this page)' })
        .textContent,
    ).toContain('By day');
    const bar = document.querySelector<HTMLElement>(
      '[data-slot="dashboard-filter-bar"]',
    )!;
    // Nothing but each reading's lock, whose note a press opens.
    expect(
      within(bar)
        .queryAllByRole('button')
        .map(button => button.dataset.slot),
    ).toEqual([
      'dashboard-filter-locked',
      'dashboard-filter-locked',
      'dashboard-filter-locked',
    ]);
    expect(within(bar).queryAllByRole('textbox')).toEqual([]);
    expect(within(bar).queryAllByRole('combobox')).toEqual([]);
    expect(document.querySelector('[data-slot="view-expand"]')).toBeNull();
    // Nor does a record panel's header sort or resize: nothing on the
    // board changes how it is looked at.
    const list = screen.getByRole('group', { name: 'Order list' });
    await waitFor(() =>
      expect(within(list).getAllByRole('columnheader').length).toBeGreaterThan(
        0,
      ),
    );
    for (const head of within(list).getAllByRole('columnheader'))
      expect(within(head).queryByRole('button')).toBeNull();
    expect(list.querySelector('[data-slot="column-resizer"]')).toBeNull();
    // What the page holds is still its own: the reader's value came in
    // from the address and is in force, never held by the page.
    expect(runtime().getSnapshot().filters.values).toEqual({
      status: ['SHIPPED'],
    });
  });

  /**
   * 「铺满屏幕」 on an interactive embed, where the host asked for it (D36):
   * the embed's own surface fills the screen in place, and Escape puts it
   * back — the workbench's `useViewExpansion`, not the browser's
   * fullscreen.
   */
  it('fills the screen from its first row in the interactive tier, where the host asked', async () => {
    const { rerender } = embed({ interaction: 'interactive' });
    await chartRow('CN');
    expect(document.querySelector('[data-slot="view-expand"]')).toBeNull();

    rerender({ interaction: 'interactive', expandable: true });
    const expand = await screen.findByRole('button', {
      name: 'Fill the screen',
    });
    const surface = expand.closest<HTMLElement>('.fve-root')!;
    await userEvent.click(expand);
    expect(surface.getAttribute('data-view-expanded')).toBe('true');
    expect(expand.getAttribute('aria-expanded')).toBe('true');
    await userEvent.keyboard('{Escape}');
    expect(surface.hasAttribute('data-view-expanded')).toBe(false);
  });

  /**
   * Filling the screen keeps what reading the board needs (D70): the host's
   * title and its caption were drawn outside the embed and are covered, so
   * the board draws its own title — its panels a level under it — and the
   * caption the host handed it under that; on the page, neither.
   */
  it('draws its title and the host’s caption while it fills the screen, and neither on the page', async () => {
    embed({
      interaction: 'interactive',
      expandable: true,
      caption: <span>Read for yesterday</span>,
    });
    await chartRow('CN');
    expect(document.querySelector('[data-slot="embed-head"]')).toBeNull();
    expect(screen.queryByText('Read for yesterday')).toBeNull();
    expect(
      screen.getByRole('heading', { level: 2, name: 'By warehouse' }),
    ).toBeDefined();

    const expand = screen.getByRole('button', { name: 'Fill the screen' });
    await userEvent.click(expand);
    const title = screen.getByRole('heading', { level: 2, name: 'Operations' });
    expect(
      screen.getByRole('heading', { level: 3, name: 'By warehouse' }),
    ).toBeDefined();
    const caption = document.querySelector<HTMLElement>(
      '[data-slot="embed-caption"]',
    )!;
    expect(caption.textContent).toBe('Read for yesterday');
    expect(
      title.compareDocumentPosition(caption) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
    // The button stays where it was pressed, with the keyboard on it.
    expect(
      document
        .querySelector('[data-slot="dashboard-filter-row"]')
        ?.contains(expand),
    ).toBe(true);
    expect(document.activeElement).toBe(expand);

    await userEvent.keyboard('{Escape}');
    expect(document.querySelector('[data-slot="embed-head"]')).toBeNull();
    expect(screen.queryByText('Read for yesterday')).toBeNull();
  });

  /**
   * A board with no title of its own draws no heading while it fills the
   * screen — an empty heading names nothing — and its panels keep their
   * level; the caption goes under a title, so with none it has no place.
   * Nor while it opens: no title yet.
   */
  it('draws no empty heading for a board with no title', async () => {
    embed({
      engine: engineOf(board(), undefined, ''),
      interaction: 'interactive',
      expandable: true,
      withTitle: true,
      caption: 'Read for yesterday',
    });
    expect(document.querySelector('[data-slot="embed-title"]')).toBeNull();
    await chartRow('CN');
    await userEvent.click(
      screen.getByRole('button', { name: 'Fill the screen' }),
    );
    expect(document.querySelector('[data-slot="embed-title"]')).toBeNull();
    for (const heading of screen.getAllByRole('heading'))
      expect(heading.textContent).not.toBe('');
    expect(
      screen.getByRole('heading', { level: 2, name: 'By warehouse' }),
    ).toBeDefined();
    expect(document.querySelector('[data-slot="embed-caption"]')).toBeNull();
    await userEvent.keyboard('{Escape}');
  });

  /** A host that titles the board keeps its title, and still no caption on the page. */
  it('keeps a title the host asked for, and adds only the caption when it fills the screen', async () => {
    embed({
      interaction: 'interactive',
      expandable: true,
      withTitle: true,
      caption: 'Read for yesterday',
    });
    await chartRow('CN');
    expect(screen.getAllByRole('heading', { name: 'Operations' })).toHaveLength(
      1,
    );
    expect(screen.queryByText('Read for yesterday')).toBeNull();
    await userEvent.click(
      screen.getByRole('button', { name: 'Fill the screen' }),
    );
    expect(screen.getAllByRole('heading', { name: 'Operations' })).toHaveLength(
      1,
    );
    expect(screen.getByText('Read for yesterday')).toBeDefined();
    await userEvent.keyboard('{Escape}');
  });

  /**
   * 「铺满屏幕」 never takes a row of its own (D10, the user on 2026-09-25):
   * the first row where the host asked for one, else the end of the filter
   * bar after 「清空」, else the end of the tabs; alone only on a board with
   * nothing else above its panels. The expansion is the board's, so the
   * button changing rows keeps it.
   */
  it('stands its full-screen control in a row the board draws anyway', async () => {
    const control = () =>
      screen.getByRole('button', { name: /Fill the screen|Leave full screen/ });
    const { rerender } = embed({
      interaction: 'interactive',
      expandable: true,
    });
    await chartRow('CN');
    const row = document.querySelector<HTMLElement>(
      '[data-slot="dashboard-filter-row"]',
    )!;
    // After 「清空」, outside the filters' region, on the same row.
    const bar = within(row).getByRole('region', { name: 'Filters' });
    expect(bar.contains(control())).toBe(false);
    expect(row.contains(control())).toBe(true);
    const clear = within(bar).getByRole('button', { name: 'Clear' });
    expect(
      clear.compareDocumentPosition(control()) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
    expect(document.querySelector('[data-slot="embed-head"]')).toBeNull();

    // Filling the screen, then the host asking for the time: the button
    // moves to the first row, and the board stays filling the screen.
    await userEvent.click(control());
    const surface = control().closest<HTMLElement>('.fve-root')!;
    expect(surface.getAttribute('data-view-expanded')).toBe('true');
    rerender({
      interaction: 'interactive',
      expandable: true,
      withRefresh: true,
    });
    await waitFor(() =>
      expect(
        document
          .querySelector('[data-slot="embed-actions"]')
          ?.contains(control()),
      ).toBe(true),
    );
    expect(
      document.querySelector('[data-slot="dashboard-filter-row"]'),
    ).toBeNull();
    expect(surface.getAttribute('data-view-expanded')).toBe('true');
    expect(control().getAttribute('aria-expanded')).toBe('true');
    await userEvent.keyboard('{Escape}');
    expect(surface.hasAttribute('data-view-expanded')).toBe(false);
  });

  it('stands its full-screen control beside the tabs without filters, and alone only above nothing else', async () => {
    const tabbed = dashboardConfig({
      tabs: [
        { id: 'summary', title: 'Summary' },
        { id: 'detail', title: 'Detail' },
      ],
      panels: [{ ...note('# Weekly review'), tab: 'summary' }],
    });
    embed({
      engine: engineOf(tabbed),
      interaction: 'interactive',
      expandable: true,
    });
    await screen.findByRole('heading', { name: 'Weekly review' });
    const tabs = document.querySelector<HTMLElement>(
      '[data-slot="dashboard-tabs"]',
    )!;
    const expand = screen.getByRole('button', { name: 'Fill the screen' });
    expect(tabs.contains(expand)).toBe(true);
    expect(screen.getByRole('tablist').contains(expand)).toBe(false);
    expect(document.querySelector('[data-slot="embed-head"]')).toBeNull();
    expect(
      document.querySelector('[data-slot="dashboard-filter-bar"]'),
    ).toBeNull();
    cleanup();

    embed({
      engine: engineOf(dashboardConfig({ panels: [note('# Weekly review')] })),
      interaction: 'interactive',
      expandable: true,
    });
    await screen.findByRole('heading', { name: 'Weekly review' });
    expect(
      document
        .querySelector('[data-slot="dashboard-board-controls"]')
        ?.contains(screen.getByRole('button', { name: 'Fill the screen' })),
    ).toBe(true);
  });

  /**
   * A board-level search (D36, item 4 of the embed batch): a filter of the
   * `search` kind, wired to each detail panel's search field, runs the
   * reader's words as Wow's `SEARCH` over the fields the definition names —
   * and reaches only the panels wired to it.
   */
  it('searches the detail panel through a board filter of the search kind', async () => {
    const orders = ordersDefinition();
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          {
            ...orders,
            fields: [
              ...orders.fields,
              {
                name: 'q',
                label: 'Search',
                kind: 'search',
                searchFields: ['id', 'status'],
              },
            ],
          },
          overviewDefinition(),
        ],
        () => source,
      ),
      store: new MemoryViewStore({
        instances: [
          ...views,
          {
            id: 'board',
            definitionId: 'overview',
            title: 'Operations',
            scope: 'shared',
            revision: '1',
            config: dashboardConfig({
              fields: [{ name: 'q', label: 'Find', kind: 'search' }],
              panels: [
                panel('list', 'list', 'Order list', {
                  bindings: [{ dashboardField: 'q', panelField: 'q' }],
                }),
              ],
            }),
          },
        ],
      }),
    });
    embed({ engine, interaction: 'interactive' });

    const find = await screen.findByRole('group', { name: 'Find' });
    // Empty, it invites a search rather than saying 「未设置」.
    expect(within(find).getByRole('textbox').getAttribute('placeholder')).toBe(
      'Search…',
    );
    await userEvent.type(within(find).getByRole('textbox'), 'SO-1');
    await waitFor(() =>
      expect(vi.mocked(source.paged).mock.lastCall?.[0].filter).toEqual({
        op: FilterOperator.SEARCH,
        query: 'SO-1',
        mode: SearchMode.TERMS,
        fields: ['id', 'status'],
      }),
    );
  });

  /**
   * Embeds never write (D36): no 「编辑」, no save, no 另存为 in either tier,
   * even for a reader who may save the board — building a board is
   * `DashboardWorkbench`'s.
   */
  it('offers no building, save or save-as in either tier, whoever reads it', async () => {
    const { rerender } = embed({ withTitle: true, withExport: true });
    await chartRow('CN');
    const none = () => {
      for (const name of [/^Edit$/, /^Save$/, /^Save as/])
        expect(screen.queryByRole('button', { name })).toBeNull();
      expect(document.querySelector('[data-slot="dashboard-edit"]')).toBeNull();
      expect(document.querySelector('[data-slot="edit-bar"]')).toBeNull();
    };
    none();

    rerender({ withTitle: true, withExport: true, interaction: 'interactive' });
    await chartRow('CN');
    none();
    // The panel menu holds what reads, never what builds.
    await userEvent.click(
      screen.getByRole('button', { name: 'Actions for “Order list”' }),
    );
    expect(
      within(await screen.findByRole('menu'))
        .getAllByRole('menuitem')
        .map(item => item.textContent),
    ).toEqual(['Refresh this panel', 'Export data…']);
  });

  /**
   * The old console home had a refresh button and 「更新于 HH:mm」 (batch 6):
   * an embedded board says when its numbers were read, where the host
   * asked, and the interactive tier refreshes it with the workbench's own
   * button — no interval menu, nothing written (D36).
   */
  it('says when its panels were read and refreshes them, where the host asked', async () => {
    const clock = testEnvironment();
    const engine = engineOf(board(), clock.environment);
    const saves = vi.spyOn(engine.store, 'save');
    const { rerender } = embed({ engine, interaction: 'interactive' });
    await chartRow('CN');
    // Not asked: no row of chrome (D10).
    expect(document.querySelector('[data-slot="embed-read-at"]')).toBeNull();
    expect(document.querySelector('[data-slot="refresh-now"]')).toBeNull();

    rerender({ engine, interaction: 'interactive', withRefresh: true });
    const readAt = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="embed-read-at"]',
      );
      expect(found?.textContent).toMatch(/^Read at .*10:30/);
      return found!;
    });
    expect(readAt.getAttribute('dateTime')).toBe('2026-09-16T10:30:00.000Z');
    // The workbench's button, without the interval menu.
    expect(document.querySelector('[data-slot="refresh-interval"]')).toBeNull();

    clock.advance(5 * 60_000);
    await userEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/10:35/),
    );
    expect(saves).not.toHaveBeenCalled();

    // A board left open overnight says which day it was read.
    clock.advance(24 * 60 * 60_000);
    rerender({
      engine,
      interaction: 'interactive',
      withRefresh: true,
      withTitle: true,
    });
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/Sep 16, 2026.*10:35|2026.*10:35/),
    );
  });

  it('reads the time alone in the static tier, with no control', async () => {
    const clock = testEnvironment();
    embed({
      engine: engineOf(board(), clock.environment),
      withRefresh: true,
    });
    await chartRow('CN');
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/^Read at .*10:30/),
    );
    expect(document.querySelector('[data-slot="refresh-now"]')).toBeNull();
  });

  it('labels the read timestamp truthfully in Chinese as well', async () => {
    const clock = testEnvironment();
    embed({
      engine: engineOf(board(), clock.environment),
      withRefresh: true,
      locale: 'zh-CN',
      messages: zhCN,
    });
    await chartRow('CN');
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/^读取于 .*10:30/),
    );
  });
});
