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
 * A group is one of those pressed when its bucket lies inside the window a
 * date filter holds from a press on its panel (D22 I). The held window is
 * read as the panel's runs read it (#7987): a wall-clock bound in the
 * runtime's zone, a date-only end through the end of that day, a pinned
 * zone where the window names one. A host's address may hand back such a
 * window (`setFilters`), so it is not always one the engine wrote at UTC.
 */

import {
  AggregationDateUnit,
  AggregationGroupType,
  TimeUnit,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  builtinFieldKindRegistry,
  type AggregationDateUnitName,
  type DashboardViewConfig,
  type DataViewDefinition,
  type FilterValue,
  type ViewInstance,
} from '../src/index.js';
import { validateDashboard } from '../src/dashboard/validate.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

function orders(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        ...(base.analysis?.fields ?? []),
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.HOUR],
        },
      ],
    },
  };
}

function trend(unit: AggregationDateUnitName): ViewInstance {
  return {
    id: 'trend',
    definitionId: 'orders',
    title: 'Trend',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        {
          alias: 'createdAt',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'createdAt', series: [{ metric: 'orders' }] },
      },
    }),
  };
}

const BOARD: DashboardViewConfig = dashboardConfig({
  fields: [{ name: 'created', label: 'Created', kind: 'datetime' }],
  panels: [
    {
      id: 'trend',
      kind: 'view',
      instanceId: 'trend',
      bindings: [{ dashboardField: 'created', panelField: 'createdAt' }],
      layout: { x: 0, y: 0, w: 8, h: 4 },
    },
  ],
});

/** A board in `timeZone` whose one panel buckets by `unit`. */
async function boardIn(timeZone: string, unit: AggregationDateUnitName) {
  const clock = testEnvironment();
  const source = testSource({
    aggregate: vi.fn(() => Promise.resolve({ rows: [] })),
  });
  const store = new MemoryViewStore({ instances: [trend(unit)] });
  const engine = new ViewEngine({
    resources: resourcesOf([orders(), overviewDefinition()], () => source),
    store,
    environment: { ...clock.environment, timeZone },
  });
  const saved = await store.create(
    {
      definitionId: 'overview',
      title: 'Board',
      scope: 'shared',
      config: BOARD,
    },
    { requestId: 'board' },
  );
  const runtime = await engine.open(saved.id);
  await nextTask();
  if (!(runtime instanceof DashboardViewRuntime))
    throw new Error('expected a dashboard');
  return runtime;
}

interface Row {
  name: string;
  timeZone: string;
  unit: AggregationDateUnitName;
  held: FilterValue;
  /** The bucket's first instant, as the panel's rows carry it. */
  bucket: number | string;
  pressed: boolean;
}

const TOKYO = 'Asia/Tokyo';
const LOS_ANGELES = 'America/Los_Angeles';
const DAY = AggregationDateUnit.DAY;
const HOUR = AggregationDateUnit.HOUR;
const january = (from: string, to: string): FilterValue => ({
  type: 'absolute',
  from,
  to,
});

/**
 * Each fails on `main`, which read the held window with `Date.parse`: the
 * date-only ones on any machine, the wall-clock one on a machine's clock up
 * to UTC+12.
 */
const ROWS: Row[] = [
  {
    name: 'the last day of a date-only window, in a zone east of UTC',
    timeZone: TOKYO,
    unit: DAY,
    held: january('2026-01-01', '2026-01-10'),
    // The 10th in Tokyo starts on the 9th at 15:00 UTC.
    bucket: Date.UTC(2026, 0, 9, 15),
    pressed: true,
  },
  {
    name: 'the first day of a date-only window, in a zone east of UTC',
    timeZone: TOKYO,
    unit: DAY,
    held: january('2026-01-01', '2026-01-10'),
    bucket: Date.UTC(2025, 11, 31, 15),
    pressed: true,
  },
  {
    // `Date.parse` read the end on the machine's clock: on any clock up to
    // UTC+12, past the end of the 10th in Kiritimati (UTC+14).
    name: 'an hour after a wall-clock end, in a zone far east of UTC',
    timeZone: 'Pacific/Kiritimati',
    unit: HOUR,
    held: january('2026-01-09T00:00', '2026-01-10T23:59'),
    // 00:00 on the 11th in Kiritimati.
    bucket: Date.UTC(2026, 0, 10, 10),
    pressed: false,
  },
  {
    name: 'a wall-clock date-histogram key at the start of a held window west of UTC (#8061)',
    timeZone: LOS_ANGELES,
    unit: DAY,
    held: january('2026-01-01', '2026-01-10'),
    bucket: '2026-01-01',
    pressed: true,
  },
  {
    name: 'a wall-clock date-histogram key after a held window west of UTC (#8061)',
    timeZone: LOS_ANGELES,
    unit: DAY,
    held: january('2026-01-01', '2026-01-10'),
    bucket: '2026-01-11',
    pressed: false,
  },
];

