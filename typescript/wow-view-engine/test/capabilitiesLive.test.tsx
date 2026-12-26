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
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewConfig,
  type DataViewDefinition,
  type ViewInstance,
  type ViewRuntime,
  type ViewSource,
} from '../src/index.js';
import {
  DashboardWorkbench,
  DataWorkbench,
  EmbeddedView,
  RecordTable,
} from '../src/ui/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { withoutFirstUnavailable } from '../src/runtime/failure/unavailable.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  requireRecordConfig,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { describedText, recordTableController } from './fixtures/ui.js';
import {
  describedField,
  notModified,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';
import {
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  FilterOperator,
  HavingExpressionType,
  PagingMode,
  QueryConstraintTypes,
  SortDirection,
  QueryErrorCodes,
} from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

/** A saved view that sorts by amount and keeps the pending orders. */
const pending: ViewInstance = {
  id: 'pending',
  definitionId: 'orders',
  title: 'Pending by amount',
  scope: 'personal',
  revision: '1',
  config: recordConfig({
    filter: {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperator.EQ, value: 'PENDING' },
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    },
    sort: [{ field: 'amount', direction: SortDirection.DESC }],
  }),
};

/** Orders on a store that neither filters by status nor sorts by amount. */
function narrower(version = 'sha256:orders-narrow'): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    version,
    fields: base.fields.map(field =>
      field.path === 'status'
        ? describedField('status', { filter: { operators: [] } })
        : field.path === 'amount'
          ? describedField('amount', { sort: { paged: false, cursor: false } })
          : field,
    ),
  };
}

function harness(
  answers: QueryModelDescriptor[],
  options: {
    definition?: DataViewDefinition;
    source?: Partial<ViewSource>;
    instances?: ViewInstance[];
  } = {},
) {
  const describe = vi.fn();
  for (const answer of answers) describe.mockResolvedValueOnce(read(answer));
  describe.mockImplementation((version?: string) =>
    Promise.resolve(notModified(version ?? '')),
  );
  const source = testSource({ describe, ...options.source });
  const clock = testEnvironment();
  const onError = vi.fn();
  const engine = new ViewEngine({
    resources: resourcesOf(
      [options.definition ?? ordersDefinition()],
      () => source,
    ),
    store: new MemoryViewStore({ instances: options.instances ?? [pending] }),
    environment: { ...clock.environment, onError },
  });
  return { engine, source, describe, clock, onError };
}

async function openData(
  engine: ViewEngine,
  id: string,
): Promise<ViewRuntime<DataViewConfig>> {
  const runtime = await engine.open(id);
  if (runtime.kind === 'dashboard') throw new Error('a data view');
  return runtime;
}

describe('a saved view using what the source no longer admits (Q2)', () => {
  it('is flagged, sends nothing, and is fixed with one press', async () => {
    const { engine, source } = harness([narrower()]);

    const runtime = await openData(engine, 'pending');
    await nextTask();

    const codes = runtime.unavailable().map(found => found.code);
    expect(codes).toEqual(
      expect.arrayContaining([
        'filter.operator.unsupported',
        'record.sort.not-sortable',
      ]),
    );
    expect(source.paged).not.toHaveBeenCalled();

    runtime.removeUnavailable();
    const { draft, issues } = runtime.getSnapshot();
    expect(draft).toMatchObject({
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      },
      sort: [],
    });
    expect(issues.filter(found => found.severity === 'error')).toEqual([]);
    expect(runtime.unavailable()).toEqual([]);
    // Taken out of the draft; nothing runs until it is applied.
    expect(source.paged).not.toHaveBeenCalled();
    runtime.apply();
    await nextTask();
    expect(source.paged).toHaveBeenCalledTimes(1);
  });

  it('leaves an ordinary mistake alone: only what the source changed is unavailable', async () => {
    const broken: ViewInstance = {
      ...pending,
      id: 'broken',
      config: recordConfig({
        sort: [{ field: 'status', direction: SortDirection.ASC }],
      }),
    };
    const { engine } = harness([narrower()], { instances: [broken] });

    const runtime = await openData(engine, 'broken');

    // `status` was never sortable: that is the view's own mistake.
    expect(runtime.getSnapshot().issues.map(found => found.code)).toContain(
      'record.sort.not-sortable',
    );
    expect(runtime.unavailable()).toEqual([]);
    runtime.removeUnavailable();
    expect(runtime.getSnapshot().draft).toEqual(broken.config);
  });

  it('offers the press in the workbench, and takes the conditions out', async () => {
    const { engine } = harness([narrower()]);
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="pending"
      />,
    );

    const press = await screen.findByRole('button', {
      name: 'Remove unavailable conditions',
    });
    expect(
      screen.getByText(
        'This view uses what its data source no longer offers, and waits until it is removed',
      ),
    ).toBeTruthy();
    fireEvent.click(press);

    await waitFor(() =>
      expect(
        screen.queryByRole('button', { name: 'Remove unavailable conditions' }),
      ).toBeNull(),
    );
    const runtime = engine.openRuntimes()[0];
    expect(runtime.getSnapshot().draft).toMatchObject({ sort: [] });
  });
});

