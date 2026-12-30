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

import { useMemo } from 'react';
import type { AnalysisColumnView } from '../../analysis/index.js';
import type {
  ChartSpec,
  FieldTone,
  FunnelStages,
  NumberFormat,
  RecordData,
} from '../../model/index.js';
import {
  AggregationMetricTypes,
  AggregationFunctions,
} from '../../model/index.js';
import { inCurrency } from '../../model/currency.js';
import type { PickAnchor } from '../kit/anchor.js';
import { bandText } from '../kit/band.js';
import { columnTitle, missingText, valueText } from '../kit/display.js';
import { displayValue } from '../../runtime/reading/display.js';
import { typedOr } from '../kit/estimated.js';
import { compactFormat, formatPoints } from '../kit/numbers.js';
import { formatNumber } from '../../runtime/reading/numbers.js';
import {
  useViewMessages,
  type MessageFormatters,
} from '../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { formatTick } from './axis.js';
import type { DateTicks } from './dateTicks.js';

/**
 * A value as its column shows it, by the alias the chart read it from.
 *
 * It labels both halves of a chart: a category on an axis or in a legend, and
 * a measured number on a tick, in a tooltip or on a bar. They go through one
 * function on purpose — a table showing ¥1,234.00 beside a tooltip showing
 * 1234 is two readings of one number, and only one of them is the column's.
 */
export type ValueLabel = (
  alias: string | undefined,
  value: unknown,
  /**
   * Written short, where room is scarce: a tick, a label over a bar. Only a
   * number is shortened, and still in its column's format — 「¥1,110万」 in
   * Chinese and `CN¥11.1M` in English (`compactFormat`); a tooltip, the
   * reading table and the table layout keep the whole number. A `tick` is
   * short too, with the digits it takes to be itself (`formatTick`).
   */
  compact?: boolean | 'tick',
  /**
   * Row-specific ISO 4217 currency code for money whose currency each record
   * holds when rows differ in currency (#8019).
   */
  currency?: string,
) => string;

/** What `AnalysisChart` hands whichever family the data asked for. */
/**
 * Told which group of the result a mark stands for when it is pressed, and
 * where — the mark's element, or the point pressed — so the follow-up menu
 * opens against it. Left out, marks are not pressable.
 * @experimental
 */
export type OnPick = (
  row: RecordData,
  anchor: PickAnchor,
  /**
   * Where the keyboard goes back to when the menu closes: the table row that
   * was pressed. A mark is not focusable and leaves nothing to return to,
   * and the anchor is no longer that row — it is the cell or the point the
   * menu hangs from — so the two are said apart.
   */
  origin?: HTMLElement,
  /**
   * The press is a span, not one group (D33 Q52): every bucket of a time
   * axis from `row`'s through this one's — a brush along the axis, or a
   * second row of the table picked with Shift. The follow-up menu reads the
   * two as one range (`AnalysisResultController.followUp`).
   */
  through?: RecordData,
) => void;

export interface FamilyProps<D> {
  data: D;
  spec?: ChartSpec;
  className?: string;
  onPick?: OnPick;
  label: ValueLabel;
  /**
   * A change in a column's own terms, signed (`useChangeAmount`); left
   * out, the value as its column reads it, with its sign.
   */
  change?: ChangeAmount;
  /** An alias as its column is titled; `undefined` when no column holds it. */
  column: ColumnTitle;
  /**
   * The short ticks of a time axis (`useDateTicks`): an axis of dates
   * writes 「9月1日」 with the year only where it changes. Left out, every
   * tick reads as its column does.
   */
  dateTicks?: DateTicks;
  /**
   * What is drawn, in one line: the name of the `role="img"` every family's
   * drawing is (`EChart`'s `chart-plot`). The metric card is the exception:
   * its value is already text, so only its sparkline is a picture.
   */
  name: string;
  /**
   * Whether a column's numbers add up across groups — a count, a sum — so a
   * whole written over them (a donut's centre) is a number at all: the
   * total of some averages is not an average of anything.
   */
  adds?: (alias: string | undefined) => boolean;
  /**
   * The rows are not every group: some are past the limit or may be, some
   * 「只保留」 dropped, some the source may have hidden (`groupsLeftOut`). A
   * family that draws a whole, or shares of one, says that it is of the
   * groups shown.
   */
  cutShort?: boolean;
  /**
   * The result's columns, so tooltips and plot notes can read date-column
   * period marks (`AnalysisColumnView.cutPeriods`, `unfinished`).
   */
  columns?: readonly AnalysisColumnView[];
  /**
   * Quiet notes naming cut periods drawn across the chart's date dimensions
   * and any ongoing period not marked elsewhere (`chartPeriodNotes`, #10310).
   */
  periodNotes?: readonly string[];
  /**
   * The group a press set the board's filter to (D22 I): a family that can
   * say which of its marks stands for a group draws the others faint
   * (`faded`); left out, every mark as it is.
   */
  highlight?: (row: RecordData) => boolean;
  /** A filled-in value as the tooltip says it (`useFilledNote`). */
  filled?: FilledNote;
  /**
   * What a series or a slice standing for one group value is called
   * (`useSeriesName`); left out, the value as its column reads it.
   */
  seriesName?: SeriesName;
  /**
   * The tone the definition gave a group value (`FieldOption.tone`,
   * `useToneOf`): a family that colours by category paints a toned one in
   * its role colour, as its badge is (`toneColor`).
   */
  toneOf?: ToneOf;
  /**
   * The series the reader switched off in the legend, by key — a family
   * with a legend of series draws them nowhere else (`CartesianContext`).
   */
  hidden?: ReadonlySet<string>;
  /** Switches a series off or back on; left out, the legend is text. */
  onToggleSeries?: (key: string) => void;
  /**
   * Whether a long axis zooms by gesture as well as by its slider: a
   * workbench's chart, not a dashboard panel's (`zoomOption`).
   */
  zoomGestures?: boolean;
  /**
   * What a zoom belongs to (`EChart`'s `zoomFor`): the result before its
   * keys are said in the current wording, so a wording change or a new
   * messages object keeps the reader's zoom window (#9103). Defaults to
   * `data`.
   */
  zoomFor?: unknown;
}