/** What holds beside them. */
const GUARDS: Row[] = [
  {
    name: 'a day outside a date-only window',
    timeZone: TOKYO,
    unit: DAY,
    held: january('2026-01-01', '2026-01-10'),
    bucket: Date.UTC(2026, 0, 10, 15),
    pressed: false,
  },
  {
    name: 'an hour inside a wall-clock window',
    timeZone: LOS_ANGELES,
    unit: HOUR,
    held: january('2026-01-10T00:00', '2026-01-10T23:59'),
    bucket: Date.UTC(2026, 0, 10, 8),
    pressed: true,
  },
  {
    name: 'a window the engine wrote at UTC, pinned to the panel’s zone',
    timeZone: TOKYO,
    unit: HOUR,
    held: {
      type: 'absolute',
      from: '2026-01-09T15:00:00.000Z',
      to: '2026-01-10T14:59:59.999Z',
      timeZone: TOKYO,
    },
    bucket: Date.UTC(2026, 0, 10, 14),
    pressed: true,
  },
  {
    name: 'a window pinned to another zone than the runtime’s',
    timeZone: TOKYO,
    unit: HOUR,
    // The 10th in Los Angeles: from 08:00 UTC on the 10th.
    held: {
      type: 'absolute',
      from: '2026-01-10',
      to: '2026-01-10',
      timeZone: LOS_ANGELES,
    },
    bucket: Date.UTC(2026, 0, 10, 7),
    pressed: false,
  },
  {
    name: 'a window open at its end',
    timeZone: TOKYO,
    unit: DAY,
    held: { type: 'absolute', from: '2026-01-01' },
    bucket: Date.UTC(2026, 0, 9, 15),
    pressed: false,
  },
];

describe('a group inside the window a press set, read in the runtime’s zone (#7987)', () => {
  it.each([...ROWS, ...GUARDS].map(row => [row.name, row] as const))(
    '%s',
    async (_name, row) => {
      const runtime = await boardIn(row.timeZone, row.unit);
      expect(
        runtime.setFilters({
          values: { created: row.held },
          from: { created: 'trend' },
        }),
      ).toEqual([]);
      expect(runtime.getSnapshot().filters.from).toEqual({ created: 'trend' });
      expect(runtime.pressed('trend', { createdAt: row.bucket })).toBe(
        row.pressed,
      );
      runtime.dispose();
    },
  );
});

