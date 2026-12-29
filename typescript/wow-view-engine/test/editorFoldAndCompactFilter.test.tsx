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
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  ComparisonOperator,
  DateDiffUnit,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type ViewInstance,
} from '../src/index.js';
import { useFilterEditor } from '../src/react/index.js';
import {
  DataWorkbench,
  FilterPanel,
  type DataViewKind,
  type DataWorkbenchProps,
  type EditorFoldTarget,
  type EditorOpenChangeDetail,
} from '../src/ui/index.js';
import type {
  EditorFoldTarget as WorkbenchEditorFoldTarget,
  EditorOpenChangeDetail as WorkbenchEditorOpenChangeDetail,
} from '../src/ui/workbench.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { useLiftedEditorFold } from '../src/ui/workbench/useEditorFold.js';
import {
  analysisConfig,
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

const recordView: ViewInstance = {
  id: 'orders-record',
  definitionId: 'orders',
  title: 'Orders list',
  scope: 'personal',
  revision: '1',
  config: recordConfig(),
};

const blankRecordView: ViewInstance = {
  id: 'orders-blank',
  definitionId: 'orders',
  title: 'Blank prompt',
  scope: 'personal',
  revision: '1',
  config: recordConfig({
    filter: {
      op: 'and',
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: '' },
      ],
    },
  }),
};

const analysisView: ViewInstance = {
  id: 'orders-analysis',
  definitionId: 'orders',
  title: 'Orders by status',
  scope: 'personal',
  revision: '1',
  // With a condition of its own: an empty analysis without one offers no way
  // out (`AnalysisEmpty`), since nothing its editor does could fill it.
  config: analysisConfig({
    filter: {
      op: 'and',
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'south' },
      ],
    },
  }),
};

afterEach(cleanup);