describe('a search inside an element on a source that has none (#3608)', () => {
  /** The orders with lines whose SKUs can be searched, where the source can. */
  const withLines = ordersDefinition({
    fields: [
      ...ordersDefinition().fields,
      {
        name: 'lines',
        label: 'Lines',
        kind: 'elementMatch',
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          {
            name: 'q',
            label: 'Search lines',
            kind: 'search',
            searchFields: ['sku'],
          },
        ],
      },
    ],
  });

  /** A store that filters the lines one by one and searches none of them. */
  const noElementSearch = ordersDescriptor({
    version: 'sha256:orders-no-element-search',
    fields: [
      ...ordersDescriptor().fields,
      describedField('lines'),
      describedField('lines.sku', { scope: 'lines' }),
    ],
    elements: [{ path: 'lines', filter: true, aggregate: true }],
  });

  function saved(
    ...inside: { field: string; operator: string; value: unknown }[]
  ): ViewInstance {
    return {
      ...pending,
      id: 'lines',
      config: recordConfig({
        filter: {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
            {
              field: 'lines',
              operator: FilterOperator.ELEMENT_MATCH,
              value: { op: 'and', children: inside },
            },
          ],
        } as never,
      }),
    };
  }

  const search = {
    field: 'lines.q',
    operator: FilterOperator.SEARCH,
    value: 'tea',
  };

  it('takes the element match out with its only condition', async () => {
    const { engine } = harness([noElementSearch], {
      definition: withLines,
      instances: [saved(search)],
    });
    const runtime = await openData(engine, 'lines');
    await nextTask();
    expect(runtime.unavailable()).not.toEqual([]);

    runtime.removeUnavailable();

    expect(runtime.unavailable()).toEqual([]);
    expect(runtime.getSnapshot().draft.filter).toEqual({
      op: 'and',
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    });
  });

  it('keeps the element match when another condition is left in it', async () => {
    const sku = {
      field: 'lines.sku',
      operator: FilterOperator.EQ,
      value: 'TEA-01',
    };
    const { engine } = harness([noElementSearch], {
      definition: withLines,
      instances: [saved(sku, search)],
    });
    const runtime = await openData(engine, 'lines');
    await nextTask();

    runtime.removeUnavailable();

    expect(runtime.unavailable()).toEqual([]);
    expect(runtime.getSnapshot().draft.filter.children[1]).toEqual({
      field: 'lines',
      operator: FilterOperator.ELEMENT_MATCH,
      value: { op: 'and', children: [sku] },
    });
  });

  it('answers nothing, rather than an unchanged config, when a finding points nowhere', () => {
    const config = requireRecordConfig(saved(search).config);
    expect(
      withoutFirstUnavailable(config, [
        {
          code: 'x',
          severity: 'error',
          path: ['children', 5, 'children', 0],
          params: {},
        },
      ]),
    ).toBeNull();
  });
});

describe('what the workbench says of an unavailable condition (second review R1-P1-5)', () => {
  it('says it once, with the way to the conditions, and on the pill in words', async () => {
    const { engine } = harness([narrower()]);
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="pending"
      />,
    );
    await screen.findByRole('button', {
      name: 'Remove unavailable conditions',
    });
    // One strip for what the source no longer offers: a second one over the
    // same condition said 「（1 项）」 beside 「还有 1 项」, and the sort it
    // cannot take was said a third time in the error strip.
    const strips = document.querySelectorAll('[data-slot="status-strip"]');
    expect(strips).toHaveLength(1);
    const strip = strips[0] as HTMLElement;
    fireEvent.click(within(strip).getByRole('button', { name: 'Show 2' }));
    expect(strip.querySelectorAll('li')).toHaveLength(2);

    fireEvent.click(
      within(strip).getByRole('button', { name: 'Show conditions' }),
    );
    const pill = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="filter-condition"][data-invalid]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    // The operator it holds, in its word rather than the protocol's.
    expect(
      within(pill).getByRole('combobox', { name: /operator/i }).textContent,
    ).toMatch(/^is\b/);
    // Why the border is red, in words, and named to a screen reader.
    const reason = pill.querySelector('[data-slot="filter-condition-reason"]');
    expect(reason?.textContent).not.toBe('');
    expect(describedText(pill)).toBe(reason?.textContent);
  });
});