/** Looks up a column by its alias, returning `undefined` for an unset alias. */
export function columnLookup(
  columns: readonly AnalysisColumnView[] | undefined,
): (alias: string | undefined) => AnalysisColumnView | undefined {
  const byAlias = new Map(
    (columns ?? []).map(column => [column.alias, column]),
  );
  return alias => (alias === undefined ? undefined : byAlias.get(alias));
}

export function useValueLabel(
  columns: readonly AnalysisColumnView[] | undefined,
): ValueLabel {
  const display = useSurfaceDisplay();
  const messages = useViewMessages();
  return useMemo(() => {
    const columnOf = columnLookup(columns);
    // As the analysis table shows the same value: the bucket of records with
    // no value in the surface's words, a number band as the band,
    // what the field's kind names next, then a number in its format and a
    // boolean in words, all in the surface's language. A band is short
    // already, so the axis and the tooltip read it alike. A currency is
    // written only where the table writes one (`ColumnCurrency.writes`): a
    // variance of dollars, or an amount times an amount, is in none.
    return (alias, value, compact, currency) => {
      const column = columnOf(alias);
      const format =
        currency !== undefined && column?.currency?.writes === true
          ? inCurrency(column.numberFormat, currency)
          : column?.numberFormat;
      const shown =
        column &&
        (missingText(value, column, messages) ??
          bandText(value, column, messages, display) ??
          displayValue(value, column, display));
      if (shown !== undefined && shown !== '') return shown;
      if (column?.role === 'group' && value === '')
        return messages.label('label.value.blank');
      return compact && typeof value === 'number'
        ? (compact === 'tick' ? formatTick : formatNumber)(
            value,
            compactFormat(format),
            display.locale,
          )
        : valueText(value, messages, format, display.locale);
    };
  }, [columns, display, messages]);
}

/**
 * What a series or a slice is called when it stands for one value of a
 * dimension, where no header names the dimension beside it: the legend, the
 * tooltip's row, the reading table's column. A value that names itself —
 * 「华东」, 「2026年9月」 — reads as its column shows it (`label`); a yes or
 * a no says nothing of *what* until its field is said with it, so a split
 * by a yes/no field reads 「新客：是」 and 「新客：否」, not 「是」「否」.
 */
export type SeriesName = (alias: string | undefined, value: unknown) => string;

export function useSeriesName(
  columns: readonly AnalysisColumnView[] | undefined,
  label: ValueLabel,
): SeriesName {
  const messages = useViewMessages();
  return useMemo(() => {
    const columnOf = columnLookup(columns);
    return (alias, value) => {
      const shown = label(alias, value);
      const column = columnOf(alias);
      // An answer the field names itself (「新客」「老客」) needs no field.
      const named = column?.options?.some(
        option => option.value === String(value),
      );
      return column?.kind === 'boolean' && typeof value === 'boolean' && !named
        ? messages.label('label.chart.series.of-field', {
            field: columnTitle(column, messages),
            value: shown,
          })
        : shown;
    };
  }, [columns, label, messages]);
}

/**
 * A value the chart filled in rather than measured, as the tooltip and the
 * reading table say it: 「0（这一天没有记录）」 on a day axis, the unit's own
 * words on another — 这一周, 这个月 — and 「0（这一组没有记录）」 for a split
 * combination along categories (Q14). `alias` is the axis
 * the filled point stands on; `value` the number already written; `metric`
 * the one it is of. One with a condition of its own is written as the number
 * alone in a bucket the source filled (`dense`): none of the records there
 * met it, which does not say there were none (#10469). A bucket the rows
 * lack had none, whatever the condition.
 */
