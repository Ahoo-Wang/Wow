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

import type { AnalysisViewConfig, RecordData } from '../model/index.js';
import { isAdditiveMetric } from './additive.js';
import {
  hasAnyCurrency,
  hasDistinctCurrencies,
  registerChartCurrencies,
} from './chartCurrencies.js';
import { amountCurrency, heldCurrency } from './currency.js';
import {
  absenceReader,
  orNull,
  rowReader,
  seriesKey,
  type RowReader,
} from './chartRows.js';

/** One stage of a funnel: its label and value. */
export interface FunnelStage {
  label: string;
  /**
   * The stage's number — unless `unmeasured` is set, when it is a
   * placeholder (0) and not a measurement.
   */
  value: number;
  /**
   * Set when nothing measured this stage: its metric over no record (an
   * average, a minimum), a number the projection could not put one figure
   * on (a sum of several currencies, a metric outside the question's
   * dates), or a group the rows lack that is not known to have had no
   * records (#7900). When set, `value` is a placeholder and not a
   * measurement: it stays a number only because the member cannot widen
   * once the API is frozen, so read this before `value`. Such a stage has
   * no `conversion`, `share` or `drop`, nor has the stage after it a
   * `conversion` or a `drop`; a first stage with none leaves every stage
   * without a `share`. A stage that accumulates one (`cumulative`) has
   * none either, and nor does one that would add stages in different
   * currencies — money whose currency each record holds, a dollar stage
   * after a yen one.
   */
  unmeasured?: true;
  /**
   * For a stage taken from a dimension, that dimension's value as the rows
   * hold it — what a press on the stage names the group by (D33 batch C),
   * the stage's key where no row has it. Absent for a metric's stage, which
   * is no group.
   */
  group?: unknown;
  /**
   * This stage against the one before it — 1 for the first stage, nothing
   * when the one before is 0, where there is nothing to convert from, or
   * when either has no number (`unmeasured`) or the two are amounts in
   * different currencies.
   */
  conversion?: number;
  /**
   * This stage against the first — nothing when the first is 0, or when
   * either has no number (`unmeasured`) or the two are amounts in different
   * currencies. The last stage's is the funnel's overall conversion.
   */
  share?: number;
  /**
   * What the one before it had and this stage has not: the one before's
   * value minus this one's — negative where this stage is bigger. Absent on
   * the first stage, which has nothing before it, and where either has no
   * number (`unmeasured`) or the two are amounts in different currencies.
   */
  drop?: number;
}

/**
 * What a funnel chart draws: its stages and their values.
 * @experimental
 */
export interface FunnelData {
  type: 'funnel';
  stages: FunnelStage[];
  /**
   * Each stage is "reached at least this stage" — itself and every later
   * one added up — rather than the stage's own rows, because the spec asked
   * for it (`FunnelStages.cumulative`). Its values then differ from the
   * table's, and a drawing that does not say so reads as a wrong number.
   */
  cumulative?: true;
  /**
   * The stage whose drop from the one before is the largest share of the
   * one before — the step where the funnel loses the most, the first of
   * equals. Absent when no stage lost anything, or none can say how much of
   * what it had (the one before was 0), or a stage has no number
   * (`unmeasured`): the steps into and out of it lost what nobody can say,
   * and either may be the largest — 100, then none, then 10 lost at least
   * two thirds on one of the two. So does a step between two stages in
   * different currencies.
   */
  largestDrop?: number;
}

/**
 * A stage's number, or none where nothing measured it (`unmeasured`): the
 * one way the package reads a stage's value, so the placeholder a stage
 * with no number carries is never read as one (#7900). A test holds every
 * reader to it (`test/measuredAccess.test.ts`).
 * @experimental
 */
export function stageValue(stage: FunnelStage): number | null {
  return stage.unmeasured === true ? null : stage.value;
}

/** A stage of `label` at `value`, or one with no number when none. */
function stageAt(label: string, value: number | null): FunnelStage {
  return value === null
    ? { label, value: 0, unmeasured: true }
    : { label, value };
}

