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

import { useCallback, useMemo } from 'react';
import { valueLabelsOn, type PieData } from '../../analysis/index.js';
import { pointAnchor } from '../kit/anchor.js';
import { estimateNotes } from '../kit/estimated.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { formatShare } from './axis.js';
import { ChartLegend } from './ChartLegend.js';
import { chartNotes } from './ChartNotes.js';
import { EChart, type ChartClick } from './EChart.js';
import { faded, type Lit } from './highlight.js';
import type { FamilyProps } from './family.js';
import { legendAt } from './legend.js';
import { measureText } from './measure.js';
import { useChartMotion } from './motion.js';
import {
  drawnSlices,
  pieCaptions,
  pieFit,
  pieHug,
  pieOption,
} from './pieOption.js';
import type { ChartTheme } from './theme.js';

/**
 * A pie or a donut, drawn by ECharts from `pieOption`.
 *
 * The legend is the key to the picture, so it is always there unless the
 * spec says none — beside the pie by default, as Metabase draws a donut's,
 * and under it on a frame too narrow for both (`LEGEND_BESIDE_MIN`) — and
 * it leads with what the slices measure, the column's own title, then each
 * slice with its share. The labels outside the slices are written whole or
 * not at all, as the plot's size allows (`pieFit`): the legend holds every
 * share either way. When the rows are the first groups of more, or some
 * groups were left out for want of a number (`omitted`) or for a number not
 * above zero (`notAboveZero`), the lead also says
 * the shares are of the groups drawn: the rest is not on the pie, and a share
 * read as of the whole would be wrong by exactly it.
 *
 * It is drawn only with a slice to draw: data of none is the empty state,
 * which `AnalysisChart` draws instead (`family`).
 */
export function PieSlices({
  data,
  spec,
  className,
  label,
  column,
  seriesName,
  toneOf,
  adds,
  name,
  onPick,
  cutShort,
  highlight,
}: FamilyProps<PieData>) {
  const animate = useChartMotion();
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  const other = messages.label('label.chart.other');
  const total = messages.label('label.chart.total');
  const measured = spec?.pie?.value;
  const additive = adds?.(measured) ?? false;
  const pickable = onPick !== undefined;
  // The slice pressed, when a press set the board's filter: every other
  // drawn faint (D22 I); the merged remainder stands for no one group.
  const category = spec?.pie?.category;
  const lit = useMemo<Lit | undefined>(
    () =>
      highlight && category !== undefined
        ? (_series, at) => {
            const slice = data.slices[at];
            return (
              slice !== undefined &&
              slice.other !== true &&
              highlight({ [category]: slice.category })
            );
          }
        : undefined,
    [highlight, category, data],
  );
  const option = useCallback(
    (theme: ChartTheme) =>
      faded(
        pieOption(
          data,
          {
            spec,
            label,
            seriesName,
            toneOf,
            locale,
            other,
            total,
            adds: additive,
            cutShort,
            animate,
            pickable,
          },
          theme,
        ),
        lit,
      ),
    [
      data,
      spec,
      label,
      seriesName,
      toneOf,
      locale,
      other,
      total,
      additive,
      cutShort,
      animate,
      pickable,
      lit,
    ],
  );
  const slices = useMemo(
    () => drawnSlices(data, { spec, label, other, seriesName, toneOf }),
    [data, spec, label, other, seriesName, toneOf],
  );
  const donut = spec?.pie?.donut === true;
  // Whether the plot has room for the labels, whole (`pieFit`).
  const adapt = useCallback(
    (
      width: number,
      height: number,
      _window: unknown,
      text: ChartTheme['text'],
    ) =>
      pieFit(
        pieCaptions(data, { spec, label, locale, other, seriesName }),
        width,
        height,
        caption => measureText(caption, undefined, text.size),
        donut,
        text,
      ),
    [data, spec, label, locale, other, seriesName, donut],
  );
  // The circle and its labels' room, so the legend stands by them (`pieHug`).
  const hug = useCallback(
    (tall: number, text: ChartTheme['text']) =>
      pieHug(
        pieCaptions(data, { spec, label, locale, other, seriesName }),
        tall,
        caption => measureText(caption, undefined, text.size),
        text,
      ),
    [data, spec, label, locale, other, seriesName],
  );
  // The merged remainder is not a group of the result: it stands for
  // several, and no one condition selects them.
  const onClick = useMemo(
    () =>
      onPick &&
      ((click: ChartClick) => {
        const slice = data.slices[click.dataIndex];
        const category = spec?.pie?.category;
        if (
          click.componentType !== 'series' ||
          !slice ||
          slice.other === true ||
          category === undefined
        )
          return;
        onPick(
          { [category]: slice.category },
          pointAnchor(click.event?.event ?? { clientX: 0, clientY: 0 }),
        );
      }),
    [onPick, data, spec],
  );
  const listed = legendAt(spec?.legend, true, 'right');
  const measure = column(measured);
  // The shares are of the slices drawn when rows were cut or groups left
  // out: said in the legend's lead, or — with no lead to say it in — as a
  // note, so the slices' shares never go without their basis (#7970).
  const leftOut = leftOutNotes(data, messages);
  const partBasis = cutShort === true || leftOut.length > 0;
  const leadSays = listed !== undefined && measure !== undefined;
  const basis = messages.label('label.chart.share-basis');
  const lead = [
    ...estimateNotes(messages, [measure]),
    ...(partBasis ? [basis] : []),
  ];
  const notes = [...(leadSays ? [] : lead), ...leftOut];
  const at = listed ?? (notes.length > 0 ? 'top' : undefined);
  const entries = slices.map(slice => ({
    key: slice.key,
    label: slice.name,
    color: slice.color,
    ...(slice.share === undefined
      ? {}
      : { value: formatShare(slice.share, locale) }),
  }));
  return (
    <EChart
      name={name}
      className={className}
      option={option}
      adapt={adapt}
      onClick={onClick}
      hug={hug}
      legendEntries={listed ? entries : undefined}
      // The picture has no lead: what it says is among its notes.
      notes={[...lead, ...leftOut]}
      legend={
        at && {
          at,
          node: placed => {
            const legend = listed && (
              <ChartLegend
                at={placed}
                lead={
                  measure !== undefined && (
                    <li
                      data-slot="pie-measure"
                      className="fve:text-foreground fve:font-medium"
                    >
                      {partBasis ? `${measure} · ${basis}` : measure}
                    </li>
                  )
                }
                entries={entries}
              />
            );
            return notes.length > 0
              ? chartNotes(notes, 'pie-notes', legend)?.node(placed)
              : legend;
          },
        }
      }
      data={{
        'data-chart': spec?.pie?.donut === true ? 'donut' : 'pie',
        'data-marks': data.slices.length,
        'data-labels': valueLabelsOn(spec) ? 'on' : 'off',
        ...(lit
          ? {
              'data-highlighted': data.slices.filter((_slice, at) => lit(0, at))
                .length,
            }
          : {}),
      }}
    />
  );
}

/**
 * The groups a pie left out, each cause said apart — for want of a number,
 * and for a number not above zero (#9933) — above the legend, as a
 * cartesian chart's gaps are, and above the plot when there is none.
 */
function leftOutNotes(
  data: PieData,
  messages: ReturnType<typeof useViewMessages>,
): string[] {
  return [
    ...(data.omitted
      ? [messages.label('label.chart.pie.omitted', { count: data.omitted })]
      : []),
    ...(data.notAboveZero
      ? [
          messages.label('label.chart.pie.not-above-zero', {
            count: data.notAboveZero,
          }),
        ]
      : []),
  ];
}
