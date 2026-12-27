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
  AnalysisViewConfig,
  RecordData,
  WaterfallSpec,
} from '../model/index.js';
import { rowReader, UNMEASURED, wholeReader } from './chartRows.js';
import { forwardInTime, timeGroup } from './timeAxis.js';

/** One step of a waterfall: its group, its change, and where it floats. */
export interface WaterfallStep {
  /** The group value the step stands for. */
  x: unknown;
  /**
   * The change the step brings, as its row measured it — unless
   * `unmeasured` is set, when it is a placeholder (0) and not a
   * measurement.
   */
  value: number;
  /** The running total before the step. */
  start: number;
  /** The running total after it: `start + value`. */
  end: number;
  /**
   * Set when nothing measured the step's change: a sum the projection could
   * not put one number on (several currencies, a metric outside the
   * question's dates), or a source that answered none (#7900). When set,
   * `value` is a placeholder and not a measurement: it stays a number only
   * because the member cannot widen once the API is frozen, so read this
   * before `value`. The step changes nothing it can say: `start` and `end`
   * are both the running total where it stands, and the total leaves it out
   * (`WaterfallData.total`).
   */
  unmeasured?: true;
}

/**
 * What a waterfall chart draws: its steps and their running total.
 * @experimental
 */
export interface WaterfallData {
  type: 'waterfall';
  steps: WaterfallStep[];
  /**
   * The total the steps arrive at, drawn as the closing bar from zero —
   * left out when the spec asked for none (`WaterfallSpec.total`). When every
   * shown step is measured it is always the sum of the steps drawn, so the
   * chart closes on itself; over rows cut short it stays the sum of the
   * groups shown (with the truncation note) even when an ungrouped totals row
   * measured the whole (#7951). Only when a shown step has no number
   * (`WaterfallStep.unmeasured`) — so the sum of the others is no whole —
   * does the total fall back to the whole the totals row measured
   * (`totalWhole`), else that sum flagged as partial (`totalPartial`), which
   * a drawing says is of the steps measured; and with no step measured and no
   * whole, it is left out and `totalUnmeasured` set.
   */
  total?: number;
  /**
   * Set when `total` is the whole the ungrouped totals row measured
   * (`table.totals`) rather than the steps' sum: only when a shown step had
   * no number and the whole did (never when every shown step is measured,
   * even over truncated rows, #7951). The steps then need not arrive at it.
   */
  totalWhole?: true;
  /**
   * Set when `total` is the sum of the steps measured and not the whole: a
   * step had no number, and no totals row measured the whole. It is a sum
   * of some steps, so a reader that takes `total` for the total reads this
   * first, as the drawing does when it says what the total is of.
   */
  totalPartial?: true;
  /**
   * Set when a total was asked for and nothing measured one: no step had a
   * number and no totals row measured the whole. `total` is then absent,
   * and the total is read as no number, not as one of 0.
   */
  totalUnmeasured?: true;
}

/**
 * A step's change, or none where nothing measured it (`unmeasured`): the
 * one way the package reads a step's value, so the placeholder a step with
 * no number carries is never read as one (#7900). A test holds every
 * reader to it (`test/measuredAccess.test.ts`).
 * @experimental
 */
export function stepValue(step: WaterfallStep): number | null {
  return step.unmeasured === true ? null : step.value;
}

/**
 * A waterfall's steps, each its row's number and the running total it
 * starts and ends at, from zero. A step over time runs earliest first, as
 * every time axis does; any other dimension keeps the rows' order, which is
 * the view's sort — the steps are read in that order, so it is the
 * analyst's. A period the rows lack is no step: nothing changed in it that
 * the rows know of, and a 0 written in would say what the query did not.
 * A row whose number nothing measured is a step that changes nothing it
 * can say (`WaterfallStep.unmeasured`), in its place, and the total is
 * what is known of the whole (`WaterfallData.total`).
 */
export function shapeWaterfall(
  spec: WaterfallSpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  totals?: RecordData,
  numericMetrics?: readonly string[],
): WaterfallData {
  const ordered = timeGroup(config, spec.x)
    ? forwardInTime(rows, row => row[spec.x])
    : rows;
  const read = rowReader(config, numericMetrics);
  let running = 0;
  let measured = 0;
  const steps = ordered.map((row): WaterfallStep => {
    const value = read(row, spec.value);
    const start = running;
    if (value === UNMEASURED)
      return { x: row[spec.x], value: 0, start, end: start, unmeasured: true };
    measured += 1;
    running += value;
    return { x: row[spec.x], value, start, end: running };
  });
  return {
    type: 'waterfall',
    steps,
    ...(spec.total === false
      ? {}
      : totalOf(
          running,
          measured < steps.length,
          measured,
          totals,
          spec,
          config,
          numericMetrics,
        )),
  };
}

/**
 * The closing total, one of four the data tell apart: the steps' sum while
 * every shown step was measured — keeping step-to-total closure over
 * truncated rows even when a totals row measured the whole (#7951), paired
 * with the truncation note; past a step with none, the whole the totals row
 * measured (`totalWhole`), else the sum of those measured (`totalPartial`),
 * else nothing (`totalUnmeasured`).
 */
function totalOf(
  sum: number,
  stepped: boolean,
  measured: number,
  totals: RecordData | undefined,
  spec: WaterfallSpec,
  config: AnalysisViewConfig,
  numericMetrics?: readonly string[],
): Pick<
  WaterfallData,
  'total' | 'totalWhole' | 'totalPartial' | 'totalUnmeasured'
> {
  if (!stepped) return { total: sum };
  const whole =
    totals === undefined
      ? UNMEASURED
      : wholeReader(config, numericMetrics)(totals, spec.value);
  if (whole !== UNMEASURED) return { total: whole, totalWhole: true };
  return measured > 0
    ? { total: sum, totalPartial: true }
    : { totalUnmeasured: true };
}