/**
 * A funnel's stages, each its own number or none (#7900). A metric's stage
 * reads the one row of an ungrouped question; a group's stage the row of
 * that group. A row the rows lack is a 0 only where the metric adds up and
 * the group is known to have had no records (`absenceReader`) — an
 * ungrouped question over no record came back with no row at all, and its
 * count is 0 — and has no number otherwise, as a pivot fills its holes.
 * Over a source that hides the groups of few records (`hidesGroups`) no row
 * is known to be a 0, the one of an ungrouped question included.
 */
export function shapeFunnel(
  spec: NonNullable<AnalysisViewConfig['chart']['funnel']>,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  numericMetrics?: readonly string[],
  hidesGroups = false,
): FunnelData {
  const read = rowReader(config, numericMetrics);
  const absent = absenceReader(config, rows, hidesGroups);
  const missing = (metric: string, at: Record<string, unknown>) =>
    isAdditiveMetric(config.metrics.find(entry => entry.alias === metric)) &&
    absent(at)
      ? 0
      : null;
  // Each stage's currency, for money whose currency each record holds: two
  // stages in different ones are two amounts, neither a part of the other.
  const { stages: from } = spec;
  const codesBy = (codeOf: typeof heldCurrency) =>
    from.from === 'metrics'
      ? from.items.map(item => codeOf(item.metric, config, rows[0]))
      : stageRows(from, rows).map(row => codeOf(from.value, config, row));
  const codes = codesBy(heldCurrency);
  const raw: FunnelStage[] =
    spec.stages.from === 'metrics'
      ? spec.stages.items.map(item => {
          const row = rows[0];
          return stageAt(
            item.label ?? item.metric,
            row === undefined
              ? missing(item.metric, {})
              : orNull(read(row, item.metric)),
          );
        })
      : stagesFromGroup(spec.stages, rows, read, missing, codes);

  const stages = withConversion(raw, codes);
  const largestDrop = largestDropOf(stages, codes);
  const data: FunnelData = {
    type: 'funnel',
    stages,
    ...(largestDrop === undefined ? {} : { largestDrop }),
    ...(spec.stages.from === 'group' && spec.stages.cumulative === true
      ? { cumulative: true as const }
      : {}),
  };
  const measured = (of: readonly (string | undefined)[]) =>
    stages.map((stage, index) =>
      stageValue(stage) === null ? undefined : of[index],
    );
  const held = measured(codes);
  if (hasAnyCurrency(held)) {
    registerChartCurrencies(data, {
      type: 'funnel',
      stages: measured(codesBy(amountCurrency)),
      mixed: hasDistinctCurrencies(held),
    });
  }
  return data;
}

/**
 * The stages a group's values make, in the business order, each its own
 * rows' number — the same number the table and the bar chart show beside
 * that value, which is what Metabase draws too.
 *
 * Accumulating was the default once, on the reading that each object sits
 * in exactly one stage and "reached at least here" is this stage and every
 * later one. That holds for a status an order moves through and for nothing
 * else a category can be: an event's type, a warehouse. The compensation
 * service's 「事件类型分布」 drew 「首次失败 1,831,229」 — the seven types
 * added up — beside a table that said 65.9万. So a funnel accumulates only
 * when asked, and then says so (`FunnelData.cumulative`).
 */