describe('an open view when the descriptor changes version', () => {
  it('takes the new narrowing at once, and waits when its config no longer runs', async () => {
    const { engine, source, describe, clock } = harness([ordersDescriptor()]);
    const runtime = await openData(engine, 'pending');
    await nextTask();
    expect(source.paged).toHaveBeenCalledTimes(1);
    expect(runtime.unavailable()).toEqual([]);

    const answer = deferred<ReturnType<typeof read>>();
    describe.mockReturnValueOnce(answer.promise);
    clock.advance(5 * 60 * 1000);
    act(() => runtime.refresh());
    await nextTask();
    expect(source.paged).toHaveBeenCalledTimes(2);
    answer.resolve(read(narrower('sha256:orders-2')));
    await nextTask();

    // The result stays on screen; what it was asked with is flagged.
    expect(runtime.getSnapshot().result).not.toBeNull();
    expect(runtime.unavailable().length).toBeGreaterThan(0);
    // Nothing more is sent for it, by a press of refresh or by the clock.
    runtime.refresh();
    await nextTask();
    expect(source.paged).toHaveBeenCalledTimes(2);
  });

  it('refuses the view when the new descriptor contradicts its definition', async () => {
    const contradicting = {
      ...ordersDescriptor(),
      version: 'sha256:orders-cursor-only',
      record: {
        ...ordersDescriptor().record,
        paging: [PagingMode.CURSOR] as never,
      },
    };
    const { engine, source, describe, clock } = harness([ordersDescriptor()]);
    const runtime = await openData(engine, 'system:orders:all');
    await nextTask();
    describe.mockResolvedValueOnce(read(contradicting));
    clock.advance(5 * 60 * 1000);
    runtime.refresh();
    await nextTask();
    const asked = vi.mocked(source.paged).mock.calls.length;

    expect(runtime.getSnapshot().issues[0]).toMatchObject({
      code: 'view.definition.invalid',
    });
    runtime.refresh();
    await nextTask();
    expect(source.paged).toHaveBeenCalledTimes(asked);
  });

  it('executes a view refused at opening once a newer descriptor admits it (#10671)', async () => {
    const { engine, source, describe, clock } = harness([narrower()]);
    const refused = await openData(engine, 'pending');
    const sibling = await openData(engine, 'system:orders:all');
    await nextTask();

    expect(refused.getSnapshot().issues.length).toBeGreaterThan(0);
    expect(refused.getSnapshot().result).toBeNull();
    expect(source.paged).toHaveBeenCalledTimes(1);

    // Newer descriptor admits `pending`'s filter and sort again.
    describe.mockResolvedValueOnce(
      read({ ...ordersDescriptor(), version: 'sha256:orders-wider' }),
    );
    clock.advance(5 * 60 * 1000);
    sibling.refresh();
    await nextTask();
    await nextTask();

    expect(refused.getSnapshot().issues).toEqual([]);
    expect(refused.getSnapshot().result).not.toBeNull();
    expect(source.paged).toHaveBeenCalledTimes(3);
  });
});

