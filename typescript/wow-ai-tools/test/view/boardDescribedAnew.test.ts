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
 * A board that stays open while its source describes itself anew. It names the
 * fields of its panels as they were when it read them, so once one has another
 * name or mark the tools neither read nor change it until it is opened again.
 */

import {
  AggregationGroupType,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnyViewRuntime,
  type DashboardField,
  type DashboardRuntime,
  type DashboardViewConfig,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { definitionInForce } from '@ahoo-wang/wow-view-engine/spi';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  projectDashboardView,
  type SurfaceToolBinding,
} from '../../src/view/index.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  nextTask,
  ordersDefinition,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from '../fixtures/descriptor.js';

const pii = { level: 'pii', comparable: true } as const;
const marked = { sensitivity: { ...pii, aggregatable: true } };
const aliases = ['buyer'];
/** How a source may describe the buyer; `late`: not before the board opens. */
const BUYER = {
  plain: describedField('buyer'),
  marked: describedField('buyer', marked),
  renamed: describedField('customer', { aliases }),
  both: describedField('customer', { ...marked, aliases }),
  again: describedField('client', { aliases }),
  againBoth: describedField('client', { ...marked, aliases }),
  display: describedField('buyer', {
    sensitivity: { level: 'display', comparable: true },
  }),
  secret: describedField('buyer', {
    sensitivity: { level: 'secret', comparable: true },
  }),
};
type Described = keyof typeof BUYER;
type First = Described | 'late';

/** Orders, of whose fields the definition marks the card alone. */
function orders(more: Partial<DataViewDefinition> = {}): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: [
      ...base.fields,
      { name: 'card', label: 'Card', kind: 'enum', sensitivity: pii },
      {
        name: 'buyer',
        label: 'Buyer',
        kind: 'enum',
        options: [{ value: 'A', label: 'Ada' }],
      },
    ],
    analysis: {
      ...base.analysis!,
      fields: [
        ...base.analysis!.fields,
        { field: 'buyer', groups: [AggregationGroupType.TERMS], functions: [] },
      ],
    },
    ...more,
  });
}

/** Version `version` of a source, which lists its fields in another order each time. */
function described(
  version: number,
  buyer: FieldDescriptor,
  more: Partial<QueryModelDescriptor> = {},
) {
  const said = ordersDescriptor({ version: String(version), ...more });
  const fields = [...said.fields, describedField('card'), buyer];
  return read({ ...said, fields: version % 2 ? fields : fields.reverse() });
}

/** A row's `warehouse`, as the fixture's rows have it, is the buyer's here. */
const byBuyer = analysisConfig({
  groups: [
    { alias: 'warehouse', field: 'buyer', type: AggregationGroupType.TERMS },
  ],
});
const PANELS = {
  'it refers to': { instanceId: 'system:orders:all' },
  'it owns': { owned: { definitionId: 'orders', config: byBuyer } },
};
type Panel = keyof typeof PANELS;

const boardOf = (panel: Panel, tab: string) =>
  dashboardConfig({
    fields: [{ name: 'who', label: 'Who', kind: 'enum' }] as DashboardField[],
    tabs: [
      { id: 'first', title: 'First' },
      { id: 'second', title: 'Second' },
    ],
    panels: [
      {
        id: 'p0',
        kind: 'view',
        title: 'Those of Ada',
        ...PANELS[panel],
        tab,
        bindings: [{ dashboardField: 'who', panelField: 'buyer' }],
        layout: { x: 0, y: 0, w: 6, h: 4 },
      },
    ] as DashboardViewConfig['panels'],
  });

