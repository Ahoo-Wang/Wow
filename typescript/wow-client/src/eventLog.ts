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

import type { FilterExpression } from './dsl/filter/types.js';
import type { PagedList, PagedQuery, TotalMode } from './dsl/queryable.js';
import type { FieldSort, SortDirection } from './dsl/sort.js';
import type { RequestOptions } from './http.js';
import type {
  CommittedEvent,
  EventStream,
  EventStreamField,
  Operator,
} from './wire.js';

const DEFAULT_EVENT_LOG_PAGE = 1;
const DEFAULT_EVENT_LOG_SIZE = 20;

function normalizeStringList(
  value: string | readonly string[] | undefined,
): string[] {
  if (value === undefined) return [];
  const raw = typeof value === 'string' ? [value] : value;
  const unique = new Set<string>();
  for (const item of raw) {
    const trimmed = item.trim();
    if (trimmed) unique.add(trimmed);
  }
  return [...unique];
}

function finiteNumber(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value)
    ? value
    : undefined;
}

/**
 * Parameters for building a paged aggregate event-log query against
 * `POST /{context}/{aggregate}/events/query`.
 */
export interface AggregateEventLogQueryParams {
  /** Target aggregate identifier (`aggregate-id` filter). */
  readonly aggregateId?: string;
  /** Commit ordering: `'desc'` (newest first, default) or `'asc'` (chronological). */
  readonly direction?: SortDirection;
  /** Restrict commits to those containing at least one event whose `name` is in this list. */
  readonly eventNames?: readonly string[];
  /** Additional filter expression combined with `and`. */
  readonly extraFilter?: FilterExpression<EventStreamField>;
  /** Inclusive lower bound on `commitTime` (epoch milliseconds). */
  readonly fromTime?: number;
  /** Restrict commits by `operator.id` (single operator id or list of ids). */
  readonly operatorIds?: string | readonly string[];
  /** 1-based page index (defaults to `1`). */
  readonly page?: number;
  /** Page size (defaults to `20`). */
  readonly size?: number;
  /** Inclusive upper bound on `commitTime` (epoch milliseconds). */
  readonly toTime?: number;
  /** Total counting mode (omitted when undefined so the server default applies). */
  readonly total?: TotalMode;
}

/**
 * Builds a paged {@link EventStream} query for aggregate audit and operation
 * log views (`POST /{context}/{aggregate}/events/query`), applying optional
 * aggregate, event-name (`element-match`), operator, and `commitTime` filters
 * and sorting by `commitTime` then `version`.
 *
 * @param params - Event-log filter, sort, and pagination parameters
 */
export function buildAggregateEventLogQuery(
  params: AggregateEventLogQueryParams = {},
): PagedQuery<EventStreamField> {
  const operands: FilterExpression<EventStreamField>[] = [];
  const aggregateId = params.aggregateId?.trim();
  if (aggregateId) {
    operands.push({ op: 'aggregate-id', value: aggregateId });
  }
  const eventNames = normalizeStringList(params.eventNames);
  if (eventNames.length > 0) {
    operands.push({
      op: 'element-match',
      field: 'events',
      predicate: { op: 'in', field: 'name', values: eventNames },
    });
  }
  const operatorIds = normalizeStringList(params.operatorIds);
  if (operatorIds.length === 1) {
    operands.push({ op: 'eq', field: 'operator.id', value: operatorIds[0]! });
  } else if (operatorIds.length > 1) {
    operands.push({ op: 'in', field: 'operator.id', values: operatorIds });
  }
  const fromTime = finiteNumber(params.fromTime);
  const toTime = finiteNumber(params.toTime);
  if (fromTime !== undefined && toTime !== undefined) {
    operands.push({
      op: 'between',
      field: 'commitTime',
      lowerBound: fromTime,
      upperBound: toTime,
    });
  } else if (fromTime !== undefined) {
    operands.push({ op: 'gte', field: 'commitTime', value: fromTime });
  } else if (toTime !== undefined) {
    operands.push({ op: 'lte', field: 'commitTime', value: toTime });
  }
  if (params.extraFilter !== undefined) {
    operands.push(params.extraFilter);
  }

  const filter: FilterExpression<EventStreamField> =
    operands.length === 0
      ? { op: 'match-all' }
      : operands.length === 1
        ? operands[0]!
        : { op: 'and', operands };
  const direction: SortDirection = params.direction ?? 'desc';
  const sort: FieldSort<EventStreamField>[] = [
    { field: 'commitTime', direction },
    { field: 'version', direction },
  ];
  const pagination = {
    index: params.page ?? DEFAULT_EVENT_LOG_PAGE,
    size: params.size ?? DEFAULT_EVENT_LOG_SIZE,
  };
  return {
    filter,
    sort,
    pagination,
    ...(params.total === undefined ? {} : { total: params.total }),
  };
}

/**
 * A single committed event flattened from an {@link EventStream} commit with
 * its commit metadata for timeline and audit views.
 *
 * @typeParam E - The committed event type.
 */
export interface AggregateEventLogEntry<
  E extends CommittedEvent = CommittedEvent,
