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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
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
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FilterTree,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import type { RuntimeEnvironment, ViewRuntime } from '../src/runtime/index.js';
import { useAnalysisEditor, useFilterEditor } from '../src/react/index.js';
import { useAutoRefresh } from '../src/react/useAutoRefresh.js';
import {
  openCondition,
  settleOpenConditions,
} from '../src/react/openConditions.js';
import { DataWorkbench, formatMessage } from '../src/ui/index.js';
import {
  NewAnalysisDialog,
  type NewAnalysis,
} from '../src/ui/dashboard/NewAnalysisDialog.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  analysisConfig,
  ordersDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import { openTray } from './fixtures/workbench.js';

afterEach(cleanup);

/**
 * A condition block opened over an optional tree — a metric's own, an
 * expansion level's gate — and the moment its emptiness becomes true
 * (#7918). Opening writes nothing; a tree that names nothing is held by the
 * block, not the draft; every press that runs the draft or stores it
 * settles an open block first, so an empty one is refused rather than run
 * or stored as "every record"; auto-run is not a press.
 *
 * The metric's opening and Apply rows are `test/metricCondition.test.tsx`;
 * the gate's card is `test/elementsSlot.test.tsx`.
 */

const EMPTY: FilterTree = { op: 'and', children: [] };

const metrics: AnalysisViewConfig['metrics'] = [
  { alias: 'orders', type: AggregationMetricType.COUNT },
  {
    alias: 'amount',
    type: AggregationMetricType.NUMERIC,
    function: AggregationFunction.SUM,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
];

function instance(
  id: string,
  config: Partial<AnalysisViewConfig> = {},
): ViewInstance {
  return {
    id,
    definitionId: 'orders',
    title: id,
    scope: 'personal',
    revision: '1',
    config: analysisConfig({ metrics, ...config }),
  };
}

/** Orders holding items holding batches: a declared two-level chain. */
function chainedDefinition(): DataViewDefinition {
  return ordersDefinition({
    recordNoun: 'Orders',
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'amount', label: 'Amount', kind: 'number' },
      {
        name: 'status',
        label: 'Status',
        kind: 'enum',
        options: [
          { value: 'PAID', label: 'Paid' },
          { value: 'PENDING', label: 'Pending' },
        ],
      },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          { name: 'qty', label: 'Qty', kind: 'number' },
        ],
      },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
      ],
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
          ],
        },
      ],
    },
  });
}

interface Opened {
  engine: ViewEngine;
  store: MemoryViewStore;
  source: ViewSource;
  rerender(instanceId: string): void;
}

/** A saved analysis view on screen, its tray opened. */
async function open(
  config: Partial<AnalysisViewConfig> = {},
  others: ViewInstance[] = [],
  environment?: RuntimeEnvironment,
): Promise<Opened> {
  const source = testSource();
  const store = new MemoryViewStore({
    instances: [instance('orders-1', config), ...others],
  });
  const engine = new ViewEngine({
    resources: resourcesOf([chainedDefinition()], () => source),
    store,
    ...(environment ? { environment } : {}),
  });
  const workbench = (instanceId: string) => (
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId={instanceId}
      viewKinds={['analysis']}
    />
  );
  const { rerender } = render(workbench('orders-1'));
  await openTray();
  return {
    engine,
    store,
    source,
    rerender: id => rerender(workbench(id)),
  };
}

const runtimeOf = (engine: ViewEngine) =>
  engine.openRuntimes()[0] as ViewRuntime<AnalysisViewConfig>;

/** The config being edited. */
const draft = (engine: ViewEngine) => runtimeOf(engine).getSnapshot().draft;

const codes = (engine: ViewEngine) =>
  runtimeOf(engine)
    .getSnapshot()
    .issues.map(issue => issue.code);

const asked = (source: ViewSource) =>
  vi.mocked(source.aggregate).mock.calls.length;

const label = (
  key: keyof typeof defaultMessages,
  params: Record<string, string> = {},
) => formatMessage(defaultMessages, key, params);

const AMOUNT = formatMessage(defaultMessages, 'label.summary.of', {
  field: 'Amount',
  fn: defaultMessages[`label.summary.fn.${AggregationFunction.SUM}`],
});

const block = () =>
  document.querySelector<HTMLElement>('[data-slot="card-conditions"]');

