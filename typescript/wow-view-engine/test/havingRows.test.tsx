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
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  AggregationExpressionType,
  HavingExpressionType,
  ComparisonOperator,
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
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import {
  DataWorkbench,
  formatMessage,
  zhCN,
  type ViewMessages,
} from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  analysisConfig,
  ordersDefinition,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { openTray } from './fixtures/workbench.js';

afterEach(cleanup);

/**
 * A metric is *referred to* here, not titled: 「只保留」 names one where no
 * summary control stands beside it, so it says the same sentence the result
 * column is headed with — two summaries of one field stay two choices.
 */
const AMOUNT_SUM = formatMessage(defaultMessages, 'label.summary.of', {
  field: 'Amount',
  fn: defaultMessages[`label.summary.fn.${AggregationFunction.SUM}`],
});

/**
 * 「只保留」 (D20 屏 B; Wow `having`): which of the grouped rows the result
 * keeps, said as rows of one comparison each under the metrics. The kernel
 * that reads and writes the expression is `test/having.test.ts`; this is the
 * block of controls over it — when it exists at all, what a row sends and
 * when, and what it does with a stored shape it cannot say.
 */

const view: ViewInstance = {
  id: 'orders-1',
  definitionId: 'orders',
  title: 'By warehouse',
  scope: 'personal',
  revision: '1',
  config: analysisConfig(),
};

/**
 * Two measurable fields and a sample value, so the metric list has both
 * something to offer and something to leave out: Wow refuses a having over
 * an `ANY` metric, so the select must not list one.
 */
function keepingDefinition(having = true): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      { name: 'cost', label: 'Cost', kind: 'number', sortable: true },
    ],
    analysis: {
      count: true,
      expressions: true,
      ...(having ? { having: true } : {}),
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
          any: true,
        },
        { field: 'cost', groups: [], functions: [AggregationFunction.SUM] },
      ],
    },
  });
}

