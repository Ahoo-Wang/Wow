/** Where else a withheld value could be said: titles, clicks, having, issues, source errors. */
import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardViewConfig,
  type DataViewDefinition,
  type FilterTree,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { analysisConfig, dashboardConfig, recordConfig } from '../fixtures.js';
import {
  shownParams,
  withheldPaths,
} from '../../src/view/withheldConditions.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { safeViewTitle, titledByTool } from '../../src/view/withheldTitles.js';
import {
  engineOf,
  openBoard,
  orders,
  PHONE,
  toolsOver,
} from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;
const withheld = () => orders({ sensitivity: pii });
const tree = (...children: unknown[]): FilterTree =>
  ({ op: 'and', children }) as unknown as FilterTree;
const leaf = (field: string, value: unknown) => ({
  field,
  operator: 'eq',
  value,
});
const text = (name: string, more: object = {}) => ({
  name,
  label: name,
  kind: 'string',
  ...more,
});
const panel = (
  id: string,
  wires: Record<string, string>,
  more: object = {},
) => ({
  id,
  kind: 'view',
  ...('owned' in more ? {} : { instanceId: 'system:orders:all' }),
  bindings: Object.entries(wires).map(([panelField, dashboardField]) => ({
    dashboardField,
    panelField,
  })),
  layout: { x: 0, y: Number(id.slice(1)) * 4, w: 6, h: 4 },
  ...more,
});
const board = (panels: unknown[], more: object = {}) =>
  ({
    fields: [text('who', { default: [PHONE] })],
    fixed: tree(),
    panels,
    ...more,
  }) as unknown as Partial<DashboardViewConfig>;
const shows = (answer: unknown) => JSON.stringify(answer).includes(PHONE);

