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

import { useCallback, useMemo, type ReactNode } from 'react';
import { hasMixedChartCurrencies } from '../../analysis/chartCurrencies.js';
import {
  valueLabelsOn,
  type CartesianData,
  type PlacedLine,
} from '../../analysis/index.js';
import { readInstant } from '../../filter/index.js';
import type { ChartSpec, RecordData } from '../../model/index.js';
import { pointAnchor } from '../kit/anchor.js';
import {
  useViewMessages,
  type MessageFormatters,
} from '../kit/MessagesProvider.js';
import { formatNumber } from '../../runtime/reading/numbers.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { axisId, specTick } from './axis.js';
import { brushedSpan, useCoarsePointer } from './cartesianBrush.js';
import { cartesianFit } from './cartesianFit.js';
import { optionOf } from './cartesianOption.js';
import {
  cartesianPlan,
  withoutHidden,
  type CartesianPlan,
} from './cartesianPlan.js';
import { axesOutside, zeroBasedAxes } from './cartesianBounds.js';
import { missingParts } from './cartesianStacks.js';
import { zooms, type ZoomWindow } from './cartesianZoom.js';
import { ChartLegend } from './ChartLegend.js';
import { EChart, type ChartClick } from './EChart.js';
import { faded, type Lit } from './highlight.js';
import type { FamilyProps } from './family.js';
import { legendAt } from './legend.js';
import { DERIVED_STROKE } from './cartesianMarks.js';
import { estimateNotes } from '../kit/estimated.js';
import {
  basisNotes,
  cutPeriodNotes,
  gapNotes,
  markWords,
  untitled,
} from './markWords.js';
import { measureText } from './measure.js';
import { useChartMotion } from './motion.js';
import type { ChartTheme } from './theme.js';

/**
 * Bar, line, area and combo, drawn by ECharts from `cartesianOption`
 * (docs/design/decisions.md D21): the legend beside the plot, the category
 * names fitted to the width, and a press on a mark handed back as its group.
 */
