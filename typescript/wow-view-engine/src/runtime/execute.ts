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

import type { CursorQuery, PagedQuery } from '@ahoo-wang/wow-client/dsl';
import {
  FIRST_PAGE,
  OTHER_LANE_ID,
  compileRecord,
  kanbanLanes,
  laneConfig,
  compileSummaries,
  projectRecord,
  projectSummaries,
  validateRecord,
  type RecordProjection,
  type SummaryRow,
} from '../record/index.js';
import {
  chartAsTable,
  compileAnalysis,
  compileAnalysisTotals,
  projectAnalysis,
  validateAnalysis,
  type AnalysisProjection,
} from '../analysis/index.js';
import { currencyIssues } from '../analysis/currency.js';
import {
  SHARE_REFUSAL_CODES,
  shareRefusals,
} from '../analysis/shareCurrency.js';
import { foldsSplit, splitWholeConfig } from '../analysis/splitOther.js';
import { drawnAsTable, drawnChart } from '../analysis/drawnChart.js';
import { metricReach } from '../analysis/metricWindow.js';
import {
  issue,
  type FieldKindRegistry,
  type FilterCompileContext,
} from '../filter/index.js';
import type {
  AnalysisViewConfig,
  DataViewConfig,
  DataViewDefinition,
  Issue,
  ViewConfig,
  RecordData,
  RecordPageTarget,
  RecordViewConfig,
  RuntimeLimits,
} from '../model/index.js';
import type { RuntimeEnvironment } from './environment.js';
import {
  isCalledOff,
  type QueryFailureReporter,
  type QueryReadOperation,
} from './failure/failures.js';
import {
  resultIssues,
  type ProjectedView,
  type RecordSource,
} from './source.js';
import { sourceReason } from './failure/sourceReason.js';
import { deprecatedUses } from './deprecated.js';
import { executeKanban } from './kanban.js';
import {
  aggregationWeight,
  queryWeight,
  type QueryWeight,
} from './queryWeight.js';

/** Everything an execution needs besides the config itself. */
export interface KernelContext {
  definition: DataViewDefinition;
  kinds: FieldKindRegistry;
  limits: RuntimeLimits;
  environment: RuntimeEnvironment;
  source: RecordSource;
  /**
   * Tells the host of a query that failed where nothing rejects to a caller
   * who would: a summary, a total or a split answered without (D40). The
   * view's own query is told by the runtime, which knows whether it still
   * counts. The report waits for the source's answer to be read, so it can
   * say the rule a Wow service said the query broke (D40).
   */
  queryFailed: QueryFailureReporter;
}

/** Admission, dispatched by kind. Both kernels take the same three inputs. */
export function validateDataConfig(
  context: Pick<KernelContext, 'definition' | 'kinds' | 'limits'>,
  config: DataViewConfig,
): Issue[] {
  const { definition, kinds, limits } = context;
  const found =
    config.kind === 'record'
      ? validateRecord(definition, config, kinds, { limits })
      : validateAnalysis(definition, config, kinds, { limits });
  // Only a config the kernel admits compiles; its weight is judged then.
  return found.some(entry => entry.severity === 'error')
    ? found
    : [
        ...found,
        ...weightIssues(context, config),
        ...deprecatedUses(definition.fields, config),
      ];
}

/**
 * The compiled query weighed as the source's guard weighs it (capabilities.md
 * 4.5, C3): over `maxQueryFilterNodes` nodes, or a node over
 * `maxFilterValues` values, and the source refuses it, so it is refused
 * here first and never sent. Relative times compile to the same shape
 * whenever they are resolved, so any moment will do.
 */
function weightIssues(
  context: Pick<KernelContext, 'definition' | 'kinds' | 'limits'>,
  config: DataViewConfig,
): Issue[] {
  const { definition, kinds, limits } = context;
  const at: FilterCompileContext = { now: WEIGHED_AT, timeZone: 'UTC' };
  let weight: QueryWeight;
  try {
    weight =
      config.kind === 'record'
        ? recordWeight(definition, config, kinds, at)
        : aggregationWeight(
            compileAnalysis(definition, config, { kinds, context: at, limits }),
          );
  } catch {
    // A compiler that throws on an admitted config is a defect the query
    // itself will report; the weight has nothing to add to it.
    return [];
  }
  const issues: Issue[] = [];
  if (weight.nodes > limits.maxQueryFilterNodes)
    issues.push(
      issue('runtime.query.too-many-nodes', ['filter'], {
        count: weight.nodes,
        max: limits.maxQueryFilterNodes,
      }),
    );
  if (weight.values > limits.maxFilterValues)
    issues.push(
      issue('runtime.query.too-many-values', ['filter'], {
        count: weight.values,
        max: limits.maxFilterValues,
      }),
    );
  return issues;
}