/** The groups the open block draws, its own root among them. */
const groupsDrawn = () =>
  block()!.querySelectorAll('[data-slot="filter-group"]').length;

const funnel = () =>
  screen.getByRole('button', {
    name: label('label.analysis.condition-of', { name: AMOUNT }),
  });

const gate = () =>
  screen.getByRole('button', {
    name: label('label.analysis.element-condition-of', { name: 'Items' }),
  });

function applyButton(): HTMLElement {
  return within(
    document.querySelector<HTMLElement>('[data-slot="analysis-tray-actions"]')!,
  ).getByRole('button', { name: defaultMessages['label.filter.apply'] });
}

const close = () =>
  fireEvent.click(
    within(block()!).getByRole('button', {
      name: label('label.analysis.condition-close'),
    }),
  );

async function expandItems(): Promise<void> {
  fireEvent.click(
    screen.getByRole('button', {
      name: label('label.analysis.expand-into', { name: 'Items' }),
    }),
  );
  await waitFor(() =>
    expect(
      document.querySelectorAll('[data-slot="element-card"]'),
    ).toHaveLength(1),
  );
}

/** Adds a group of no conditions through the open block's own ▾. */
async function addEmptyGroup(): Promise<void> {
  fireEvent.click(
    within(block()!).getAllByRole('button', {
      name: defaultMessages['label.filter.add-group'],
    })[0]!,
  );
  const menu = await screen.findByRole('menu');
  fireEvent.click(
    within(menu).getByRole('menuitem', { name: 'OR Any condition' }),
  );
  await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());
}

/** Ticks one field in the open block's picker; that adds its condition. */
async function addCondition(scope: string, field: string): Promise<void> {
  fireEvent.click(
    within(block()!).getAllByRole('button', {
      name: `${scope} ${defaultMessages['label.filter.add-condition']}`,
    })[0]!,
  );
  const picker = await screen.findByRole('dialog', {
    name: defaultMessages['label.filter.pick-fields'],
  });
  fireEvent.click(within(picker).getByRole('checkbox', { name: field }));
  fireEvent.click(
    within(picker).getByRole('button', {
      name: defaultMessages['label.filter.pick-done'],
    }),
  );
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
}

/** An edit of the draft that is not a condition, so there is a save to make. */
const editLimit = (engine: ViewEngine) =>
  act(() => runtimeOf(engine).edit({ limit: 50 }));

/** ⌘S, from anywhere on the surface. */
const pressSave = () =>
  fireEvent.keyDown(
    document.querySelector<HTMLElement>('[data-slot="view-surface"]')!,
    { key: 's', metaKey: true },
  );

async function stored(store: MemoryViewStore, id = 'orders-1') {
  return await store.get(id);
}