/** A board open over orders with one panel, its filter `who` holding Ada. */
async function opened(
  panel: Panel = 'it refers to',
  first: First = 'plain',
  tab = 'first',
) {
  const { environment, advance } = testEnvironment();
  const late = deferred<ReturnType<typeof described>>();
  let version = 1;
  let now = first === 'late' ? null : described(1, BUYER[first]);
  const source = testSource({
    describe: () => (now ? Promise.resolve(now) : late.promise),
  });
  const engine = new ViewEngine({
    environment,
    resources: [
      { definition: orders(), source },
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
          config: boardOf(panel, tab),
        },
      ],
    }),
  });
  const onExportCsv = vi.fn(() => true);
  const registry = createViewToolRegistry();
  const tools = createViewEngineTools({
    registry,
    profile: 'full',
    onExportCsv,
    viewManagePolicy: { enabled: true },
  });
  const ctx = { signal: new AbortController().signal, callId: 'c1' };
  const tool = (name: string) => tools.find(each => each.name === name)!;
  const call = async (name: string, args: ToolJsonObject = {}) =>
    (await tool(name).execute(args, ctx)) as ToolJsonObject;
  /** Opens the board, or a view, in place of what the tools see. */
  const open = async (id = 'b1') => {
    let runtime: AnyViewRuntime | undefined;
    void engine.open(id).then(found => (runtime = found));
    // An opening waits only so long for a source to describe itself.
    for (await nextTask(); !runtime; await nextTask()) advance(10_000);
    if (runtime.kind === 'dashboard') {
      runtime.setBuilding(true);
      runtime.holdFilters({ values: { who: ['A'] } });
    }
    registry.registerSurface({
      kind: runtime.kind,
      targetId: 'it',
      surfaceRole: 'workbench',
      engine,
      runtime,
      editable: true,
      openPanelInWorkbench: () => true,
    } as SurfaceToolBinding);
    return runtime;
  };
  const board = (await open()) as DashboardRuntime;
  return {
    board,
    engine,
    onExportCsv,
    call,
    ctx,
    open,
    tool,
    /** The source describes itself anew. */
    describeAs: async (
      buyer: Described,
      more?: Partial<QueryModelDescriptor>,
    ) => {
      version += 1;
      now = described(version, BUYER[buyer], more);
      late.resolve(now);
      advance(5 * 60 * 1000);
      board.refresh();
      await engine.open('system:orders:all');
      await expect
        .poll(() => definitionInForce(engine, 'orders'))
        .toMatchObject({ narrowing: { version: String(version) } });
    },
  };
}

/** Calls that read the board, and then such as change it. */
const CALLS: readonly [string, ToolJsonObject][] = [
  ['dashboard_control', { action: 'show_tab', tabId: 'second' }],
  ['dashboard_control', { action: 'show_tab', tabId: 'first' }],
  ['view_inspect', { include: ['panels', 'schema', 'data', 'views'] }],
  ['view_inspect', { panelId: 'p0' }],
  ['field_lookup_values', { source: 'dashboard_filter', field: 'who' }],
  ['field_lookup_values', { panelId: 'p0', field: 'warehouse' }],
  ['view_explore', { action: 'export_csv', panelId: 'p0' }],
  [
    'view_explore',
    { action: 'drill_records', panelId: 'p0', row: { warehouse: 'CN' } },
  ],
  [
    'view_explore',
    {
      action: 'open_ad_hoc',
      targetDefinitionId: 'orders',
      adHoc: { kind: 'record', config: {}, showInWorkbench: false },
    },
  ],
  ['dashboard_control', { action: 'open_panel', panelId: 'p0' }],
  [
    'dashboard_control',
    { action: 'set_filter', filterName: 'who', filterValue: ['A'] },
  ],
  ['dashboard_control', { action: 'clear_filters' }],
  [
    'dashboard_control',
    {
      action: 'manage_filter',
      filterSpec: {
        op: 'bind',
        name: 'who',
        panelId: 'p0',
        panelField: 'warehouse',
      },
    },
  ],
  ['dashboard_control', { action: 'duplicate_panel', panelId: 'p0' }],
  ['dashboard_control', { action: 'remove_panel', panelId: 'p0' }],
];

type Opened = Awaited<ReturnType<typeof opened>>;

/** What each of `CALLS` answers, but for the number of a view. */
async function answers({ call }: Opened) {
  const said: ToolJsonObject[] = [];
  for (const [name, args] of CALLS) said.push(await call(name, args));
  return JSON.parse(
    JSON.stringify(said).replace(/runtime-\d+/g, 'runtime'),
  ) as ToolJsonObject[];
}

/** What the tools say of the filter and of its panel, on tab `tabId`. */
async function said({ call }: Opened, tabId = 'first') {
  await call('dashboard_control', { action: 'show_tab', tabId });
  const seen = await call('view_inspect', { include: ['panels'] });
  const [filter] = seen.filters as readonly ToolJsonObject[];
  const [{ title }] = seen.panels as readonly ToolJsonObject[];
  return { value: filter.value, title };
}
const SHOWN = { value: ['A'], title: 'Those of Ada' };
const WITHHELD = { value: REDACTED_VALUE, title: 'Orders' };
const saidAs = (is: Described) =>
  BUYER[is].sensitivity === undefined ? SHOWN : WITHHELD;

const REFUSED = {
  ok: false,
  code: 'conflict',
  message:
    'The data of this dashboard has described itself anew since it was opened: it has to be opened again before anything of it is read or changed.',
  definitionId: 'board',
  instanceId: 'b1',
};

const places = (Object.keys(PANELS) as Panel[]).flatMap(panel =>
  ['first', 'second'].map(tab => [panel, tab] as const),
);

