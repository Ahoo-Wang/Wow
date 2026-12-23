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
  AggregationQuery,
  AggregationResult,
} from './dsl/aggregation/index.js';
import type { CursorPage, CursorQuery } from './dsl/cursorQuery.js';
import type { Projected } from './dsl/projection.js';
import type { TextNumbers } from './exactJson.js';
import { textNumbersFromDescriptor } from './descriptorNumbers.js';
import { marksNumberAt } from './numberPaths.js';
import { eventNumbers, recordNumbers } from './recordNumbers.js';
import type {
  DescriptorResult,
  QueryModelDescriptor,
} from './dsl/descriptor.js';
import {
  FrameworkErrorCodes,
  PROBLEM_TYPE_PREFIX,
  WowProblemError,
} from './problem.js';
import { bodyNumbers, rowNumbers } from './queryNumbers.js';
import { sanitizeCause } from './sanitizeError.js';
import type {
  CountQuery,
  CountResult,
  ListQuery,
  ListResult,
  SingleQuery,
  PagedList,
  PagedQuery,
} from './dsl/queryable.js';
import {
  type Answer,
  entityTag,
  type RequestOptions,
  send,
  typePath,
  type WowClientOptions,
  WowHeaders,
} from './http.js';
import type {
  AccessField,
  AccessValues,
  AggregateType,
  EventStreamField,
  EventStream,
  CommittedEvent,
  Snapshot,
  SnapshotSystemField,
} from './wire.js';
import {
  resumableQueryRows,
  type Positioned,
  type StreamResumeOptions,
} from './queryStreams.js';
import { describeObjectShape, type ShapeField } from './streams.js';

/** How a list is streamed: the request's options, and how it resumes. */
export interface StreamOptions extends RequestOptions {
  /** How the stream resumes (decision D253); `false` never resumes it. */
  readonly resume?: StreamResumeOptions | false;
}

/**
 * Queries one query model of a Wow service: `POST {path}` with a body
 * whose `kind` names the operation, `GET {path}` for the capability
 * descriptor. A query written with literal `include`
 * paths answers records narrowed to them ({@link Projected}, review R4-Q,
 * Q-14).
 *
 * @typeParam R - The record's type.
 * @typeParam FIELDS - The field paths a filter, sort or projection takes.
 */
export class QueryModelClient<R, FIELDS extends string = string> {
  /**
   * @param path - The query route, `/{context}/{aggregate}/{model}/query`
   * @param options - How the service is reached
   * @param textNumbers - The numbers of each record read as their exact
   *   text (review R4-Q, Q-9)
   */
  constructor(
    readonly path: string,
    private readonly options: WowClientOptions = {},
    readonly textNumbers?: TextNumbers,
  ) {}

  /**
   * Whether this client reads the number at the dotted `path` of each
   * record as its exact text, as far as it knows now: by its
   * {@link textNumbers}, or a dataset's client by the last descriptor it
   * read (#8975), `false` before it read one. A filter's operand on such a
   * path may be a number's text, which goes on the wire as the number it
   * spells, so a value a double cannot hold keeps its digits (#9015).
   *
   * @param path - A field's path as a filter names it, `state.amount`
   */
  readsNumberExactly(path: string): boolean {
    return marksNumberAt(this.textNumbers, path);
  }

  /**
   * Returns a new {@link QueryModelClient} bound to the same route and client
   * options with exact-number marks derived from `descriptor`
   * ({@link textNumbersFromDescriptor}). Subsequent queries through the
   * returned client need no extra `describe()` round-trip.
   *
   * @param descriptor - The capability descriptor returned by {@link describe}
   */
  withDescriptor(
    descriptor: QueryModelDescriptor,
  ): QueryModelClient<R, FIELDS> {
    return new QueryModelClient<R, FIELDS>(
      this.path,
      this.options,
      textNumbersFromDescriptor(descriptor),
    );
  }