function recordWeight(
  definition: DataViewDefinition,
  config: RecordViewConfig,
  kinds: FieldKindRegistry,
  at: FilterCompileContext,
): QueryWeight {
  const page = firstPageOf(definition);
  if (!page) return { nodes: 0, values: 0 };
  // A kanban's heaviest question is its「其他」lane, whose `NOT_IN` carries
  // every option (D83); its counts ask the same tree with the shown ones.
  const other = kanbanLanes(definition, config).find(
    lane => lane.id === OTHER_LANE_ID,
  );
  const asked = other ? laneConfig(definition, config, other) : config;
  const query = compileRecord(definition, asked, { kinds, context: at, page });
  return queryWeight([query.filter]);
}

const WEIGHED_AT = new Date(0);

/** The first page of the definition's paging mode. */
export function firstPageOf(
  definition: DataViewDefinition,
): RecordPageTarget | undefined {
  const paging = definition.record?.paging;
  return paging ? FIRST_PAGE[paging] : undefined;
}

/**
 * Compiles, queries and projects, in one scheduler slot.
 *
 * Summaries and totals travel with their main query rather than taking a slot
 * of their own: they belong to the same view of the same moment, and a second
 * slot would let them supersede or outlive it.
 */
export function executeDataConfig(
  context: KernelContext,
  config: DataViewConfig,
  page: RecordPageTarget | undefined,
  controller: AbortController,
): Promise<ProjectedView> {
  const filterContext: FilterCompileContext = {
    now: context.environment.now(),
    timeZone: context.environment.timeZone,
  };
  return config.kind === 'record'
    ? executeRecord(context, config, page, filterContext, controller)
    : executeAnalysis(context, config, filterContext, controller);
}

async function executeRecord(
  context: KernelContext,
  config: RecordViewConfig,
  page: RecordPageTarget | undefined,
  filterContext: FilterCompileContext,
  controller: AbortController,
): Promise<ProjectedView> {
  if (config.layout === 'kanban')
    return executeKanban(context, config, filterContext, controller);
  const { definition, kinds, source } = context;
  // `validateRecord` rejects a record config whose definition declares no
  // record capability, so the paging mode is known by the time we execute.
  const target = page ?? firstPageOf(definition) ?? FIRST_PAGE.paged;
  const query = compileRecord(definition, config, {
    kinds,
    context: filterContext,
    page: target,
  });
  const totals = compileSummaries(definition, config, kinds, filterContext);

  const [result, rows] = await Promise.all([
    'cursor' in target
      ? source.cursor(query as CursorQuery, { signal: controller.signal })
      : source.paged(query as PagedQuery, { signal: controller.signal }),
    // A failed summary query costs the summary row's scope, never the page
    // itself — and the downgrade is reported rather than absorbed, below.
    totals
      ? attempt(
          context,
          'summaries',
          controller,
          source.aggregate(totals, { signal: controller.signal }),
        )
      : null,
  ]);

  const index = 'index' in target ? target.index : 1;
  const view = projectRecord(definition, config, result, {
    pageIndex: index,
    limits: context.limits,
  });
  const summaries = summaryRow(context, config, result.list, rows);
  return {
    kind: 'record',
    view,
    summaries,
    issues: summaries?.over === 'page' ? [summaryDowngraded()] : [],
  };
}

/**
 * The summary row again, over rows already on screen.
 *
 * A record view whose summaries changed and nothing else (`restyledOnly`)
 * asks the source for the aggregation alone: the page it would fetch with it
 * is the page it has, so fetching it again would only say 「正在查询」 over
 * rows that do not change. `view` is those rows, already drawn under the
 * new config; the aggregation failing falls back to adding them up, as it
 * does beside a page.
 */
