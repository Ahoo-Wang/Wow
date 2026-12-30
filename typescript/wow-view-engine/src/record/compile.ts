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
  aggregation,
  SortDirection,
  type AggregationMetric,
  type AggregationQuery,
  type CursorQuery,
  type FieldSort,
  type PagedQuery,
  type Projection,
} from '@ahoo-wang/wow-client/dsl';
import { summaryAlias } from './summaryAlias.js';
import { summaryCurrency } from './summaryCurrency.js';
import {
  columnHidden,
  currencyPathOf,
  isFieldlessKind,
  AggregationFunctions,
  AggregationMetricTypes,
  SortDirections,
  type DataViewDefinition,
  type RecordPageTarget,
  type RecordViewConfig,
  type SummaryFunction,
} from '../model/index.js';
import {
  compileFilter,
  missingCurrencyFilter,
  type FieldKindRegistry,
  type FilterCompileContext,
} from '../filter/index.js';

/** The first page of either paging mode; Wow numbers pages from 1. */
export const FIRST_PAGE: Readonly<
  Record<'paged' | 'cursor', RecordPageTarget>
> = Object.freeze({
  paged: Object.freeze({ index: 1 }),
  cursor: Object.freeze({ cursor: null }),
});

/**
 * The config's sort, then the row key as the last key, matching the primary
 * sort's direction (ascending when no sort is given).
 *
 * Paging by index over a sort that ties is not stable: a backend may order
 * the tied rows one way for page 2 and another for page 3, so one row shows
 * on both and another on neither — measured against a Wow service ordering
 * failed executions by `eventTime`, where many share the millisecond. Wow
 * adds a unique key only to cursor queries, and not every backend adds one
 * at all, so the engine does: the row key is unique by definition, which
 * makes every sort total. Cursor queries carry it too — one rule, and
 * harmless where the backend already breaks ties. A sort already naming the
 * row key, in either direction, is total already and is left as it is.
 *
 * Following the primary sort's direction keeps a descending query such as
 * `lastEventTime DESC, aggregateId DESC` aligned with a MongoDB
 * `@QueryIndex` like `{ tenant_id: 1, lastEventTime: 1, _id: 1 }` so the
 * backend can scan the index in reverse instead of falling back to a full
 * in-memory `SORT` (#9479).
 *
 * The key is the query's, never the user's: the config keeps the sort the
 * user chose, and every control reads that.
 */
function compileSort(config: RecordViewConfig, rowKey: string): FieldSort[] {
  const sort = config.sort.map(entry => ({
    field: entry.field,
    direction:
      entry.direction === SortDirections.DESC
        ? SortDirection.DESC
        : SortDirection.ASC,
  }));
  if (sort.some(entry => entry.field === rowKey)) return sort;
  const direction = sort[0]?.direction ?? SortDirection.ASC;
  return [...sort, { field: rowKey, direction }];
}

/**
 * The fields a page of this view asks its source for: what the view shows,
 * and what reads a row besides.
 *
 * A Wow snapshot is the whole document, and a document can carry far more
 * than anyone looks at — a failed execution holds its stack trace, several
 * KB of it, on every row. Against the compensation service a page of 100
 * failed executions measured 808 KB and 2.9 s asked for whole, and 46 KB and
 * 1.6 s asked for what its view shows. So a page names its fields:
 *
 * - the row key, which is what a row *is* — selection, the row's React key
 *   and every action read it;
 * - the table's visible columns, and the card's title, image and body when
 *   the definition offers cards or a kanban, whose lanes hold the same
 *   cards. Both, whichever layout is current: table or cards is a
 *   presentation member (`RECORD_PRESENTATION_MEMBERS`), so switching draws
 *   the same rows from the same query at once, and a card switched to must
 *   not come up blank waiting for a second one;
 * - the sort, so a source that works the next cursor out of the last row
 *   finds its values there — Wow's own backend adds them itself, but
 *   `ViewSource` is a port anyone implements. A sort orders rows and reads
 *   none of a row, so it asks for its field as the view reads it: an array
 *   of objects by its element titles (below), never whole. No Wow
 *   descriptor grants a cursor sort to an array;
 * - every summary but `COUNT`: the page scope is the rows on screen added
 *   up (`pageSummaries`), and it is also what the row falls back to when
 *   the totals' own aggregation fails. `COUNT` counts rows and reads none;
 * - `RecordCapability.rowFields`: what the host's own code reads off a row
 *   — a row or bulk action, a custom cell — that the view need not show.
 *
 * A hidden column is not drawn and not exported, so it is not fetched
 * either: switching it back on edits the config and applies it, and the
 * query that brings the column also brings its values.
 *
 * Only paths the definition declares are asked for — the config comes from
 * a store — and a field-less kind's name is a handle, not a path, so it is
 * left out; the row key is always a path. A path under another one asked
 * for is dropped: the ancestor brings it, and MongoDB refuses the two
 * together as a path collision.
 */
