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

import type { Answer } from './http.js';
import {
  DEFAULT_RETRY,
  FrameworkErrorCodes,
  RAISED_PROBLEMS,
} from './frameworkErrors.js';
import {
  fromGateway,
  PROBLEM_TYPE_PREFIX,
  problemFromRecord,
  WowProblemError,
} from './problem.js';
import { PROBLEM_NUMBERS } from './recordNumbers.js';
import { WowRequestError } from './requestError.js';
import { StreamEvents, type StreamEndReason } from './streamEvents.js';
import {
  describeObjectShape,
  eventsOf,
  hasUnquotedComma,
  isEventStream,
  mediaTypeOf,
} from './streams.js';

/** The data of the `end` event that ends a resumable streamed list. */
interface StreamEnd {
  /** Why it ended. */
  readonly [StreamEvents.REASON]: StreamEndReason | (string & {});
  /** Whether asking again with `Last-Event-ID` goes on where it ended. */
  readonly [StreamEvents.RESUMABLE]: boolean;
}

/** One row of a streamed list, with its position. Kotlin's `Positioned`. */
export interface Positioned<T> {
  /** The row. */
  readonly row: T;
  /**
   * The record's position, its event's `id`: an opaque cursor token to
   * resume after it ({@link StreamResumeOptions.lastEventId}). Absent from a
   * list whose sort cannot order a cursor, which cannot be resumed, and from a
   * record whose own event gave none: the stream cannot be resumed after it,
   * only after a later record that has one.
   */
  readonly position?: string;
}

/**
 * How a streamed list resumes. A stream the server ends with
 * a resumable `end`, one cut off before its `end`, and one that fails with a
 * retryable problem (a 429 after its `Retry-After`) are asked for again with
 * `Last-Event-ID`, the position of the last record read, and go on strictly
 * after it.
 */
export interface StreamResumeOptions {
  /** Starts after this position: a {@link Positioned.position} read before. */
  readonly lastEventId?: string;
  /**
   * How many times in a row the stream is asked for without a record in
   * between, the first request included, before it fails with what stopped
   * it, as the Kotlin client's `RetryPolicy.maxAttempts`: the catalog's
   * attempts by default; 1 never resumes.
   */
  readonly maxAttempts?: number;
  /**
   * The wait before the first resume without a `Retry-After`, doubled for
   * each next, as `RetryPolicy.backoff`: the catalog's by default.
   */
  readonly backoffMs?: number;
  /**
   * The longest wait between attempts, as `RetryPolicy.maxRetryAfter`: the
   * catalog's by default. A `Retry-After` beyond it is not waited out: the
   * stream fails at once with the problem that asked for it.
   */
  readonly maxRetryAfterMs?: number;
}

const MAX_BACKOFF_SHIFT = 10;
const BAD_GATEWAY = 502;
const MAX_MEDIA_TYPE = 64;
/** How many of the last positions read a stream remembers, with a `limit` or without. */
const MAX_SEEN_POSITIONS = 10_000;

/**
 * Milliseconds to wait before the next retry after `failures` failed attempts
 * (1 after the first attempt), matching Kotlin `RetryPolicy.delayBefore`
 * (internal). Returns `undefined` when no attempt remains or when `retryAfterMs`
 * exceeds `maxRetryAfterMs`.
 */
export function retryDelayMs(
  failures: number,
  maxAttempts: number,
  backoffMs: number,
  maxRetryAfterMs: number,
  retryAfterMs?: number,
): number | undefined {
  if (failures >= maxAttempts) return undefined;
  if (retryAfterMs !== undefined) {
    return retryAfterMs <= maxRetryAfterMs ? retryAfterMs : undefined;
  }
  const wait = backoffMs * 2 ** Math.min(failures - 1, MAX_BACKOFF_SHIFT);
  return maxRetryAfterMs > 0
    ? Math.min(Math.max(maxRetryAfterMs, backoffMs), wait)
    : wait;
}

/**
 * The media type of `response` safe for a problem detail: capped at
 * `MAX_MEDIA_TYPE` first, then control characters replaced; `undefined` when
 * absent or blank.
 */