describe('an entry that needs a condition (Q3)', () => {
  const counted = (): QueryModelDescriptor => ({
    ...ordersDescriptor(),
    constraints: [{ type: QueryConstraintTypes.COUNT_REQUIRES_FILTER }],
  });

  it('sends nothing for a view without one, and runs once one is added', async () => {
    const bare: ViewInstance = {
      ...pending,
      id: 'bare',
      config: recordConfig(),
    };
    const { engine, source } = harness([counted()], { instances: [bare] });

    const runtime = await openData(engine, 'bare');
    await nextTask();

    expect(runtime.getSnapshot().issues).toContainEqual({
      code: 'record.filter.required',
      severity: 'error',
      path: [],
    });
    expect(source.paged).not.toHaveBeenCalled();
    // Not something the source changed under a saved view: nothing to remove.
    expect(runtime.unavailable()).toEqual([]);

    runtime.edit({
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      },
    });
    runtime.apply();
    await nextTask();
    expect(source.paged).toHaveBeenCalledTimes(1);
  });

  it('says so in the table, with the way to add one', () => {
    const onEmptyAction = vi.fn();
    render(
      <RecordTable
        table={recordTableController({
          hasResult: false,
          status: 'idle',
          filterRequired: true,
        })}
        emptyWayOut="add"
        onEmptyAction={onEmptyAction}
      />,
    );

    expect(screen.getByText('Add a condition first')).toBeTruthy();
    fireEvent.click(screen.getByRole('button'));
    expect(onEmptyAction).toHaveBeenCalledTimes(1);
  });

  it('draws the empty state where the rows would be in the workbench, and no error', async () => {
    const { engine } = harness([counted()], {
      instances: [{ ...pending, id: 'bare', config: recordConfig() }],
    });
    render(
      <DataWorkbench engine={engine} definitionId="orders" instanceId="bare" />,
    );

    expect(await screen.findByText('Add a condition first')).toBeTruthy();
    expect(
      screen.queryByText('This view needs fixing before it runs'),
    ).toBeNull();
  });

  // Review R1-P1-10: the empty state's 「添加条件」 only unfolded the
  // editor and left the keyboard on the button, and Apply with no condition
  // — or one with no value — did nothing and said nothing.
  it('takes 「添加条件」 into the field list, and says why Apply will not run', async () => {
    const { engine } = harness([counted()], {
      instances: [{ ...pending, id: 'bare', config: recordConfig() }],
    });
    render(
      <DataWorkbench engine={engine} definitionId="orders" instanceId="bare" />,
    );
    await screen.findByText('Add a condition first');

    fireEvent.click(screen.getByRole('button', { name: 'Add a condition' }));
    const picker = await screen.findByRole('dialog', {
      name: 'Choose fields',
    });
    await waitFor(() =>
      expect(picker.contains(document.activeElement)).toBe(true),
    );

    const apply = () => screen.getByRole('button', { name: /^Apply/ });
    fireEvent.click(within(picker).getByRole('button', { name: 'Done' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(apply()).toHaveProperty('disabled', true);
    expect(describedText(apply())).toBe('Add a condition to run the query');

    await userEvent.click(screen.getByRole('button', { name: 'Add' }));
    const again = await screen.findByRole('dialog', { name: 'Choose fields' });
    fireEvent.click(within(again).getByRole('checkbox', { name: 'Warehouse' }));
    fireEvent.click(within(again).getByRole('button', { name: 'Done' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    // The keyboard is on the value the new condition is waiting for.
    await waitFor(() =>
      expect(
        screen
          .getByRole('group', { name: 'Warehouse condition' })
          .querySelector('[data-slot="filter-value"]')
          ?.contains(document.activeElement),
      ).toBe(true),
    );
    await waitFor(() =>
      expect(describedText(apply())).toBe(
        'Give a condition a value to run the query',
      ),
    );
  });

  it('asks nothing of a cursor source, which counts nothing', async () => {
    const { engine, source } = harness([counted()], {
      definition: ordersDefinition({
        record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
      }),
      instances: [{ ...pending, id: 'bare', config: recordConfig() }],
    });

    const runtime = await openData(engine, 'bare');
    await nextTask();

    expect(runtime.getSnapshot().issues).toEqual([]);
    expect(source.cursor).toHaveBeenCalledTimes(1);
  });
});

/** A Wow rejection of a cursor it cannot read, carrying `INVALID_CURSOR`. */
function invalidCursor(detail = 'Invalid cursor.') {
  const body = {
    code: 'wow.query.malformed',
    detail,
    violations: [
      { path: 'cursor', message: detail, code: QueryErrorCodes.INVALID_CURSOR },
    ],
  };
  return Object.assign(new Error('Request failed with status code 400'), {
    exchange: {
      response: { status: 400 },
      extractResult: () => Promise.resolve(body),
    },
  });
}

/** A failure of the service itself, which Wow answers with 500. */
function serverFault(detail: string) {
  const body = { code: 'wow.query.failed', detail };
  return Object.assign(new Error('Request failed with status code 500'), {
    exchange: {
      response: { status: 500 },
      extractResult: () => Promise.resolve(body),
    },
  });
}

describe('a cursor-paged view (#3502)', () => {
  const cursorOrders = ordersDefinition({
    record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
  });

  function cursorHarness(cursor: ViewSource['cursor']) {
    const onError = vi.fn();
    const engine = new ViewEngine({
      resources: resourcesOf([cursorOrders], () => testSource({ cursor })),
      store: new MemoryViewStore({ instances: [] }),
      environment: { ...testEnvironment().environment, onError },
    });
    return { engine, onError };
  }

  it('starts over from the first page when its sort or conditions change', async () => {
    const cursor = vi.fn((query: { cursor?: string | null }) => {
      void query;
      return Promise.resolve({ nextCursor: 'next', list: [] });
    });
    const { engine } = cursorHarness(cursor as never);
    const runtime = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    });
    await nextTask();
    if (!('page' in runtime)) throw new Error('a record view');
    runtime.page({ cursor: 'next' });
    await nextTask();
    expect(cursor).toHaveBeenLastCalledWith(
      expect.objectContaining({ cursor: 'next' }),
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );

    runtime.edit({
      sort: [{ field: 'amount', direction: SortDirection.DESC }],
    });
    runtime.apply();
    await nextTask();
    expect(cursor.mock.lastCall?.[0]).not.toHaveProperty('cursor', 'next');

    runtime.page({ cursor: 'next' });
    await nextTask();
    runtime.edit({
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      },
    });
    runtime.apply();
    await nextTask();
    expect(cursor.mock.lastCall?.[0]).not.toHaveProperty('cursor', 'next');
  });

  it('falls back to the first page once when the source cannot read its cursor', async () => {
    const cursor = vi.fn((query: { cursor?: string | null }) =>
      query.cursor === 'stale'
        ? Promise.reject(invalidCursor())
        : Promise.resolve({ nextCursor: 'more', list: [] }),
    );
    const { engine, onError } = cursorHarness(cursor as never);
    const runtime = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    });
    await nextTask();
    if (!('page' in runtime)) throw new Error('a record view');

    runtime.page({ cursor: 'stale' });
    await nextTask();
    await nextTask();

    expect(runtime.getSnapshot().query.status).toBe('success');
    expect(onError).not.toHaveBeenCalled();
    expect(cursor.mock.lastCall?.[0]).not.toHaveProperty('cursor', 'stale');
  });

  it('falls back on the INVALID_CURSOR code, whatever its words', async () => {
    const cursor = vi.fn((query: { cursor?: string | null }) =>
      query.cursor === 'stale'
        ? Promise.reject(invalidCursor('The cursor expired.'))
        : Promise.resolve({ nextCursor: 'more', list: [] }),
    );
    const { engine, onError } = cursorHarness(cursor as never);
    const runtime = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    });
    await nextTask();
    if (!('page' in runtime)) throw new Error('a record view');

    runtime.page({ cursor: 'stale' });
    await nextTask();
    await nextTask();

    expect(runtime.getSnapshot().query.status).toBe('success');
    expect(onError).not.toHaveBeenCalled();
    expect(cursor.mock.lastCall?.[0]).not.toHaveProperty('cursor', 'stale');
  });

  it('says a server fault on a cursor page, and does not start over', async () => {
    const cursor = vi.fn((query: { cursor?: string | null }) =>
      query.cursor === 'next'
        ? Promise.reject(serverFault('Cursor position could not be encoded.'))
        : Promise.resolve({ nextCursor: 'next', list: [] }),
    );
    const { engine, onError } = cursorHarness(cursor as never);
    const runtime = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    });
    await nextTask();
    if (!('page' in runtime)) throw new Error('a record view');

    runtime.page({ cursor: 'next' });
    await nextTask();
    await nextTask();

    expect(runtime.getSnapshot().query.status).toBe('error');
    expect(onError).toHaveBeenCalledTimes(1);
    expect(cursor.mock.lastCall?.[0]).toHaveProperty('cursor', 'next');
  });

  it('says the failure when the first page is refused too', async () => {
    const cursor = vi.fn(() => Promise.reject(invalidCursor()));
    const { engine, onError } = cursorHarness(cursor);
    const runtime = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    });
    await nextTask();
    await nextTask();

    // A first page carries no cursor to fall back from: the failure is said.
    expect(runtime.getSnapshot().query.status).toBe('error');
    expect(onError).toHaveBeenCalledTimes(1);
    expect(cursor).toHaveBeenCalledTimes(1);
  });
});