describe('a held window on a panel field kept as days (#8060)', () => {
  it('marks day buckets by calendar day to match what the wired panels send', async () => {
    const base = ordersDefinition();
    const def: DataViewDefinition = {
      ...base,
      fields: [
        ...base.fields,
        {
          name: 'dueDate',
          label: 'Due',
          kind: 'date',
          temporal: { type: 'date' },
        },
      ],
      analysis: {
        count: true,
        fields: [
          ...(base.analysis?.fields ?? []),
          {
            field: 'dueDate',
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            functions: [],
            dateUnits: [AggregationDateUnit.DAY],
          },
        ],
      },
    };
    const dayTrend: ViewInstance = {
      id: 'due-trend',
      definitionId: 'orders',
      title: 'Due trend',
      scope: 'shared',
      revision: '1',
      config: analysisConfig({
        groups: [
          {
            alias: 'dueDate',
            field: 'dueDate',
            type: AggregationGroupType.DATE_HISTOGRAM,
            unit: DAY,
          },
        ],
        chart: {
          type: 'bar',
          cartesian: { x: 'dueDate', series: [{ metric: 'orders' }] },
        },
      }),
    };
    const clock = testEnvironment();
    const source = testSource({
      aggregate: vi.fn(() => Promise.resolve({ rows: [] })),
    });
    const store = new MemoryViewStore({ instances: [dayTrend] });
    const engine = new ViewEngine({
      resources: resourcesOf([def, overviewDefinition()], () => source),
      store,
      environment: { ...clock.environment, timeZone: TOKYO },
    });
    const saved = await store.create(
      {
        definitionId: 'overview',
        title: 'Board',
        scope: 'shared',
        config: dashboardConfig({
          fields: [{ name: 'due', label: 'Due', kind: 'datetime' }],
          panels: [
            {
              id: 'due-trend',
              kind: 'view',
              instanceId: 'due-trend',
              bindings: [{ dashboardField: 'due', panelField: 'dueDate' }],
              layout: { x: 0, y: 0, w: 8, h: 4 },
            },
          ],
        }),
      },
      { requestId: 'board-day' },
    );
    const runtime = await engine.open(saved.id);
    await nextTask();
    if (!(runtime instanceof DashboardViewRuntime))
      throw new Error('expected a dashboard');

    expect(
      runtime.setFilters({
        values: {
          due: {
            type: 'absolute',
            from: '2026-01-01T08:00',
            to: '2026-01-10T07:00',
          },
        },
        from: { due: 'due-trend' },
      }),
    ).toEqual([]);
    // Both edge days fall inside 2026-01-01..2026-01-10 even though the
    // host-written window carries times of day inside those days.
    expect(
      runtime.pressed('due-trend', { dueDate: Date.UTC(2025, 11, 31, 15) }),
    ).toBe(true);
    expect(
      runtime.pressed('due-trend', { dueDate: Date.UTC(2026, 0, 9, 15) }),
    ).toBe(true);
    expect(
      runtime.pressed('due-trend', { dueDate: Date.UTC(2025, 11, 30, 15) }),
    ).toBe(false);
    expect(
      runtime.pressed('due-trend', { dueDate: Date.UTC(2026, 0, 10, 15) }),
    ).toBe(false);
    runtime.dispose();
  });

  it('validates a board date window at the finest grain among wired panel fields (#8060)', async () => {
    const base = ordersDefinition();
    const def: DataViewDefinition = {
      ...base,
      fields: [
        ...base.fields,
        {
          name: 'dueDate',
          label: 'Due',
          kind: 'date',
          temporal: { type: 'date' },
        },
        {
          name: 'settledAt',
          label: 'Settled',
          kind: 'datetime',
          temporal: { type: 'epoch', timeUnit: TimeUnit.SECONDS },
        },
      ],
      analysis: {
        count: true,
        fields: [
          ...(base.analysis?.fields ?? []),
          {
            field: 'dueDate',
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            functions: [],
            dateUnits: [AggregationDateUnit.DAY],
          },
        ],
      },
    };
    const dayView: ViewInstance = {
      id: 'due-trend',
      definitionId: 'orders',
      title: 'Due trend',
      scope: 'shared',
      revision: '1',
      config: analysisConfig({
        groups: [
          {
            alias: 'dueDate',
            field: 'dueDate',
            type: AggregationGroupType.DATE_HISTOGRAM,
            unit: DAY,
          },
        ],
        chart: {
          type: 'bar',
          cartesian: { x: 'dueDate', series: [{ metric: 'orders' }] },
        },
      }),
    };
    const sameDayReversed: FilterValue = {
      type: 'absolute',
      from: '2026-01-01T08:00',
      to: '2026-01-01T07:00',
    };
    const nextDayReversed: FilterValue = {
      type: 'absolute',
      from: '2026-01-02T07:00',
      to: '2026-01-01T08:00',
    };
    const sameSecondReversed: FilterValue = {
      type: 'absolute',
      from: '2026-01-01T08:00:00.900Z',
      to: '2026-01-01T08:00:00.100Z',
    };

    const openBoard = async (config: DashboardViewConfig) => {
      const source = testSource({
        aggregate: vi.fn(() => Promise.resolve({ rows: [] })),
      });
      const store = new MemoryViewStore({ instances: [dayView] });
      const engine = new ViewEngine({
        resources: resourcesOf([def, overviewDefinition()], () => source),
        store,
        environment: { ...testEnvironment().environment, timeZone: TOKYO },
      });
      const saved = await store.create(
        {
          definitionId: 'overview',
          title: 'Board',
          scope: 'shared',
          config,
        },
        { requestId: `board-${Math.random()}` },
      );
      const runtime = await engine.open(saved.id);
      await nextTask();
      if (!(runtime instanceof DashboardViewRuntime))
        throw new Error('expected a dashboard');
      return runtime;
    };

    // 1. All wired panel fields kept as days -> day grain (admits same-day
    //    times, refuses inverted days), both in setFilters and default config.
    const dayOnlyConfig = dashboardConfig({
      fields: [
        { name: 'due', label: 'Due', kind: 'date', default: sameDayReversed },
      ],
      panels: [
        {
          id: 'p-day',
          kind: 'view',
          instanceId: 'due-trend',
          bindings: [{ dashboardField: 'due', panelField: 'dueDate' }],
          layout: { x: 0, y: 0, w: 8, h: 4 },
        },
      ],
    });
    const refs = new Map([
      ['due-trend', { instance: dayView, definition: def, fields: def.fields }],
    ]);
    expect(
      validateDashboard(dayOnlyConfig, 'shared', refs, builtinFieldKindRegistry)
        .filter(found => found.severity === 'error')
        .map(found => found.code),
    ).toEqual([]);

    const dayRuntime = await openBoard(dayOnlyConfig);
    expect(dayRuntime.setFilters({ values: { due: sameDayReversed } })).toEqual(
      [],
    );
    expect(
      dayRuntime
        .setFilters({ values: { due: nextDayReversed } })
        .map(found => found.code),
    ).toEqual(['filter.value.inverted-range']);
    dayRuntime.dispose();

    // 2. Mixed date + instant panel fields -> finest grain is instant.
    const mixedRuntime = await openBoard(
      dashboardConfig({
        fields: [{ name: 'due', label: 'Due', kind: 'date' }],
        panels: [
          {
            id: 'p-day',
            kind: 'view',
            instanceId: 'due-trend',
            bindings: [{ dashboardField: 'due', panelField: 'dueDate' }],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
          {
            id: 'p-instant',
            kind: 'view',
            instanceId: 'due-trend',
            bindings: [{ dashboardField: 'due', panelField: 'createdAt' }],
            layout: { x: 6, y: 0, w: 6, h: 4 },
          },
        ],
      }),
    );
    expect(
      mixedRuntime
        .setFilters({ values: { due: sameDayReversed } })
        .map(found => found.code),
    ).toEqual(['filter.value.inverted-range']);
    mixedRuntime.dispose();

    // 3. Mixed date + epoch-seconds panel fields -> finest grain is second.
    const secondsRuntime = await openBoard(
      dashboardConfig({
        fields: [{ name: 'due', label: 'Due', kind: 'datetime' }],
        panels: [
          {
            id: 'p-day',
            kind: 'view',
            instanceId: 'due-trend',
            bindings: [{ dashboardField: 'due', panelField: 'dueDate' }],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
          {
            id: 'p-sec',
            kind: 'view',
            instanceId: 'due-trend',
            bindings: [{ dashboardField: 'due', panelField: 'settledAt' }],
            layout: { x: 6, y: 0, w: 6, h: 4 },
          },
        ],
      }),
    );
    expect(
      secondsRuntime.setFilters({ values: { due: sameSecondReversed } }),
    ).toEqual([]);
    expect(
      secondsRuntime
        .setFilters({ values: { due: sameDayReversed } })
        .map(found => found.code),
    ).toEqual(['filter.value.inverted-range']);
    secondsRuntime.dispose();

    // 4. Unwired board date filter -> instant grain.
    const unwiredRuntime = await openBoard(
      dashboardConfig({
        fields: [{ name: 'due', label: 'Due', kind: 'date' }],
        panels: [],
      }),
    );
    expect(
      unwiredRuntime
        .setFilters({ values: { due: sameDayReversed } })
        .map(found => found.code),
    ).toEqual(['filter.value.inverted-range']);
    unwiredRuntime.dispose();
  });
});
