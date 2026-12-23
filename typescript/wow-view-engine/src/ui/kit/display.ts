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
  DEFAULT_APPROXIMATE_METRICS,
  isDateCell,
  isExactNumberText,
  AggregationFunctions,
  AggregationMetricTypes,
  type AggregationDatePartName,
  type AggregationDateUnitName,
  type RecordData,
  type NumberFormat,
  type SummaryFunction,
} from '../../model/index.js';
import {
  DEFAULT_MISSING_KEY,
  wordReferences,
  type MetricCondition,
  type MetricFunction,
} from '../../analysis/index.js';
import { recordValue } from '../../record/index.js';
import type { CsvCell } from '../../record/export.js';
import {
  displayValue,
  type DisplayContext,
  type DisplayField,
  type ElementTitleField,
} from '../../runtime/reading/display.js';
import { effectiveOptions } from '../../runtime/reading/options.js';
import { formatNumber } from '../../runtime/reading/numbers.js';
import type { MessageKey } from './messages.js';
import type { MessageFormatters } from './MessagesProvider.js';
import { conditionedTitle } from './conditionedTitle.js';
import { estimatedTitle } from './estimated.js';
import { badgeEntries, type BadgeEntry } from './badges.js';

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
): MessageKey {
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
  messages: MessageFormatters,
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
  messages: MessageFormatters,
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

/**
 * A value an analysis shows when its field's kind has nothing to add: a number
 * as `formatNumber` prints it; a boolean in the catalogue's words; anything
 * else as text. A table cell, a chart axis and a tooltip read the same, so a
 * currency metric is not a bare number on the axis.
 */
export function valueText(
  value: unknown,
  messages: MessageFormatters,
  format?: NumberFormat,
  locale?: string,
): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'number' || typeof value === 'bigint')
    return formatNumber(value, format, locale);
  if (typeof value === 'boolean')
    return messages.label(value ? 'label.value.yes' : 'label.value.no');
  // A number a source sent as its exact text (a whole number past 2^53, a
  // decimal amount), in a column that declared a number format: written as
  // that format says, its currency and its scale, every digit kept (#6904).
  if (typeof value === 'string')
    return format && isExactNumberText(value)
      ? formatNumber(value, format, locale)
      : value;
  return JSON.stringify(value) ?? '';
}

/**
 * One cell as text, for somewhere a React node cannot go — a CSV file, a
 * copied selection, a title attribute.
 *
 * It is the same reading `cellValue` draws and deliberately the same code
 * path: the badges come from `badgeEntries`, the times and enums from
 * `displayValue`, the numbers and booleans from the rules under them. What it
 * drops is only what a node carries and a line of text cannot — a badge is
 * its label, a link is its URL, a clamped paragraph is the whole paragraph.
 * Several badges, several elements or several plain values read as one list
 * joined by the catalogue's separator, the way the cell reads out loud; an
 * array of objects or an object reads as `heldReading` says.
 *
 * An option's label is said through `context.say`: give it (`useSay()`)
 * for a definition written in keys, or the text carries the keys (D2).
 */
export function cellText(
  value: unknown,
  field: DisplayField,
  messages: MessageFormatters,
  context: DisplayContext,
): string {
  return readCell(value, field, messages, context).text;
}

function readCell(
  value: unknown,
  field: DisplayField,
  messages: MessageFormatters,
  context: DisplayContext,
): CsvCell {
  const cell = (text: string, numeric = false): CsvCell => ({
    value,
    text,
    numeric,
  });
  if (value === null || value === undefined) return cell('');
  const held = heldReading(value, field, messages, context);
  if (held)
    return cell('text' in held ? held.text : labelsOf(held.elements, messages));
  const badges = badgeEntries(
    value,
    field,
    context.say,
    effectiveOptions(field, context),
  );
  if (badges) return cell(labelsOf(badges, messages));
  // A list of plain values, one reading each: an enum's labels, a list of
  // dates each in the surface's zone — never `["a","b"]`.
  if (Array.isArray(value))
    return cell(
      value
        .map(item => cellText(item, field, messages, context))
        .join(messages.label('label.filter.join')),
    );
  const shown = displayValue(value, field, context);
  if (shown !== undefined) return cell(shown);
  if (typeof value === 'number' || typeof value === 'bigint')
    return cell(formatNumber(value, field.numberFormat, context.locale), true);
  return cell(
    valueText(value, messages, field.numberFormat, context.locale),
    typeof value === 'string' &&
      field.numberFormat !== undefined &&
      isExactNumberText(value),
  );
}

/**
 * Several readings as one line, joined by the catalogue's list separator —
 * 「、」 in Chinese, ", " in English — the one every read-out list in this
 * package is joined by.
 */
export function labelsOf(
  entries: readonly BadgeEntry[],
  messages: MessageFormatters,
): string {
  return entries
    .map(entry => entry.label)
    .join(messages.label('label.filter.join'));
}