describe.each(places)(
  'a board with a panel %s, on its %s tab',
  (panel, tab) => {
    it.each<[First, ...Described[]]>([
      ['plain', 'marked'],
      ['plain', 'renamed'],
      ['plain', 'both'],
      ['plain', 'renamed', 'againBoth'],
      ['marked', 'plain'],
      ['renamed', 'plain'],
      ['renamed', 'marked'],
      ['renamed', 'again'],
      ['both', 'marked'],
      ['both', 'againBoth'],
      ['late', 'marked'],
      ['late', 'renamed'],
    ])(
      'has to be opened again where its field was %s and is %s now',
      async (was, ...then) => {
        const one = await opened(panel, was, tab);
        const before = one.board.getSnapshot();
        for (const next of then) await one.describeAs(next);
        const told = await answers(one);
        expect(told).toEqual(told.map(() => expect.objectContaining(REFUSED)));
        expect(JSON.stringify(told)).not.toMatch(/Ada|"A"|CN/);
        const { draft, filters, history } = one.board.getSnapshot();
        expect({ draft, filters, history }).toEqual({
          draft: before.draft,
          filters: before.filters,
          history: before.history,
        });

        // Opened again it is as one the page opens for the first time.
        const is = then[then.length - 1];
        one.engine.close(one.board);
        await one.open();
        expect(await said(one, tab)).toEqual(saidAs(is));
        expect(await answers(one)).toEqual(
          await answers(await opened(panel, is, tab)),
        );
      },
    );

    it.each<[First, Described]>([
      ['plain', 'plain'],
      ['marked', 'marked'],
      ['renamed', 'renamed'],
      ['both', 'both'],
      ['late', 'plain'],
    ])('is read on where its field was %s and stays %s', async (was, is) => {
      const one = await opened(panel, was, tab);
      await one.describeAs(is);
      expect(await said(one, tab)).toEqual(saidAs(is));
      expect(await answers(one)).toEqual(
        await answers(await opened(panel, is, tab)),
      );
    });
  },
);

describe('a board whose source takes back what it described anew', () => {
  it.each<[Described, Described]>([
    ['plain', 'marked'],
    ['both', 'plain'],
  ])('is read on where its field was %s, then %s', async (was, then) => {
    const one = await opened('it owns', was);
    await one.describeAs(then);
    await one.describeAs(was);
    expect(await answers(one)).toEqual(
      await answers(await opened('it owns', was)),
    );
  });

  it.each(['first', 'second'])(
    'has to be opened again only where a panel took the other name, on the %s tab',
    async tab => {
      const one = await opened('it owns', 'plain', tab);
      await one.describeAs('renamed');
      await one.describeAs('plain');
      const { code = 'ok' } = await one.call('view_inspect');
      expect(code).toBe(tab === 'first' ? 'conflict' : 'ok');
    },
  );
});

describe('a board whose source, its fields named as they were, now says', () => {
  const { fields, limits } = ordersDescriptor();
  const phone = describedField('place.phone', marked);
  const masks = (more: object) => ({ access: { scoped: true, ...more } });
  const as = (name: string, at: number) =>
    describedField(name, { aliases: [fields[at].path] });
  it.each<[string, Described, Described, object, object]>([
    ['its buyer is sensitive, and shown', 'plain', 'display', {}, REFUSED],
    ['its buyer is withheld as another is', 'marked', 'secret', {}, REFUSED],
    [
      'its buyer is masked besides',
      'display',
      'display',
      masks({ maskedColumns: ['buyer'] }),
      REFUSED,
    ],
    [
      'one the definition does not name is masked',
      'plain',
      'plain',
      masks({ maskedColumns: ['place.phone'] }),
      REFUSED,
    ],
    [
      'a joined one is masked',
      'plain',
      'plain',
      masks({ joinMasks: [{ join: 'buyers', columns: ['place.phone'] }] }),
      REFUSED,
    ],
    [
      'it withholds one the definition does not name',
      'plain',
      'plain',
      { fields: [...fields, phone] },
      REFUSED,
    ],
    [
      'neither of them anything, but of its pages',
      'plain',
      'plain',
      { limits: { ...limits, maxPageSize: 50 } },
      { ok: true },
    ],
  ])('%s', async (_what, was, is, more, expected) => {
    const { call, describeAs } = await opened('it refers to', was);
    await describeAs(is, more);
    expect(await call('view_inspect')).toMatchObject(expected);
  });

  it('two of them by the name the other had', async () => {
    const { call, describeAs, open } = await opened();
    const rest = fields.filter(({ path }) => !/warehouse|status/.test(path));
    const [one, other] = ['warehouse', 'status'].map(name =>
      fields.findIndex(({ path }) => path === name),
    );
    await describeAs('plain', {
      fields: [...rest, as('a', one), as('b', other)],
    });
    await open();
    expect(await call('view_inspect')).toMatchObject({ ok: true });
    await describeAs('plain', {
      fields: [...rest, as('b', one), as('a', other)],
    });
    expect(await call('view_inspect')).toMatchObject(REFUSED);
  });
});