export function recordProjection(
  definition: DataViewDefinition,
  config: RecordViewConfig,
): Projection & { include: string[] } {
  const capability = definition.record;
  if (!capability)
    throw new Error(
      `Definition ${definition.id} declares no record capability`,
    );
  // A field the source will not project (`projectable: false`) is not
  // asked for: its column reads empty rather than the page being refused.
  const valued = definition.fields.filter(
    field => !isFieldlessKind(field.kind) && field.projectable !== false,
  );
  const paths = new Set(valued.map(field => field.name));
  // What a shown array of objects needs is each element's title, not the
  // elements: the cell, the card and the CSV read nothing else of them, and
  // the rest can be most of the page — an event stream's events carry their
  // payloads and stack traces (10 KB a page of titles against 860 KB whole,
  // measured on the compensation service). A sort naming the array asks
  // the same (#9044). The detail reads the record whole on its own, and a
  // host that reads the array names it whole in `rowFields`, which the
  // ancestor rule below then keeps.
  const shownPath = new Map<string, string>();
  for (const field of valued) {
    const title = field.elementTitle;
    if (title && field.elements?.some(element => element.name === title)) {
      const path = `${field.name}.${title}`;
      shownPath.set(field.name, path);
      paths.add(path);
    }
  }
  const shown = (field: string) => shownPath.get(field) ?? field;
  const asked: string[] = [capability.rowKey];
  for (const column of config.table.columns)
    if (!columnHidden(column.hidden)) asked.push(shown(column.field));
  // A kanban's lanes are the very cards (D83), so it asks for them too.
  if (
    capability.layouts.includes('card') ||
    capability.layouts.includes('kanban')
  ) {
    asked.push(shown(config.card.title));
    if (config.card.image !== undefined) asked.push(config.card.image);
    asked.push(...config.card.fields.map(shown));
  }
  // A kanban's card carries the stage it is in: the host's move reads it,
  // and so does the menu that offers every stage but this one (D83).
  if (capability.layouts.includes('kanban') && config.kanban)
    asked.push(config.kanban.lane);
  for (const sort of config.sort) asked.push(shown(sort.field));
  for (const summary of config.summaries ?? [])
    if (summary.function !== AggregationMetricTypes.COUNT)
      asked.push(summary.field);
  asked.push(...(capability.rowFields ?? []));
  if (capability.rowName !== undefined) asked.push(capability.rowName);
  // Money whose currency each record holds reads in that currency, so the
  // field holding it comes back with the amount, shown or not. Its path is
  // the definition's, never the stored config's, so it is asked for as
  // written (`currencyPathOf`).
  // So does the tenant a reference names its target in: an action on the
  // target is another tenant's without it.
  const beside = new Set<string>();
  const byName = new Map(valued.map(field => [field.name, field]));
  for (const name of asked) {
    const field = byName.get(name);
    const currency = field && currencyPathOf(field);
    if (currency !== undefined) beside.add(currency);
    const tenant = field?.reference?.tenantField;
    if (tenant !== undefined && byName.has(tenant)) beside.add(tenant);
  }

  const include = [
    ...new Set(
      [...asked, ...beside].filter(
        field =>
          field === capability.rowKey || paths.has(field) || beside.has(field),
      ),
    ),
  ];
  return {
    include: include.filter(
      field => !include.some(other => field.startsWith(`${other}.`)),
    ),
  };
}

/**
 * How `compileRecord` compiles a config, beside the config itself.
 * @experimental
 */
