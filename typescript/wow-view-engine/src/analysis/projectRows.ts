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
  AggregationGroupTypes,
  AggregationMetricTypes,
  type AnalysisGroup,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordData,
  type RuntimeLimits,
} from '../model/index.js';
import {
  type RowReader,
  UNMEASURED,
  withProjectedNulls,
  withoutAliases,
} from './chartRows.js';
import type { ColumnCurrency } from './columns.js';
import { analysisProbeLimit } from './limitBounds.js';
import { companionsReading } from './currency.js';

/**
 * The totals row without the metrics the whole range has no value of: an
 * `ANY` is one record's value, which under 「合计」 reads as the whole's.
 * Every other aggregate the ungrouped query answers is the whole's own —
 * a derived one is computed from the operands' wholes, which is right too.
 */
export function wholeOf(
  row: RecordData,
  config: AnalysisViewConfig,
): RecordData {
  const wholeless = config.metrics
    .filter(metric => metric.type === AggregationMetricTypes.ANY)
    .map(metric => metric.alias);
  return wholeless.length === 0 ? row : withoutAliases(row, wholeless);
}

/**
 * The rows with the group of records that have no date last, where the rows
 * run in time — sorted by a date dimension, or not sorted at all — as a time
 * axis draws it (`forwardInTime`). A date dimension keeps no sentinel key
 * (Wow allows one on a single string field only), so the records with no
 * date come back as a bucket of their own with no key, wherever the source
 * put it: second in the table, last on the chart, and the two read as
 * different results (second review R2-P1-4). A table sorted by a metric
 * keeps that order: there the bucket stands where its number puts it.
 */
export function undatedLast(
  config: AnalysisViewConfig,
  rows: RecordData[],
): RecordData[] {
  const first = config.sort[0];
  const group =
    first === undefined
      ? config.groups[0]
      : config.groups.find(one => one.alias === first.alias);
  if (group?.type !== AggregationGroupTypes.DATE_HISTOGRAM) return rows;
  const undated = (row: RecordData) =>
    row[group.alias] === null || row[group.alias] === undefined;
  return rows.some(undated)
    ? [...rows.filter(row => !undated(row)), ...rows.filter(undated)]
    : rows;
}

/**
 * The rows the reader asked for, and what is known about the ones below them
 * — see `AnalysisProjection.truncated` and `AnalysisProjection.atLimit`.
 *
 * The query asked for one row more than the limit, so a result longer than
 * the limit is the probe coming back: more groups exist, and the extra row is
 * dropped rather than shown. A result no longer than the limit is the whole
 * grouping, whatever its length.
 *
 * Where the probe was impossible — the configured limit already on the
 * ceiling — only "exactly full" is left, and that is the one case reported as
 * a maybe.
 *
 * The limit is read as the untrusted number it is. `validateAnalysis` refuses
 * anything but a positive integer, but `projectAnalysis` is exported and a
 * host may project a config nothing admitted; a missing or nonsensical limit
 * means nothing is known about what was left out, which is not the same as
 * knowing nothing was.
 */
export function cutShort(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  result: readonly RecordData[],
  limits: Pick<RuntimeLimits, 'maxAnalysisRows'> | undefined,
): { rows: RecordData[]; truncated: boolean; atLimit?: number } {
  const rows = [...result];
  // An analysis with no groups asks one question and gets one row back, so a
  // limit of one is met by every successful answer and cuts nothing short.
  // Only a grouping can lose rows to a ceiling.
  if (config.groups.length === 0) return { rows, truncated: false };
  const limit = config.limit;
  if (!Number.isInteger(limit) || limit < 1) return { rows, truncated: false };

  const kept = rows.slice(0, limit);
  if (analysisProbeLimit(definition, config, limits) > limit)
    return { rows: kept, truncated: result.length > limit };
  // No probe: the limit is the ceiling. A source that answered past a ceiling
  // it cannot have honoured still filled the limit, and the reader still sees
  // exactly `limit` rows.
  return {
    rows: kept,
    truncated: false,
    ...(result.length >= limit ? { atLimit: limit } : {}),
  };
}

/**
 * A row with every metric whose records are in several currencies taken
 * out: a sum of yuan and yen is no amount, so it reaches no cell, bar or
 * card as one. The companions stay, so a reader is told why it is blank,
 * and the null is marked as the projection's (`withProjectedNulls`): the
 * bucket had records, so a source-filled histogram does not read it as 0.
 */
export function settleRow(
  row: RecordData,
  currencies: ReadonlyMap<string, ColumnCurrency>,
  read: RowReader,
): RecordData {
  const mixed = [...currencies]
    .filter(
      ([alias, currency]) =>
        read(row, alias) !== UNMEASURED &&
        companionsReading(row, currency.companions)?.type === 'mixed',
    )
    .map(([alias]) => alias);
  return withProjectedNulls(row, mixed);
}

/**
 * The values each group's field lists, in the host's order, by the group's
 * alias (`ShapeContext.valueOrder`); a group over a field that lists none is
 * left out.
 */
export function listedValues(
  groups: readonly AnalysisGroup[],
  byName: ReadonlyMap<string, FieldDefinition>,
): Record<string, (string | number)[]> {
  return Object.fromEntries(
    groups.flatMap(group => {
      const options =
        group.field === undefined
          ? undefined
          : byName.get(group.field)?.options;
      return options && options.length > 0
        ? [[group.alias, options.map(option => option.value)]]
        : [];
    }),
  );
}