function reportedMediaTypeOf(response: Response): string | undefined {
  const raw = response.headers.get('Content-Type');
  if (raw === null) return undefined;
  const shown = hasUnquotedComma(raw)
    ? raw.replace(/^[ \t]+|[ \t]+$/g, '')
    : mediaTypeOf(response);
  if (shown === undefined || shown.length === 0) return undefined;
  return (
    shown
      .slice(0, MAX_MEDIA_TYPE)
      // eslint-disable-next-line no-control-regex -- sanitize control characters from header
      .replace(/[\u0000-\u001f\u007f-\u009f]/g, '?')
  );
}

/**
 * The error of a query stream answered 2xx with a content type other than
 * `text/event-stream` (internal): a non-retryable `wow.query.failed` (502)
 * problem, as Kotlin's `HttpTransport` answers one (#8146).
 */
function notEventStream(response: Response): WowProblemError {
  const code = FrameworkErrorCodes.QUERY_FAILED;
  const type = reportedMediaTypeOf(response);
  const described =
    type === undefined ? 'no content type' : `content type ${type}`;
  return new WowProblemError({
    type: `${PROBLEM_TYPE_PREFIX}${code}`,
    title: 'Query failed',
    status: BAD_GATEWAY,
    code,
    retry: 'none',
    detail: `The query stream was answered HTTP ${response.status} with ${described}, not text/event-stream.`,
  });
}

/** Waits `ms`, or rejects once `signal` aborts. */
function sleep(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    const abort = () => {
      clearTimeout(timer);
      reject(signal?.reason);
    };
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', abort);
      resolve();
    }, ms);
    signal?.addEventListener('abort', abort);
  });
}

/**
 * The error of a query stream that lost its connection, or was cut off
 * before its `end` event, past its resumes (internal): a
 * `wow.peer.unavailable` problem, `retry` `new-request`, as the Kotlin
 * client's `HttpQueryApi` answers one, the network's error its `cause`.
 *
 * @param detail - What happened to the stream
 * @param cause - What the read or the request to resume failed with
 */
function streamLost(detail: string, cause?: unknown): WowProblemError {
  const code = FrameworkErrorCodes.PEER_UNAVAILABLE;
  return new WowProblemError(
    {
      type: `${PROBLEM_TYPE_PREFIX}${code}`,
      ...RAISED_PROBLEMS[code],
      code,
      detail,
    },
    cause === undefined ? {} : { cause },
  );
}

/**
 * The error of a query stream row whose JSON data is not a JSON object
 * (internal): a non-retryable `wow.query.failed` (502) problem naming only the
 * JSON kind, never any row value, failing immediately without retry as
 * Kotlin's `HttpQueryApi.kt` does (which throws `IllegalStateException`).
 */
function invalidStreamPayload(reason: string): WowProblemError {
  const code = FrameworkErrorCodes.QUERY_FAILED;
  return new WowProblemError({
    type: `${PROBLEM_TYPE_PREFIX}${code}`,
    title: 'Query failed',
    status: BAD_GATEWAY,
    code,
    retry: 'none',
    detail: `The stream query ${reason}`,
  });
}

function invalidRow(reason: string): WowProblemError {
  return invalidStreamPayload(`row could not be read: ${reason}`);
}

function problemOf(data: unknown): WowProblemError {
  return new WowProblemError(
    typeof data === 'object' && data !== null && !Array.isArray(data)
      ? problemFromRecord(data as Record<string, unknown>, 'Query failed')
      : { type: 'about:blank', title: 'Query failed', status: 500 },
  );
}