export interface CompileRecordOptions {
  /** The field kinds conditions are compiled with. */
  kinds: FieldKindRegistry;
  /** The moment and the zone a relative condition is read in. */
  context: FilterCompileContext;
  /** The page asked for. */
  page: RecordPageTarget;
}

/**
 * Compiles the applied config into the query its source understands. Which of
 * the two it is comes from the definition, not from the config: paging is a
 * property of the backing query API.
 * @experimental
 */
export function compileRecord(
  definition: DataViewDefinition,
  config: RecordViewConfig,
  options: CompileRecordOptions,
): PagedQuery | CursorQuery {
  const { kinds, context, page } = options;
  const capability = definition.record;
  if (!capability)
    throw new Error(
      `Definition ${definition.id} declares no record capability`,
    );
  const compiled = compileFilter(
    definition.fields,
    config.filter,
    kinds,
    context,
  );
  const sort = compileSort(config, capability.rowKey);
  const projection = recordProjection(definition, config);

  // The mode decides, and the target must agree with it. Reading the mode off
  // the target instead would let a cursor target quietly turn a paged source
  // into a cursor query, which is a programming error rather than something a
  // config can say — `RecordPageTarget` is typed by the declared mode.
  if (capability.paging === 'cursor') {
    if (!('cursor' in page))
      throw new Error(
        `Definition ${definition.id} pages by cursor, but the page target names an index`,
      );
    return {
      filter: compiled,
      projection,
      sort,
      size: config.pageSize,
      cursor: page.cursor,
    };
  }
  if (!('index' in page))
    throw new Error(
      `Definition ${definition.id} pages by index, but the page target names a cursor`,
    );
  return {
    filter: compiled,
    projection,
    sort,
    pagination: { index: page.index, size: config.pageSize },
  };
}

const SUMMARY_METRIC: Readonly<
  Record<SummaryFunction, (field: string, alias: string) => AggregationMetric>
> = Object.freeze({
  [AggregationMetricTypes.COUNT]: (_field, alias) => aggregation.count(alias),
  [AggregationFunctions.SUM]: (field, alias) =>
    aggregation.sum(aggregation.field(field), alias),
  [AggregationFunctions.AVG]: (field, alias) =>
    aggregation.avg(aggregation.field(field), alias),
  [AggregationFunctions.MIN]: (field, alias) =>
    aggregation.min(aggregation.field(field), alias),
  [AggregationFunctions.MAX]: (field, alias) =>
    aggregation.max(aggregation.field(field), alias),
});

/**
 * Totals over the whole filtered range, as one ungrouped aggregation. Page
 * totals need no query: they are computed from the rows already on screen.
 */
export function compileSummaries(
  definition: DataViewDefinition,
  config: RecordViewConfig,
  kinds: FieldKindRegistry,
  context: FilterCompileContext,
): AggregationQuery | null {
  const summaries = config.summaries ?? [];
  if (summaries.length === 0) return null;
  return {
    filter: compileFilter(definition.fields, config.filter, kinds, context),
    metrics: summaryMetrics(definition, config) as [
      AggregationMetric,
      ...AggregationMetric[],
    ],
  };
}

/**
 * The metrics a config's summaries ask an aggregation for, each under the
 * alias the projection reads it back by — over the whole range
 * (`compileSummaries`) or per kanban lane (`compileKanbanCounts`).
 */
export function summaryMetrics(
  definition: DataViewDefinition,
  config: RecordViewConfig,
): AggregationMetric[] {
  const summaries = config.summaries ?? [];
  const metrics = summaries.map(summary =>
    SUMMARY_METRIC[summary.function](
      summary.field,
      summaryAlias(summary.field, summary.function),
    ),
  );
  // Money in a currency each record holds asks which currencies the range
  // holds (`summaryCurrency`), so its total is never a sum of unlike
  // amounts passed off as one.
  for (const summary of summaries) {
    const currency = summaryCurrency(definition, summary);
    if (!currency) continue;
    metrics.push(
      aggregation.distinctCount(
        aggregation.field(currency.field),
        currency.count,
      ),
      aggregation.any(currency.field, currency.code),
    );
    if (currency.checkMissing)
      metrics.push(
        aggregation.count(currency.missing, {
          filter: missingCurrencyFilter(
            currency.nullableAmount ? [summary.field] : [],
            currency.field,
          ),
        }),
      );
  }
  return metrics;
}
