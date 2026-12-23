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
 * A drill whose row is on the field the analysis is already scoped by: the
 * day of 「2025 双 11 前后」, a brushed stretch of 「截至昨日」, a status
 * among the statuses asked about. The drilled filter must be one a view
 * admits — one condition per field in a group — and still say exactly the
 * records behind the row.
 */

import { describe, expect, it } from 'vitest';
import {
  drillConditions,
  drillFilter,
  drillGroups,
  focusOn,
  narrowsTo,
} from '../src/analysis/index.js';
import { drillRecordConditions, drillSpan } from '../src/analysis/drill.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
  isSimpleTree,
  validateFilter,
} from '../src/filter/index.js';
import type {
  AnalysisGroup,
  FieldDefinition,
  FilterLeaf,
  FilterNode,
  FilterTree,
  RecordData,
} from '../src/model/index.js';
import { withHandedFilter } from '../src/runtime/navigation.js';
import { memorySource } from '../src/testing/index.js';
import { analysisConfig } from './fixtures.js';
import {
  AggregationDateUnit,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';

const SHANGHAI = 'Asia/Shanghai';
const context = { timeZone: SHANGHAI };

const FIELDS: FieldDefinition[] = [
  {
    name: 'status',
    label: 'Status',
    kind: 'enum',
    options: [
      { value: 'PENDING', label: 'Pending' },
      { value: 'SHIPPED', label: 'Shipped' },
    ],
  },
  { name: 'amount', label: 'Amount', kind: 'number' },
  { name: 'createdAt', label: 'Created', kind: 'datetime' },
  {
    name: 'items',
    label: 'Items',
    kind: 'elementMatch',
    elements: [{ name: 'placedAt', label: 'Placed', kind: 'datetime' }],
  },
];

const DAYS: AnalysisGroup = {
  alias: 'day',
  field: 'createdAt',
  type: AggregationGroupType.DATE_HISTOGRAM,
  unit: AggregationDateUnit.DAY,
};

/** 2025-10-15 through 2025-11-20 in Shanghai, as A-11 scopes itself. */
const AUTUMN: FilterLeaf = {
  field: 'createdAt',
  operator: FilterOperator.BETWEEN,
  value: {
    type: 'absolute',
    from: '2025-10-15T00:00:00+08:00',
    to: '2025-11-20T23:59:59.999+08:00',
  },
};

/** Up to yesterday, as A-02 scopes itself: a bound that moves with the clock. */
const TO_YESTERDAY: FilterLeaf = {
  field: 'createdAt',
  operator: FilterOperator.LTE,
  value: { type: 'preset', preset: 'yesterday' },
};

const PENDING: FilterLeaf = {
  field: 'status',
  operator: FilterOperator.IN,
  value: ['PENDING'],
};

function scoped(...children: FilterNode[]): FilterTree {
  return { op: 'and', children };
}

/** A day's key: its Shanghai midnight. */
function day(date: string): string {
  return new Date(`${date}T00:00:00+08:00`).toISOString();
}

function rowOf(filter: FilterTree, groups: AnalysisGroup[], row: RecordData) {
  const conditions = drillConditions(
    analysisConfig({ filter, groups }),
    FIELDS,
    builtinFieldKindRegistry,
    row,
    context,
  );
  expect(conditions).not.toBeNull();
  return conditions!;
}

function spanOf(filter: FilterTree, first: RecordData, last: RecordData) {
  const config = analysisConfig({ filter, groups: [DAYS] });
  const drilled = drillSpan(
    config,
    FIELDS,
    builtinFieldKindRegistry,
    first,
    last,
    context,
  );
  expect(drilled).not.toBeNull();
  return drillRecordConditions(
    config,
    FIELDS,
    builtinFieldKindRegistry,
    drilled!,
  )!;
}

/** What a view would say of the tree: nothing, for a tree it admits. */
function admitted(tree: FilterTree) {
  return validateFilter(FIELDS, tree, builtinFieldKindRegistry);
}

describe('drilling into a group on the field the analysis is scoped by', () => {
  it('a day inside an absolute stretch takes the stretch’s place (查看这些记录)', () => {
    const scope = scoped(PENDING, AUTUMN);
    const row = rowOf(scope, [DAYS], { day: day('2025-11-11') });

    const filter = drillFilter(scope, row);

    expect(admitted(filter)).toEqual([]);
    // One condition on the field, the day's: it already says every record
    // the stretch would have allowed of it.
    expect(filter).toEqual(scoped(PENDING, row[0]));
    expect(isSimpleTree(filter)).toBe(true);
    expect(narrowsTo(filter, row)).toBe(true);
  });

  it('a brushed stretch inside an absolute stretch takes its place (只显示这段时间)', () => {
    const scope = scoped(AUTUMN);
    const row = spanOf(
      scope,
      { day: day('2025-11-09') },
      { day: day('2025-11-12') },
    );

    const filter = drillFilter(scope, row);

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(scoped(row[0]));
    const value = (row[0] as FilterLeaf).value as { from: string; to: string };
    expect(Date.parse(value.from)).toBe(
      Date.parse('2025-11-09T00:00:00+08:00'),
    );
    expect(Date.parse(value.to)).toBe(
      Date.parse('2025-11-13T00:00:00+08:00') - 1,
    );
  });

  it('a stretch that moves with the clock stays beside the row, nested', () => {
    const scope = scoped(PENDING, TO_YESTERDAY);
    const row = spanOf(
      scope,
      { day: day('2025-11-09') },
      { day: day('2025-11-12') },
    );

    const filter = drillFilter(scope, row);

    expect(admitted(filter)).toEqual([]);
    // Both hold: the scope where it stood, the row in an "all of" of its own.
    expect(filter).toEqual(scoped(PENDING, TO_YESTERDAY, scoped(...row)));
    expect(isSimpleTree(filter)).toBe(false);
    expect(narrowsTo(filter, row)).toBe(true);
  });

  it('a day only partly inside the stretch keeps both, so no record outside either', () => {
    const scope = scoped({
      ...AUTUMN,
      value: {
        type: 'absolute',
        from: '2025-11-11T12:00:00+08:00',
        to: '2025-11-20T23:59:59.999+08:00',
      },
    });
    const row = rowOf(scope, [DAYS], { day: day('2025-11-11') });

    const filter = drillFilter(scope, row);

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(scoped(scope.children[0], scoped(...row)));
  });

  it('a band of a number histogram beside a bound on the same number', () => {
    const scope = scoped({
      field: 'amount',
      operator: FilterOperator.GTE,
      value: 50,
    });
    const row = rowOf(
      scope,
      [
        {
          alias: 'band',
          field: 'amount',
          type: AggregationGroupType.HISTOGRAM,
          interval: 100,
        },
      ],
      { band: 100 },
    );

    const filter = drillFilter(scope, row);

    expect(admitted(filter)).toEqual([]);
    // The band's pair stays one pair, in one group of its own.
    expect(filter).toEqual(scoped(scope.children[0], scoped(...row)));
  });

  it('a status among the statuses asked about (只显示这一组)', () => {
    const scope = scoped({
      field: 'status',
      operator: FilterOperator.IN,
      value: ['PENDING', 'SHIPPED'],
    });
    const status: AnalysisGroup = {
      alias: 'status',
      field: 'status',
      type: AggregationGroupType.TERMS,
    };
    const config = analysisConfig({ filter: scope, groups: [status] });
    const row = drillGroups(
      config,
      FIELDS,
      builtinFieldKindRegistry,
      {
        status: 'SHIPPED',
      },
      context,
    )!.flatMap(group => group.conditions);

    const focused = focusOn(config, row);

    expect(admitted(focused.filter)).toEqual([]);
    expect(focused.filter).toEqual(scoped(scope.children[0], scoped(...row)));
    // Nested, so the analysis reads it in the advanced editor.
    expect(focused.filterMode).toBe('advanced');
  });

  it('只显示这一组 on a day inside the stretch stays simple', () => {
    const config = analysisConfig({ filter: scoped(AUTUMN), groups: [DAYS] });
    const row = rowOf(config.filter, [DAYS], { day: day('2025-11-11') });

    const focused = focusOn(config, row);

    expect(admitted(focused.filter)).toEqual([]);
    expect(focused.filter).toEqual(scoped(row[0]));
    expect(focused.filterMode).toBe('simple');
  });
});

/**
 * Conditions that arrive together on one field: two dimensions over it, or a
 * board's filter with the group pressed. Each holds, the view admits the
 * tree, and it asks for the records of the group (#10512).
 */
describe('conditions on one field that arrive together', () => {
  const MONTHS: AnalysisGroup = {
    ...DAYS,
    alias: 'month',
    unit: AggregationDateUnit.MONTH,
  };
  const band = (interval: number): AnalysisGroup => ({
    alias: `by-${interval}`,
    field: 'amount',
    type: AggregationGroupType.HISTOGRAM,
    interval,
  });
  const NOVEMBER_11 = { month: day('2025-11-01'), day: day('2025-11-11') };
  const at = (moment: string) => Date.parse(`${moment}+08:00`);
  const record = (id: string, moment: string, amount: number) => ({
    id,
    createdAt: at(moment),
    amount,
    status: 'PENDING',
    items: [{ placedAt: at(moment) }],
  });
  const RECORDS = [
    record('of the group', '2025-11-11T08:00:00', 155),
    record('of its month', '2025-11-20T08:00:00', 120),
    record('of its day a month before', '2025-10-11T08:00:00', 155),
    record('of the year before', '2024-11-11T08:00:00', 155),
  ];
  /** The ids a view under `tree` shows, on 30 November 2025. */
  async function shown(tree: FilterTree): Promise<unknown[]> {
    const filter = compileFilter(FIELDS, tree, builtinFieldKindRegistry, {
      now: new Date(at('2025-11-30T12:00:00')),
      timeZone: SHANGHAI,
    });
    const { list } = await memorySource(RECORDS).paged({ filter });
    return list.map(row => (row as RecordData).id);
  }
  const YEAR: FilterLeaf = {
    ...AUTUMN,
    value: {
      type: 'absolute',
      from: '2025-01-01T00:00:00+08:00',
      to: '2025-12-31T23:59:59.999+08:00',
    },
  };
  const ADVANCED: FilterTree = {
    op: 'or',
    children: [PENDING, { ...PENDING, value: ['SHIPPED'] }],
  };

  it('says a month beside a day of it, each in a place of its own', async () => {
    const row = rowOf(scoped(), [MONTHS, DAYS], NOVEMBER_11);

    const filter = drillFilter(scoped(), row);

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(scoped(row[0], scoped(row[1])));
    expect(narrowsTo(filter, row)).toBe(true);
    expect(await shown(filter)).toEqual(['of the group']);
  });

  it.each([
    ['the month first', [MONTHS, DAYS]],
    ['the day first', [DAYS, MONTHS]],
  ])(
    'lets one take the place of a wider range, and keeps both: %s',
    async (_order, groups) => {
      const scope = scoped(YEAR, PENDING);
      const row = rowOf(scope, groups, NOVEMBER_11);

      const filter = drillFilter(scope, row);

      expect(admitted(filter)).toEqual([]);
      expect(filter).toEqual(scoped(row[0], PENDING, scoped(row[1])));
      expect(narrowsTo(filter, row)).toBe(true);
      expect(await shown(filter)).toEqual(['of the group']);
    },
  );

  it('keeps each beside a range that neither replaces', async () => {
    const scope = scoped(TO_YESTERDAY);
    const row = rowOf(scope, [MONTHS, DAYS], NOVEMBER_11);

    const filter = drillFilter(scope, row);

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(
      scoped(TO_YESTERDAY, scoped(row[0]), scoped(row[1])),
    );
    expect(await shown(filter)).toEqual(['of the group']);
  });

  it('holds beside an advanced tree too', async () => {
    const row = rowOf(ADVANCED, [MONTHS, DAYS], NOVEMBER_11);

    const filter = drillFilter(ADVANCED, row);

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(scoped(ADVANCED, row[0], scoped(row[1])));
    expect(narrowsTo(filter, row)).toBe(true);
    expect(await shown(filter)).toEqual(['of the group']);
  });

  it('keeps the two bounds of a band together, and two bands apart', async () => {
    const row = rowOf(scoped(), [band(100), band(10)], {
      'by-100': 100,
      'by-10': 150,
    });

    const filter = drillFilter(scoped(), row);

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(scoped(row[0], row[1], scoped(row[2], row[3])));
    expect(await shown(filter)).toEqual([
      'of the group',
      'of its day a month before',
      'of the year before',
    ]);
  });

  const amount = (operator: FilterOperator, value: number): FilterLeaf => ({
    field: 'amount',
    operator,
    value,
  });
  const FROM = amount(FilterOperator.GTE, 100);
  const UP_TO = amount(FilterOperator.LTE, 130);
  const BELOW = amount(FilterOperator.LT, 160);

  it.each([
    ['the lower first', [FROM, UP_TO]],
    ['the upper first', [UP_TO, FROM]],
    ['one between them', [FROM, PENDING, UP_TO]],
  ])(
    'keeps a lower and an upper bound together, as a group admits them: %s',
    async (_order, bounds) => {
      const { filter, filterMode } = withHandedFilter(
        analysisConfig(),
        scoped(...bounds),
      );

      expect(admitted(filter)).toEqual([]);
      expect(filter).toEqual(scoped(...bounds));
      expect(filterMode).toBe('simple');
      expect(await shown(filter)).toEqual(['of its month']);
    },
  );

  it('takes no third bound into the pair', async () => {
    const filter = drillFilter(scoped(), [FROM, BELOW, UP_TO]);

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(scoped(FROM, BELOW, scoped(UP_TO)));
    expect(await shown(filter)).toEqual(['of its month']);
  });

  it('takes a board’s filter with the group pressed, as a press hands them to a view', async () => {
    const lastDays: FilterLeaf = {
      field: 'createdAt',
      operator: FilterOperator.BETWEEN,
      value: { type: 'relative', amount: 30, unit: 'day', direction: 'past' },
    };
    const row = rowOf(scoped(), [MONTHS], NOVEMBER_11);

    const { filter, filterMode } = withHandedFilter(
      analysisConfig(),
      scoped(lastDays, ...row),
    );

    expect(admitted(filter)).toEqual([]);
    expect(filter).toEqual(scoped(lastDays, scoped(...row)));
    expect(filterMode).toBe('advanced');
    expect(await shown(filter)).toEqual(['of the group', 'of its month']);
  });

  it.each([
    ['with no gate', undefined],
    ['under a gate on the field', scoped({ ...YEAR, field: 'items.placedAt' })],
  ])('asks them of one element, %s', async (_gate, gate) => {
    const config = analysisConfig({
      elements: [{ path: 'items', ...(gate ? { filter: gate } : {}) }],
      groups: [
        { ...MONTHS, field: 'items.placedAt' },
        { ...DAYS, field: 'items.placedAt' },
      ],
    });
    const row = drillConditions(
      config,
      FIELDS,
      builtinFieldKindRegistry,
      NOVEMBER_11,
      context,
    )!;

    const filter = drillFilter(scoped(), row);

    expect(admitted(filter)).toEqual([]);
    expect(await shown(filter)).toEqual(['of the group']);
  });
});