describe('what 「移除不可用的条件」 takes out of an analysis', () => {
  const unavailable = (path: (string | number)[], params = {}) => ({
    code: 'x',
    severity: 'error' as const,
    path,
    params,
  });
  const base = analysisConfig({
    groups: [
      {
        alias: 'warehouse',
        field: 'warehouse',
        type: AggregationGroupType.TERMS,
        missingKey: '(empty)',
      },
    ],
    metrics: [
      {
        alias: 'orders',
        type: AggregationMetricType.COUNT,
        filter: {
          op: 'and',
          children: [
            { field: 'status', operator: FilterOperator.EQ, value: 'PENDING' },
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
          ],
        },
      },
    ],
    having: {
      type: HavingExpressionType.CONDITION,
      metric: 'orders',
      operator: ComparisonOperator.GT,
      value: 1,
    },
  });

  it('a dimension loses its missing-value group, and keeps its field', () => {
    const next = withoutFirstUnavailable(base, [
      unavailable(['groups', 0, 'missingKey']),
    ]);
    expect(next?.groups[0]).toEqual({
      alias: 'warehouse',
      field: 'warehouse',
      type: AggregationGroupType.TERMS,
    });
  });

  it('「只保留」 goes whole, and a metric loses the conditions on a field', () => {
    expect(
      withoutFirstUnavailable(base, [unavailable(['having', 'metric'])]),
    ).not.toHaveProperty('having');
    const next = withoutFirstUnavailable(base, [
      unavailable(['metrics', 0, 'filter'], { field: 'status' }),
    ]);
    expect(next?.metrics[0]).toMatchObject({
      filter: {
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      },
    });
  });

  it('a metric loses a condition inside an element match, and the match with its last one (#3608)', () => {
    const inLines = (...children: unknown[]) =>
      analysisConfig({
        metrics: [
          {
            alias: 'orders',
            type: AggregationMetricType.COUNT,
            filter: {
              op: 'and',
              children: [
                {
                  field: 'status',
                  operator: FilterOperator.EQ,
                  value: 'PENDING',
                },
                {
                  field: 'lines',
                  operator: FilterOperator.ELEMENT_MATCH,
                  value: { op: 'and', children },
                },
              ],
            } as never,
          },
        ],
      });
    const sku = {
      field: 'lines.sku',
      operator: FilterOperator.EQ,
      value: 'TEA-01',
    };
    const search = {
      field: 'lines.q',
      operator: FilterOperator.SEARCH,
      value: 'tea',
    };
    const at = unavailable([
      'metrics',
      0,
      'filter',
      'children',
      1,
      'children',
      1,
    ]);

    expect(
      withoutFirstUnavailable(inLines(sku, search), [at])?.metrics[0],
    ).toMatchObject({
      filter: {
        children: [
          { field: 'status' },
          { field: 'lines', value: { op: 'and', children: [sku] } },
        ],
      },
    });
    const alone = unavailable([
      'metrics',
      0,
      'filter',
      'children',
      1,
      'children',
      0,
    ]);
    expect(
      withoutFirstUnavailable(inLines(search), [alone])?.metrics[0],
    ).toMatchObject({
      filter: { op: 'and', children: [{ field: 'status' }] },
    });
    // Pointing past the predicate takes nothing, and says so.
    expect(withoutFirstUnavailable(inLines(search), [at])).toBeNull();
  });

  it('a metric or a dimension itself stays, for the reader to change', () => {
    expect(
      withoutFirstUnavailable(base, [unavailable(['metrics', 0, 'field'])]),
    ).toBeNull();
    expect(
      withoutFirstUnavailable(base, [unavailable(['groups', 0, 'field'])]),
    ).toBeNull();
    expect(
      withoutFirstUnavailable(recordConfig(), [unavailable(['children'])]),
    ).toBeNull();
  });
});

