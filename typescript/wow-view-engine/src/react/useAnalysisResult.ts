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

import { useEffect, useMemo } from 'react';
import {
  fitChartSlots,
  fitCharts,
  measureColumns,
  momentColumns,
  asksForWhole,
  projectAnalysis,
  shapeChart,
  switchChartType,
  withStagesFrom,
  type AnalysisColumnView,
  type AnalysisProjection,
  type ChartData,
  type ChartFit,
  type Picked,
} from '../analysis/index.js';
import { drillGap, drillRecordConditions } from '../analysis/drill.js';
import { movingWindow } from '../analysis/derived.js';
import { valueOrderOf } from '../analysis/project.js';
import { numericColumns } from '../analysis/columns.js';
import { shareRefusals } from '../analysis/shareCurrency.js';
import { drawnChart } from '../analysis/drawnChart.js';
import { carriedBeside } from '../analysis/askedBeside.js';
import { hiddenMetrics } from '../analysis/serverLines.js';
import { foldsSplit } from '../analysis/splitOther.js';
import {
  canonicalJson,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type ChartSpec,
  type ChartType,
  type DataViewDefinition,
  type RecordData,
} from '../model/index.js';
import { hasAsked, type ViewRuntime } from '../runtime/index.js';
import type { AnalysisFieldOption } from './analysisFields.js';
import type { AnalysisEditorController } from './useAnalysisEditor.js';
import type { FollowUpHost } from './usePanelFollowUps.js';
import { followUpOf, type FollowUp } from './followUp.js';

/** Stable identity for "nothing asked yet", so the memos below stay quiet. */
const NO_COLUMNS: readonly AnalysisColumnView[] = [];

/**
 * What of the analysis editor the result reads and drives: the draft's
 * shape and look, and the commands a chart pick and a repair call.
 * @experimental
 */
export type AnalysisResultInput = Pick<
  AnalysisEditorController,
  | 'aliases'
  | 'chart'
  | 'fields'
  | 'groups'
  | 'layout'
  | 'metrics'
  | 'moments'
  | 'pending'
  | 'setChartType'
  | 'setLayout'
  | 'submit'
  | 'updateChart'
  | 'windows'
>;

/**
 * Options of `useAnalysisResult`: the draft it reads the result through, and
 * where a follow-up opens.
 * @experimental
 */
export interface AnalysisResultOptions {
  /** The draft the result is looked at through. */
  analysis: AnalysisResultInput;
  /**
   * What a follow-up opens through: the workbench, or what a dashboard
   * panel hands in its place (`usePanelFollowUps`).
   */
  workbench: FollowUpHost;
}

/**
 * What `useAnalysisResult` answers: the result on screen, its chart and the
 * follow-ups a group offers.
 * @experimental
 */