/** The config the suites start from: a count, an amount and a sample value. */
function keepingConfig(
  overrides: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig {
  return analysisConfig({
    metrics: [
      { alias: 'orders', type: AggregationMetricType.COUNT },
      {
        alias: 'amount',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      },
      { alias: 'sample', type: AggregationMetricType.ANY, field: 'amount' },
    ],
    chart: {
      type: 'bar',
      cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
    },
    ...overrides,
  });
}

/** A saved analysis view on screen, its tray opened. */
async function open(
  config: Partial<AnalysisViewConfig> = {},
  definition: DataViewDefinition = keepingDefinition(),
): Promise<{ engine: ViewEngine; source: ViewSource }> {
  const store = new MemoryViewStore({
    instances: [{ ...view, config: keepingConfig(config) }],
  });
  const source = testSource();
  const engine = new ViewEngine({
    resources: resourcesOf([definition], () => source),
    store,
  });
  render(
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId="orders-1"
      viewKinds={['analysis']}
    />,
  );
  await openTray();
  return { engine, source };
}

/** The config being edited, an analysis config here by construction. */
function draft(engine: ViewEngine): AnalysisViewConfig {
  return engine.openRuntimes()[0].getSnapshot().draft as AnalysisViewConfig;
}

/** The draft as the plain JSON it is, so a test can ask whether a key is there. */
const json = (value: object) => value as unknown as Record<string, unknown>;

const group = () =>
  document.querySelector<HTMLElement>('[data-slot="analysis-having"]');

const rows = () => [
  ...document.querySelectorAll<HTMLElement>('[data-slot="having-row"]'),
];

const addRow = () =>
  document.querySelector<HTMLElement>('[data-slot="add-having"]');

/** The aggregation the source was asked for last. */
function lastQuery(source: ViewSource) {
  const calls = vi.mocked(source.aggregate).mock.calls;
  return calls[calls.length - 1]?.[0];
}

function applyButton(): HTMLElement {
  return within(
    document.querySelector<HTMLElement>('[data-slot="analysis-tray-actions"]')!,
  ).getByRole('button', { name: defaultMessages['label.filter.apply'] });
}

/** Types a number into one of a row's boxes, the way a user fills it in. */
function type(box: HTMLElement, value: string) {
  fireEvent.change(box, { target: { value } });
}

describe('keeping only some of the groups', () => {
  /**
   * A having is the definition's to allow — a backend that cannot filter
   * grouped rows should not be offered the control — and Wow refuses one
   * over an ungrouped aggregation, so the block waits for a dimension too.
   * Neither is drawn disabled: there is nothing the user could do about it.
   */
  it('exists only where the capability declares it and a dimension is there', async () => {
    await open({}, keepingDefinition(false));
    expect(group()).toBeNull();

    expect(addRow()).toBeNull();

    cleanup();
    await open({ groups: [] });
    expect(group()).toBeNull();
    expect(addRow()).toBeNull();

    cleanup();
    await open();
    // With no row yet there is no block — a legend over a lone button was
    // two rows of the tray saying nothing is kept (2026-09-23 audit P1) —
    // only 「只保留…」 on the result's line, beside the sort and the N.
    expect(group()).toBeNull();
    const order = document.querySelector<HTMLElement>(
      '[data-slot="analysis-order"]',
    )!;
    expect(order.contains(addRow())).toBe(true);
    expect(addRow()!.textContent).toBe(
      defaultMessages['label.analysis.having-first'],
    );

    fireEvent.click(addRow()!);
    await waitFor(() => expect(group()).not.toBeNull());
    // Named by its visible label — the legend — in the result slot, not by
    // an `aria-label` a sighted reader never sees (2026-09-23 audit).
    expect(
      within(
        screen.getByRole('region', {
          name: defaultMessages['label.analysis.slot.result'],
        }),
      ).getByRole('group', {
        name: defaultMessages['label.analysis.having-title'],
      }),
    ).toBe(group());
    expect(group()!.hasAttribute('aria-label')).toBe(false);
    // Under its legend the next row's way in says what it adds.
    expect(addRow()!.textContent).toBe(
      defaultMessages['label.analysis.having'],
    );
    expect(group()!.contains(addRow())).toBe(true);
  });

  /**
   * The legend says 「只保留」 once; a second row reads on from the first
   * with 「并且」, because every one of them has to hold.
   */
  it('joins the rows after the first with the word that says all must hold', async () => {
    await open();

    fireEvent.click(addRow()!);
    fireEvent.click(addRow()!);

    await waitFor(() => expect(rows()).toHaveLength(2));
    const and = defaultMessages['label.analysis.having-and'];
    expect(within(rows()[0]).queryByText(and)).toBeNull();
    expect(within(rows()[1]).getByText(and)).toBeDefined();
  });

  /**
   * A row without a value is the editor's, not the config's: 「金额总和
   * 大于 」 is not a comparison Wow can run, and a config on disk is always
   * one it accepts. So the row appears, and nothing is written until it says
   * a number.
   */
  it('adds a row that writes nothing until it has a value', async () => {
    const { engine } = await open();

    fireEvent.click(addRow()!);

    await waitFor(() => expect(rows()).toHaveLength(1));
    expect('having' in json(draft(engine))).toBe(false);

    type(
      within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      ),
      '2000',
    );

    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'orders',
        operator: ComparisonOperator.GT,
        value: 2000,
      }),
    );
  });

  /**
   * A row being filled in lives in the editor, not the config, so the
   * config's following a removed metric (`withoutDangling`) never saw it:
   * the row stayed on the metric that left, and its value then wrote a
   * having admission refuses (`analysis.having.unknown-metric`). It follows
   * the metrics as the config's rows do.
   */
  it('takes a row being filled in with the metric it compared', async () => {
    const { engine } = await open();

    fireEvent.click(addRow()!);
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(
      within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-metric'],
      ).textContent,
    ).not.toBe('');

    fireEvent.click(
      screen.getByRole('button', {
        name: formatMessage(defaultMessages, 'label.analysis.remove-metric', {
          name: defaultMessages['label.analysis.row-count'],
        }),
      }),
    );

    await waitFor(() =>
      expect(draft(engine).metrics.map(metric => metric.alias)).toEqual([
        'amount',
        'sample',
      ]),
    );
    expect(rows()).toHaveLength(0);
    expect('having' in json(draft(engine))).toBe(false);
    expect(
      engine
        .openRuntimes()[0]
        .getSnapshot()
        .issues.filter(found => found.code.startsWith('analysis.having')),
    ).toEqual([]);
  });

  /**
   * Several rows are one AND — every one of them has to hold — and taking
   * one back returns the expression to what the rest of them say, down to
   * the key being gone when the last row goes. A config is plain JSON: a
   * `having: undefined` left behind is a shape no new config would have.
   */
  it('reads several rows as one AND, and unwinds to no key at all', async () => {
    const { engine } = await open();
    const value = (at: number) =>
      within(rows()[at]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      );

    fireEvent.click(addRow()!);
    type(await waitFor(() => value(0)), '2000');
    await waitFor(() =>
      expect(draft(engine).having?.type).toBe(HavingExpressionType.CONDITION),
    );

    fireEvent.click(addRow()!);
    await waitFor(() => expect(rows()).toHaveLength(2));
    // Metric, comparison, value and remove wear the same four names in
    // every row, so the row itself is the group that says which one it is.
    expect(rows().map(row => row.getAttribute('role'))).toEqual([
      'group',
      'group',
    ]);
    expect(rows().map(row => row.getAttribute('aria-label'))).toEqual([
      'Keep-only condition 1',
      'Keep-only condition 2',
    ]);
    type(value(1), '5');

    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.AND,
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GT,
            value: 2000,
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GT,
            value: 5,
          },
        ],
      }),
    );

    // The note is about the rows, so it is there while they are.
    expect(
      document.querySelector('[data-slot="having-note"]')?.textContent,
    ).toBe(defaultMessages['label.analysis.having-note']);

    fireEvent.click(
      within(rows()[1]).getByRole('button', {
        name: defaultMessages['label.analysis.remove-having'],
      }),
    );
    await waitFor(() =>
      expect(draft(engine).having?.type).toBe(HavingExpressionType.CONDITION),
    );

    fireEvent.click(
      within(rows()[0]).getByRole('button', {
        name: defaultMessages['label.analysis.remove-having'],
      }),
    );
    await waitFor(() => expect('having' in json(draft(engine))).toBe(false));
    expect(document.querySelector('[data-slot="having-note"]')).toBeNull();
  });

  /**
   * A row whose value is cleared stays in its place, so what is typed next
   * lands in that row and not in the one that would have moved up (#9954);
   * and an edit from outside — a revert — starts the rows over.
   */
  it('keeps a cleared row in its place, so typing edits that row', async () => {
    const { engine } = await open({
      having: {
        type: HavingExpressionType.AND,
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'amount',
            operator: ComparisonOperator.GT,
            value: 100,
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GT,
            value: 5,
          },
        ],
      },
    });
    const value = (at: number) =>
      within(rows()[at]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      ) as HTMLInputElement;
    await waitFor(() => expect(rows()).toHaveLength(2));
    const box = value(0);

    type(box, '');
    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'orders',
        operator: ComparisonOperator.GT,
        value: 5,
      }),
    );
    // The first row is still the total's, empty, and the same box.
    expect(value(0)).toBe(box);
    expect(value(0).value).toBe('');
    expect(value(1).value).toBe('5');

    type(value(0), '200');
    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.AND,
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'amount',
            operator: ComparisonOperator.GT,
            value: 200,
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GT,
            value: 5,
          },
        ],
      }),
    );

    // A half-made row, then the having set from elsewhere: the rows are
    // the config's again.
    fireEvent.click(addRow()!);
    await waitFor(() => expect(rows()).toHaveLength(3));
    act(() =>
      engine.openRuntimes()[0].edit({
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.LT,
          value: 9,
        },
      } as Partial<AnalysisViewConfig>),
    );
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(value(0).value).toBe('9');
  });

  /**
   * Wow's having compares numbers, and a sample value is not one — it
   * refuses a having over an `ANY` metric outright. So the select does not
   * list one: a choice that makes the config unrunnable is not a choice.
   */
  it('offers every metric but the sample value', async () => {
    const user = userEvent.setup();
    await open();

    fireEvent.click(addRow()!);
    await waitFor(() => expect(rows()).toHaveLength(1));
    await user.click(
      within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-metric'],
      ),
    );

    expect(
      (await screen.findAllByRole('option')).map(option => option.textContent),
    ).toEqual([defaultMessages['label.analysis.row-count'], AMOUNT_SUM]);
  });

  /**
   * The comparison is the row's second control, and it writes the operator
   * Wow names rather than the words the row reads as.
   */
  it('writes the comparison the row is set to', async () => {
    const user = userEvent.setup();
    const { engine } = await open({
      having: {
        type: HavingExpressionType.CONDITION,
        metric: 'amount',
        operator: ComparisonOperator.GT,
        value: 1,
      },
    });

    await user.click(
      within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-operator'],
      ),
    );
    await user.click(
      await screen.findByRole('option', {
        name: defaultMessages[`label.having.op.${ComparisonOperator.LTE}`],
      }),
    );

    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'amount',
        operator: ComparisonOperator.LTE,
        value: 1,
      }),
    );
  });

  /**
   * And which metric a row keeps by: the row is a sentence with three
   * changeable words, not a fixed one with a number in it.
   */
  it('writes the metric the row keeps by', async () => {
    const user = userEvent.setup();
    const { engine } = await open({
      having: {
        type: HavingExpressionType.CONDITION,
        metric: 'orders',
        operator: ComparisonOperator.GT,
        value: 3,
      },
    });

    await user.click(
      within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-metric'],
      ),
    );
    await user.click(await screen.findByRole('option', { name: AMOUNT_SUM }));

    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'amount',
        operator: ComparisonOperator.GT,
        value: 3,
      }),
    );
  });

  /**
   * Wow's having is a small language — ranges, sets, null checks, OR trees —
   * and the rows say one shape of it. A stored config may hold any of the
   * rest, and flattening a `BETWEEN` into two rows would be the editor
   * inventing a config the author never wrote. So it says the rule is there,
   * and offers the one honest way out.
   */
  it('shows a stored shape the rows cannot say, and clears it', async () => {
    const { engine } = await open({
      having: {
        type: HavingExpressionType.BETWEEN,
        metric: 'amount',
        lower: 10,
        upper: 20,
      },
    });

    expect(rows()).toHaveLength(0);
    expect(addRow()).toBeNull();
    expect(
      within(group()!).getByText(
        defaultMessages['label.analysis.having-unreadable'],
      ),
    ).toBeDefined();

    fireEvent.click(
      within(group()!).getByRole('button', {
        name: defaultMessages['label.analysis.clear-having'],
      }),
    );

    await waitFor(() => expect('having' in json(draft(engine))).toBe(false));
    // Nothing kept, so no block: the line's 「只保留…」 is the way back in.
    await waitFor(() => expect(group()).toBeNull());
    expect(
      screen.queryByText(defaultMessages['label.analysis.having-unreadable']),
    ).toBeNull();
    expect(addRow()!.textContent).toBe(
      defaultMessages['label.analysis.having-first'],
    );
  });

  /** And the whole point: the query that runs carries it. */
  it('sends the having with the query Apply runs', async () => {
    const { source } = await open();

    fireEvent.click(addRow()!);
    type(
      await waitFor(() =>
        within(rows()[0]).getByLabelText(
          defaultMessages['label.analysis.having-value'],
        ),
      ),
      '2000',
    );
    fireEvent.click(applyButton());

    await waitFor(() =>
      expect(lastQuery(source)?.having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'orders',
        operator: ComparisonOperator.GT,
        value: 2000,
      }),
    );
  });
});