describe('an expansion level’s gate (#7918)', () => {
  it('opens without writing a gate, and without refusing the draft', async () => {
    const { engine } = await open();
    await expandItems();

    fireEvent.click(gate());
    expect(block()).not.toBeNull();

    expect(draft(engine).elements?.[0]?.filter).toBeUndefined();
    expect(codes(engine)).not.toContain('analysis.elementFilter.empty');
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('leaves no gate behind once the block is closed over nothing', async () => {
    const { engine } = await open();
    await expandItems();
    fireEvent.click(gate());

    close();
    await waitFor(() => expect(block()).toBeNull());

    expect(draft(engine).elements?.[0]).toEqual({ path: 'items' });
    expect(codes(engine)).toEqual([]);
  });

  it('leaves no gate once the last condition is taken out', async () => {
    const { engine } = await open();
    await expandItems();
    fireEvent.click(gate());
    await addCondition('Items', 'SKU');
    await waitFor(() =>
      expect(draft(engine).elements?.[0]?.filter).toMatchObject({
        children: [{ field: 'items.sku' }],
      }),
    );

    fireEvent.click(
      within(block()!).getByRole('button', {
        name: label('label.filter.remove-of', { field: 'SKU' }),
      }),
    );

    await waitFor(() =>
      expect(draft(engine).elements?.[0]).toEqual({ path: 'items' }),
    );
    expect(codes(engine)).toEqual([]);
    expect(block()).not.toBeNull();
  });

  /**
   * The press that runs the draft past an open, empty gate is when the gate
   * becomes empty: the empty group is written, admission refuses, nothing is
   * asked, and the page says that every item would be expanded.
   */
  it('is refused when Apply runs past it open and empty', async () => {
    const { engine, source } = await open(
      {},
      [],
      testEnvironment().environment,
    );
    await expandItems();
    fireEvent.click(gate());
    const before = asked(source);

    fireEvent.click(applyButton());

    expect(draft(engine).elements?.[0]?.filter).toEqual(EMPTY);
    expect(codes(engine)).toContain('analysis.elementFilter.empty');
    expect((await screen.findByRole('alert')).textContent).toContain(
      defaultMessages['analysis.elementFilter.empty'],
    );
    expect(asked(source)).toBe(before);
  });

  /**
   * A group added and not filled in names nothing either: held in the
   * block, drawn there, and not in the draft — and Apply past it writes
   * what it writes past an untouched block, with the same refusal, while
   * the group stays drawn.
   */
  it('holds a group of nothing out of the draft, and keeps it drawn when Apply refuses', async () => {
    const { engine } = await open();
    await expandItems();
    fireEvent.click(gate());

    await addEmptyGroup();

    expect(groupsDrawn()).toBe(2);
    expect(draft(engine).elements?.[0]).toEqual({ path: 'items' });
    expect(codes(engine)).toEqual([]);

    fireEvent.click(applyButton());

    expect(draft(engine).elements?.[0]?.filter).toEqual(EMPTY);
    expect(codes(engine)).toEqual(['analysis.elementFilter.empty']);
    await waitFor(() => expect(groupsDrawn()).toBe(2));

    // A condition named inside the group held is what writes the gate.
    await addCondition('Items', 'SKU');
    await waitFor(() =>
      expect(draft(engine).elements?.[0]?.filter).toMatchObject({
        op: 'and',
        children: [{ op: 'or', children: [{ field: 'items.sku' }] }],
      }),
    );
    expect(codes(engine)).not.toContain('analysis.elementFilter.empty');
  });

  it('goes with its level: collapsed and expanded again, nothing is held', async () => {
    const { engine } = await open();
    await expandItems();
    fireEvent.click(gate());
    await addEmptyGroup();

    act(() => runtimeOf(engine).edit({ elements: [] }));
    await waitFor(() =>
      expect(document.querySelector('[data-slot="element-card"]')).toBeNull(),
    );
    await expandItems();
    fireEvent.click(gate());

    expect(groupsDrawn()).toBe(1);
    fireEvent.click(applyButton());
    expect(draft(engine).elements?.[0]?.filter).toEqual(EMPTY);
  });

  /**
   * Auto-run is not a press: a run made due by another edit goes without
   * the open, empty gate. On `main` the gate's draft was refused from the
   * moment it opened, and nothing ran.
   */
  it('lets auto-run go without it', async () => {
    const { engine } = await open();
    await expandItems();
    await waitFor(() =>
      expect(runtimeOf(engine).getSnapshot().applied.elements).toHaveLength(1),
    );
    fireEvent.click(gate());

    editLimit(engine);

    await waitFor(() =>
      expect(runtimeOf(engine).getSnapshot().applied.limit).toBe(50),
    );
    expect(runtimeOf(engine).getSnapshot().applied.elements).toEqual([
      { path: 'items' },
    ]);
    expect(codes(engine)).toEqual([]);
    expect(block()).not.toBeNull();
  });

  it('leaves no gate once pressed again after a press refused it', async () => {
    const { engine } = await open();
    await expandItems();
    fireEvent.click(gate());
    fireEvent.click(applyButton());
    expect(draft(engine).elements?.[0]?.filter).toEqual(EMPTY);

    fireEvent.click(gate());

    expect(block()).toBeNull();
    expect(draft(engine).elements?.[0]).toEqual({ path: 'items' });
    expect(codes(engine)).toEqual([]);
  });

  /** What admission refuses in a stored config, it still refuses. */
  it('leaves a stored empty gate refused', async () => {
    const { engine, source } = await open({
      elements: [{ path: 'items', filter: EMPTY }],
    });
    await waitFor(() =>
      expect(codes(engine)).toContain('analysis.elementFilter.empty'),
    );
    fireEvent.click(gate());
    const before = asked(source);

    fireEvent.click(applyButton());

    expect(draft(engine).elements?.[0]?.filter).toEqual(EMPTY);
    expect(codes(engine)).toContain('analysis.elementFilter.empty');
    expect(asked(source)).toBe(before);
  });
});

describe('a metric’s conditions (#7918)', () => {
  it('holds a group of nothing out of the draft, and keeps it drawn when Apply refuses', async () => {
    const { engine, source } = await open();
    fireEvent.click(funnel());
    await addEmptyGroup();

    expect(groupsDrawn()).toBe(2);
    expect('filter' in draft(engine).metrics[1]!).toBe(false);
    expect(codes(engine)).toEqual([]);
    const before = asked(source);

    fireEvent.click(applyButton());

    // What Apply writes past an untouched block, with the same code.
    expect(draft(engine).metrics[1]!).toMatchObject({ filter: EMPTY });
    expect(codes(engine)).toEqual(['analysis.metricFilter.empty']);
    expect(asked(source)).toBe(before);
    await waitFor(() => expect(groupsDrawn()).toBe(2));
  });

  it('takes the last condition of a group out to no condition, the group still drawn', async () => {
    const { engine } = await open();
    fireEvent.click(funnel());
    await addEmptyGroup();
    await addCondition(AMOUNT, 'Status');
    await waitFor(() =>
      expect(draft(engine).metrics[1]).toMatchObject({
        filter: { children: [{ op: 'or', children: [{ field: 'status' }] }] },
      }),
    );

    fireEvent.click(
      within(block()!).getByRole('button', {
        name: label('label.filter.remove-of', { field: 'Status' }),
      }),
    );

    await waitFor(() =>
      expect('filter' in draft(engine).metrics[1]!).toBe(false),
    );
    expect(codes(engine)).toEqual([]);
    expect(groupsDrawn()).toBe(2);
  });

  it('keeps what it holds across an edit of another card', async () => {
    const { engine } = await open();
    fireEvent.click(funnel());
    await addEmptyGroup();

    const [orders, amount] = draft(engine).metrics;
    act(() =>
      runtimeOf(engine).edit({
        metrics: [{ ...orders!, label: 'Orders' }, amount!],
      }),
    );
    editLimit(engine);

    expect(draft(engine).metrics[1]).toBe(amount);
    expect(groupsDrawn()).toBe(2);
  });

  /**
   * A press wrote the empty group and admission refused. However the block
   * is closed — its funnel pressed again, another card's block opened, a
   * copy made and opened — closing over no condition leaves none.
   */
  describe('closed after a press refused it', () => {
    async function refused() {
      const opened = await open();
      fireEvent.click(funnel());
      fireEvent.click(applyButton());
      expect(draft(opened.engine).metrics[1]).toMatchObject({ filter: EMPTY });
      return opened;
    }

    it('by its funnel pressed again', async () => {
      const { engine } = await refused();

      fireEvent.click(funnel());

      expect(block()).toBeNull();
      expect('filter' in draft(engine).metrics[1]!).toBe(false);
      expect(codes(engine)).toEqual([]);
    });

    it('by another card’s block opened', async () => {
      const { engine } = await refused();

      fireEvent.click(
        screen.getByRole('button', {
          name: label('label.analysis.condition-of', { name: 'Record count' }),
        }),
      );

      expect(
        document.querySelector('[data-slot="metric-card"]')!.contains(block()),
      ).toBe(true);
      expect('filter' in draft(engine).metrics[1]!).toBe(false);
      expect(codes(engine)).toEqual([]);
    });

    it('by a copy made and opened', async () => {
      const { engine } = await refused();

      fireEvent.click(
        screen.getByRole('button', {
          name: label('label.analysis.card-menu', { name: AMOUNT }),
        }),
      );
      fireEvent.click(
        await screen.findByRole('menuitem', {
          name: label('label.analysis.copy-with-condition', { name: AMOUNT }),
        }),
      );

      await waitFor(() => expect(draft(engine).metrics).toHaveLength(3));
      expect('filter' in draft(engine).metrics[1]!).toBe(false);
      expect('filter' in draft(engine).metrics[2]!).toBe(false);
      expect(codes(engine)).toEqual([]);
    });
  });

  /** Its metric moved to another place: the held group and the settle follow it. */
  it('follows its metric moved to another place', async () => {
    const { engine } = await open();
    fireEvent.click(funnel());
    await addEmptyGroup();

    const [orders, amount] = draft(engine).metrics;
    act(() => runtimeOf(engine).edit({ metrics: [amount!, orders!] }));
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="metric-card"]')!.contains(block()),
      ).toBe(true),
    );
    expect(groupsDrawn()).toBe(2);

    fireEvent.click(applyButton());
    expect(draft(engine).metrics[0]).toMatchObject({
      alias: 'amount',
      filter: EMPTY,
    });
    expect('filter' in draft(engine).metrics[1]!).toBe(false);
  });

  it('holds nothing past a revert', async () => {
    const { engine } = await open();
    fireEvent.click(funnel());
    await addEmptyGroup();
    editLimit(engine);
    expect(groupsDrawn()).toBe(2);

    act(() => runtimeOf(engine).revert());

    await waitFor(() => expect(groupsDrawn()).toBe(1));
    expect('filter' in draft(engine).metrics[1]!).toBe(false);
  });

  /** Another view opened: the block goes with the view, and holds nothing reopened. */
  it('closes with another view opened, and holds nothing reopened', async () => {
    const { engine, rerender } = await open({}, [instance('orders-2')]);
    fireEvent.click(funnel());
    await addEmptyGroup();
    const first = runtimeOf(engine);

    rerender('orders-2');

    await waitFor(() => expect(runtimeOf(engine)).not.toBe(first));
    if (!document.querySelector('[data-slot="analysis-tray"]'))
      await openTray();
    await waitFor(() => expect(funnel()).not.toBeNull());
    expect(block()).toBeNull();
    fireEvent.click(funnel());
    expect(groupsDrawn()).toBe(1);
    expect('filter' in draft(engine).metrics[1]!).toBe(false);
  });

  it('is gone when its metric is taken out', async () => {
    const { engine, source } = await open();
    fireEvent.click(funnel());
    await addEmptyGroup();

    act(() => runtimeOf(engine).edit({ metrics: [draft(engine).metrics[0]!] }));
    await waitFor(() => expect(block()).toBeNull());
    const before = asked(source);

    fireEvent.click(applyButton());

    expect(codes(engine)).toEqual([]);
    await waitFor(() => expect(asked(source)).toBeGreaterThan(before));
  });
});