export async function executeSummaries(
  context: KernelContext,
  config: RecordViewConfig,
  view: RecordProjection,
  controller: AbortController,
): Promise<ProjectedView> {
  const filterContext: FilterCompileContext = {
    now: context.environment.now(),
    timeZone: context.environment.timeZone,
  };
  const { definition, kinds, source } = context;
  const totals = compileSummaries(definition, config, kinds, filterContext);
  const rows = totals
    ? await attempt(
        context,
        'summaries',
        controller,
        source.aggregate(totals, { signal: controller.signal }),
      )
    : null;
  const summaries = summaryRow(
    context,
    config,
    view.rows.map(row => row.data),
    rows,
  );
  return {
    kind: 'record',
    view,
    summaries,
    issues: summaries?.over === 'page' ? [summaryDowngraded()] : [],
  };
}

/**
 * A query whose failure is one of the answers, not the end of the request.
 * The screen says what it cost; the host is told what failed — unless the
 * request it rode with was called off, which is no failure at all.
 */
function attempt<T>(
  context: KernelContext,
  operation: QueryReadOperation,
  controller: AbortController,
  query: Promise<T>,
): Promise<T | null> {
  return query.catch(async (error: unknown) => {
    if (!isCalledOff(error, controller.signal))
      await context.queryFailed(operation, error);
    return null;
  });
}

/**
 * The summary row, at the widest scope that actually answered.
 *
 * `total` is its own aggregation over everything the conditions match;
 * `page` is the rows on screen added up, which is all that is left when that
 * aggregation fails. Dropping the row instead would be no kinder — a page
 * total is a useful number — so it stays, saying which of the two it is, and
 * the caller reports the downgrade. An AVG over the twenty rows in front of
 * you, presented as the AVG over forty thousand, is the one mistake this row
 * could make; silence about it is how that mistake is made.
 */
function summaryRow(
  context: KernelContext,
  config: RecordViewConfig,
  pageRows: readonly RecordData[],
  totals: RecordData[] | null,
): SummaryRow | null {
  if ((config.summaries ?? []).length === 0) return null;
  return totals
    ? projectSummaries(context.definition, config, {
        scope: 'total',
        result: totals,
      })
    : projectSummaries(context.definition, config, {
        scope: 'page',
        rows: pageRows,
      });
}

/**
 * The scope the summary row lost.
 *
 * Nothing is parameterised: the path addresses the `summaries` the config
 * asked for, and which rows the row does cover is what its own label says.
 * It is built per result all the same, so no two results share one object.
 */
function summaryDowngraded(): Issue {
  return issue(
    'runtime.summary.page-only',
    ['summaries'],
    undefined,
    'warning',
  );
}

async function executeAnalysis(
  context: KernelContext,
  config: AnalysisViewConfig,
  filterContext: FilterCompileContext,
  controller: AbortController,
): Promise<ProjectedView> {
  const { definition, kinds, limits, source } = context;
  const query = compileAnalysis(definition, config, {
    kinds,
    context: filterContext,
    limits,
  });
  const totalsQuery = compileAnalysisTotals(
    definition,
    config,
    kinds,
    filterContext,
  );

  const [rows, totals] = await Promise.all([
    source.aggregate(query, { signal: controller.signal }),
    totalsQuery
      ? attempt(
          context,
          'totals',
          controller,
          source.aggregate(totalsQuery, { signal: controller.signal }),
        )
      : null,
  ]);

  const projected = projectAnalysis(definition, config, rows, {
    totals: totals ?? undefined,
    kinds,
    context: filterContext,
    limits,
  });
  // A split past the palette that adds up asks once more, grouped by its
  // axis alone, for the rest it folds into 「其他」 (D33 Q56) — only then, so
  // every other chart costs the queries it did. Failing, the chart draws
  // every series, as over a metric that does not add up — and says so,
  // with the source's reason (D42): a chart that quietly draws another
  // chart than the one asked for is the one thing it must not do.
  // A chart drawn as its table for its shape (`chartAsTable`) folds no
  // split, and no edit of the chart alone makes that shape fit. One its
  // rows' currencies refuse still asks: a chart edit that lifts the refusal
  // (the stack turned off) draws the split at once, and needs its rest.
  const unfit = chartAsTable(definition, config);
  const whole =
    !unfit && foldsSplit(config, projected.rows)
      ? await source
          .aggregate(
            compileAnalysis(
              definition,
              splitWholeConfig(definition, config, limits),
              { kinds, context: filterContext, limits },
            ),
            { signal: controller.signal },
          )
          .then(
            answer => ({ rows: answer }),
            async (error: unknown) => {
              // The host is told what failed, as `attempt` tells it, unless
              // the request it rode with was called off.
              if (!isCalledOff(error, controller.signal))
                await context.queryFailed('split', error);
              return { reason: await sourceReason(error) };
            },
          )
      : null;
  const view =
    whole && 'rows' in whole
      ? projectAnalysis(definition, config, rows, {
          totals: totals ?? undefined,
          kinds,
          context: { ...filterContext, splitWhole: whole.rows },
          limits,
        })
      : projected;
  return {
    kind: 'analysis',
    view,
    issues: [
      ...(whole && 'reason' in whole
        ? [
            issue(
              SPLIT_WHOLE_FAILED,
              ['chart', 'cartesian', 'splitBy'],
              { reason: whole.reason },
              'warning',
            ),
          ]
        : []),
      ...currencyIssues(definition, config, [
        ...view.rows,
        ...(view.overall ? [view.overall] : []),
      ]),
      ...howDrawn(config, view, unfit),
      ...outOfReachIssues(config, filterContext),
    ],
  };
}