export interface AnalysisResultController {
  /** The rows on screen, or null while there are none of an analysis. */
  view: AnalysisProjection | null;
  /** The config those rows ran on: what a chart and a follow-up address. */
  ran: AnalysisViewConfig | undefined;
  /**
   * The question the result answers or will answer: `ran` once rows are on
   * screen; before any are, the config on its way or the one that failed.
   * Undefined while nothing has been asked (`hasAsked`). What the rows are
   * *shaped* by — the reading, the chart types that fit, the slots a chart
   * can name — is known from the moment the question is sent, so the
   * toolbar and the visualization panel work while the first answer is on
   * its way and after it failed; only what needs the rows waits for them.
   */
  question: AnalysisViewConfig | undefined;
  /**
   * Every column of that question, as the result names them — the rows' own
   * schema, or the same projection over no rows while none have landed —
   * and the ones the table draws, in its order (`AnalysisProjection.columns`).
   * Both empty while nothing has been asked. The toolbar reads the first
   * out; a skeleton standing in for the table draws a bar per the second.
   */
  columns: readonly AnalysisColumnView[];
  tableColumns: readonly AnalysisColumnView[];
  /** The chart drawn over those rows, as the draft says to draw it. */
  chart: ChartSpec;
  /** The rows shaped for `chart`, or undefined while there is nothing to draw. */
  chartData: ChartData | undefined;
  /**
   * Which chart types the question's shape can draw, its rows included once
   * there are any (`fitCharts`); before anything was asked, the draft's
   * shape and the stages its chart names.
   */
  fits: Record<ChartType, ChartFit>;
  /** What the visualization panel shows as chosen. */
  picked: Picked;
  /**
   * Draw the rows as this type, or as the table. Over a question — rows on
   * screen, the first answer on its way, or a query that failed — it
   * redraws and never runs; with none asked — a saved chart refused, so
   * nothing ran — it fits the type to the draft's shape and runs (`repair`).
   */
  choose(next: Picked): void;
  /**
   * Whether a group of this result can be followed up at all. Over one
   * level of expanded elements its records are asked of one element (D38);
   * over elements of elements the menu opens and says why it cannot; over
   * an array the definition lets no condition match into, not at all.
   */
  pickable: boolean;
  /**
   * The menu over one pressed group, or null when no condition can say it;
   * without an action where its fields take none of what would be asked.
   * With `through`, over a span instead (D33 Q52): every bucket of a time
   * axis from `row`'s to `through`'s, read as one range (`drillSpan`) — a
   * brush along the axis, or a second row picked with Shift in the table.
   */
  followUp(row: RecordData, through?: RecordData): FollowUp | null;
}

/**
 * The draft's groups and metrics, the same arrays while their content is the
 * same: the editor may hand fresh ones on a render, and a chart refitted anew
 * each time would redraw (its zoom reset) while a dimension waits for Apply.
 */
function useSteadyShape(
  analysis: Pick<AnalysisResultInput, 'groups' | 'metrics'>,
): readonly [readonly AnalysisGroup[], readonly AnalysisMetric[]] {
  const key = canonicalJson([analysis.groups, analysis.metrics]);
  return useMemo(
    () => JSON.parse(key) as [AnalysisGroup[], AnalysisMetric[]],
    [key],
  );
}

/**
 * The analysis result as a host draws it (phase-2 review, developer #9):
 * which rows, which chart over them, what the picker offers, and what a
 * press on one group can do next. Everything here reads a kernel and writes
 * the runtime; the component that draws it keeps only what is about the
 * screen — which panel is open, where the keyboard is, which mark was
 * pressed and where. `/ui` consumes this and nothing below it, which is
 * the contract its entry states.
 *
 * **The rows are the config that ran; how they are looked at is the
 * draft.** A result's rows and columns come from the config it was shaped
 * by, and nothing else can name them. The layout and the chart are
 * presentation (D20, `ANALYSIS_PRESENTATION_MEMBERS`): drawn from those
 * rows as the draft says, so switching to a chart or picking another type
 * redraws without a run. The draft's chart is fitted to the shape that ran
 * **only while the two shapes differ** — a dimension added in the tray but
 * not yet run is no column of these rows — because `fitChartSlots` opens a
 * narrowed slot back up, which is right when the shape moved under the
 * chart and wrong on every render of a chart narrowed on purpose.
 *
 * A follow-up is read off the same config the rows ran on, not the draft:
 * the group pressed is a group of that result, not of what is being edited.
 * @experimental
 */