export function Cartesian({
  data,
  spec,
  className,
  label,
  change,
  column,
  seriesName,
  toneOf,
  dateTicks,
  name,
  onPick,
  highlight,
  filled,
  hidden,
  onToggleSeries,
  zoomGestures,
  zoomFor,
  cutShort,
}: FamilyProps<CartesianData>) {
  const animate = useChartMotion();
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  const join = messages.label('label.filter.join');
  const against = messages.label('label.chart.change.against');
  // What the lines and points drawn over the marks are called (batch B).
  const words = useMemo(() => markWords(messages), [messages]);
  const pickable = onPick !== undefined;
  // A time axis writes its ticks short — the year only where it changes.
  const ticks = useMemo(
    () =>
      dateTicks?.(
        spec?.cartesian?.x,
        data.points.map(point => point.x),
      ),
    [dateTicks, spec, data],
  );
  // A stretch of a time axis is brushed for the follow-up menu (D33 Q52):
  // an axis of dates — its ticks written as dates, or its buckets known to
  // follow one another — whose marks are pressable.
  // Not under a finger, which would brush where it meant to scroll
  // (`useCoarsePointer`).
  const coarse = useCoarsePointer();
  const brushes =
    pickable && !coarse && (ticks !== undefined || data.timeline === true);
  // The same short ticks for some of the buckets: the ones a thinned axis
  // names (`datedFit`).
  const tickFor = useMemo(
    () =>
      ticks &&
      ((values: readonly unknown[]) => dateTicks?.(spec?.cartesian?.x, values)),
    [ticks, dateTicks, spec],
  );
  // The series drawn, in the order the marks are: the legend's switched-off
  // ones taken out, so a mark's index names its series.
  const drawn = useMemo(() => withoutHidden(data, hidden), [data, hidden]);
  // The group pressed, when a press set the board's filter: every other
  // mark drawn faint (D22 I).
  const lit = useMemo<Lit | undefined>(() => {
    const cartesian = spec?.cartesian;
    if (!highlight || !cartesian) return undefined;
    return (series, at) => {
      const entry = drawn.series[series];
      const point = data.points[at];
      return (
        entry !== undefined &&
        point !== undefined &&
        highlight(groupOf(cartesian, point.x, entry.value))
      );
    };
  }, [highlight, spec, data, drawn]);
  // What the chart decides before it has a theme or a size, once: which
  // way it lies, its stacks, its scales, what each label writes.
  const plan = useMemo(
    () =>
      cartesianPlan(data, {
        spec,
        label,
        change,
        column,
        seriesName,
        toneOf,
        locale,
        animate,
        pickable,
        ticks,
        tickFor,
        join,
        filled,
        hidden,
        against,
        zoomGestures,
        brushes,
        words,
      }),
    [
      data,
      spec,
      label,
      change,
      column,
      seriesName,
      toneOf,
      locale,
      animate,
      pickable,
      ticks,
      tickFor,
      join,
      filled,
      hidden,
      against,
      zoomGestures,
      brushes,
      words,
    ],
  );
  // What the spec asked to draw over the marks and the rows could not
  // carry, each said with why above the plot (Q53) — and a log scale the
  // numbers on its axis refuse, drawn linear instead (D33 batch E).
  const notes = useMemo(
    () => [
      ...(hasMixedChartCurrencies(drawn)
        ? [messages.label('label.chart.mixed-currencies')]
        : []),
      ...estimateNotes(messages, untitled(plan, spec).map(column)),
      ...basisNotes(messages, plan, cutShort),
      ...cutPeriodNotes(messages, data, x => label(spec?.cartesian?.x, x)),
      ...gapNotes(messages, data, column),
      ...(missingParts(plan.stacks, data.points).some(parts => parts.size > 0)
        ? [messages.label('label.chart.stack.missing-part')]
        : []),
      ...axisBoundNotes(messages, plan, spec),
      ...plan.logRefused.map(side =>
        messages.label('label.chart.log-refused', {
          axis: messages.label(`label.chart.axis.${side}`),
        }),
      ),
      ...plan.linesOutside.map(line =>
        referenceOutsideNote(messages, plan, line, locale),
      ),
    ],
    [messages, drawn, data, column, plan, locale, spec, label, cutShort],
  );
  const option = useCallback(
    (theme: ChartTheme) => faded(optionOf(plan, theme), lit),
    [plan, lit],
  );
  // The names that fit, and the value labels there is room for.
  const adapt = useCallback(
    (
      width: number,
      height: number,
      window: ZoomWindow | undefined,
      text: ChartTheme['text'],
    ) =>
      cartesianFit(
        plan,
        width,
        height,
        name => measureText(name, undefined, text.size),
        window,
        text,
      ),
    [plan],
  );
  // The legend lists every series, the switched-off ones too, and after
  // them the derived lines, each a dash in the ink it is drawn in.
  const legend = [
    ...plan.legend.map(entry => ({
      key: entry.key,
      label: entry.name,
      color: entry.color,
      hidden: hidden?.has(entry.key) === true,
    })),
    ...plan.derivedLegend.map(line => ({
      key: line.key,
      label: line.name,
      color: 'currentColor',
      dashed: DERIVED_STROKE[line.kind],
      hidden: hidden?.has(line.key) === true,
    })),
  ];
  const listed = legendAt(spec?.legend, legend.length > 1);
  // A note has somewhere to stand even with no legend: above the plot.
  const at = listed ?? (notes.length > 0 ? 'top' : undefined);
  // The group a bar stands for: its category, and the split value when the
  // series is one — named by the aliases the spec put on the axes, which is
  // what the kernel reads a row by.
  const onClick = useMemo(
    () =>
      onPick &&
      ((click: ChartClick) => {
        const entry = drawn.series[click.seriesIndex ?? -1];
        const point = data.points[click.dataIndex];
        const cartesian = spec?.cartesian;
        // The folded 「其他」 is several groups, which no one condition
        // selects: it is read, never followed up (D33 Q56).
        if (
          click.componentType !== 'series' ||
          !entry ||
          entry.other === true ||
          !point ||
          !cartesian
        )
          return;
        onPick(
          groupOf(cartesian, point.x, entry.value),
          pointAnchor(click.event?.event ?? { clientX: 0, clientY: 0 }),
        );
      }),
    [onPick, data, drawn, spec],
  );
  // A finished brush, as the span of groups it covers: its first and last
  // bucket that is a time at all — the bucket of records with no value
  // stands at the axis's end and is no part of a stretch of time.
  const onBrush = useMemo(
    () =>
      onPick &&
      brushes &&
      ((said: unknown, at: { clientX: number; clientY: number }) => {
        const span = brushedSpan(said, data.points.length);
        const x = spec?.cartesian?.x;
        if (!span || x === undefined) return;
        const timed = data.points
          .slice(span.from, span.to + 1)
          .filter(point => readInstant(point.x) !== undefined);
        const first = timed[0];
        const last = timed[timed.length - 1];
        if (!first || !last) return;
        onPick({ [x]: first.x }, pointAnchor(at), undefined, {
          [x]: last.x,
        });
      }),
    [onPick, brushes, data, spec],
  );
  const marks = data.points.reduce(
    (count, point) =>
      count +
      drawn.series.filter(entry => typeof point.values[entry.key] === 'number')
        .length,
    0,
  );
  return (
    <EChart
      name={name}
      className={className}
      option={option}
      adapt={adapt}
      onClick={onClick}
      onBrush={onBrush || undefined}
      zoomFor={zoomFor ?? data}
      legendEntries={listed ? legend : undefined}
      notes={notes}
      legend={
        at && {
          at,
          node: placed => (
            <ChartNotes notes={notes}>
              {listed && (
                <ChartLegend
                  at={placed}
                  onToggle={onToggleSeries}
                  entries={legend}
                />
              )}
            </ChartNotes>
          ),
        }
      }
      data={{
        'data-chart': data.chart,
        'data-marks': marks,
        'data-labels': valueLabelsOn(spec) ? 'on' : 'off',
        ...(lit ? { 'data-highlighted': litCount(drawn, lit) } : {}),
        'data-orientation': plan.horizontal ? 'horizontal' : 'vertical',
        // The value axes stepped by powers of ten (D33 batch E).
        'data-log': plan.sides.filter(plan.logOn).join(' ') || undefined,
        'data-brush': brushes && !plan.horizontal ? 'on' : undefined,
        // How a long axis zooms: by its slider, by gestures too, or not.
        'data-zoom': zooms(plan)
          ? zoomGestures
            ? 'gestures'
            : 'slider'
          : undefined,
      }}
    />
  );
}

