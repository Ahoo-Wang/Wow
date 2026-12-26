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

import type {
  CartesianData,
  CartesianGap,
  DerivedLine,
} from '../../analysis/index.js';
import type { ChartSpec } from '../../model/index.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import type { CartesianPlan } from './cartesianPlan.js';
import { measuredInPart, partialPeriods } from './partialPeriods.js';

/** The words the reference, derived and extreme marks are written with. */
export interface MarkWords {
  /** A derived line's name: 「7 期移动平均（算出的）」, and whose. */
  derived(line: DerivedLine, series: string | undefined): string;
  /** A statistic line's caption, its number already written. */
  statistic(of: 'average' | 'median', value: string): string;
  high: string;
  low: string;
  /** A split's folded rest (D33 Q56), as the pie's is called: 「其他」. */
  other: string;
  /** Over the period still under way (R2-P1-7): 「进行中」. */
  ongoing: string;
  /** That period as the tooltip names it: 「2026年9月（进行中）」. */
  ongoingPeriod(period: string): string;
  /** A period the question's dates cut short (#10247): 「2026年7月（只含一段）」. */
  cutPeriod(period: string): string;
  /** A period both cut at its start and still under way (#10310): 「2026年9月（只含一段，进行中）」. */
  cutOngoingPeriod?(period: string): string;
  /**
   * How a number moved from an earlier period's (D88), its change already
   * written: 「较去年同期 +12.3%」. Absent, the tooltip says no change.
   */
  changeFrom?(kind: 'previous' | 'previous-year', change: string): string;
}

/**
 * A derived line's name as the legend, the tooltip and the reading table
 * say it — 「7 期移动平均（算出的）」 — with the series it follows when the
 * chart draws more than one: 「累计 · 金额的总和（算出的）」.
 */
export function derivedName(
  messages: MessageFormatters,
  line: Pick<DerivedLine, 'kind' | 'window'>,
  series?: string,
): string {
  // A moving average not drawn has no window to name: it is 「移动平均」.
  const kind =
    line.kind === 'moving-average' && line.window === undefined
      ? messages.label('label.chart.derived.add.moving-average')
      : messages.label(`label.chart.derived.${line.kind}`, {
          window: line.window ?? '',
        });
  const name =
    series === undefined
      ? kind
      : messages.label('label.chart.derived.of', { name: kind, series });
  return messages.label('label.chart.derived.computed', { name });
}

/** The words the reference, derived and extreme marks are written with. */
export function markWords(messages: MessageFormatters): MarkWords {
  return {
    derived: (line, series) => derivedName(messages, line, series),
    statistic: (of, value) =>
      messages.label('label.chart.statistic.caption', {
        statistic: messages.label(`label.chart.statistic.${of}`),
        value,
      }),
    high: messages.label('label.chart.extreme.high'),
    low: messages.label('label.chart.extreme.low'),
    other: messages.label('label.chart.other'),
    ongoing: messages.label('label.chart.ongoing.band'),
    ongoingPeriod: period => messages.label('label.chart.ongoing', { period }),
    cutPeriod: period => messages.label('label.chart.cut-period', { period }),
    cutOngoingPeriod: period =>
      messages.label('label.chart.cut-ongoing', { period }),
    changeFrom: (kind, change) =>
      messages.label('label.chart.derived.change', {
        name: messages.label(`label.chart.derived.${kind}`),
        change,
      }),
  };
}

/**
 * Why a line the spec asked for is not drawn, one sentence each (Q53):
 * 「趋势（算出的）没有画：结果只显示了前 100 组，算出的线会不完整。」
 */
export function gapNotes(
  messages: MessageFormatters,
  data: CartesianData,
  column: (alias: string | undefined) => string | undefined,
): string[] {
  const several = data.series.length > 1;
  return (data.gaps ?? []).map(gap => {
    const series = several ? (column(gap.metric) ?? gap.metric) : undefined;
    const what =
      gap.kind === 'average' || gap.kind === 'median'
        ? messages.label('label.chart.statistic.caption', {
            statistic: messages.label(`label.chart.statistic.${gap.kind}`),
            value: column(gap.metric) ?? gap.metric,
          })
        : derivedName(messages, { kind: gap.kind }, series);
    return messages.label('label.chart.gap.note', {
      what,
      reason: inPart(data, gap)
        ? messages.label(
            gap.kind === 'trend'
              ? 'label.chart.gap.too-few-whole'
              : 'label.chart.gap.none-whole',
          )
        : gapReason(messages, gap),
    });
  });
}

/**
 * Whether a line is missing for want of whole periods rather than of
 * numbers: its metric was measured, in periods that are not whole (#10247).
 */
function inPart(data: CartesianData, gap: CartesianGap): boolean {
  return (
    (gap.gap === 'none-measured' ||
      (gap.gap === 'too-few' && gap.kind === 'trend')) &&
    measuredInPart(data, gap.metric)
  );
}

/** 「2026年7月只有一段在所选日期内。」, over the plot (#10247). */
export function cutPeriodNotes(
  messages: MessageFormatters,
  data: CartesianData,
  name: (x: unknown) => string,
): string[] {
  const { cut } = partialPeriods(data);
  return cut.length === 0
    ? []
    : [
        messages.label('label.chart.cut-period.note', {
          count: cut.length,
          periods: cut.map(name).join(messages.label('label.filter.join')),
        }),
      ];
}

/**
 * What a chart whose rows are not every group (`FamilyProps.cutShort`) says
 * of the numbers it takes across them: the stacks of a split — a value past
 * the limit is in none of them, unless 「其他」 holds it — the average and
 * median lines, and the points marked highest and lowest.
 */
export function basisNotes(
  messages: MessageFormatters,
  plan: CartesianPlan,
  cutShort: boolean | undefined,
): string[] {
  if (cutShort !== true) return [];
  const { data, context } = plan;
  const stacks =
    context.spec?.cartesian?.splitBy !== undefined &&
    !data.series.some(entry => entry.other === true) &&
    plan.series.some(entry => plan.stackOf(entry) !== undefined);
  return [
    ...(stacks
      ? [
          messages.label(
            plan.sides.some(side => plan.sharesOn(side))
              ? 'label.chart.share-basis'
              : 'label.chart.waterfall.total-basis',
          ),
        ]
      : []),
    ...(data.references?.some(line => line.statistic !== undefined) ||
    (context.spec?.cartesian?.extremes === true && data.extremes !== undefined)
      ? [messages.label('label.chart.statistic.basis')]
      : []),
  ];
}

/**
 * The metrics whose titles stand nowhere on the plot: several on one axis,
 * which only the legend tells apart, with the legend switched off.
 */
export function untitled(
  plan: CartesianPlan,
  spec: ChartSpec | undefined,
): string[] {
  const metrics = [...new Set(plan.series.map(entry => entry.metric))];
  return spec?.legend === 'none' &&
    plan.sides.length === 1 &&
    metrics.length > 1
    ? metrics
    : [];
}

/**
 * One gap's reason, as the options page greys a choice with it too; a
 * result cut short says at how many groups.
 */
export function gapReason(
  messages: MessageFormatters,
  gap: Pick<CartesianGap, 'kind' | 'gap'> & { limit?: number },
): string {
  const statistic = gap.kind === 'average' || gap.kind === 'median';
  return messages.label(
    statistic && (gap.gap === 'split' || gap.gap === 'not-additive')
      ? `label.chart.gap.statistic-${gap.gap}`
      : `label.chart.gap.${gap.gap}`,
    { limit: gap.limit ?? '' },
  );
}