/**
 * A note for each metric whose own dates the question's miss altogether
 * (`metricReach`): its column reads empty, and the reader is told why —
 * 「上月同期」 on a board narrowed to one day this month counted nothing
 * of last month, and an empty bar says less than a 0 would, but not why.
 */
function outOfReachIssues(
  config: AnalysisViewConfig,
  filterContext: FilterCompileContext,
): Issue[] {
  const reach = metricReach(config, filterContext);
  return config.metrics.flatMap((metric, index) =>
    reach.get(metric.alias) === 'out'
      ? [
          issue(
            'analysis.metric.out-of-reach',
            ['metrics', index],
            { metric: metric.label ?? metric.alias },
            'note',
          ),
        ]
      : [],
  );
}

/** A split's rest asked for and not had (D42). */
const SPLIT_WHOLE_FAILED = 'analysis.split.whole-failed';

/**
 * The findings a result makes about the groups below its last row
 * (`cutShortIssues`). A workbench draws them beside the result they are
 * about rather than in the status line over the whole view: a sentence
 * about the rows belongs where the rows are (2026-09-23 audit).
 */
export const CUT_SHORT_CODES: readonly string[] = [
  'analysis.result.more-groups',
  'analysis.result.at-limit',
];

/**
 * What the screen is told about the groups below the last row.
 *
 * A grouping that goes on past the last row shown makes every share,
 * percentage and slice on the screen a fraction of a prefix — the one thing a
 * reader cannot check for themselves. The query asked for one row more than
 * the limit, so this is normally a fact rather than a guess
 * (`analysis.result.more-groups`); only where no probe was possible is it
 * still said as a maybe (`analysis.result.at-limit`), and the two are never
 * both true. See `analysisProbeLimit` and `AnalysisProjection.truncated`.
 */
function cutShortIssues(
  config: AnalysisViewConfig,
  view: Pick<AnalysisProjection, 'truncated' | 'atLimit'>,
): Issue[] {
  // Only shares of a whole mislead when the whole is cut short: a pie's
  // slices are fractions of the groups shown. Elsewhere every row is its
  // own true number, and a view that asks for its top 30 has left the rest
  // out on purpose — worth saying, but as a note, not as a warning that
  // something is wrong.
  const severity = sharesOfWhole(config) ? 'warning' : 'note';
  // A ranking — the groups ordered by a metric and cut at N — left the rest
  // out on purpose: 「销售额前 10 的城市」 is the question, and a note under
  // it saying "only the first 10 are shown" tells its author what they
  // asked for. The probe cannot know intent; the sort is the one place the
  // config says it. Unsorted, or sorted by a dimension, the first N are
  // whichever the order happens to put first, and the note stays. A pie
  // keeps its warning either way: its slices are shares of what is shown.
  if (severity === 'note' && isRanking(config)) return [];
  if (view.truncated)
    return [
      issue(
        'analysis.result.more-groups',
        ['limit'],
        { limit: config.limit },
        severity,
      ),
    ];
  if (view.atLimit === undefined) return [];
  return [
    issue(
      'analysis.result.at-limit',
      ['limit'],
      { limit: view.atLimit },
      severity,
    ),
  ];
}