  /**
   * The exact numbers of each record this client reads: its
   * {@link textNumbers}. A client that learns them elsewhere answers them
   * here: a dataset's, from its descriptor (#8975).
   *
   * @param options - The read's own options, for a request it makes first
   */
  protected recordMarks(
    options?: RequestOptions,
  ): Promise<TextNumbers | undefined> {
    void options;
    return Promise.resolve(this.textNumbers);
  }

  /**
   * The records that match, at most `limit` (the server's default when absent),
   * and whether more records matched than were returned (`limited`).
   */
  list<const INCLUDE extends FIELDS>(
    query: Including<ListQuery<FIELDS>, INCLUDE>,
    options?: RequestOptions,
  ): Promise<ListResult<Projected<R, INCLUDE>>>;
  list(
    query: ListQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<ListResult<R>>;
  async list(
    query: ListQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<unknown> {
    const records = await this.recordMarks(options);
    const answer = await this.post(
      'list',
      query,
      records,
      page(records),
      options,
    );
    return readQueryJson(answer, 'list', LIST_RESULT_FIELDS);
  }

  /**
   * The records that match, as server-sent events read one at a time; a
   * failure after the first record errors the stream with its problem. The
   * stream resumes where it stopped (decision D253) when the server ends it
   * to be resumed, when it is cut off and when it fails with a retryable
   * problem: see {@link StreamResumeOptions}. Past its resumes, a stream cut
   * off or whose connection is lost errors with a `wow.peer.unavailable`
   * {@link WowProblemError}, as the Kotlin client's; one the server ends
   * without letting it resume with a `TypeError`. A `limit` counts every
   * record read, resumed or not, and the stream is complete at the record
   * that reaches it, whatever follows (an end event, a cut-off, a lost
   * connection), as the Kotlin client's is; one cut off before it resumes, or
   * fails past its resumes, as any other. A 2xx answer whose content type is
   * not `text/event-stream` is discarded and fails at once with a non-retryable
   * `wow.query.failed` (502) {@link WowProblemError}, as the Kotlin client's
   * does: the stream's content type has to reach the client.
   */
  stream<const INCLUDE extends FIELDS>(
    query: Including<ListQuery<FIELDS>, INCLUDE>,
    options?: StreamOptions,
  ): Promise<ReadableStream<Projected<R, INCLUDE>>>;
  stream(
    query: ListQuery<FIELDS>,
    options?: StreamOptions,
  ): Promise<ReadableStream<R>>;
  async stream(
    query: ListQuery<FIELDS>,
    options?: StreamOptions,
  ): Promise<unknown> {
    return (await this.streamRows(query, options)).pipeThrough(
      new TransformStream<Positioned<R>, R>({
        transform(positioned, controller) {
          controller.enqueue(positioned.row);
        },
      }),
    );
  }

  /**
   * The records that match as {@link stream} reads them, each with its
   * position: keep the last one read to resume the stream later
   * ({@link StreamResumeOptions.lastEventId}), on another page or after a
   * restart. Kotlin's `RowQueries.stream` answers these rows (`Positioned`).
   */
  streamRows<const INCLUDE extends FIELDS>(
    query: Including<ListQuery<FIELDS>, INCLUDE>,
    options?: StreamOptions,
  ): Promise<ReadableStream<Positioned<Projected<R, INCLUDE>>>>;
  streamRows(
    query: ListQuery<FIELDS>,
    options?: StreamOptions,
  ): Promise<ReadableStream<Positioned<R>>>;
  async streamRows(
    query: ListQuery<FIELDS>,
    options: StreamOptions = {},
  ): Promise<ReadableStream<Positioned<R>>> {
    const resume =
      options.resume === false ? { maxAttempts: 1 } : options.resume;
    const limit = query.limit;
    const records = await this.recordMarks(options);
    const open = (
      lastEventId: string | undefined,
      received: number,
      signal: AbortSignal | undefined,
    ) => {
      return this.post(
        'list',
        limit === undefined ? query : { ...query, limit: limit - received },
        records,
        records,
        signal === undefined ? options : { ...options, signal },
        'text/event-stream',
        lastEventId,
      );
    };
    const first = await open(resume?.lastEventId, 0, options.signal);
    return resumableQueryRows<R>(first, open, {
      ...resume,
      ...(options.signal === undefined ? {} : { signal: options.signal }),
      ...(limit === undefined ? {} : { limit }),
    });
  }

  /** One page of the records that match, and their total. */
  paged<const INCLUDE extends FIELDS>(
    query: Including<PagedQuery<FIELDS>, INCLUDE>,
    options?: RequestOptions,
  ): Promise<PagedList<Projected<R, INCLUDE>>>;
  paged(
    query: PagedQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<PagedList<R>>;
  async paged(
    query: PagedQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<unknown> {
    const records = await this.recordMarks(options);
    const answer = await this.post(
      'paged',
      query,
      records,
      page(records),
      options,
    );
    return readQueryJson(answer, 'paged', PAGED_LIST_FIELDS);
  }

  /** One page of a forward-only cursor over the records that match. */
  cursor<const INCLUDE extends FIELDS>(
    query: Including<CursorQuery<FIELDS>, INCLUDE>,
    options?: RequestOptions,
  ): Promise<CursorPage<Projected<R, INCLUDE>>>;
  cursor(
    query: CursorQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<CursorPage<R>>;
  async cursor(
    query: CursorQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<unknown> {
    const records = await this.recordMarks(options);
    const answer = await this.post(
      'cursor',
      query,
      records,
      page(records),
      options,
    );
    return readQueryJson(answer, 'cursor', CURSOR_PAGE_FIELDS);
  }

  /**
   * The first record that matches, or `undefined` when none does: the
   * service's 404 `wow.query.not-found` or `wow.aggregate.not-found`, as
   * Kotlin's `QueryApi.single` answers `null`. Any other 404, of a dataset
   * or a route that does not exist, still rejects.
   */
  single<const INCLUDE extends FIELDS>(
    query: Including<SingleQuery<FIELDS>, INCLUDE>,
    options?: RequestOptions,
  ): Promise<Projected<R, INCLUDE> | undefined>;
  single(
    query: SingleQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<R | undefined>;
  async single(
    query: SingleQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<unknown> {
    const records = await this.recordMarks(options);
    let answer: Answer;
    try {
      answer = await this.post('single', query, records, records, options);
    } catch (error) {
      if (isNoMatch(error)) return undefined;
      throw error;
    }
    return readQueryJson(answer, 'single', SINGLE_RECORD_FIELDS);
  }

  /** How many records match, bounded by the count's limit. */
  async count(
    query: CountQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<CountResult> {
    // A count is an integer far below 2^53: no exact numbers in its answer.
    const records = await this.recordMarks(options);
    const answer = await this.post('count', query, records, undefined, options);
    return readQueryJson<CountResult>(answer, 'count', COUNT_RESULT_FIELDS);
  }

  /**
   * The groups and metrics of an aggregation, one row per group. A field
   * this client reads as its exact text (an `int64`, `bigint` or `decimal`
   * field the generated types say `string` of) stays exact wherever the
   * query names it, each field read where the server reads it: under the
   * elements the query expands, against the innermost one. An operand of
   * the root's filter, of each element's and of each metric's is written as
   * the number it spells; a `terms` group's key, and the value of an `any`,
   * `first` or `last` metric, a value of its field, are read as their text,
   * so two groups never read as one key. A `min`, `max` or `sum` of such a
   * field, exact wherever the store holds the field's decimals, is a
   * `number` up to ±(2^53 − 1) and its digits past it. Any other computed
   * value (a histogram's bucket, a count, an average, a percentile, a metric
   * of an expression) is read as a `number`.
   */
  async aggregate<ROW = Record<string, unknown>>(
    query: AggregationQuery<FIELDS, string>,
    options?: RequestOptions,
  ): Promise<AggregationResult<ROW>> {
    const records = await this.recordMarks(options);
    const answer = await this.post(
      'aggregate',
      query,
      records,
      rowNumbers(query, records),
      options,
    );
    return readQueryJson<AggregationResult<ROW>>(
      answer,
      'aggregate',
      AGGREGATION_RESULT_FIELDS,
    );
  }

  /**
   * The model's capability descriptor; with the `version` already held, a
   * 304 answers `notModified`.
   */
  async describe(
    version?: string,
    options?: RequestOptions,
  ): Promise<DescriptorResult> {
    const answer = await send(this.options, {
      method: 'GET',
      path: this.path,
      headers: {
        [WowHeaders.IF_NONE_MATCH]:
          version === undefined ? undefined : `"${version}"`,
      },
      numbers: {},
      options,
      notModified: true,
    });
    const tag = entityTag(answer.response);
    if (answer.response.status === 304) {
      return { notModified: true, version: tag ?? version ?? '' };
    }
    return {
      notModified: false,
      ...(tag === undefined ? {} : { version: tag }),
      descriptor: await readQueryJson<QueryModelDescriptor>(
        answer,
        'describe',
        DESCRIPTOR_FIELDS,
      ),
    };
  }

  /**
   * Posts a query of `kind`, its answer's exact numbers `numbers`: each
   * filter's operands on a field the records (marked `records`) hold as exact
   * text are written as the numbers they spell (`bodyNumbers`).
   */
  private post(
    kind: string,
    query: object,
    records: TextNumbers | undefined,
    numbers: TextNumbers | undefined,
    options?: RequestOptions,
    accept?: string,
    lastEventId?: string,
  ): Promise<Answer> {
    return send(this.options, {
      method: 'POST',
      path: this.path,
      headers: { Accept: accept, [WowHeaders.LAST_EVENT_ID]: lastEventId },
      body: { ...query, kind },
      numbers: { body: bodyNumbers(query, records), answer: numbers },
      options,
    });
  }
}

/** The marks of a list or page of records marked `records`. */
function page(records: TextNumbers | undefined): TextNumbers | undefined {
  return records === undefined ? undefined : { list: { '*': records } };
}

/**
 * Whether `error` is a 404 that answers "no match": a query that found no
 * record, or an aggregate that does not exist. A 404 of another code, or of
 * none (a route that does not exist), is a mistake the caller must hear of.
 */
function isNoMatch(error: unknown): boolean {
  return (
    error instanceof WowProblemError &&
    error.status === 404 &&
    (error.code === FrameworkErrorCodes.QUERY_NOT_FOUND ||
      error.code === FrameworkErrorCodes.AGGREGATE_NOT_FOUND)
  );
}

const BAD_GATEWAY = 502;

const isBoolean = (value: unknown): boolean => typeof value === 'boolean';
const isString = (value: unknown): boolean => typeof value === 'string';
const isFiniteNumber = (value: unknown): boolean =>
  typeof value === 'number' && Number.isFinite(value);

const LIST_RESULT_FIELDS: readonly ShapeField[] = [
  ['list', 'array', Array.isArray],
  ['limited', 'boolean', isBoolean],
];

const PAGED_LIST_FIELDS: readonly ShapeField[] = [
  ['list', 'array', Array.isArray],
  ['total', 'number or null', value => value === null || isFiniteNumber(value)],
  ['exact', 'boolean', isBoolean, true],
];

const CURSOR_PAGE_FIELDS: readonly ShapeField[] = [
  ['list', 'array', Array.isArray],
  ['nextCursor', 'string or null', value => value === null || isString(value)],
];

const SINGLE_RECORD_FIELDS: readonly ShapeField[] = [];

const COUNT_RESULT_FIELDS: readonly ShapeField[] = [
  ['count', 'number', isFiniteNumber],
  ['exact', 'boolean', isBoolean],
];

const AGGREGATION_RESULT_FIELDS: readonly ShapeField[] = [
  ['rows', 'array', Array.isArray],
];

const DESCRIPTOR_FIELDS: readonly ShapeField[] = [
  ['model', 'string', isString],
];

/**
 * The `wow.query.failed` (502) error of a query answer that cannot be read
 * (internal): `reason` says why.
 */
export function invalidQueryAnswer(
  operation: string,
  reason: string,
  cause?: unknown,
): WowProblemError {
  const code = FrameworkErrorCodes.QUERY_FAILED;
  return new WowProblemError(
    {
      type: `${PROBLEM_TYPE_PREFIX}${code}`,
      title: 'Query failed',
      status: BAD_GATEWAY,
      code,
      retry: 'none',
      detail: `The ${operation} query answer could not be read: ${reason}`,
    },
    cause === undefined ? {} : { cause },
  );
}

/**
 * `answer`'s JSON, checked to have `fields` (internal). Only text that is no
 * JSON is the answer's fault: what else ends the read (a connection lost past
 * the head, the caller's abort) rejects as it came, as one before the head does.
 */
export async function readQueryJson<T>(
  answer: Answer,
  operation: string,
  fields: readonly ShapeField[],
): Promise<T> {
  let data: unknown;
  try {
    data = await answer.json<unknown>();
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw sanitizeCause(error);
    throw invalidQueryAnswer(operation, 'body is not valid JSON.', error);
  }
  const issue = describeObjectShape(data, fields);
  if (issue !== undefined) {
    throw invalidQueryAnswer(operation, issue);
  }
  return data as T;
}

/**
 * A query whose projection includes the literal paths `INCLUDE`: a query
 * client narrows its records to them ({@link Projected}).
 */
export type Including<Q, INCLUDE extends string> = Q & {
  readonly projection: { readonly include: readonly INCLUDE[] };
};

/**
 * The query route of a model of an aggregate type, its context and name each
 * one segment of the path.
 *
 * @throws TypeError when the context or the name is empty, `.` or `..`
 */
function queryPath(type: AggregateType, model: string): string {
  return `${typePath(type)}/${model}/query`;
}

/**
 * Queries an aggregate type's snapshots, the default read
 * model; only where the aggregate keeps them.
 *
 * @typeParam S - The state's type.
 * @typeParam STATE_FIELDS - The `state.*` paths of the state.
 * @typeParam A - Its access attributes, whose `access.<name>` paths a query
 *   names ({@link AccessField}); {@link NoAccess} for an aggregate that
 *   declares none.
 */
export class SnapshotQueryClient<
  S = unknown,
  STATE_FIELDS extends string = `state.${string}`,
  A = AccessValues,
> extends QueryModelClient<
  Snapshot<S, A>,
  SnapshotSystemField | STATE_FIELDS | AccessField<A>
> {
  /**
   * @param type - The aggregate type
   * @param options - How the service is reached
   * @throws TypeError when the type's context or name is empty, `.` or `..`
   */
  constructor(
    readonly type: AggregateType,
    options?: WowClientOptions,
  ) {
    super(
      queryPath(type, 'snapshot'),
      options,
      recordNumbers({
        state: type.textNumbers?.state,
        access: type.textNumbers?.access,
      }),
    );
  }
}

/**
 * Queries an aggregate type's event streams on the same
 * engine as its snapshots: one record per commit, `count` counts commits, a
 * condition on an event is an `elementMatch` on `events`, and per-event
 * analytics expand `events` in an aggregation (`elements`). A filter need
 * not name the aggregate, but one that does not reads the log the service
 * appends to: the budget bounds it.
 *
 * @typeParam E - The events' type.
 * @typeParam A - The aggregate's declared access attributes, whose
 *   `access.<name>` paths a query names beside the built-in `access.owner`
 *   and `access.space`.
 */
export class EventQueryClient<
  E extends CommittedEvent = CommittedEvent,
  A = AccessValues,
> extends QueryModelClient<
  EventStream<E, A>,
  EventStreamField | AccessField<A>
> {
  /**
   * @param type - The aggregate type
   * @param options - How the service is reached
   * @throws TypeError when the type's context or name is empty, `.` or `..`
   */
  constructor(
    readonly type: AggregateType,
    options?: WowClientOptions,
  ) {
    const events = eventNumbers(type);
    super(
      queryPath(type, 'events'),
      options,
      recordNumbers({
        events: events === undefined ? undefined : { '*': events },
        access: type.textNumbers?.access,
      }),
    );
  }
}