export function useAnalysisResult(
  runtime: ViewRuntime<AnalysisViewConfig> | null,
  { analysis, workbench }: AnalysisResultOptions,
): AnalysisResultController {
  const result = workbench.state?.result;
  const data = result?.data;
  const view: AnalysisProjection | null =
    data?.kind === 'analysis' ? data.view : null;
  const ran = result?.config.kind === 'analysis' ? result.config : undefined;
  // Before the first answer, the question itself. A query that was sent was
  // admitted, so the applied config is one the kernel can project; a config
  // refused before it ran was never asked, and stays undefined.
  const state = workbench.state;
  const applied = state?.applied;
  const asked =
    !ran && hasAsked(state) && applied?.kind === 'analysis'
      ? applied
      : undefined;
  const question = ran ?? asked;
  const definition = runtime?.definition;
  const shape = useMemo<Pick<AnalysisProjection, 'columns' | 'schema'> | null>(
    () =>
      view ??
      (asked && definition
        ? // Over no rows and as a table: the columns are all that is
          // wanted, and a chart shaped from nothing is work for no one.
          projectAnalysis(definition, { ...asked, layout: 'table' }, [])
        : null),
    [view, asked, definition],
  );
  const columns = shape ? (shape.schema ?? shape.columns) : NO_COLUMNS;
  const tableColumns = shape?.columns ?? NO_COLUMNS;

  // The moments of the question, read off its projection: a column that
  // reads as a date is one (`momentMetrics`), and no mark measures it.
  const moments = useMemo(() => momentColumns(columns), [columns]);
  const numericMetrics = useMemo(() => [...numericColumns(columns)], [columns]);
  // And what each measures (`metricMeasure`), so a combo picked here puts a
  // count and an amount on two axes as the editor would.
  const measures = useMemo(() => measureColumns(columns), [columns]);
  // The chart drawn over the rows that ran (`drawnChart`): the draft's own,
  // or refitted to the shape that ran while a dimension or a metric waits
  // for Apply. The sentences beside the result judge the same chart
  // (`drawnResultIssues`).
  const [draftGroups, draftMetrics] = useSteadyShape(analysis);
  const chart = useMemo(
    () =>
      question
        ? drawnChart(
            question,
            {
              groups: draftGroups,
              metrics: draftMetrics,
              chart: analysis.chart,
            },
            columns,
          )
        : analysis.chart,
    [analysis.chart, question, draftGroups, draftMetrics, columns],
  );
  // What the picker offers. Over rows, the shape that ran and the rows
  // themselves: a funnel over one dimension takes its stages from them the
  // moment it is picked (`withStagesFrom`), so only they say whether it has
  // the two it needs. Before anything ran — a saved view whose chart is
  // refused runs nothing — the draft's shape, and the stages its chart
  // already names: picking from there is how such a view is repaired.
  const fits = useMemo(
    () =>
      question
        ? fitCharts({
            groups: question.groups,
            metrics: question.metrics,
            moments,
            steps: stepsOf(question.groups, analysis.fields),
            ...(view ? { rows: view.rows } : {}),
          })
        : fitCharts({
            groups: analysis.groups,
            metrics: analysis.metrics,
            moments: analysis.moments,
            steps: stepsOf(analysis.groups, analysis.fields),
            chart: analysis.chart,
          }),
    [
      question,
      view,
      moments,
      analysis.groups,
      analysis.metrics,
      analysis.moments,
      analysis.chart,
      analysis.fields,
    ],
  );
  // A chart the question's shape cannot draw — every metric a moment,
  // nothing to measure — is its table: the rows are there, and an empty
  // frame would say there were none. Before anything was asked there is no
  // shape to judge. So is a share of a whole over rows in different
  // currencies (`shareRefusals`), which the runtime says why of beside the
  // result (`drawnResultIssues`); the table reads each row in its own.
  const fitting = !question || fits[chart.type]?.available !== false;
  const refused = useMemo(
    () =>
      view !== null &&
      ran !== undefined &&
      shareRefusals(
        { ...ran, chart, layout: 'chart' },
        view.rows,
        numericMetrics,
      ).length > 0,
    [view, ran, chart, numericMetrics],
  );
  const drawable = fitting && !refused;
  // Shaped as the runtime shaped it (`projectAnalysis`): day buckets stepped
  // in the engine's zone rather than the browser's, and a trend card's last
  // period the last one over when the question was asked — which is when
  // its answer arrived, less the time it took.
  const timeZone = runtime?.environment.timeZone;
  const askedAt = result ? result.receivedAt - result.elapsedMs : undefined;
  const chartData = useMemo(
    () =>
      view && ran && drawable
        ? shapeChart(
            { ...ran, chart, layout: 'chart' },
            view.rows,
            view.overall,
            chartShapeContext(
              view,
              ran,
              chart,
              timeZone,
              askedAt,
              definition,
              numericMetrics,
            ),
          )
        : undefined,
    [view, ran, chart, drawable, timeZone, askedAt, definition, numericMetrics],
  );
  // A refused share of a whole stays the chart picked: its options — the
  // stack, the 100% box, the value — are how it is put right, and the
  // picker shows the chart it is set to, though the table is drawn.
  const picked: Picked =
    analysis.layout === 'table' || !fitting ? 'table' : chart.type;

  // A chart that headlines the whole — a metric card over a trend — is one
  // the rows cannot draw alone: the buckets are only the groups that fit the
  // limit (`asksForWhole`). Picked over rows that ran without the whole, it
  // runs once, as the totals switch does. Not while the draft holds another
  // edit waiting for Apply — running would apply that too, which is not this
  // gesture's to do; the card adds up its buckets until then — and never
  // again for a config that asked and did not get it, which is a failed
  // query and not a missing question.
  const { submit, pending } = analysis;
  const wantsWhole =
    ran !== undefined &&
    analysis.layout === 'chart' &&
    drawable &&
    !asksForWhole(ran) &&
    asksForWhole({ ...ran, chart });
  // So does a split picked past the palette over rows that ran without its
  // axis's whole — including when `x` and `splitBy` swapped, since the kept
  // whole was grouped by the old axis (#8056): its rest is folded into
  // 「其他」 against that (D33 Q56).
  const wantsSplitWhole =
    view !== null &&
    ran !== undefined &&
    analysis.layout === 'chart' &&
    drawable &&
    foldsSplit({ ...ran, chart }, view.rows) &&
    (!foldsSplit(ran, view.rows) ||
      ran.chart.cartesian?.x !== chart.cartesian?.x);
  // And so does a chart that asks the source for a hidden metric the rows
  // that ran lack — a line Wow computes (D87–D88), a card's same period a
  // year earlier (D90): a chart edit never asks the source, and without the
  // run the line or the change would say the source cannot, when it was
  // only never asked.
  const wantsHidden =
    ran !== undefined &&
    analysis.layout === 'chart' &&
    drawable &&
    asksMore(
      analysis.windows,
      ran,
      { ...ran, chart },
      analysis.moments,
      view?.rows ?? [],
      definition?.analysis?.limits?.maxMetrics,
    );
  useEffect(() => {
    if ((wantsWhole || wantsSplitWhole || wantsHidden) && !pending) submit();
  }, [wantsWhole, wantsSplitWhole, wantsHidden, pending, submit]);

  const choose = (next: Picked) => {
    // Nothing asked — a saved chart refused, so nothing ran — is a repair.
    // A question on its way or one that failed is not: its shape is known,
    // and a pick redraws over it as it would over rows.
    if (!question) {
      repair(analysis, next);
      return;
    }
    if (next === 'table') {
      analysis.setLayout('table');
      return;
    }
    analysis.setLayout('chart');
    // Fitted to the question's shape, so a type picked while the first
    // answer is on its way — or after it failed — is the chart the rows
    // land in; and a funnel of a group's values given the order they came
    // in, once there are rows to take it from.
    const fitted = fitChartSlots(
      switchChartType(chart, next),
      question.groups,
      question.metrics,
      moments,
      measures,
    );
    analysis.updateChart(view ? withStagesFrom(fitted, view.rows) : fitted);
  };

  // Over expanded elements a group names an element, and the records behind
  // it are the ones with such an element (D38): one level can say that, a
  // deeper chain cannot and says so, an array no condition matches into
  // offers nothing.
  const expanded = (ran?.elements?.length ?? 0) > 0;
  const gap = ran && drillGap(ran);
  const pickable =
    ran !== undefined &&
    runtime !== null &&
    (!expanded ||
      gap !== undefined ||
      drillRecordConditions(ran, runtime.fields, runtime.kinds, []) !== null);

  const followUp = (row: RecordData, through?: RecordData): FollowUp | null =>
    followUpOf(
      {
        pickable,
        ran,
        runtime,
        workbench,
        analysis,
        chart,
        gap,
        expanded,
        moments,
      },
      row,
      through,
    );

  return {
    view,
    ran,
    question,
    columns,
    tableColumns,
    chart,
    chartData,
    fits,
    picked,
    choose,
    pickable,
    followUp,
  };
}