/**
 * What a value holding structure reads as: an array of objects, or an
 * object. `undefined` for anything else — a scalar, or a list of scalars —
 * which the readings after it answer.
 *
 * **Never as JSON.** On the Wow event stream the events of one stream sit in
 * an array `body` of objects, each carrying its payload; written out, one
 * cell held a stack trace and pushed the table far off the screen, while
 * saying nothing an operator asked — which step was this? So:
 *
 * - with an element title declared, the array reads as **its elements**,
 *   each by that field and the way that field reads (`elements`): an enum
 *   element field wears its option's label and tone, a string its text. One
 *   entry per element, as a list of tags is one badge per tag: joined into
 *   one they would read as one name with a comma in it. An element whose
 *   title is empty is still an element, and reads as untitled rather than
 *   dropping out of the count;
 * - without one, it reads as **how many** it holds — 「3 项」 — which is true,
 *   short, and all that can be said without knowing what an element is;
 * - an object that is not an array reads as how many fields it holds, for
 *   the same reason, unless the field names a title, when it is the one
 *   element it is.
 *
 * An empty array or object holds nothing and reads as nothing, as an empty
 * list of tags draws no badge.
 */
export function heldReading(
  value: unknown,
  field: DisplayField,
  messages: MessageFormatters,
  context: DisplayContext,
): { elements: BadgeEntry[] } | { text: string } | undefined {
  const title = field.elementTitle;
  if (Array.isArray(value)) {
    if (title)
      return {
        elements: value.map(element =>
          elementEntry(element, title, messages, context),
        ),
      };
    if (!value.some(isStructured)) return undefined;
    return { text: countText(value.length, 'items', messages) };
  }
  if (!isStructured(value)) return undefined;
  if (title)
    return { elements: [elementEntry(value, title, messages, context)] };
  return { text: countText(Object.keys(value).length, 'fields', messages) };
}

/** One element, by its title field: that field's label and, for a single choice, its tone. */
function elementEntry(
  element: unknown,
  title: ElementTitleField,
  messages: MessageFormatters,
  context: DisplayContext,
): BadgeEntry {
  const value = isStructured(element)
    ? recordValue(element as RecordData, title.name)
    : undefined;
  const label =
    cellText(value, title, messages, context) ||
    messages.label('label.value.untitled');
  const badges = badgeEntries(
    value,
    title,
    context.say,
    effectiveOptions(title, context),
  );
  const tone = badges?.length === 1 ? badges[0].tone : undefined;
  return { value, label, ...(tone ? { tone } : {}) };
}

function countText(
  count: number,
  noun: 'items' | 'fields',
  messages: MessageFormatters,
): string {
  if (count === 0) return '';
  return messages.label(`label.value.${noun}`, { count });
}

/** An object a reader would otherwise see as JSON: a record, or a list. */
function isStructured(value: unknown): value is object {
  return typeof value === 'object' && value !== null;
}

/**
 * One cell as a CSV file holds it: the screen's reading (`cellText`), except
 * a number the screen reads as a number and no format was declared for, which
 * is written as the number it is: a `number`, a `bigint` and a number's exact
 * text alike (`isExactNumberText`).
 *
 * On screen such a number is grouped for the reader — 534,897 — but a CSV is
 * read by a spreadsheet, and `534,897` in a CSV is a string no column sums.
 * A number whose field *declares* a format (a currency, a percentage) keeps
 * it: the author said how it reads, and the file says the same. One whose
 * reading comes from the source's semantics instead (`numeric`: a decimal,
 * money) is written as the number it is, and money's currency goes in a
 * column of its own beside it (`currencyCsvText`) — a column of `¥1,204.50`
 * and `JP¥1,205` is text no spreadsheet adds up, nor tells apart.
 */
export function csvCellText(
  value: unknown,
  field: DisplayField,
  messages: MessageFormatters,
  context: DisplayContext,
): string {
  return csvCell(value, field, messages, context).text;
}

/** One CSV cell with whether its text is the number's own reading (`CsvCell.numeric`). */
export function csvCell(
  value: unknown,
  field: DisplayField,
  messages: MessageFormatters,
  context: DisplayContext,
): CsvCell {
  // A number the screen reads as something else is that in the file too: a
  // time, a choice's label, a reference's name. A list is `readCell`'s, which
  // joins its entries in the catalogue's way.
  const shown = Array.isArray(value)
    ? undefined
    : displayValue(value, field, context);
  if (shown !== undefined) return { value, text: shown, numeric: false };
  // Written raw unless the author's own format decides how it reads.
  if (!(field.numberFormat && !field.numeric)) {
    if (typeof value === 'number')
      return {
        value,
        text: Number.isFinite(value) ? String(value) : '',
        numeric: true,
      };
    if (typeof value === 'bigint')
      return { value, text: String(value), numeric: true };
    if (isExactNumberText(value)) return { value, text: value, numeric: true };
  }
  return readCell(value, field, messages, context);
}