/**
 * A saved view opens with its tray folded, so what 「只保留」 dropped was
 * nowhere on screen: the table drew some of the groups, the totals row
 * counted every record, and a reader took the missing groups for groups
 * without data (the 2026-09-23 audit, P0-2). The result's reading says it,
 * after the metrics and in the tray's own words, read off the config that
 * ran.
 */
describe("the result's reading says which groups were kept", () => {
  /** A saved view on screen, its tray left folded as it opens. */
  async function showSaved(
    config: Partial<AnalysisViewConfig>,
    {
      messages,
      locale,
      autoRun,
    }: { messages?: ViewMessages; locale?: string; autoRun?: boolean } = {},
  ): Promise<void> {
    const store = new MemoryViewStore({
      instances: [{ ...view, config: keepingConfig(config) }],
      ...(autoRun === undefined
        ? {}
        : {
            preferences: {
              orders: {
                order: [],
                defaultInstanceId: null,
                autoRun,
                revision: '1',
              },
            },
          }),
    });
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf([keepingDefinition()], () => source),
      store,
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
        viewKinds={['analysis']}
        messages={messages}
        locale={locale}
      />,
    );
    await waitFor(() => expect(reading()).not.toBeNull());
  }

  const reading = () =>
    document.querySelector<HTMLElement>('[data-slot="analysis-reading"]');

  const SHAPED =
    'By Warehouse · Record count, Sum of Amount, Any value of Amount';

  it('says the having after the metrics with the tray folded', async () => {
    await showSaved({
      having: {
        type: HavingExpressionType.CONDITION,
        metric: 'amount',
        operator: ComparisonOperator.GT,
        value: 2000,
      },
    });

    expect(document.querySelector('[data-slot="analysis-tray"]')).toBeNull();
    expect(reading()!.textContent).toBe(
      `${SHAPED} · Keep only Sum of Amount more than 2,000`,
    );
  });

  it('joins several rows with the word the tray joins them with', async () => {
    await showSaved({
      having: {
        type: HavingExpressionType.AND,
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'amount',
            operator: ComparisonOperator.GT,
            value: 2000,
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'orders',
            operator: ComparisonOperator.GTE,
            value: 2,
          },
        ],
      },
    });

    expect(reading()!.textContent).toBe(
      `${SHAPED} · Keep only Sum of Amount more than 2,000 and Record count at least 2`,
    );
  });

  /**
   * A shape the rows cannot say is still said to be there — groups were
   * dropped all the same — without claiming which rule dropped them.
   */
  it('says a having of another shape is there without spelling it', async () => {
    await showSaved({
      having: {
        type: HavingExpressionType.BETWEEN,
        metric: 'amount',
        lower: 10,
        upper: 20,
      },
    });

    expect(reading()!.textContent).toBe(
      `${SHAPED} · Keep only groups matching a custom rule`,
    );
  });

  it('says nothing more where every group was kept', async () => {
    await showSaved({});

    expect(reading()!.textContent).toBe(SHAPED);
  });

  it('reads it in Chinese with zhCN', async () => {
    await showSaved(
      {
        having: {
          type: HavingExpressionType.AND,
          operands: [
            {
              type: HavingExpressionType.CONDITION,
              metric: 'amount',
              operator: ComparisonOperator.GT,
              value: 2000,
            },
            {
              type: HavingExpressionType.CONDITION,
              metric: 'orders',
              operator: ComparisonOperator.LTE,
              value: 5,
            },
          ],
        },
      },
      { messages: zhCN, locale: 'zh-CN' },
    );

    expect(reading()!.textContent).toBe(
      'Warehouse · 记录数、Amount的总和、Amount的任一值 · 只保留 Amount的总和 大于 2,000 并且 记录数 不大于 5',
    );

    cleanup();
    await showSaved(
      {
        having: {
          type: HavingExpressionType.BETWEEN,
          metric: 'amount',
          lower: 10,
          upper: 20,
        },
      },
      { messages: zhCN, locale: 'zh-CN' },
    );
    expect(reading()!.textContent).toBe(
      'Warehouse · 记录数、Amount的总和、Amount的任一值 · 只保留符合自定义规则的组',
    );
  });

  /**
   * The reading is the result's, so a comparison edited in the tray is not
   * said until it has run: the numbers below still answer the old one.
   */
  it('reads the having that ran, not the one being edited', async () => {
    await showSaved(
      {
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'amount',
          operator: ComparisonOperator.GT,
          value: 2000,
        },
      },
      { autoRun: false },
    );
    await openTray();

    type(
      within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      ),
      '3000',
    );

    expect(reading()!.textContent).toBe(
      `${SHAPED} · Keep only Sum of Amount more than 2,000`,
    );
    fireEvent.click(applyButton());
    await waitFor(() =>
      expect(reading()!.textContent).toBe(
        `${SHAPED} · Keep only Sum of Amount more than 3,000`,
      ),
    );
  });
});