describe('a withheld value', () => {
  it('is not in a filter’s own options once its wire is taken off', async () => {
    const { call } = await openBoard(
      board([panel('p1', { contact: 'who' })], {
        fields: [text('who', { options: [{ value: PHONE, label: 'Alice' }] })],
      }),
    );
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('Alice');
    await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: { op: 'unbind', name: 'who', panelId: 'p1' },
    });
    const seen = JSON.stringify(await call('view_inspect'));
    expect(seen).not.toContain('Alice');
    expect(seen).not.toContain(PHONE);
  });

  it('is withheld by any of two panels stored under one id', async () => {
    const plain: DataViewDefinition = {
      ...orders({}),
      id: 'plain',
      title: 'Plain',
    };
    const { call } = await openBoard(
      board([
        panel('p1', {}, { instanceId: 'system:plain:all' }),
        panel('p1', { contact: 'who' }),
      ]),
      withheld(),
      [plain],
    );
    expect(shows(await call('view_inspect'))).toBe(false);
  });

  it('keeps its last withheld wire when a tool binds the filter to a plain field', async () => {
    const { call } = await openBoard(board([panel('p1', { contact: 'who' })]));
    const edit = await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: {
        op: 'bind',
        name: 'who',
        panelId: 'p1',
        panelField: 'status',
      },
    });
    expect(shows(await call('view_inspect'))).toBe(false);
    expect(edit).toMatchObject({ ok: false, code: 'forbidden' });
  });

  it('is told by no press of a tool on a withheld group, whatever its value', async () => {
    const { runtime, call } = await openBoard(
      board(
        [
          panel(
            'p1',
            { contact: 'who' },
            {
              owned: {
                definitionId: 'orders',
                config: analysisConfig({
                  groups: [{ type: 'terms', field: 'contact', alias: 'c' }],
                } as never),
              },
              click: { kind: 'filter', filter: 'who' },
            },
          ),
        ],
        { fields: [text('who')] },
      ),
    );
    await expect
      .poll(() => runtime.panelRuntime('p1')?.getSnapshot().query.status, {
        timeout: 2_000,
      })
      .toBe('success');
    const press = (c: string) =>
      call('dashboard_control', {
        action: 'cross_filter',
        panelId: 'p1',
        row: { c, count: 1 },
      });
    runtime.crossFilter('p1', { c: PHONE, count: 1 });
    const other = await press('13900000000');
    const same = await press(PHONE);
    expect(other).toEqual(same);
    expect(same).toMatchObject({ ok: false, code: 'forbidden' });
    expect(runtime.getSnapshot().filters.values.who).toEqual([PHONE]);
  });

  it('is told by no press of a tool on a shown group of the panel that set it', async () => {
    const { runtime, call } = await openBoard(
      board(
        [
          panel('p1', { contact: 'who' }),
          panel(
            'p3',
            { warehouse: 'who' },
            {
              owned: {
                definitionId: 'orders',
                config: analysisConfig({
                  groups: [{ type: 'terms', field: 'warehouse', alias: 'w' }],
                } as never),
              },
              click: { kind: 'filter', filter: 'who' },
            },
          ),
        ],
        { fields: [text('who')] },
      ),
    );
    await expect
      .poll(() => runtime.panelRuntime('p3')?.getSnapshot().query.status, {
        timeout: 2_000,
      })
      .toBe('success');
    runtime.crossFilter('p3', { w: 'CN', count: 1 });
    expect(runtime.getSnapshot().filters.from?.who).toBe('p3');
    const press = await call('dashboard_control', {
      action: 'cross_filter',
      panelId: 'p3',
      row: { w: 'CN', count: 1 },
    });
    expect(press).toMatchObject({ ok: false, code: 'forbidden' });
    expect(runtime.getSnapshot().filters.values.who).toEqual(['CN']);
  });

  it('is carried off the board by no press a tool sets up', async () => {
    const { call } = await openBoard(board([panel('p1', { contact: 'who' })]));
    const set = await call('dashboard_control', {
      action: 'update_panel',
      panelId: 'p1',
      panelSpec: {
        click: {
          kind: 'dashboard',
          instanceId: 'b1',
          values: { where: { filter: 'who' } },
        },
      },
    });
    expect(set).toMatchObject({ ok: false, code: 'forbidden' });
  });

  it('is carried into a view by no press a tool sets up on a panel it narrows', async () => {
    const grouped = (more: object = {}) =>
      panel(
        'p2',
        { warehouse: 'who' },
        {
          owned: {
            definitionId: 'orders',
            config: analysisConfig({
              groups: [{ type: 'terms', field: 'warehouse', alias: 'w' }],
            } as never),
          },
          ...more,
        },
      );
    const opens = {
      action: 'update_panel',
      panelId: 'p2',
      panelSpec: { click: { kind: 'view', instanceId: 'system:orders:all' } },
    };
    const held = await openBoard(
      board([panel('p1', { contact: 'who' }), grouped()]),
    );
    expect(await held.call('dashboard_control', opens)).toMatchObject({
      ok: false,
      code: 'forbidden',
    });
    const plain = await openBoard(
      board([panel('p1', { contact: 'who' }), grouped()], {
        fields: [text('who')],
      }),
    );
    expect(await plain.call('dashboard_control', opens)).toMatchObject({
      ok: true,
    });
  });

  it('is not said by a panel’s own title', async () => {
    const { call, runtime } = await openBoard(
      board(
        [
          panel(
            'p1',
            {},
            {
              title: `Orders · ${PHONE}`,
              owned: {
                definitionId: 'orders',
                config: analysisConfig({
                  filter: tree(leaf('contact', PHONE)),
                } as never),
              },
            },
          ),
        ],
        { fields: [] },
      ),
    );
    expect(runtime.getSnapshot().panels[0]!.issues).toEqual([]);
    expect(shows(await call('view_inspect'))).toBe(false);
  });

  it('is not said by the title of a view a tool opens without showing it', async () => {
    const engine = engineOf(withheld());
    const mine = engine.create('orders', {
      title: `Orders · ${PHONE}`,
      audience: 'personal',
      config: recordConfig({}),
    });
    const call = toolsOver(engine, mine);
    await call('view_explore', {
      action: 'open_ad_hoc',
      targetDefinitionId: 'orders',
      adHoc: {
        kind: 'record',
        config: {},
        title: `Orders · ${PHONE}`,
        showInWorkbench: false,
      },
    });
    expect(shows(await call('view_inspect'))).toBe(false);
  });

  it('is not said by a title a tool gave under another caller, or to another view', () => {
    const engine = engineOf(withheld());
    const titled = `Orders · ${PHONE}`;
    const open = () =>
      engine.create('orders', {
        title: titled,
        audience: 'personal',
        config: recordConfig({}),
      });
    titledByTool(engine, titled);
    const first = open();
    expect(safeViewTitle(first, engine)).toBe(titled);
    // The view that took it keeps it; another of that title does not.
    expect(safeViewTitle(open(), engine)).toBe('Orders');
    expect(safeViewTitle(first, engine)).toBe(titled);
    // Given before the caller changed, it says nothing to the next one.
    titledByTool(engine, titled);
    engine.forgetCaller();
    expect(safeViewTitle(open(), engine)).toBe('Orders');
  });

  it('held by no filter of a board leaves the source’s reason as it is', async () => {
    const failing = new Proxy(memorySource([]), {
      get: (target, key) => {
        const member = Reflect.get(target, key);
        return typeof member === 'function'
          ? () => Promise.reject(new Error('no: the reason'))
          : member;
      },
    });
    const definition = withheld();
    const engine = new ViewEngine({
      resources: [
        { definition, source: failing },
        { definition: { id: 'board', kind: 'dashboard', title: 'Board' } },
      ],
      store: new MemoryViewStore({
        instances: [
          {
            id: 'b1',
            definitionId: 'board',
            title: 'Main',
            scope: 'personal',
            revision: '1',
            config: dashboardConfig({
              fields: [text('where', { default: ['CN'] })],
              fixed: tree(),
              panels: [panel('p1', { warehouse: 'where' })],
            } as never),
          },
        ],
      }),
    });
    const runtime = await engine.open('b1');
    const call = toolsOver(engine, runtime as never);
    const answer = await call('field_lookup_values', {
      field: 'where',
      source: 'dashboard_filter',
    }).catch((error: Error) => ({ thrown: error.message }));
    expect(JSON.stringify(answer)).toContain('the reason');
  });

  it('held by a saved view withholds its title, whether or not the title repeats it', async () => {
    const engine = engineOf(withheld());
    const runtime = engine.create('orders', {
      title: 'Q1 2026',
      audience: 'personal',
      config: recordConfig({ filter: tree(leaf('contact', '1')) }),
    });
    await engine.save(runtime);
    const { target } = (await toolsOver(engine, runtime)('view_inspect')) as {
      target: ToolJsonObject;
    };
    expect(target.title).toBe('Orders');
  });

  it.each<[string, object]>([
    ['value', { operator: 'eq', value: REDACTED_VALUE }],
    ['values', { operator: 'in', values: [REDACTED_VALUE] }],
    ['lower', { operator: 'between', lower: REDACTED_VALUE, upper: 9 }],
    ['upper', { operator: 'between', lower: 1, upper: REDACTED_VALUE }],
  ])(
    'given back as the mask in a having’s %s is refused as the mask',
    async (_, operands) => {
      const engine = engineOf(withheld());
      const runtime = engine.create('orders', {
        title: 'Amounts',
        audience: 'personal',
        config: analysisConfig({
          metrics: [
            {
              type: 'count',
              alias: 'theirs',
              filter: tree(leaf('contact', PHONE)),
            },
          ],
        } as never),
      });
      const answer = await toolsOver(engine, runtime)('view_query', {
        analysis: {
          metrics: [{ type: 'count', alias: 'n' }],
          having: { type: 'condition', metric: 'n', ...operands },
        },
      });
      expect(answer).toMatchObject({ code: 'invalid_arguments' });
      expect(JSON.stringify(answer)).toContain('mask');
    },
  );

  it('is in no param of an issue on a having, which keeps its metric and type', () => {
    const config = analysisConfig({
      metrics: [{ type: 'max', field: 'price', alias: 'top' }],
      having: {
        type: 'condition',
        metric: 'top',
        operator: 'gt',
        value: 918273,
      },
    } as never);
    const params = shownParams(
      {
        code: 'x',
        severity: 'error',
        path: ['having', 'value'],
        params: { metric: 'top', type: 'max', value: 918273 },
      } as never,
      config,
      withheldPaths(withheld()),
    );
    expect(params).toEqual({ metric: 'top', type: 'max' });
  });

  it('held by a filter with no wire is shown once a tool binds it to a plain field', async () => {
    const { call } = await openBoard(board([panel('p1', {})]));
    expect(shows(await call('view_inspect'))).toBe(false);
    await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: {
        op: 'bind',
        name: 'who',
        panelId: 'p1',
        panelField: 'warehouse',
      },
    });
    // Nothing says it is withheld before, and the field after shows it.
    expect(shows(await call('view_inspect'))).toBe(true);
  });
});