function stagesFromGroup(
  stages: Extract<
    NonNullable<AnalysisViewConfig['chart']['funnel']>['stages'],
    { from: 'group' }
  >,
  rows: readonly RecordData[],
  read: RowReader,
  missing: (metric: string, at: Record<string, unknown>) => number | null,
  codes: readonly (string | undefined)[],
): FunnelStage[] {
  const byCategory = new Map<
    string,
    { value: number | null; group: unknown }
  >();
  for (const row of rows) {
    byCategory.set(seriesKey(row[stages.category]), {
      value: orNull(read(row, stages.value)),
      group: row[stages.category],
    });
  }

  // The configured order names group values, so it is read through the same
  // key: a stage written as `1` is the string `1`, never the number. A value
  // no row has is a group the rows lack: a 0 only where that is known.
  const ordered = stages.order.map(key => {
    const found = byCategory.get(seriesKey(key));
    return {
      label: key,
      value:
        found === undefined
          ? missing(stages.value, { [stages.category]: key })
          : found.value,
      group: found?.group ?? key,
    };
  });
  if (stages.cumulative !== true)
    return ordered.map(stage => ({
      ...stageAt(stage.label, stage.value),
      group: stage.group,
    }));

  // Asked to, each object is read as sitting in exactly one stage, so
  // "reached at least here" is the sum of this stage and every later one —
  // and no number from the first later one that has none.
  // Nor from the first later one in another currency than those after it.
  let running: number | null = 0;
  const summed = new Set<string>();
  return ordered
    .map((stage, index) => ({ ...stage, code: codes[index] }))
    .reverse()
    .map(stage => {
      if (stage.code !== undefined) summed.add(stage.code);
      running =
        running === null || stage.value === null || summed.size > 1
          ? null
          : running + stage.value;
      return { ...stageAt(stage.label, running), group: stage.group };
    })
    .reverse();
}

/** Each of a group's stages' row, in the business order; none where the rows lack it. */
function stageRows(
  stages: Extract<
    NonNullable<AnalysisViewConfig['chart']['funnel']>['stages'],
    { from: 'group' }
  >,
  rows: readonly RecordData[],
): (RecordData | undefined)[] {
  const byCategory = new Map(
    rows.map(row => [seriesKey(row[stages.category]), row] as const),
  );
  return stages.order.map(key => byCategory.get(seriesKey(key)));
}

/** Whether stages `a` and `b` are amounts in different currencies. */
function apart(
  codes: readonly (string | undefined)[],
  a: number,
  b: number,
): boolean {
  return (
    codes[a] !== undefined && codes[b] !== undefined && codes[a] !== codes[b]
  );
}

/**
 * Each stage against the one before it and against the first, and what it
 * lost on the way from the one before. Both conversions, always: the one
 * before says where the funnel leaks, the first says how much of what came
 * in is still here, and a reader asks both of one drawing (2026-09-25).
 * They are read off the numbers drawn, so a funnel that accumulates
 * (`cumulative`) converts its "reached at least" numbers, and its drop
 * between two stages is exactly the earlier stage's own rows — the ones
 * that stopped there.
 */
function withConversion(
  stages: FunnelStage[],
  codes: readonly (string | undefined)[],
): FunnelStage[] {
  if (stages.length === 0) return stages;
  const first = stageValue(stages[0]);
  return stages.map((stage, index) => {
    const value = stageValue(stage);
    // A stage with no number converts nothing and is converted to nothing;
    // nor is a stage in another currency than the one it is read against.
    if (value === null) return stage;
    const share =
      first === null || first === 0 || apart(codes, index, 0)
        ? undefined
        : value / first;
    if (index === 0)
      return {
        ...stage,
        conversion: 1,
        ...(share === undefined ? {} : { share }),
      };
    const before = apart(codes, index, index - 1)
      ? null
      : stageValue(stages[index - 1]);
    return {
      ...stage,
      ...(before === null || before === 0
        ? {}
        : { conversion: value / before }),
      ...(share === undefined ? {} : { share }),
      ...(before === null ? {} : { drop: before - value }),
    };
  });
}

/**
 * The stage that lost the largest share of the one before it, if any lost
 * and every step's loss is known.
 */
function largestDropOf(
  stages: readonly FunnelStage[],
  codes: readonly (string | undefined)[],
): number | undefined {
  if (
    stages.some(
      (stage, index) =>
        stageValue(stage) === null ||
        (index > 0 && apart(codes, index, index - 1)),
    )
  )
    return undefined;
  let found: number | undefined;
  let deepest = 0;
  stages.forEach((stage, index) => {
    if (index === 0 || stage.conversion === undefined) return;
    const lost = 1 - stage.conversion;
    if (lost > deepest) {
      deepest = lost;
      found = index;
    }
  });
  return found;
}