/**
 * The records of a resumable streamed list, read from
 * `answer` and, each time the stream is to be resumed, from what `reopen`
 * answers for the position of the last record read (none before the first),
 * with how many records were read so far. Each record comes with its
 * position. With a `limit`, the stream is complete at the record that
 * reaches it, whatever follows: an end event, a cut-off, a lost connection
 * or more records, as the Kotlin client's is (`Streamed.read`, #7500); a
 * stream cut off before it is resumed as any other. A stream cut off after a
 * record that has no position is not: asked for after an earlier one, it would
 * send that record again. A record at a position read before, which a stream
 * that starts over sends, one without a position once the stream was asked for
 * after one, at first or again, which cannot be told from one read before, an
 * `error` event that is not retryable, a failure `reopen` cannot get past, and
 * an abort of `signal` error the stream. The positions it recognises are the
 * first, those it was asked for after, and the last {@link MAX_SEEN_POSITIONS}.
 * The signal `reopen` is given aborts once `signal` does or
 * the stream's reader cancels it: a cancel during a wait to resume, or while
 * the stream is asked for again, sends nothing more and leaves no response
 * open.
 *
 * @param answer - The first response
 * @param reopen - Asks for the stream again after a position
 * @param options - How the stream resumes, what cancels it, the most records
 *   it reads (the query's `limit`), and what is told each response it resumes
 *   from, before its records (`onAnswer`); what that throws errors the stream
 */