describe('keeping groups by an exact-number metric past 2^53 (#9137)', () => {
  const PAST = '9007199254740993';
  const DECIMAL = '12345678901234567.125';

  function exactDefinition(): DataViewDefinition {
    return ordersDefinition({
      fields: [
        { name: 'id', label: 'Order', kind: 'string', sortable: true },
        { name: 'warehouse', label: 'Warehouse', kind: 'string' },
        {
          name: 'seq',
          label: 'Sequence',
          kind: 'number',
          exactNumbers: 'integer',
        },
        {
          name: 'amount',
          label: 'Amount',
          kind: 'number',
          exactNumbers: 'decimal',
        },
      ],
      analysis: {
        count: true,
        having: true,
        fields: [
          {
            field: 'warehouse',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
          {
            field: 'seq',
            groups: [],
            functions: [AggregationFunction.MAX, AggregationFunction.AVG],
          },
          {
            field: 'amount',
            groups: [],
            functions: [AggregationFunction.SUM],
          },
        ],
      },
    });
  }

  function exactConfig(
    overrides: Partial<AnalysisViewConfig> = {},
  ): AnalysisViewConfig {
    return analysisConfig({
      metrics: [
        {
          alias: 'maxSeq',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.MAX,
          expression: { type: AggregationExpressionType.FIELD, field: 'seq' },
        },
        {
          alias: 'totalAmount',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
        },
        {
          alias: 'avgSeq',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.AVG,
          expression: { type: AggregationExpressionType.FIELD, field: 'seq' },
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'warehouse', series: [{ metric: 'maxSeq' }] },
      },
      ...overrides,
    });
  }

  async function openExact(overrides: Partial<AnalysisViewConfig> = {}) {
    const store = new MemoryViewStore({
      instances: [{ ...view, config: exactConfig(overrides) }],
    });
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf([exactDefinition()], () => source),
      store,
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
        viewKinds={['analysis']}
      />,
    );
    await openTray();
    return { engine, source };
  }

  it('keeps every typed or pasted digit past 2^53 on an exact integer metric and sends it on Apply', async () => {
    const user = userEvent.setup();
    const { engine, source } = await openExact();

    fireEvent.click(addRow()!);
    await waitFor(() => expect(rows()).toHaveLength(1));

    const box = within(rows()[0]).getByLabelText(
      defaultMessages['label.analysis.having-value'],
    ) as HTMLInputElement;
    await user.type(box, PAST);

    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'maxSeq',
        operator: ComparisonOperator.GT,
        value: PAST,
      }),
    );
    expect(box.value).toBe(PAST);

    // A safe integer stays a plain number; a pasted grouped 64-bit integer keeps its digits.
    await user.clear(box);
    await user.type(box, '42');
    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'maxSeq',
        operator: ComparisonOperator.GT,
        value: 42,
      }),
    );

    await user.clear(box);
    await user.click(box);
    await user.paste('9,007,199,254,740,993');
    await waitFor(() =>
      expect(draft(engine).having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'maxSeq',
        operator: ComparisonOperator.GT,
        value: PAST,
      }),
    );

    fireEvent.click(applyButton());
    await waitFor(() =>
      expect(lastQuery(source)?.having).toEqual({
        type: HavingExpressionType.CONDITION,
        metric: 'maxSeq',
        operator: ComparisonOperator.GT,
        value: PAST,
      }),
    );
    const reading = document.querySelector<HTMLElement>(
      '[data-slot="analysis-reading"]',
    );
    expect(reading?.textContent).toContain(PAST);
  });

  it('shows a stored exact decimal past a double whole and editable on a decimal or average metric (#9959)', async () => {
    const user = userEvent.setup();
    const { engine } = await openExact({
      having: {
        type: HavingExpressionType.AND,
        operands: [
          {
            type: HavingExpressionType.CONDITION,
            metric: 'totalAmount',
            operator: ComparisonOperator.GTE,
            value: DECIMAL,
          },
          {
            type: HavingExpressionType.CONDITION,
            metric: 'avgSeq',
            operator: ComparisonOperator.GT,
            value: PAST,
          },
        ],
      },
    });

    const decimalBox = within(rows()[0]).getByLabelText(
      defaultMessages['label.analysis.having-value'],
    ) as HTMLInputElement;
    expect(decimalBox.value).toBe(DECIMAL);
    expect(decimalBox.readOnly).toBe(false);

    const avgBox = within(rows()[1]).getByLabelText(
      defaultMessages['label.analysis.having-value'],
    ) as HTMLInputElement;
    expect(avgBox.value).toBe(PAST);
    expect(avgBox.readOnly).toBe(false);

    // Clearing the box leaves the unfinished row in its place (#9954), and
    // the remaining stored row untouched.
    await user.clear(decimalBox);
    await waitFor(() => {
      const cleared = within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      ) as HTMLInputElement;
      const kept = within(rows()[1]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      ) as HTMLInputElement;
      expect(kept.value).toBe(PAST);
      expect(cleared.value).toBe('');
      expect(cleared.readOnly).toBe(false);
    });
    expect(draft(engine).having).toEqual({
      type: HavingExpressionType.CONDITION,
      metric: 'avgSeq',
      operator: ComparisonOperator.GT,
      value: PAST,
    });

    // Clearing the remaining stored row removes `having` from draft.
    await user.clear(
      within(rows()[1]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      ),
    );
    await waitFor(() => expect('having' in json(draft(engine))).toBe(false));
  });

  it('holds a stored fraction on an integer metric read-only, and shows an exact text whole when switching to a decimal metric', async () => {
    const user = userEvent.setup();
    await openExact({
      having: {
        type: HavingExpressionType.CONDITION,
        metric: 'maxSeq',
        operator: ComparisonOperator.GT,
        value: 1.5,
      },
    });
    const heldFraction = within(rows()[0]).getByLabelText(
      defaultMessages['label.analysis.having-value'],
    ) as HTMLInputElement;
    expect(heldFraction.value).toBe('1.5');
    expect(heldFraction.readOnly).toBe(true);

    cleanup();
    await openExact({
      having: {
        type: HavingExpressionType.CONDITION,
        metric: 'maxSeq',
        operator: ComparisonOperator.GT,
        value: PAST,
      },
    });
    const integerBox = within(rows()[0]).getByLabelText(
      defaultMessages['label.analysis.having-value'],
    ) as HTMLInputElement;
    expect(integerBox.value).toBe(PAST);
    expect(integerBox.readOnly).toBe(false);

    await user.click(
      within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-metric'],
      ),
    );
    await user.click(await screen.findByRole('option', { name: AMOUNT_SUM }));
    await waitFor(() => {
      const switched = within(rows()[0]).getByLabelText(
        defaultMessages['label.analysis.having-value'],
      ) as HTMLInputElement;
      expect(switched.value).toBe(PAST);
      expect(switched.readOnly).toBe(false);
    });
  });

  it('draws the clear control instead of looping when a stored having condition has a null value (#10671)', async () => {
    const { engine } = await open({
      having: {
        type: HavingExpressionType.CONDITION,
        metric: 'count',
        operator: ComparisonOperator.GT,
        value: null as unknown as number,
      },
    });
    const clear = within(group()!).getByRole('button', {
      name: defaultMessages['label.analysis.clear-having'],
    });
    fireEvent.click(clear);
    await waitFor(() => expect('having' in json(draft(engine))).toBe(false));
  });
});
