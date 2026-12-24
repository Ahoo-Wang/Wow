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

import { describe, expect, it } from 'vitest';
import {
  AggregationDateUnit,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  type AnalysisViewConfig,
  type RecordData,
} from '../src/index.js';
import {
  drillGroups,
  projectAnalysis,
  resultSpan,
  shapeChart,
} from '../src/analysis/index.js';
import { consecutive, withoutHoles } from '../src/analysis/timeAxis.js';
import { drillSpan } from '../src/analysis/drill.js';
import { analysisConfig, dailyOrdersDefinition } from './fixtures.js';

/**
 * Java's ZoneId accepts spellings (`UTC+8`, `GMT+8`, `Z`) and newer IANA
 * zones that the browser's `Intl.DateTimeFormat` refuses with `RangeError`
 * (#10778). The rows and charts must still render, leaving out only what
 * requires reading that zone's clock (ongoing-bucket mark, hole filling,
 * period span, and bucket-range drill).
 */
describe('date dimension in a time zone the browser cannot read (#10778)', () => {
  const def = dailyOrdersDefinition();
  const day1 = Date.UTC(2026, 8, 18, 16, 0, 0); // 2026-09-19T00:00+08:00
  const day2 = Date.UTC(2026, 8, 19, 16, 0, 0); // 2026-09-20T00:00+08:00
  const day3 = Date.UTC(2026, 8, 21, 16, 0, 0); // 2026-09-22T00:00+08:00 (gap)
  const now = new Date(Date.UTC(2026, 8, 21, 20, 0, 0));

  const configFor = (
    timeZone: string,
    chart?: AnalysisViewConfig['chart'],
  ): AnalysisViewConfig =>
    analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          timeZone,
        },
      ],
      metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }],
      ...(chart ? { chart } : {}),
    });

  const rows: RecordData[] = [
    { day: day1, orders: 10 },
    { day: day3, orders: 20 },
  ];

  it.each(['UTC+8', 'UTC+08:00', 'GMT+8', 'Z', 'Mars/Olympus'])(
    'projects rows without throwing for %s and leaves out the unfinished mark',
    zone => {
      const config = configFor(zone);
      const view = projectAnalysis(def, config, rows, {
        context: { now, timeZone: 'UTC' },
      });
      expect(view.rows).toHaveLength(2);
      expect(view.rows[0]?.orders).toBe(10);
      expect(
        view.columns.find(c => c.alias === 'day')?.unfinished,
      ).toBeUndefined();
    },
  );

  it('draws charts and degrades time-axis helpers without throwing for UTC+8', () => {
    const lineConfig = configFor('UTC+8', {
      type: 'line',
      cartesian: { x: 'day', series: [{ metric: 'orders' }] },
    });
    const view = projectAnalysis(def, lineConfig, rows, {
      context: { now, timeZone: 'UTC' },
    });
    const line = shapeChart(lineConfig, view.rows, undefined, {
      now,
      timeZone: 'UTC',
    });
    expect(line?.type).toBe('cartesian');
    if (line?.type === 'cartesian') {
      expect(line.points.map(point => point.x)).toEqual([day1, day3]);
      expect(line.unfinished).toBeUndefined();
    }

    const metricConfig = configFor('UTC+8', {
      type: 'metric',
      metric: { metric: 'orders', trend: { x: 'day' } },
    });
    const card = shapeChart(metricConfig, view.rows, undefined, {
      now,
      timeZone: 'UTC',
    });
    expect(card?.type).toBe('metric');

    const calendarConfig = configFor('UTC+8', {
      type: 'calendar',
      calendar: { date: 'day', value: 'orders' },
    });
    const cal = shapeChart(calendarConfig, view.rows, undefined, {
      now,
      timeZone: 'UTC',
    });
    expect(cal?.type).toBe('calendar');

    const group = lineConfig.groups[0]!;
    if (group.type !== AggregationGroupType.DATE_HISTOGRAM)
      throw new Error('expected date histogram');
    expect(
      withoutHoles(
        rows,
        r => r.day,
        group,
        'UTC',
        k => ({ day: k, orders: 0 }),
      ),
    ).toEqual(rows);
    expect(
      consecutive(
        [
          { day: day1, orders: 10 },
          { day: day2, orders: 15 },
        ],
        r => r.day,
        group,
        'UTC',
      ),
    ).toBe(false);
    expect(resultSpan(rows, lineConfig.groups, 'createdAt', 'UTC')).toBeNull();
  });

  it('refuses bucket drill and brush span cleanly instead of throwing for UTC+8', () => {
    const config = configFor('UTC+8');
    const context = { timeZone: 'UTC' };
    expect(
      drillGroups(
        config,
        def.fields,
        builtinFieldKindRegistry,
        rows[0]!,
        context,
      ),
    ).toBeNull();
    expect(
      drillSpan(
        config,
        def.fields,
        builtinFieldKindRegistry,
        rows[0]!,
        rows[1]!,
        context,
      ),
    ).toBeNull();
  });

  it('still computes unfinished mark, holes, span, and drill for readable zones (+08:00)', () => {
    const config = configFor('+08:00');
    const view = projectAnalysis(def, config, rows, {
      context: { now, timeZone: 'UTC' },
    });
    expect(view.columns.find(c => c.alias === 'day')?.unfinished).toBe(day3);
    const group = config.groups[0]!;
    if (group.type !== AggregationGroupType.DATE_HISTOGRAM)
      throw new Error('expected date histogram');
    expect(
      consecutive(
        [
          { day: day1, orders: 10 },
          { day: day2, orders: 15 },
        ],
        r => r.day,
        group,
        'UTC',
      ),
    ).toBe(true);
    expect(resultSpan(rows, config.groups, 'createdAt', 'UTC')).toBeGreaterThan(
      0,
    );
    expect(
      drillGroups(config, def.fields, builtinFieldKindRegistry, rows[0]!, {
        timeZone: 'UTC',
      }),
    ).not.toBeNull();
  });
});
