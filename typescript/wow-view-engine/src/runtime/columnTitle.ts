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
 * What a column is headed by, in the words of whoever shows it: a surface's
 * catalogue, or the package's own where a file is written without one
 * (`fileWords`).
 */

import {
  DEFAULT_APPROXIMATE_METRICS,
  isDateCell,
  AggregationFunctions,
  AggregationMetricTypes,
  type AggregationDatePartName,
  type AggregationDateUnitName,
  type Issue,
  type SummaryFunction,
} from '../model/index.js';
import {
  DEFAULT_MISSING_KEY,
  wordReferences,
  type MetricCondition,
  type MetricFunction,
} from '../analysis/index.js';
import type { FileWordKey } from './reading/words.js';

/** The words a title is composed of; a surface's `MessageFormatters` are. */
export interface TitleWords {
  label(key: FileWordKey, params?: Issue['params']): string;
  /** A definition's own words, a key in them said as it is shown here. */
  say(value: string): string;
}

/**
 * What a summary function is called under a column of these values.
 *
 * `MIN` of a number is its smallest and `MIN` of a moment is its earliest —
 * one word each, in the vocabulary of what is being summarised, rather than
 * one word stretched over both. The reading decides, because the reading is
 * what the column shows; every other function keeps its one name. A record
 * column's summary and an analysis metric are named by this one rule, so the
 * latest of a datetime is 「最晚」 under a record column, in an analysis
 * header and in the tray's summary select alike.
 */
export function summaryFunctionKey(
  fn:
    | SummaryFunction
    | Exclude<MetricFunction, typeof AggregationMetricTypes.DERIVED>,
  cell?: string,
): FileWordKey {
  return (fn === AggregationFunctions.MIN || fn === AggregationFunctions.MAX) &&
    isDateCell(cell)
    ? `label.summary.fn.date.${fn}`
    : `label.summary.fn.${fn}`;
}

/**
 * What an analysis column is called on screen.
 *
 * A group is its field — and a time group says what one of its rows spans,
 * 「创建时间（按日）」, because a bucket key reads as a moment and a column of
 * 「9月1日」 does not say whether each row is that day or that month. A metric
 * is two words the kernel hands over separately — the field and the summary
 * — because only a catalogue knows their order: 「金额的平均」 and "Average
 * of Amount" are the same header. Composing it
 * here is what makes two summaries of one field two different headers, where
 * the alias (`amount_1`) named the machine and the label named them both the
 * same. A count is neither: it counts records rather than summarising a
 * field, so it says so in one word.
 *
 * A metric the source estimates wears 「≈」 in front of it (D20 口径): the
 * types in `estimated`, which the projection reads off what the source says
 * it estimates (`AnalysisProjection.approximate`, from
 * `AnalysisCapability.approximate` — a descriptor's `analysis.approximate`,
 * percentiles when nothing says otherwise). A p95
 * that prints to two decimals beside an exact sum reads as exact — the sign
 * is one character and travels everywhere the header does, the chart's axis
 * and legend included. The word behind the sign is
 * `label.analysis.approximate`, which the table header's tooltip and
 * description carry (`SortableHeader`'s `note`).
 *
 * A metric with a condition of its own says it after a 「·」 (D20 显示名):
 * 「金额的总和 · 已发运」 when the condition keeps one value of one field,
 * 「金额的总和 · 有条件」 otherwise (`metricCondition`). Without it a sum over
 * the shipped orders wore the header of a sum over all of them, and a
 * region with none shipped read as a region with no sales.
 */