/**
 * A pick with no rows on screen. Nothing has run — most often because the
 * saved chart is refused (a funnel of one stage, or of averages), and a
 * refused config never runs — so there is nothing to redraw: the pick is
 * fitted to the shape of the draft (`setChartType`), which makes the config
 * one that validates, and then it runs.
 *
 * The table is always a way out, and needs nothing else: under the table
 * the chart is not judged (D20, `validateAnalysis`), so the refused chart
 * stays as it was saved and the table runs. The run is left to Apply while
 * the draft holds another edit, as a chart that asks for the whole is
 * (`wantsWhole`): running would apply that too, which is not this gesture's
 * to do.
 */
function chartShapeContext(
  view: AnalysisProjection,
  ran: AnalysisViewConfig,
  chart: ChartSpec,
  timeZone: string | undefined,
  askedAt: number | undefined,
  definition: DataViewDefinition | undefined,
  numericMetrics: readonly string[],
) {
  return {
    ...(timeZone === undefined ? {} : { timeZone }),
    ...(askedAt === undefined ? {} : { now: new Date(askedAt) }),
    cutShort: view.truncated || view.atLimit !== undefined,
    ...(view.hidesGroups ? { hidesGroups: true } : {}),
    ...(view.splitWhole && ran.chart.cartesian?.x === chart.cartesian?.x
      ? { splitWhole: view.splitWhole }
      : {}),
    ...(view.approximate ? { approximate: view.approximate } : {}),
    ...(definition?.analysis
      ? { valueOrder: valueOrderOf(definition, ran) }
      : {}),
    ...(numericMetrics.length > 0 ? { numericMetrics } : {}),
  };
}