describe('DataWorkbench editor fold callbacks (PR 1B)', () => {
  it('exports EditorFoldTarget (narrowed to DataViewKind) and EditorOpenChangeDetail from /ui and /ui/workbench', () => {
    // Type-level check: EditorFoldTarget['kind'] is DataViewKind ('record' | 'analysis'), not 'dashboard'.
    type AssertExact<A, B> =
      (<T>() => T extends A ? 1 : 2) extends <T>() => T extends B ? 1 : 2
        ? true
        : false;
    const kindIsDataViewKind: AssertExact<
      EditorFoldTarget['kind'],
      DataViewKind
    > = true;
    expect(kindIsDataViewKind).toBe(true);

    const target: EditorFoldTarget = { instanceId: 'v-1', kind: 'record' };
    const wbTarget: WorkbenchEditorFoldTarget = target;
    const detail: EditorOpenChangeDetail = { view: wbTarget, by: 'toggle' };
    const wbDetail: WorkbenchEditorOpenChangeDetail = detail;
    expect(wbDetail).toEqual({
      view: { instanceId: 'v-1', kind: 'record' },
      by: 'toggle',
    });
  });

  it('evaluates defaultEditorOpen(view) per view, falls back to engine rules on undefined (both folded and leftBlank), and re-evaluates on switch without stale closures', async () => {
    const seen: EditorFoldTarget[] = [];
    const user = userEvent.setup();
    const ordinarySaved: ViewInstance = {
      ...recordView,
      id: 'orders-ordinary',
      title: 'Ordinary saved',
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({
        instances: [recordView, ordinarySaved, blankRecordView, analysisView],
      }),
    });

    const decideInitial = (view: EditorFoldTarget): boolean | undefined => {
      seen.push(view);
      if (view.instanceId === 'orders-record') return true;
      if (view.instanceId === 'orders-ordinary') return undefined;
      if (view.instanceId === 'orders-blank') return undefined;
      if (view.kind === 'analysis') return false;
      return undefined;
    };

    const { rerender } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        defaultSidebarOpen
        defaultEditorOpen={decideInitial}
      />,
    );

    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
    expect(seen).toContainEqual({
      instanceId: 'orders-record',
      kind: 'record',
    });

    // Switch to ordinary saved view: callback returns undefined -> falls back to folded (false).
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-ordinary"
        defaultSidebarOpen
        defaultEditorOpen={decideInitial}
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="view-title"]')?.textContent,
      ).toBe('Ordinary saved'),
    );
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();
    expect(seen).toContainEqual({
      instanceId: 'orders-ordinary',
      kind: 'record',
    });

    // Switch to blank-condition saved view: callback returns undefined -> falls back to leftBlank (true).
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-blank"
        defaultSidebarOpen
        defaultEditorOpen={decideInitial}
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="view-title"]')?.textContent,
      ).toBe('Blank prompt'),
    );
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
    expect(seen).toContainEqual({
      instanceId: 'orders-blank',
      kind: 'record',
    });

    // Switch to analysis view with a freshly created callback returning true (verifies no stale closure).
    const decideUpdated = vi.fn((view: EditorFoldTarget) =>
      view.kind === 'analysis' ? true : undefined,
    );
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-analysis"
        defaultSidebarOpen
        defaultEditorOpen={decideUpdated}
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="view-title"]')?.textContent,
      ).toBe('Orders by status'),
    );
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
    expect(decideUpdated).toHaveBeenCalledWith({
      instanceId: 'orders-analysis',
      kind: 'analysis',
    });

    // New unsaved view receives instanceId: null and falls back to open when undefined is returned.
    await user.click(screen.getByRole('button', { name: 'New view' }));
    await user.click(
      await screen.findByRole('menuitem', {
        name: defaultMessages['label.kind.record'],
      }),
    );
    await waitFor(() =>
      expect(decideUpdated).toHaveBeenCalledWith({
        instanceId: null,
        kind: 'record',
      }),
    );
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
  });

  it('passes { view, by: "toggle" } and { view, by: "way-out" } to onEditorOpenChange for record, analysis, and status-line way-outs, and stays 1-arg compatible', async () => {
    const emptySource = testSource({
      paged: vi.fn(() => Promise.resolve({ total: 0, exact: true, list: [] })),
      aggregate: vi.fn(() => Promise.resolve({ rows: [] })),
    });
    const brokenRecord: ViewInstance = {
      ...recordView,
      id: 'orders-broken-filter',
      title: 'Broken filter',
      config: recordConfig({
        filter: {
          op: 'and',
          children: [
            {
              field: 'warehouse',
              operator: FilterOperator.BETWEEN,
              value: ['a', 'b'],
            },
          ],
        },
      }),
    };
    const brokenAnalysis: ViewInstance = {
      ...analysisView,
      id: 'orders-broken-analysis',
      title: 'Broken analysis',
      config: analysisConfig({
        metrics: [] as never,
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => emptySource),
      store: new MemoryViewStore({
        instances: [recordView, analysisView, brokenRecord, brokenAnalysis],
      }),
    });
    const onEditorOpenChange =
      vi.fn<(open: boolean, detail: EditorOpenChangeDetail) => void>();

    const user = userEvent.setup();
    const { rerender } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        defaultEditorOpen={false}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );

    const recordAdd = await screen.findByRole('button', {
      name: defaultMessages['label.record.empty-add'],
    });
    // Empty-result way-out on record view -> by: 'way-out'.
    await user.click(recordAdd);
    expect(onEditorOpenChange).toHaveBeenCalledTimes(1);
    expect(onEditorOpenChange).toHaveBeenLastCalledWith(true, {
      view: { instanceId: 'orders-record', kind: 'record' },
      by: 'way-out',
    });

    // Title-bar toggle closes -> by: 'toggle'.
    await user.click(
      screen.getByRole('button', {
        name: new RegExp(`^${defaultMessages['label.filter.panel']}`),
      }),
    );
    expect(onEditorOpenChange).toHaveBeenCalledTimes(2);
    expect(onEditorOpenChange).toHaveBeenLastCalledWith(false, {
      view: { instanceId: 'orders-record', kind: 'record' },
      by: 'toggle',
    });

    // Switch to analysis view with empty result -> way-out reports kind: 'analysis'.
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-analysis"
        defaultEditorOpen={false}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    const analysisEdit = await screen.findByRole('button', {
      name: defaultMessages['label.analysis.empty-edit'],
    });
    await user.click(analysisEdit);
    expect(onEditorOpenChange).toHaveBeenCalledTimes(3);
    expect(onEditorOpenChange).toHaveBeenLastCalledWith(true, {
      view: { instanceId: 'orders-analysis', kind: 'analysis' },
      by: 'way-out',
    });

    // Analysis toggle closes -> by: 'toggle'.
    await user.click(
      screen.getByRole('button', {
        name: new RegExp(`^${defaultMessages['label.analysis.editor']}`),
      }),
    );
    expect(onEditorOpenChange).toHaveBeenCalledTimes(4);
    expect(onEditorOpenChange).toHaveBeenLastCalledWith(false, {
      view: { instanceId: 'orders-analysis', kind: 'analysis' },
      by: 'toggle',
    });

    // Status-line "Show conditions" way-out -> by: 'way-out' (R1-07).
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-broken-filter"
        defaultEditorOpen={false}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    const showConditions = await screen.findByRole('button', {
      name: defaultMessages['label.view.show-conditions'],
    });
    await user.click(showConditions);
    expect(onEditorOpenChange).toHaveBeenCalledTimes(5);
    expect(onEditorOpenChange).toHaveBeenLastCalledWith(true, {
      view: { instanceId: 'orders-broken-filter', kind: 'record' },
      by: 'way-out',
    });

    // Analysis error-action "Open analysis" way-out -> by: 'way-out' (R1-07).
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-broken-analysis"
        defaultEditorOpen={false}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    const openAnalysis = await screen.findByRole('button', {
      name: defaultMessages['label.analysis.open-editor'],
    });
    await user.click(openAnalysis);
    expect(onEditorOpenChange).toHaveBeenCalledTimes(6);
    expect(onEditorOpenChange).toHaveBeenLastCalledWith(true, {
      view: { instanceId: 'orders-broken-analysis', kind: 'analysis' },
      by: 'way-out',
    });

    // Real 1-arg backwards-compatible callback wired directly to DataWorkbenchProps['onEditorOpenChange'] (R1-07).
    const seenBooleans: boolean[] = [];
    const oneArg: NonNullable<DataWorkbenchProps['onEditorOpenChange']> = (
      open: boolean,
    ) => {
      seenBooleans.push(open);
    };
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        defaultEditorOpen={false}
        onEditorOpenChange={oneArg}
      />,
    );
    await user.click(
      await screen.findByRole('button', {
        name: new RegExp(`^${defaultMessages['label.filter.panel']}`),
      }),
    );
    expect(seenBooleans).toEqual([true]);
  });

  it('suppresses redundant onEditorOpenChange when way-out is pressed while editor is already open, while still opening the field checklist (B3 / R1-05)', async () => {
    const emptySource = testSource({
      paged: vi.fn(() => Promise.resolve({ total: 0, exact: true, list: [] })),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => emptySource),
      store: new MemoryViewStore({ instances: [recordView] }),
    });
    const onEditorOpenChange =
      vi.fn<(open: boolean, detail: EditorOpenChangeDetail) => void>();
    const user = userEvent.setup();

    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        defaultEditorOpen={true}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );

    const recordAdd = await screen.findByRole('button', {
      name: defaultMessages['label.record.empty-add'],
    });
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();

    // Editor is already open: pressing "Add a condition" must NOT emit a redundant true -> true change,
    // yet must still open the field checklist (`pick` still works).
    await user.click(recordAdd);
    expect(onEditorOpenChange).not.toHaveBeenCalled();
    expect(
      await screen.findByRole('dialog', {
        name: defaultMessages['label.filter.pick-fields'],
      }),
    ).toBeDefined();
  });

  it('short-circuits defaultEditorOpen(view) when controlled or already toggled, and does not leak stale held state across controlled -> uncontrolled transitions (B3 / N1)', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: [recordView] }),
    });
    const decide = vi.fn<(view: EditorFoldTarget) => boolean>(() => false);
    const onEditorOpenChange = vi.fn();
    const user = userEvent.setup();

    // Controlled mode: defaultEditorOpen(view) must not be called; clicking toggle must not leak held state.
    const { rerender } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        editorOpen={false}
        defaultEditorOpen={decide}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
    expect(decide).not.toHaveBeenCalled();

    // Click toggle in controlled mode -> host does NOT update editorOpen.
    await user.click(
      screen.getByRole('button', {
        name: new RegExp(`^${defaultMessages['label.filter.panel']}`),
      }),
    );
    expect(onEditorOpenChange).toHaveBeenCalledTimes(1);
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();

    // Transition controlled -> uncontrolled on the same runtime: must follow defaultEditorOpen (false),
    // NOT a stale `held = true` leaked during the controlled click.
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        editorOpen={undefined}
        defaultEditorOpen={decide}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();
    expect(decide).toHaveBeenCalled();

    // Once user toggles in uncontrolled mode (`mine === true`), subsequent re-renders must NOT re-invoke decide.
    await user.click(
      screen.getByRole('button', {
        name: new RegExp(`^${defaultMessages['label.filter.panel']}`),
      }),
    );
    expect(document.querySelector('[data-slot="editor-band"]')).not.toBeNull();
    const callsAfterToggle = decide.mock.calls.length;

    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        editorOpen={undefined}
        defaultEditorOpen={decide}
        onEditorOpenChange={onEditorOpenChange}
        density="compact"
      />,
    );
    expect(decide.mock.calls.length).toBe(callsAfterToggle);

    // Uncontrolled (opened above) -> controlled (host takes over and closes) -> uncontrolled:
    // the pre-controlled `held = true` must be cleared when controlled so it never springs back (F2).
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        editorOpen={true}
        defaultEditorOpen={decide}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        editorOpen={false}
        defaultEditorOpen={decide}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();

    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-record"
        editorOpen={undefined}
        defaultEditorOpen={decide}
        onEditorOpenChange={onEditorOpenChange}
      />,
    );
    expect(document.querySelector('[data-slot="editor-band"]')).toBeNull();
  });

  it('drops the fold the parts hold themselves once they are handed one', () => {
    const { result, rerender } = renderHook(
      ({ controlled }: { controlled: boolean | undefined }) =>
        useLiftedEditorFold({
          controlled,
          runtimeId: 'runtime-1',
          view: { instanceId: null, kind: 'analysis' },
          onChange: undefined,
        }),
      { initialProps: { controlled: undefined as boolean | undefined } },
    );
    act(() => result.current.set(true));
    expect(result.current.open).toBe(true);

    rerender({ controlled: false });
    expect(result.current.open).toBe(false);

    // Let go of again, the fold is the shell's to decide.
    rerender({ controlled: undefined });
    expect(result.current.open).toBeUndefined();
  });
});

