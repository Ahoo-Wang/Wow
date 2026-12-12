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
 * A value nothing measured reaches no mark as a number (#7900). An average
 * over no record is null in the kernel's answer (kernels.md Q14: 「没有记录
 * 的平均数不是一个数」), and the projection writes null itself for a metric
 * out of the question's dates and for a sum of several currencies. Every
 * family reads a row's number through `measure` or the config's reader
 * (`metricReader`, `rowReader`), which have no 0 to give for it: a family
 * leaves the row out and counts it, keeps its place with no number, or holds
 * the null its own data type names.
 *
 * The table runs every family of `FAMILY_RULES` — a family added to the
 * model is a compile error here until it has a row — with a null in each
 * metric position in turn, and asks what number the chart gives the cell
 * nothing measured: none.
 */

import { describe, expect, it } from 'vitest';
import type { AnalysisMetric, RecordData } from '../src/index.js';
import type { ChartFamily } from '../src/model/chart.js';
import { shapeChart } from '../src/analysis/chart.js';
import { FAMILY_RULES } from '../src/analysis/familyRules.js';
import { withProjectedNulls } from '../src/analysis/chartRows.js';
import { analysisConfig } from './fixtures.js';
import { CASES, sum, type Case } from './fixtures/chartFamilyCases.js';

const shape = (entry: Case, rows: RecordData[]) =>
  shapeChart(
    analysisConfig({
      groups: entry.groups,
      metrics: entry.metrics.map(sum) as [AnalysisMetric, ...AnalysisMetric[]],
      sort: [],
      chart: entry.chart,
    }),
    rows,
    undefined,
    { timeZone: 'UTC' },
  );

const rowsOfTheTable = (Object.keys(FAMILY_RULES) as ChartFamily[]).flatMap(
  family =>
    CASES[family].flatMap(entry =>
      entry.metrics.map(alias => ({ family, entry, alias })),
    ),
);

describe('a value nothing measured, in every family', () => {
  it('has a row for every family the kernel shapes', () => {
    expect(Object.keys(CASES).sort()).toEqual(Object.keys(FAMILY_RULES).sort());
  });

  it.each(
    rowsOfTheTable.map(row => [row.family, row.entry.name, row.alias, row]),
  )('%s, %s: a null %s gives no number', (_family, _name, alias, { entry }) => {
    const measured = shape(entry, entry.rows);
    // The cell has its number while it is measured, so the question
    // below is never asked of a cell the chart had no place for.
    expect(measured).toBeDefined();
    expect(entry.numbers(measured!, alias).length).toBeGreaterThan(0);

    // An ungrouped question's null is the source's answer over no
    // records, a known 0 where the metric adds (`answeredEmpty`, #7970):
    // there, a null nothing measured is one the projection wrote.
    const rows = entry.rows.map((row, at) =>
      at !== 0
        ? row
        : entry.groups.length === 0
          ? withProjectedNulls(row, [alias])
          : { ...row, [alias]: null },
    );
    const data = shape(entry, rows);
    expect(data).toBeDefined();
    expect(entry.numbers(data!, alias)).toEqual([]);
    // A family that counts what it left out counts this one.
    if (entry.told) expect(entry.told(data!)).toBe(1);
  });
});
