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

import { useCallback, useContext, useMemo, useState } from 'react';
import {
  carryChartCurrencies,
  hasNegativeThemeRiver,
} from '../../analysis/chartCurrencies.js';
import type { AnalysisColumnView, ChartData } from '../../analysis/index.js';
import type { ChartSpec, RecordData } from '../../model/index.js';
import type { Cartesian } from '../charts/Cartesian.js';
import { withoutHidden } from '../charts/cartesianPlan.js';
import {
  ChartMenuOpen,
  ChartPressHint,
  ChartSentence,
} from '../charts/EChart.js';
import { ChartImageTarget } from '../charts/image.js';
import { ChartReadingTable } from '../charts/ChartReading.js';
import { useDateTicks } from '../charts/dateTicks.js';
import {
  useAdds,
  useFilledNote,
  useChangeAmount,
  useColumnTitle,
  useSeriesName,
  useToneOf,
  useValueLabel,
  type OnPick,
} from '../charts/family.js';
import { viewOf } from '../charts/familyViews.js';
import { chartPeriodNotes } from '../charts/periodNotes.js';
import { readChart } from '../charts/reading.js';
import { AnalysisEmpty, AnalysisUnmeasured } from './EmptyResult.js';
import { sayAll, useViewMessages } from '../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';

/**
 * Props of `AnalysisChart`.
 * @experimental
 */
export interface AnalysisChartProps {
  data: ChartData;
  /** The saved spec; only `combo` and a few axis options still need it. */
  spec?: ChartSpec;
  className?: string;
  /**
   * The result's columns, so a category shows as its field's values do: an
   * enum by its label, a date bucket as its day or its month.
   */
  columns?: readonly AnalysisColumnView[];
  /**
   * Makes the marks pressable: a bar, a slice, a cell or a point opens the
   * follow-up menu on the group it stands for. The reading table beside the
   * chart is not: the keyboard's path to the same menu is the table layout,
   * where a row is a row (F10).
   */
  onPick?: OnPick;
  /**
   * The rows leave out groups the question found: the ones past its limit,
   * or that may be past it, and the ones its own condition on the groups
   * dropped. What the chart adds up over its rows — a donut's total, a
   * share, a total bar — then says that it is of the groups shown.
   */
  cutShort?: boolean;
  /**
   * The source leaves out the groups of few records
   * (`AnalysisProjection.hidesGroups`), so the rows may lack some: read as
   * `cutShort` is, and a pie of no slices says that they may be left out
   * rather than that no group matched.
   */
  hidesGroups?: boolean;
  /**
   * The group a dashboard panel's press set the board's filter to (D22 I):
   * a bar, a line's point or a slice stands out, the rest drawn faint.
   */
  highlight?: (row: RecordData) => boolean;
  /**
   * The follow-up menu is open over the chart (`DrillMenu`): the drawing's
   * tooltip is put away and stays away until it closes (`ChartMenuOpen`).
   */
  menuOpen?: boolean;
  /**
   * Whether a press on a group opens the follow-up menu here, so the
   * tooltip says so (`ChartPressHint`): a workbench, an embed that follows
   * up. A board's press filters, and its badge says that.
   */
  pressHint?: boolean;
  /**
   * Whether a long time axis also zooms by pinch and Ctrl + wheel, not only
   * by its slider — a workbench, where the chart is the page's subject; a
   * dashboard panel or a read-only embedding leaves the wheel to the page
   * (docs/design/analysis-echarts.md 2.2).
   */
  zoomGestures?: boolean;
}

/**
 * Draws what the kernel already shaped.
 *
 * Every pivot, merge, cumulation and conversion happened in `shapeChart`, so
 * `charts/` only picks marks and colours; a different chart library would
 * replace those files without touching a rule. This one dispatches by family
 * and hands each the same props, the category labeller included.
 *
 * It also reads the same projection twice: once as marks, and once as a
 * table nobody looks at. A drawing is one image with a name, so the numbers
 * have to be said somewhere, and saying them off `ChartData` — not off the
 * row projection beside it — is what keeps the two from disagreeing.
 * @experimental
 */