export type FilledNote = (
  alias: string | undefined,
  value: string,
  metric: string | undefined,
) => string;

export function useFilledNote(
  columns: readonly AnalysisColumnView[] | undefined,
): FilledNote {
  const messages = useViewMessages();
  return useMemo(() => {
    const columnOf = columnLookup(columns);
    return (alias, value, metric) => {
      const axis = columnOf(alias);
      const conditioned = columnOf(metric)?.condition !== undefined;
      if (axis?.dense && conditioned) return value;
      const unit = axis?.dateUnit;
      return messages.label(
        unit === undefined
          ? 'label.chart.filled.group'
          : `label.chart.filled.${unit}`,
        { value },
      );
    };
  }, [columns, messages]);
}

/**
 * A difference of two values of a column, signed, in the column's own terms
 * — 「+¥1,230.00」, 「-12」 — but a percentage's in points: 发货及时率 from
 * 80.0% to 65.6% fell 「-14.4 个百分点」, which beside the relative change
 * 「-18.0%」 reads as a second measure, where 「-14.4%」 read as another
 * version of the same number (R2-22).
 */
export type ChangeAmount = (
  alias: string | undefined,
  delta: number,
  currency?: string,
) => string;

export function useChangeAmount(
  columns: readonly AnalysisColumnView[] | undefined,
  label: ValueLabel,
): ChangeAmount {
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  return useMemo(() => {
    const columnOf = columnLookup(columns);
    return (alias, delta, currency) => {
      const format = columnOf(alias)?.numberFormat;
      return format?.style === 'percent'
        ? pointsText(delta, format, locale, messages)
        : `${delta > 0 ? '+' : ''}${label(alias, delta, undefined, currency)}`;
    };
  }, [columns, label, locale, messages]);
}

/** A difference of two percentages, in points, signed. */
export function pointsText(
  delta: number,
  format: NumberFormat | undefined,
  locale: string | undefined,
  messages: MessageFormatters,
): string {
  return messages.label('label.chart.change.points', {
    amount: formatPoints(delta, format, locale),
  });
}

/** Whether a column's numbers add up across groups: a count or a sum. */
export function useAdds(
  columns: readonly AnalysisColumnView[] | undefined,
): (alias: string | undefined) => boolean {
  return useMemo(() => {
    const columnOf = columnLookup(columns);
    return alias => {
      const fn = columnOf(alias)?.function;
      return (
        fn === AggregationMetricTypes.COUNT || fn === AggregationFunctions.SUM
      );
    };
  }, [columns]);
}

/**
 * An alias as its column is titled — 「金额的总和」 for a metric, the field
 * for a group — and `undefined` when this result has no such column: a name
 * that says "订单数 按 地区" is worth having, one that says "m0 按 g0" is not,
 * so the caller decides what to do without a title rather than being handed
 * the alias.
 */
export type ColumnTitle = (alias: string | undefined) => string | undefined;

export function useColumnTitle(
  columns: readonly AnalysisColumnView[] | undefined,
): ColumnTitle {
  const messages = useViewMessages();
  return useMemo(() => {
    const columnOf = columnLookup(columns);
    return alias => {
      const column = columnOf(alias);
      return column && columnTitle(column, messages);
    };
  }, [columns, messages]);
}

/**
 * What one funnel stage is called, wherever the funnel is read — the drawing
 * and the table under it say the same words.
 *
 * A stage taken from a dimension is one of that dimension's values and reads
 * as its column shows it. A stage that is a metric wears the name the
 * analyst gave it (`items[i].label`, typed on the options' data page); with
 * none given the projection falls back to the metric's alias — which names
 * the query and nothing a reader recognises — so the column's title stands
 * in, exactly as every slot on the panel is named by its column.
 */
export function stageName(
  stages: FunnelStages | undefined,
  index: number,
  /** The stage as the projection labelled it. */
  projected: string,
  label: ValueLabel,
  column: ColumnTitle,
): string {
  if (stages?.from === 'group') return label(stages.category, projected);
  const item = stages?.items[index];
  return typedOr(item?.label, column(item?.metric)) ?? projected;
}

/** The tone a column's option gives a value; `undefined` when none does. */
export type ToneOf = (
  alias: string | undefined,
  value: unknown,
) => FieldTone | undefined;

/**
 * The tones of the group columns' options, read as the badge reads them: the
 * option whose value is the group's (`FieldOption.tone`).
 */
export function useToneOf(
  columns: readonly AnalysisColumnView[] | undefined,
): ToneOf {
  return useMemo(() => {
    const columnOf = columnLookup(columns);
    return (alias, value) =>
      columnOf(alias)?.options?.find(option => option.value === value)?.tone;
  }, [columns]);
}