describe('a save past an open, empty condition (#7918)', () => {
  /**
   * ⌘S writes the draft without the tray's Apply. On `main` it stored the
   * metric with no condition — every record counted, and nothing said.
   * Now the block settles first: the draft is refused, the page says why,
   * nothing is stored; closing the block lets the save through.
   */
  it('refuses ⌘S over a metric’s open, empty block, and lets it through once the block is closed', async () => {
    const { engine, store } = await open();
    editLimit(engine);
    fireEvent.click(funnel());

    pressSave();

    expect(draft(engine).metrics[1]!).toMatchObject({ filter: EMPTY });
    expect(codes(engine)).toContain('analysis.metricFilter.empty');
    expect(
      (await screen.findAllByRole('alert')).some(alert =>
        alert.textContent?.includes(
          defaultMessages['analysis.metricFilter.empty'],
        ),
      ),
    ).toBe(true);
    await new Promise(resolve => setTimeout(resolve, 50));
    expect((await stored(store)).revision).toBe('1');

    close();
    expect('filter' in draft(engine).metrics[1]!).toBe(false);
    expect(codes(engine)).toEqual([]);

    pressSave();

    await waitFor(async () => expect((await stored(store)).revision).toBe('2'));
    const config = (await stored(store)).config as AnalysisViewConfig;
    expect('filter' in config.metrics[1]!).toBe(false);
    expect(config.limit).toBe(50);
  });

  it('refuses Apply and save over an open, empty gate', async () => {
    const { engine, store } = await open({}, [], testEnvironment().environment);
    await expandItems();
    fireEvent.click(gate());

    fireEvent.click(screen.getByRole('button', { name: /^Apply and save/ }));

    expect(draft(engine).elements?.[0]?.filter).toEqual(EMPTY);
    expect(codes(engine)).toContain('analysis.elementFilter.empty');
    await new Promise(resolve => setTimeout(resolve, 50));
    expect((await stored(store)).revision).toBe('1');
  });

  it('refuses a copy saved over an open, empty block', async () => {
    const { engine, store } = await open();
    fireEvent.click(funnel());

    fireEvent.click(screen.getByRole('button', { name: 'More view actions' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Save as' }));
    const dialog = await screen.findByRole('dialog');
    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: 'Copy' },
    });
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    await waitFor(() =>
      expect(codes(engine)).toContain('analysis.metricFilter.empty'),
    );
    await new Promise(resolve => setTimeout(resolve, 50));
    expect(
      (await store.list('orders')).items.filter(item => item.title === 'Copy'),
    ).toHaveLength(0);
  });

  /** With no block open the save is `main`'s: the draft as it stands. */
  it('stores the draft as it stands when no block is open', async () => {
    const { engine, store } = await open();
    editLimit(engine);
    const before = JSON.stringify(draft(engine));

    pressSave();

    await waitFor(async () => expect((await stored(store)).revision).toBe('2'));
    expect(JSON.stringify((await stored(store)).config)).toBe(before);
  });
});