export function columnTitle(
  column: {
    label: string;
    function?: MetricFunction;
    /**
     * Whether the source estimates it (`AnalysisColumnView.approximate`);
     * left out, read off `estimated`.
     */
    approximate?: boolean;
    named?: true;
    /** The reading of the values under it: a date's `MIN` is its earliest. */
    cell?: string;
    /** A time group's granularity: what one of its rows spans. */
    dateUnit?: AggregationDateUnitName;
    /** A calendar part group's part: what its rows fold together. */
    datePart?: AggregationDatePartName;
    /** A metric's own condition: the one value it keeps, when it is one. */
    condition?: Pick<MetricCondition, 'value'>;
  },
  messages: TitleWords,
  /**
   * The metric types the source estimates (`AnalysisProjection.approximate`);
   * percentiles where the caller holds no view.
   */
  estimated: readonly string[] = DEFAULT_APPROXIMATE_METRICS,
): string {
  // A name the analyst gave is the whole title (D20 显示名), 「≈」 aside: the
  // name does not make an estimated number exact. A derived
  // metric's text marks each metric it refers to (`metricReferenceText`);
  // each is worded as that metric's own column is, condition included.
  // A key in it is said here, where the title is shown (D2).
  const label = messages.say(
    wordReferences(column.label, (fn, referenced, condition) =>
      columnTitle(
        {
          label: referenced,
          function: fn,
          ...(condition ? { condition } : {}),
        },
        messages,
        // An exact derived metric has no estimated operand, whatever the
        // types a caller without the source's list takes for estimates.
        column.approximate === false ? [] : estimated,
      ),
    ),
  );
  const approximate =
    column.approximate ??
    (column.function !== undefined && estimated.includes(column.function));
  if (column.named) return approximate ? estimatedTitle(label) : label;
  if (column.function === undefined) {
    if (column.datePart !== undefined)
      return messages.label(`label.analysis.part.${column.datePart}`, {
        field: label,
      });
    return column.dateUnit === undefined
      ? label
      : messages.label(`label.analysis.dated.${column.dateUnit}`, {
          field: label,
        });
  }
  // A derived metric is arithmetic over other metrics: no field stands behind
  // it, so its stored name is all there is to show.
  if (column.function === AggregationMetricTypes.DERIVED)
    return approximate ? estimatedTitle(label) : label;
  const title =
    column.function === AggregationMetricTypes.COUNT
      ? messages.label('label.analysis.row-count')
      : messages.label('label.summary.of', {
          field: label,
          fn: messages.label(summaryFunctionKey(column.function, column.cell)),
        });
  return conditionedTitle(
    approximate ? estimatedTitle(title) : title,
    column.condition,
    messages,
  );
}

/** A metric's title and, after a 「·」, the condition it counts under. */
export function conditionedTitle(
  metric: string,
  condition: Pick<MetricCondition, 'value'> | undefined,
  messages: TitleWords,
): string {
  if (condition === undefined) return metric;
  return condition.value === undefined
    ? messages.label('label.analysis.metric-conditioned', { metric })
    : messages.label('label.analysis.metric-where', {
        metric,
        value: condition.value,
      });
}

/** The one character that says a number is not exact. */
const APPROXIMATELY = '≈';

/**
 * The words of an estimated number, marked 「≈」 — once: a derived metric's
 * text already carries the mark on the operand that is estimated.
 */
export function estimatedTitle(words: string): string {
  return isEstimatedTitle(words) ? words : `${APPROXIMATELY} ${words}`;
}

/**
 * Whether a title says its number is estimated. Every title is composed by
 * `columnTitle`, which marks exactly those, so a drawing that holds a title
 * need not be handed the column as well.
 */
export function isEstimatedTitle(title: string | undefined): boolean {
  return title?.includes(APPROXIMATELY) === true;
}

/**
 * The bucket of records with no value, in the surface's words — 「（空）」 —
 * when `value` is the engine's sentinel key for a group that keeps one
 * (`AnalysisColumnView.missingKey`); `undefined` for any other value.
 *
 * The sentinel is a stored key, one string in every language, because it
 * travels to Wow and back as the bucket's own key; what a reader sees is the
 * interface's to say. A key the analyst wrote themselves — 「未上报城市」 —
 * is their name for the bucket and reads as written, and a value that only
 * spells the sentinel on a group without one is some record's own value.
 */
export function missingText(
  value: unknown,
  column: { missingKey?: string; role?: 'group' | 'metric' },
  messages: TitleWords,
): string | undefined {
  // A group whose key is nothing at all is the records with no value too:
  // a date dimension keeps no sentinel key, and its bucket of records with
  // no date came back unnamed — a blank tick, a blank first cell,
  // 「从 2024年 Q3 到 ，」 (second review R2-P1-4).
  const none = column.role === 'group' && value == null;
  return none || (value === DEFAULT_MISSING_KEY && column.missingKey === value)
    ? messages.label('label.analysis.missing-group')
    : undefined;
}