describe('what is written of a board described anew', () => {
  const confirmed = async (
    { ctx, tool }: Opened,
    name: string,
    args: ToolJsonObject,
  ) => {
    const { precheck, confirmation, execute } = tool(name);
    await confirmation!(args, ctx);
    return {
      allowed: async () => await precheck!(args),
      execute: () => execute(args, { ...ctx, confirmedAt: Date.now() }),
    };
  };

  it('is no export the user confirmed before', async () => {
    const one = await opened();
    const args = { panelId: 'p0' };
    const { allowed, execute } = await confirmed(one, 'view_export', args);
    expect(await allowed()).toEqual({ allowed: true });
    await one.describeAs('marked');
    expect(await allowed()).toEqual({
      allowed: false,
      reason: REFUSED.message,
    });
    expect(await execute()).toMatchObject(REFUSED);
    expect(one.onExportCsv).not.toHaveBeenCalled();
  });

  it.each<ToolJsonObject>([
    { action: 'save' },
    { action: 'save_as', title: 'Copy' },
    { action: 'duplicate', panelId: 'p0', title: 'Copy' },
    { action: 'save_owned_view', panelId: 'p0', title: 'Copy' },
    {
      action: 'add_to_dashboard',
      dashboardId: 'b1',
      instanceId: 'system:orders:all',
    },
  ])('is not $action', async args => {
    const one = await opened('it owns');
    const before = await one.engine.store.list('board');
    const { execute } = await confirmed(one, 'view_manage', args);
    await one.describeAs('renamed');
    const { code, message } = REFUSED;
    expect(await execute()).toMatchObject({ code, message });
    expect(await one.engine.store.list('board')).toEqual(before);
  });

  it('is its name', async () => {
    const one = await opened();
    await one.describeAs('renamed');
    const args = { action: 'rename', instanceId: 'b1', title: 'Other' };
    const { execute } = await confirmed(one, 'view_manage', args);
    expect(await execute()).toMatchObject({ ok: true, title: 'Other' });
  });
});

it('is projected with no value of a filter', async () => {
  const { board, describeAs, engine } = await opened();
  expect(projectDashboardView(board, engine).filterValues).toEqual({
    who: ['A'],
  });
  await describeAs('renamed');
  const projected = projectDashboardView(board, engine);
  expect(projected.filterValues).toEqual({ who: REDACTED_VALUE });
  const reason =
    'is on a dashboard whose data has described itself anew since it was opened';
  expect(projected.filters).toMatchObject([
    { value: REDACTED_VALUE, withheldReason: reason, hiddenReason: reason },
  ]);
});

it('asks nothing of a view that is no board, which follows at once', async () => {
  const one = await opened('it refers to', 'renamed');
  await one.open('system:orders:all');
  const fields = async () =>
    JSON.stringify(await one.call('view_inspect', { include: ['schema'] }));
  expect(await fields()).toContain('"customer"');
  await one.describeAs('again');
  expect(await fields()).toContain('"client"');
});

describe('a board whose data is registered anew', () => {
  const without = (name: string) =>
    orders({ fields: orders().fields.filter(field => field.name !== name) });
  it.each<[string, Described, DataViewDefinition, object]>([
    [
      'as it was, and its source marks nothing',
      'plain',
      orders(),
      { ok: true },
    ],
    [
      'as it was, and what its source marks is not read',
      'marked',
      orders(),
      REFUSED,
    ],
    ['without its field', 'plain', without('buyer'), REFUSED],
    [
      'with another field',
      'plain',
      orders({
        fields: [
          ...orders().fields,
          { name: 'note', label: 'Note', kind: 'string' },
        ],
      }),
      { ok: true },
    ],
    [
      'with another field it withholds',
      'plain',
      orders({
        fields: [
          ...orders().fields,
          { name: 'phone', label: 'Phone', kind: 'string', sensitivity: pii },
        ],
      }),
      REFUSED,
    ],
  ])('%s', async (_how, was, definition, expected) => {
    const { call, engine } = await opened('it refers to', was);
    engine.register({ definition, source: testSource() });
    expect(await call('view_inspect')).toMatchObject(expected);
  });

  it('is read on once its data is no longer registered', async () => {
    const { call, engine } = await opened();
    engine.unregister('orders');
    expect(await call('view_inspect')).toMatchObject({
      ok: true,
      filters: [{ value: ['A'] }],
    });
  });
});