describe('a new analysis put on a board past an open, empty condition (#7918)', () => {
  it('is refused until the block is closed', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore(),
    });
    const added: NewAnalysis[] = [];
    render(
      <NewAnalysisDialog
        engine={engine}
        open
        onOpenChange={() => {}}
        onAdd={analysis => {
          added.push(analysis);
          return true;
        }}
      />,
    );
    const dialog = await screen.findByRole('dialog');
    const add = () =>
      within(dialog).getByRole('button', { name: 'Put on the dashboard' });
    await waitFor(() => expect(add().hasAttribute('disabled')).toBe(false));
    fireEvent.click(
      within(dialog).getByRole('button', {
        name: label('label.analysis.condition-of', { name: 'Record count' }),
      }),
    );

    fireEvent.click(add());

    expect(added).toEqual([]);
    expect(codes(engine)).toContain('analysis.metricFilter.empty');

    close();
    await waitFor(() => expect(add().hasAttribute('disabled')).toBe(false));
    fireEvent.click(add());

    expect(added).toHaveLength(1);
    expect('filter' in added[0]!.config.metrics[0]!).toBe(false);
  });
});

describe('the open blocks of a runtime', () => {
  it('settles each block open over the runtime it is asked about, and no other', () => {
    const one = {};
    const other = {};
    const first = vi.fn();
    const second = vi.fn();
    const elsewhere = vi.fn();
    const stop = openCondition(one, first);
    openCondition(one, second);
    openCondition(other, elsewhere);

    settleOpenConditions(one);
    expect(first).toHaveBeenCalledTimes(1);
    expect(second).toHaveBeenCalledTimes(1);
    expect(elsewhere).not.toHaveBeenCalled();

    stop();
    settleOpenConditions(one);
    expect(first).toHaveBeenCalledTimes(1);
    expect(second).toHaveBeenCalledTimes(2);

    expect(() => settleOpenConditions(null)).not.toThrow();
    expect(() => settleOpenConditions({})).not.toThrow();
  });

  /**
   * Every hook that runs the draft on a press settles first: the filter's
   * and the analysis's submit, and the refresh interval (whose choice is
   * applied). The settle runs before the run, so its write is what runs.
   */
  it('is settled by every press that runs the draft', async () => {
    const { engine } = await open();
    const runtime = runtimeOf(engine);
    const order: string[] = [];
    const apply = runtime.apply.bind(runtime);
    vi.spyOn(runtime, 'apply').mockImplementation(only => {
      order.push('apply');
      apply(only);
    });
    const stop = openCondition(runtime, () => order.push('settle'));
    const filter = renderHook(() => useFilterEditor(runtime));
    const analysis = renderHook(() => useAnalysisEditor(runtime));
    const refresh = renderHook(() => useAutoRefresh(runtime as ViewRuntime));

    act(() => filter.result.current.submit());
    act(() => analysis.result.current.submit());
    act(() => refresh.result.current.setInterval(60));

    expect(order).toEqual([
      'settle',
      'apply',
      'settle',
      'apply',
      'settle',
      'apply',
    ]);
    stop();
  });

  it('is reached through the analysis editor', async () => {
    const { engine } = await open();
    const runtime = runtimeOf(engine);
    const analysis = renderHook(() => useAnalysisEditor(runtime));
    const settle = vi.fn();

    const stop = analysis.result.current.openCondition(settle);
    settleOpenConditions(runtime);
    stop();
    settleOpenConditions(runtime);

    expect(settle).toHaveBeenCalledTimes(1);
    const none = renderHook(() => useAnalysisEditor(null));
    expect(() => none.result.current.openCondition(settle)()).not.toThrow();
  });
});