/**
 * What a chart says about what it did not draw, above its legend: one quiet
 * line a reason (`gapNotes`). Without notes, the legend as it is.
 */
function ChartNotes({
  notes,
  children,
}: {
  notes: readonly string[];
  children: ReactNode;
}) {
  if (notes.length === 0) return children;
  return (
    <div className="fve:flex fve:min-w-0 fve:flex-col fve:gap-1">
      {notes.map(note => (
        <p
          key={note}
          data-slot="chart-gap-note"
          className="fve:text-muted-foreground"
        >
          {note}
        </p>
      ))}
      {children}
    </div>
  );
}

/**
 * The group a mark stands for: its category, and the split value when the
 * series is one — named by the aliases the spec put on the axes, which is
 * what the kernel reads a row by.
 */
function groupOf(
  cartesian: NonNullable<ChartSpec['cartesian']>,
  x: unknown,
  split: unknown,
): RecordData {
  return {
    [cartesian.x]: x,
    ...(cartesian.splitBy === undefined ? {} : { [cartesian.splitBy]: split }),
  };
}

/** How many drawn marks stand for the group pressed. */
function litCount(data: CartesianData, lit: Lit): number {
  let count = 0;
  data.series.forEach((entry, series) =>
    data.points.forEach((point, at) => {
      if (typeof point.values[entry.key] === 'number' && lit(series, at))
        count += 1;
    }),
  );
  return count;
}

/** Notes for ignored zero-based bounds (#9935) and marks cut by bounds in use (#10670). */
function axisBoundNotes(
  messages: MessageFormatters,
  plan: CartesianPlan,
  spec: ChartSpec | undefined,
): string[] {
  const yAxis = spec?.cartesian?.yAxis;
  return [
    ...zeroBasedAxes(yAxis, plan.series, plan.stacked).ignored.map(
      ({ side, bound }) =>
        messages.label(`label.chart.axis.${bound}-ignored`, {
          axis: messages.label(`label.chart.axis.${side}`),
        }),
    ),
    ...axesOutside(plan, yAxis, spec?.cartesian?.referenceBands).map(side =>
      messages.label('label.chart.axis.marks-outside', {
        axis: messages.label(`label.chart.axis.${side}`),
      }),
    ),
  ];
}

/**
 * Why a constant reference line is not visible on the plot: its value stands
 * outside the axis bounds drawn for that side (#8123).
 */
function referenceOutsideNote(
  messages: MessageFormatters,
  plan: CartesianPlan,
  line: PlacedLine,
  locale: string | undefined,
): string {
  const side = axisId(line.axis);
  const { min, max } = plan.span(side);
  const shares = plan.sharesOn(side);
  const bound = (value: number) =>
    shares
      ? specTick(value, 'percent', locale)
      : formatNumber(value, undefined, locale);
  const value = bound(line.value);
  const name = line.label?.trim();
  return name
    ? messages.label('label.chart.reference-outside', {
        name,
        value,
        min: bound(min),
        max: bound(max),
      })
    : messages.label('label.chart.reference-outside.unnamed', {
        value,
        min: bound(min),
        max: bound(max),
      });
}