/**
 * The last result's findings as the screen draws them now
 * (`resultIssues`), the groups cut short judged again for the layout and
 * the chart in the draft: a redraw — table to chart, bars to a pie — runs
 * nothing, so the finding the run made described the chart it ran with,
 * and a ranking redrawn as a pie said nothing until it was saved and
 * opened again, then went on warning as the table (second review
 * R2-P1-1). So is a share of a whole the rows' currencies refuse
 * (`shareRefusals`): bars redrawn as a pie over a yen shop and a dollar
 * shop say why the pie is a table, and the groups cut short are judged as
 * the table drawn in its place; a refusal the draft's own validation makes
 * as an error is not said again. The facts are the run's (`truncated`,
 * `atLimit`, its sort and limit, its rows); only how the rows are drawn is
 * the draft's.
 */
export function drawnResultIssues(
  state:
    | {
        draft: ViewConfig;
        result: { config: ViewConfig; data: ProjectedView } | null;
        issues?: readonly Issue[];
      }
    | null
    | undefined,
): readonly Issue[] {
  const data = state?.result?.data;
  const found = resultIssues(data);
  const ran = state?.result?.config;
  const draft = state?.draft;
  if (
    data?.kind !== 'analysis' ||
    ran?.kind !== 'analysis' ||
    draft?.kind !== 'analysis'
  )
    return found;
  // The chart drawn over these rows, as the result block draws it: the
  // draft's own, or refitted to the shape that ran while a dimension or a
  // metric waits for Apply (`drawnChart`, #8028).
  const columns = data.view.schema ?? data.view.columns;
  const drawn = {
    ...ran,
    layout: draft.layout,
    chart: drawnChart(
      ran,
      {
        groups: draft.groups.map(group => group.alias),
        metrics: draft.metrics.map(metric => metric.alias),
        chart: draft.chart,
      },
      columns,
    ),
  };
  const asTable = drawnAsTable(drawn, columns);
  const said = howDrawn(drawn, data.view, asTable);
  // That a split's rest could not be had is news only about a chart drawn
  // that folds it: drawn as the table for its currencies, or as a chart that
  // folds nothing, it says nothing about the screen. (A chart drawn as the
  // table for its shape never asked for the rest, and no chart over the
  // same shape that folds a split is unfit.)
  const folds =
    drawn.layout === 'chart' &&
    !said.some(one => SHARE_REFUSAL_CODES.includes(one.code)) &&
    foldsSplit(drawn, data.view.rows);
  // A shape the draft's own validation refuses already says so, as an
  // error about its metric: said again as a warning about the rows, it
  // would be the same sentence twice.
  const draftSays = state?.issues ?? [];
  const sameError = (one: Issue) =>
    draftSays.some(
      error =>
        error.severity === 'error' &&
        error.code === one.code &&
        error.params?.metric === one.params?.metric,
    );
  return [
    ...found.filter(
      one =>
        !CUT_SHORT_CODES.includes(one.code) &&
        !SHARE_REFUSAL_CODES.includes(one.code) &&
        (folds || one.code !== SPLIT_WHOLE_FAILED),
    ),
    ...said.filter(one => !sameError(one)),
  ];
}

/**
 * What the result says about how `config` draws its rows: a share of a
 * whole the rows' currencies refuse (`shareRefusals`), unless the chart is
 * drawn as the table for its shape (`asTable`, `chart.as-table`), and the
 * groups cut short (`cutShortIssues`) — judged as the table wherever the
 * table is drawn in the chart's place, for either reason.
 */
function howDrawn(
  config: AnalysisViewConfig,
  view: Pick<AnalysisProjection, 'truncated' | 'atLimit' | 'rows'>,
  asTable: boolean,
): Issue[] {
  const refused = asTable ? [] : shareRefusals(config, view.rows);
  return [
    ...cutShortIssues(
      asTable || refused.length > 0 ? { ...config, layout: 'table' } : config,
      view,
    ),
    ...refused,
  ];
}

/** Whether the groups are ordered by a metric first: a top N, on purpose. */
function isRanking(config: AnalysisViewConfig): boolean {
  const first = config.sort[0];
  return (
    first !== undefined &&
    config.metrics.some(metric => metric.alias === first.alias)
  );
}

/** Whether the result is drawn as shares of the groups it holds. */
function sharesOfWhole(config: AnalysisViewConfig): boolean {
  return config.layout === 'chart' && config.chart?.type === 'pie';
}