> {
  /** Aggregate identifier. */
  readonly aggregateId: string;
  /** Event body payload. */
  readonly body: E['body'];
  /** Command identifier that produced the commit. */
  readonly commandId: string;
  /** Fully-qualified command type name. */
  readonly commandType: string;
  /** Commit timestamp in epoch milliseconds. */
  readonly commitTime: number;
  /** Original committed event entry. */
  readonly event: E;
  /** Zero-based index of this event within its commit's `events` array. */
  readonly eventIndex: number;
  /** Stable key identifying this event (`${aggregateId}:${version}:${eventIndex}`). */
  readonly key: string;
  /** Event type name. */
  readonly name: E['name'];
  /** Authenticated operator who sent the command, or `null` when anonymous or absent. */
  readonly operator: Operator | null;
  /** Request identifier (`Wow-Request-Id`) of the command. */
  readonly requestId: string;
  /** Event schema revision. */
  readonly revision: number;
  /** Tenant identifier. */
  readonly tenantId: string;
  /** Aggregate version after the commit. */
  readonly version: number;
}

/**
 * Flattens {@link EventStream} commits into {@link AggregateEventLogEntry}
 * items, optionally keeping only events whose `name` is in `eventNames`.
 *
 * @param streams - Event stream commits returned by an event query
 * @param eventNames - Optional event-name allowlist applied per event inside multi-event commits
 */
export function flattenEventStreams<
  E extends CommittedEvent = CommittedEvent,
  A = unknown,
>(
  streams: readonly EventStream<E, A>[],
  eventNames?: readonly string[],
): AggregateEventLogEntry<E>[] {
  const names = normalizeStringList(eventNames);
  const allowed = names.length > 0 ? new Set(names) : undefined;
  const entries: AggregateEventLogEntry<E>[] = [];
  for (const stream of streams) {
    stream.events.forEach((event, eventIndex) => {
      if (allowed !== undefined && !allowed.has(event.name)) return;
      entries.push({
        key: `${stream.aggregateId}:${stream.version}:${eventIndex}`,
        aggregateId: stream.aggregateId,
        tenantId: stream.tenantId,
        version: stream.version,
        commitTime: stream.commitTime,
        commandId: stream.commandId,
        requestId: stream.requestId,
        commandType: stream.commandType,
        operator: stream.operator ?? null,
        eventIndex,
        name: event.name,
        revision: event.revision,
        body: event.body,
        event,
      });
    });
  }
  return entries;
}

/**
 * Minimal event-query client contract accepted by
 * {@link createAggregateEventLogQuery}, satisfied directly by
 * {@link EventQueryClient} and generated event query clients.
 *
 * @typeParam E - The committed event type.
 * @typeParam A - The aggregate's access attribute shape.
 */
export interface EventLogQuerySource<
  E extends CommittedEvent = CommittedEvent,
  A = unknown,
> {
  /** Queries one page of event streams. */
  paged(
    query: PagedQuery<EventStreamField>,
    options?: RequestOptions,
  ): Promise<PagedList<EventStream<E, A>>>;
}

/**
 * Page returned by {@link AggregateEventLogQuery.load}: commit page totals,
 * raw {@link EventStream} commits, and flattened {@link AggregateEventLogEntry}
 * rows.
 *
 * @typeParam E - The committed event type.
 * @typeParam A - The aggregate's access attribute shape.
 */
export interface AggregateEventLogPage<
  E extends CommittedEvent = CommittedEvent,
  A = unknown,
> {
  /** Flattened event entries derived from `streams`. */
  readonly entries: readonly AggregateEventLogEntry<E>[];
  /** Whether `total` is exact or a bounded lower bound. */
  readonly exact: boolean;
  /** Raw event stream commits returned for this page. */
  readonly streams: readonly EventStream<E, A>[];
  /** Total matching commits (`null` when `total: 'none'`). */
  readonly total: number | null;
}

/**
 * Reusable event-log query handle returned by
 * {@link createAggregateEventLogQuery}.
 *
 * @typeParam E - The committed event type.
 * @typeParam A - The aggregate's access attribute shape.
 */
export interface AggregateEventLogQuery<
  E extends CommittedEvent = CommittedEvent,
  A = unknown,
> {
  /** Builds the underlying paged event query with default parameters applied. */
  build(params?: AggregateEventLogQueryParams): PagedQuery<EventStreamField>;
  /** Executes the event query against the bound client and flattens matching events. */
  load(
    params?: AggregateEventLogQueryParams,
    options?: RequestOptions,
  ): Promise<AggregateEventLogPage<E, A>>;
}

/**
 * Creates a reusable aggregate event-log query handle over an
 * {@link EventQueryClient} (or any {@link EventLogQuerySource}), applying
 * default parameters and flattening returned {@link EventStream} commits.
 *
 * @param client - Event query client or compatible source
 * @param defaults - Default parameters merged before each `build` or `load` call
 */
export function createAggregateEventLogQuery<
  E extends CommittedEvent = CommittedEvent,
  A = unknown,
>(
  client: EventLogQuerySource<E, A>,
  defaults: AggregateEventLogQueryParams = {},
): AggregateEventLogQuery<E, A> {
  const merge = (
    params?: AggregateEventLogQueryParams,
  ): AggregateEventLogQueryParams => {
    if (!params) return { ...defaults };
    const merged: Record<string, unknown> = { ...defaults };
    for (const [key, value] of Object.entries(params)) {
      if (value !== undefined) merged[key] = value;
    }
    return merged as AggregateEventLogQueryParams;
  };
  return {
    build(params) {
      return buildAggregateEventLogQuery(merge(params));
    },
    async load(params, options) {
      const merged = merge(params);
      const page = await client.paged(
        buildAggregateEventLogQuery(merged),
        options,
      );
      return {
        total: page.total,
        exact: page.exact,
        streams: page.list,
        entries: flattenEventStreams(page.list, merged.eventNames),
      };
    },
  };
}