describe('an embedded view using what the source no longer admits (Q2)', () => {
  it('offers the removal in the interactive tier, runs the trimmed view, and says the saved one is unchanged', async () => {
    const { engine, source } = harness([narrower()]);
    const store = engine.store;
    render(
      <EmbeddedView
        engine={engine}
        instanceId="pending"
        interaction="interactive"
      />,
    );

    const press = await screen.findByRole('button', {
      name: 'Remove unavailable conditions',
    });
    expect(source.paged).not.toHaveBeenCalled();
    fireEvent.click(press);

    await waitFor(() => expect(source.paged).toHaveBeenCalledTimes(1));
    expect(
      await screen.findByText(
        'Conditions its data source no longer offers are left out here; the saved view is unchanged.',
      ),
    ).toBeTruthy();
    // Nothing was written: the saved view keeps its conditions and sort.
    expect((await store.get('pending')).config).toEqual(pending.config);
  });

  it('says why in the static tier, with no control', async () => {
    const { engine, source } = harness([narrower()]);
    render(<EmbeddedView engine={engine} instanceId="pending" />);

    expect(
      await screen.findByText(
        'This view uses what its data source no longer offers, and waits until it is removed',
      ),
    ).toBeTruthy();
    expect(
      screen.queryByRole('button', { name: 'Remove unavailable conditions' }),
    ).toBeNull();
    expect(source.paged).not.toHaveBeenCalled();
  });

  it('draws the refusal on a board panel when a descriptor narrows and drops stale rows when a filter changes (#10671)', async () => {
    const describe = vi.fn();
    describe.mockResolvedValueOnce(read(ordersDescriptor()));
    describe.mockImplementation((version?: string) =>
      Promise.resolve(notModified(version ?? '')),
    );
    const paged = vi.fn(({ filter }: { filter?: unknown }) => {
      const text = JSON.stringify(filter ?? {});
      const isEu = text.includes('"EU"');
      return Promise.resolve({
        list: [
          {
            id: isEu ? 'ord-eu' : 'ord-cn',
            status: 'PENDING',
            warehouse: isEu ? 'EU' : 'CN',
            amount: isEu ? 202 : 101,
          },
        ],
        total: 1,
        exact: true,
      });
    });
    const source = testSource({ describe, paged });
    const clock = testEnvironment();
    const boardView: ViewInstance = {
      id: 'ops-board',
      definitionId: 'overview',
      title: 'Operations',
      scope: 'personal',
      revision: '1',
      config: dashboardConfig({
        fields: [{ name: 'region', label: 'Region', kind: 'string' }],
        panels: [
          {
            id: 'p1',
            kind: 'view',
            instanceId: 'pending',
            bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
            layout: { x: 0, y: 0, w: 12, h: 4 },
          },
        ],
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), overviewDefinition()],
        () => source,
      ),
      store: new MemoryViewStore({ instances: [pending, boardView] }),
      environment: clock.environment,
    });

    render(
      <DashboardWorkbench
        engine={engine}
        definitionId="overview"
        instanceId="ops-board"
      />,
    );

    await screen.findByText('101');
    const boardRuntime = engine
      .openRuntimes()
      .find(
        (open): open is DashboardViewRuntime =>
          open instanceof DashboardViewRuntime,
      )!;
    const panelRuntime = boardRuntime.panelRuntime('p1')!;
    const sibling = await openData(engine, 'system:orders:all');
    await nextTask();

    // A narrower descriptor refuses `pending`'s status filter and amount sort.
    describe.mockResolvedValueOnce(read(narrower()));
    clock.advance(5 * 60 * 1000);
    await act(async () => {
      sibling.refresh();
      await nextTask();
      await nextTask();
    });

    // Panel hands on the child's errors so the card draws the reason in place of old rows.
    await waitFor(() => {
      const issues = boardRuntime.getSnapshot().panels[0]?.issues ?? [];
      expect(issues.some(found => found.severity === 'error')).toBe(true);
      expect(screen.queryByText('101')).toBeNull();
    });

    // Changing a board filter drops the stale result & request while unadmitted.
    act(() => {
      boardRuntime.setFilterValue('region', ['EU']);
      boardRuntime.apply();
    });
    await waitFor(() => {
      expect(panelRuntime.getSnapshot().result).toBeNull();
      expect(panelRuntime.getSnapshot().query.status).toBe('idle');
    });

    // A later descriptor that admits the panel again runs with the new filter, not old rows.
    describe.mockResolvedValueOnce(
      read({ ...ordersDescriptor(), version: 'sha256:orders-restored' }),
    );
    clock.advance(5 * 60 * 1000);
    await act(async () => {
      sibling.refresh();
      await nextTask();
      await nextTask();
    });

    await screen.findByText('202');
    expect(screen.queryByText('101')).toBeNull();
  });
});