function repair(
  analysis: Pick<
    AnalysisResultInput,
    'setLayout' | 'setChartType' | 'pending' | 'submit'
  >,
  next: Picked,
): void {
  if (next === 'table') analysis.setLayout('table');
  else {
    analysis.setLayout('chart');
    analysis.setChartType(next);
  }
  if (!analysis.pending) analysis.submit();
}

/**
 * The dimensions, by alias, whose field the definition declares the steps of
 * one process (`AggregationFieldCapability.steps`): a funnel is offered as
 * fitting over these alone.
 */
function stepsOf(
  groups: readonly AnalysisGroup[],
  fields: readonly AnalysisFieldOption[],
): ReadonlySet<string> {
  const declared = new Set(
    fields.filter(field => field.steps).map(field => field.field),
  );
  return new Set(
    groups
      .filter(group => declared.has(group.field ?? ''))
      .map(group => group.alias),
  );
}

/**
 * Whether `next` asks the source for a hidden metric `ran` did not: one
 * the chart reads (`hiddenMetrics`) that the rows on screen were never
 * asked for, in the room what they carry beside leaves (`carriedBeside`).
 */
function asksMore(
  windows: readonly string[],
  ran: AnalysisViewConfig,
  next: AnalysisViewConfig,
  moments: ReadonlySet<string>,
  rows: readonly RecordData[],
  maxMetrics: number | undefined,
): boolean {
  if (windows.length === 0) return false;
  const { money, room } = carriedBeside(ran, rows, maxMetrics);
  const aliases = (config: AnalysisViewConfig) =>
    hiddenMetrics(
      windows,
      config,
      line => movingWindow(config, line),
      moments,
      money,
      room,
    ).map(metric => metric.alias);
  const asked = new Set(aliases(ran));
  return aliases(next).some(alias => !asked.has(alias));
}