export function resumableQueryRows<T>(
  answer: Answer,
  reopen: (
    lastEventId: string | undefined,
    received: number,
    signal: AbortSignal,
  ) => Promise<Answer>,
  options: StreamResumeOptions & {
    readonly signal?: AbortSignal;
    readonly limit?: number;
    readonly onAnswer?: (answer: Answer) => void;
  } = {},
): ReadableStream<Positioned<T>> {
  const {
    maxAttempts = DEFAULT_RETRY.maxAttempts,
    backoffMs = DEFAULT_RETRY.backoffMs,
    maxRetryAfterMs = DEFAULT_RETRY.maxRetryAfterMs,
    signal,
    limit,
  } = options;
  // A record's exact numbers are its answer's (review R4-Q, Q-9).
  const isRow = (event: string | undefined) => event === StreamEvents.ROW;
  const events = (from: Answer) => {
    if (!isEventStream(from.response)) {
      const error = notEventStream(from.response);
      void from.response.body?.cancel(error).catch(() => undefined);
      throw error;
    }
    try {
      return eventsOf(
        from,
        event =>
          isRow(event)
            ? from.numbers
            : event === StreamEvents.ERROR
              ? PROBLEM_NUMBERS
              : {},
        event =>
          isRow(event) ||
          event === StreamEvents.END ||
          event === StreamEvents.ERROR,
        event =>
          isRow(event)
            ? invalidRow('expected valid JSON.')
            : invalidStreamPayload(
                `${event} event could not be read: expected valid JSON.`,
              ),
      );
    } catch (error) {
      throw streamLost('The query stream has no readable body.', error);
    }
  };
  let reader = events(answer);
  /**
   * Releases a response the stream reads no more of: past the event that
   * ended it, its body may still be open (a peer, a proxy or the caller's
   * fetcher need not close it at once). A release that fails hides nothing:
   * what ended the stream is what its reader learns.
   */
  const release = (from: typeof reader, reason?: unknown) =>
    from.cancel(reason).catch(() => undefined);
  // The position to resume after: none once a record without one was read.
  let lastEventId = options.lastEventId;
  // The positions read, the last always among them, and two it may have dropped.
  const seen = new Set<string>();
  let firstPosition: string | undefined;
  // Set from the start when the caller resumes after one; an empty one is none.
  let resumedAfter: string | undefined = options.lastEventId || undefined;
  let received = 0;
  let failures = 0;
  // Aborted once the reader cancels: a read in flight then ends, and must not
  // be taken for a cut-off stream to ask for again. `halted` aborts with it or
  // with `signal`, and a wait to resume, or a request to, ends with `halted`
  // (`AbortSignal.any`: Node 20.3, Chrome 116, Firefox 124, Safari 17.4, all
  // within the runtimes the compatibility page states).
  const cancelling = new AbortController();
  const halted =
    signal === undefined
      ? cancelling.signal
      : AbortSignal.any([signal, cancelling.signal]);

  /** Asks for the stream again, or throws `cause` once out of retries. */
  async function resume(cause: unknown, delayMs?: number): Promise<void> {
    for (;;) {
      if (halted.aborted) throw halted.reason;
      const wait = retryDelayMs(
        ++failures,
        maxAttempts,
        backoffMs,
        maxRetryAfterMs,
        delayMs,
      );
      if (wait === undefined) throw cause;
      if (wait > 0) await sleep(wait, halted);
      if (lastEventId) resumedAfter = lastEventId;
      let next: Answer;
      try {
        next = await reopen(lastEventId, received, halted);
        if (halted.aborted) {
          // Answered as it was cancelled: nothing reads this response.
          await next.response.body?.cancel(halted.reason);
          throw halted.reason;
        }
        reader = events(next);
      } catch (error) {
        if (
          halted.aborted ||
          // Refused before it was sent, as it would be again.
          error instanceof WowRequestError ||
          (error instanceof WowProblemError &&
            (error.retry === 'none' || fromGateway(error.problem)))
        ) {
          throw error;
        }
        if (error instanceof WowProblemError) {
          delayMs = error.retryAfterMs;
          cause = error;
        } else {
          // No answer at all: the stream could not be asked for again. Its
          // wait is the backoff's, not the catalog's for the problem it reads as.
          delayMs = undefined;
          cause = streamLost(
            'The query stream could not be asked for again.',
            error,
          );
        }
        continue;
      }
      // Out of the retry above: what its reader throws is no lost connection.
      options.onAnswer?.(next);
      return;
    }
  }

  return new ReadableStream<Positioned<T>>({
    async pull(controller) {
      try {
        await read(controller);
      } catch (error) {
        await release(reader, error);
        throw error;
      }
    },
    cancel(reason) {
      cancelling.abort(reason);
      return reader.cancel(reason);
    },
  });

  /** Reads the next record into `controller`, resuming as the stream says. */
  async function read(
    controller: ReadableStreamDefaultController<Positioned<T>>,
  ): Promise<void> {
    for (;;) {
      let stop: unknown;
      let delayMs: number | undefined;
      try {
        const next = await reader.read();
        if (next.done) {
          // Every stream ends with `end`: one without was cut off.
          stop = streamLost('The query stream was cut off before its end.');
        } else {
          const { event, id, data } = next.value;
          if (event === StreamEvents.ROW) {
            const shapeIssue = describeObjectShape(data, []);
            if (shapeIssue !== undefined) {
              throw invalidRow(shapeIssue);
            }
            if (id) {
              if (
                seen.has(id) ||
                [options.lastEventId, firstPosition, resumedAfter].includes(id)
              ) {
                throw invalidRow('its position was read before.');
              }
              if (seen.size >= MAX_SEEN_POSITIONS)
                seen.delete(seen.values().next().value!);
              seen.add(id);
              firstPosition ??= id;
            } else if (resumedAfter !== undefined) {
              throw invalidRow('a resumed stream row is missing its position.');
            }
            lastEventId = id || undefined;
            received++;
            failures = 0;
            controller.enqueue(
              id ? { row: data as T, position: id } : { row: data as T },
            );
            if (limit !== undefined && received >= limit) {
              await release(reader);
              controller.close();
            }
            return;
          }
          if (event === StreamEvents.END) {
            const end = data as StreamEnd;
            if (end[StreamEvents.REASON] === StreamEvents.COMPLETE) {
              await release(reader);
              controller.close();
              return;
            }
            stop = new TypeError(
              `The query stream ended: ${end[StreamEvents.REASON]}.`,
            );
            if (!end[StreamEvents.RESUMABLE]) throw stop;
            if (end[StreamEvents.REASON] === StreamEvents.HOLD_EXPIRED)
              delayMs = 0;
          } else if (event === StreamEvents.ERROR) {
            const error = problemOf(data);
            if (error.retry === 'none' || fromGateway(error.problem)) {
              throw error;
            }
            stop = error;
            delayMs = error.retryAfterMs;
          } else {
            continue;
          }
        }
      } catch (error) {
        if (error === stop || error instanceof WowProblemError) throw error;
        // The connection was lost, unless the reader cancelled it (below).
        stop = streamLost(
          'The connection of the query stream was lost.',
          error,
        );
      }
      if (cancelling.signal.aborted) return;
      // Only a stream no record of which was read, or whose last one has a position, can be asked for again.
      if (signal?.aborted) throw signal.reason;
      if (lastEventId === undefined && received > 0) throw stop;
      // This response ends here: release it before asking for another.
      await release(reader, stop);
      await resume(stop, delayMs);
    }
  }
}