describe('Compact simple-mode filter layout & data-wide restriction (PR 1A)', () => {
  function renderFilter(definition?: DataViewDefinition) {
    const def = definition ?? {
      ...ordersDefinition(),
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'customer',
          label: 'Customer',
          kind: 'reference',
          remote: 'customers',
        },
        {
          name: 'createdAt',
          label: 'Created',
          kind: 'datetime',
        },
        {
          name: 'shippedAt',
          label: 'Shipped at',
          kind: 'datetime',
          temporal: { type: 'date' },
        },
        {
          name: 'items',
          label: 'Items',
          kind: 'elementMatch',
          elements: [
            { name: 'sku', label: 'SKU', kind: 'string' },
            { name: 'qty', label: 'Qty', kind: 'number' },
          ],
        },
      ],
    };
    const engine = new ViewEngine({
      resources: resourcesOf([def], () => testSource()),
      store: new MemoryViewStore(),
    });
    const runtime = engine.create(def.id, {
      title: 'Compact probe',
      audience: 'personal',
      config: recordConfig(),
    });
    let current!: ReturnType<typeof useFilterEditor>;
    function Probe() {
      const filter = useFilterEditor(runtime);
      current = filter;
      return <FilterPanel filter={filter} />;
    }
    render(<Probe />);
    return { filter: () => current };
  }

  it('uses a compact 3-column-capable grid without grid-flow-dense and narrows data-wide to multi-control inputs (B1 / R1-03 / B2 / R1-01)', () => {
    const { filter } = renderFilter();
    act(() => {
      // Single-control inputs: must NOT carry data-wide
      filter().addLeaf('warehouse');
      filter().addLeaf('status');
      filter().addLeaf('customer'); // remote search field
      filter().addLeaf('amount');
      filter().updateLeaf([3], { operator: FilterOperator.IN, value: [10] });
      // Multi-control inputs: MUST carry data-wide (including single-bound `date` because DateValue renders shape + date controls)
      filter().addLeaf('createdAt');
      filter().updateLeaf([4], {
        operator: FilterOperator.GTE,
        value: { type: 'absolute', from: '2026-01-01' },
      });
      filter().addLeaf('amount');
      filter().updateLeaf([5], {
        operator: FilterOperator.BETWEEN,
        value: [10, 100],
      });
      filter().addLeaf('createdAt');
      filter().updateLeaf([6], {
        operator: FilterOperator.BETWEEN,
        value: { type: 'preset', preset: 'thisMonth' },
      });
      filter().addLeaf('shippedAt');
      filter().updateLeaf([7], {
        operator: FilterOperator.EXPRESSION,
        value: {
          from: 'createdAt',
          comparison: ComparisonOperator.GT,
          value: 24,
          unit: DateDiffUnit.HOUR,
        },
      });
    });

    const conditions = document.querySelector<HTMLElement>(
      '[data-slot="filter-conditions"]',
    )!;
    // Surviving class assertion: grid track template for 3 columns at ~1020px without dense reordering (WCAG 2.4.3 / 1.3.2).
    expect(conditions.className).toContain('minmax(min(19.5rem,100%),1fr)');
    expect(conditions.className).not.toContain('grid-flow-dense');

    const pills = [
      ...conditions.querySelectorAll<HTMLElement>(
        '[data-slot="filter-condition"]',
      ),
    ];
    expect(pills).toHaveLength(8);

    // Single-control pills (warehouse, status, customer remote, amount IN) are NOT wide.
    for (const index of [0, 1, 2, 3]) {
      expect(pills[index]!.hasAttribute('data-wide')).toBe(false);
    }
    // Multi-control pills (createdAt GTE date, amount BETWEEN, createdAt BETWEEN dateRange, shippedAt duration) ARE wide
    // and match the 2-column breakpoint (2 * 19.5rem + 0.375rem = 39.375rem).
    for (const index of [4, 5, 6, 7]) {
      expect(pills[index]!.hasAttribute('data-wide')).toBe(true);
      expect(pills[index]!.className).toContain(
        'fve:@[39.375rem]:data-[wide]:col-span-2',
      );
    }

    // Operator sizer sizes only to the selected operator, not every offered operator.
    const warehouseSizers = pills[0]!.querySelectorAll(
      '[data-slot="filter-operator-sizer"]',
    );
    expect(warehouseSizers).toHaveLength(1);
  });

  it('keeps data-wide on a relative GTE date condition even when its amount is cleared to null mid-edit (B2 / R1-04)', async () => {
    const user = userEvent.setup();
    const { filter } = renderFilter();
    act(() => {
      filter().addLeaf('createdAt');
      filter().updateLeaf([0], {
        operator: FilterOperator.GTE,
        value: { type: 'relative', amount: 7, unit: 'day' },
      });
    });
    const pill = screen.getByRole('group', { name: 'Created condition' });
    expect(pill.hasAttribute('data-wide')).toBe(true);

    const amountInput = screen.getByRole('textbox', {
      name: defaultMessages['label.relative.amount'],
    });
    await user.clear(amountInput);
    // Clearing the amount emits null to the leaf while DateValue stays in relative shape (4 controls):
    // data-wide must NOT collapse mid-keystroke.
    expect(pill.hasAttribute('data-wide')).toBe(true);
  });

  it('renders filter-element with tightened embedded group chrome', () => {
    const { filter } = renderFilter();
    act(() => filter().addLeaf('items'));

    const element = screen.getByRole('group', { name: 'Items condition' });
    expect(element.getAttribute('data-slot')).toBe('filter-element');
    const nestedGroup = element.querySelector<HTMLElement>(
      '[data-slot="filter-group"]',
    )!;
    expect(nestedGroup).not.toBeNull();
    expect(nestedGroup.hasAttribute('data-embedded')).toBe(true);
  });
});