export function AnalysisChart({
  data: given,
  spec: specified,
  className,
  columns,
  onPick,
  cutShort = false,
  hidesGroups = false,
  highlight,
  menuOpen = false,
  pressHint = false,
  zoomGestures = false,
}: AnalysisChartProps) {
  const messages = useViewMessages();
  // What is drawn is said as it comes in (D2): a series, a line, a stage,
  // an axis the view names — every option built from here reads words.
  const data = useMemo(
    () => carryChartCurrencies(given, sayAll(given, messages.say)),
    [given, messages],
  );
  const spec = useMemo(
    () => specified && sayAll(specified, messages.say),
    [specified, messages],
  );
  const label = useValueLabel(columns);
  const column = useColumnTitle(columns);
  const change = useChangeAmount(columns, label);
  const seriesName = useSeriesName(columns, label);
  const toneOf = useToneOf(columns);
  const adds = useAdds(columns);
  const filled = useFilledNote(columns);
  const dateTicks = useDateTicks(columns);
  const { locale } = useSurfaceDisplay();
  const [hidden, toggle] = useHiddenSeries(data);
  // Where the drawing hands itself over to be taken away as a picture
  // (`useChartImage`, D33 Q58): the slot a surface that offers the picture
  // provides around the chart. A metric card is words, not a drawing, and
  // hands nothing over.
  const around = useContext(ChartImageTarget);
  const drawnData = useMemo(
    () => (data.type === 'cartesian' ? withoutHidden(data, hidden) : data),
    [data, hidden],
  );
  // The reading table says what is drawn: a series switched off in the
  // legend leaves it too.
  const reading = useMemo(
    () =>
      readChart(drawnData, spec, {
        messages,
        label,
        column,
        seriesName,
        locale,
        filled,
        columns,
      }),
    [
      drawnData,
      spec,
      messages,
      label,
      column,
      seriesName,
      locale,
      filled,
      columns,
    ],
  );
  const periodNotes = useMemo(
    () => chartPeriodNotes(drawnData, spec, columns, messages, label),
    [drawnData, spec, columns, messages, label],
  );
  const props = {
    spec,
    className,
    label,
    change,
    column,
    seriesName,
    toneOf,
    adds,
    dateTicks,
    name: reading.name,
    onPick,
    cutShort: cutShort || hidesGroups,
    columns,
    periodNotes,
    highlight,
    filled,
    hidden,
    onToggleSeries: toggle,
    zoomGestures,
    zoomFor: given,
  };
  return (
    <ChartMenuOpen.Provider value={menuOpen}>
      <ChartSentence.Provider value={reading.sentence}>
        <ChartPressHint.Provider value={pressHint && onPick !== undefined}>
          <ChartImageTarget.Provider
            value={data.type === 'metric' ? null : around}
          >
            {family(
              data,
              props,
              messages.label('label.chart.themeRiver.negative'),
              hidesGroups,
            )}
          </ChartImageTarget.Provider>
        </ChartPressHint.Provider>
      </ChartSentence.Provider>
      <ChartReadingTable reading={reading} />
    </ChartMenuOpen.Provider>
  );
}

/**
 * The series switched off in the legend, and the switch. Transient like a
 * zoom: never saved with the view and gone with the chart. A new result of
 * the same question keeps the reader's choice for the series it still has
 * — a re-run should not bring back the lines just put away — and a key it
 * lacks switches nothing off.
 */
function useHiddenSeries(
  data: ChartData,
): [ReadonlySet<string> | undefined, (key: string) => void] {
  const [switched, setSwitched] = useState<ReadonlySet<string>>(NONE);
  const hidden = useMemo(() => {
    if (switched.size === 0 || data.type !== 'cartesian') return undefined;
    // A derived line is switched on its own key, as a series is.
    const kept = [...data.series, ...(data.derived ?? [])].filter(entry =>
      switched.has(entry.key),
    );
    return kept.length === 0
      ? undefined
      : new Set(kept.map(entry => entry.key));
  }, [data, switched]);
  const toggle = useCallback(
    (key: string) =>
      setSwitched(previous => {
        const next = new Set(previous);
        if (!next.delete(key)) next.add(key);
        return next;
      }),
    [],
  );
  return [hidden, toggle];
}

const NONE: ReadonlySet<string> = new Set();

/** The one renderer this data asked for: its family's (`FAMILY_VIEWS`). */
function family(
  data: ChartData,
  props: Omit<Parameters<typeof Cartesian>[0], 'data'>,
  negativeRiverMessage: string,
  hidesGroups: boolean,
) {
  // No slice is no pie: the library drew a grey ring, and the legend
  // its lead alone. A result of no groups says so wherever the pie is
  // drawn; one whose every group was left out for want of a number says
  // that instead — there were groups, and 「没有符合条件的组」 would be
  // false (#7900). Said here rather than in the family, which would
  // otherwise reach into the analysis folder that draws it.
  // A group not above zero is left out too, and said the same way (#9933).
  if (data.type === 'pie' && data.slices.length === 0)
    return data.omitted || data.notAboveZero ? (
      <AnalysisUnmeasured
        count={data.omitted ?? 0}
        notAboveZero={data.notAboveZero ?? 0}
      />
    ) : (
      <AnalysisEmpty hidesGroups={hidesGroups} />
    );
  // A theme river's bands cannot have negative width (#9940): refuse the
  // drawing and say why while keeping the reading table truthful.
  if (data.type === 'themeRiver' && hasNegativeThemeRiver(data))
    return <AnalysisUnmeasured message={negativeRiverMessage} />;
  const Draw = viewOf(data).draw;
  return <Draw data={data} {...props} />;
}
