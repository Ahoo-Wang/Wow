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
  type JsonServerSentEvent,
  type ServerSentEvent,
  toServerSentEventStream,
} from '@ahoo-wang/fetcher-eventstream';
import { type AnswerBound, unanswered, unknownOutcome } from './answerBound.js';
import type { TextNumbers } from './exactJson.js';
import type { Answer } from './http.js';
import { type CommandResult, Stage } from './wire.js';
import { COMMAND_RESULT_FORMAT, isReadableResult } from './problem.js';
import { StreamEvents } from './streamEvents.js';

/** The event that ends an event stream (command or resumable list; decision D253). */
export const END_EVENT = StreamEvents.END;

/**
 * The results of a command's event stream (`Accept: text/event-stream`), one
 * per hop, each event named by its stage. A rejection or a failure after
 * admission is the stream's last result, not an error. The server ends a
 * whole stream with an `end` event after the last result, which is no result:
 * the stream closes on it. An event this client does not know, which a newer
 * server may send, is skipped; a result of a stage it does not know is still
 * a result (decision D484). One that ends without `end`, however cleanly, one
 * whose `end` gives a reason other than `complete`, one whose connection is
 * lost, one that sends a result that is no JSON or not shaped like one
 * ({@link isResultShaped}), one that outlasts its wait and a grace
 * (`CommandClient.stream`), and one the caller's own signal aborts error with
 * a `wow.command.unknown` {@link WowProblemError}, the command's outcome unknown and a retry with its
 * request id safe. A 2xx answer whose content type is not
 * `text/event-stream`, one JSON document an intermediary or a peer sent
 * whole, is read whole within the same bound, as the Kotlin client reads it:
 * a result is the stream's one result, then the stream is whole; a body that
 * is no JSON, or JSON that is not shaped like a result (the members the
 * Kotlin client requires, {@link isResultShaped}), errors with
 * `wow.command.unknown`. So does a real event stream whose
 * content type did not reach the client: it has to.
 */
export type CommandResultStream<R = Record<string, unknown>> = ReadableStream<
  CommandResult<R>
>;

/** The stages this client knows, whose events are a command's results. */
const RESULT_EVENTS: ReadonlySet<string> = new Set(Object.values(Stage));

/**
 * Whether `event` of a command's stream is a result: named by a stage this
 * client knows, or by the stage of the result it carries, one a newer server
 * added (a hop's stage is open, decision D484). Any other event is one a
 * newer server added, which this client skips.
 */
function isResult({ event, data }: JsonServerSentEvent<unknown>): boolean {
  return (
    isStage(event) ||
    (event !== undefined &&
      (data as { hop?: { stage?: unknown } } | null)?.hop?.stage === event)
  );
}

/** Whether `event` is named by a stage this client knows. */
const isStage = (event: string | undefined) => RESULT_EVENTS.has(event!);

const LF = 0x0a;
const CR = 0x0d;
const NO_ID = new TextEncoder().encode('id:\n');

/**
 * Starts each event after the first with an empty `id`, which its own `id`
 * then replaces: by the event stream format an event without one takes the
 * last id sent, even that of an event with no data, and a row would be given
 * the position of another. Works on the bytes, so that it holds with every
 * supported fetcher-eventstream, and leaves what comes before the first event
 * as it is, a byte order mark among it.
 *
 * @returns What each chunk of the body, in turn, is sent on as
 */
function ownEventIds(): (chunk: Uint8Array) => Uint8Array[] {
  let lineEmpty = true;
  let afterCr = false;
  let eventEnded = false;
  return chunk => {
    const parts: Uint8Array[] = [];
    let from = 0;
    for (let at = 0; at < chunk.length; at++) {
      const byte = chunk[at];
      // The second half of a CRLF, which ended its line at the CR.
      if (byte === LF && afterCr) {
        afterCr = false;
        continue;
      }
      afterCr = byte === CR;
      if (afterCr || byte === LF) {
        if (lineEmpty) eventEnded = true;
        lineEmpty = true;
        continue;
      }
      lineEmpty = false;
      if (!eventEnded) continue;
      eventEnded = false;
      parts.push(chunk.subarray(from, at), NO_ID);
      from = at;
    }
    parts.push(chunk.subarray(from));
    return parts;
  };
}

/**
 * `response` with {@link ownEventIds}; one whose body cannot be read is left
 * for its reader to refuse. The body is read as it is asked for, and a cancel
 * reaches it at once: a pipe would pass it on only after the reader was told
 * that it had. Its lock is released once it ended, failed or was cancelled.
 */
function withOwnEventIds(response: Response): Response {
  if (!response.body || response.bodyUsed || response.body.locked)
    return response;
  const body = response.body.getReader();
  const ownIds = ownEventIds();
  return new Response(
    new ReadableStream<Uint8Array>(
      {
        async pull(controller) {
          let ended = true;
          try {
            const { done, value } = await body.read();
            if (done) controller.close();
            else ownIds(value).forEach(part => controller.enqueue(part));
            ended = done;
          } finally {
            if (ended) body.releaseLock();
          }
        },
        cancel: reason => body.cancel(reason).finally(() => body.releaseLock()),
      },
      { highWaterMark: 0 },
    ),
  );
}

/**
 * The events of `answer`'s server-sent event stream, each event's data read
 * as JSON with the exact numbers `numbersOf` gives for its name, and its `id`
 * its own, empty when it names none ({@link ownEventIds}). An event whose data
 * is no JSON fails the read when its reader `knows` it, and is left out
 * otherwise: a newer server's event, which its reader skips whatever it holds.
 */
export function eventsOf(
  answer: Answer,
  numbersOf: (event: string | undefined) => TextNumbers | undefined,
  knows: (event: string | undefined) => boolean,
  onInvalidJson?: (event: string | undefined, error: unknown) => unknown,
): ReadableStreamDefaultReader<JsonServerSentEvent<unknown>> {
  return toServerSentEventStream(withOwnEventIds(answer.response))
    .pipeThrough(
      new TransformStream<ServerSentEvent, JsonServerSentEvent<unknown>>({
        transform(event, controller) {
          let data: unknown;
          try {
            data = answer.read(event.data, numbersOf(event.event));
          } catch (error) {
            if (knows(event.event)) {
              throw onInvalidJson ? onInvalidJson(event.event, error) : error;
            }
            return;
          }
          controller.enqueue({ ...event, data });
        },
      }),
    )
    .getReader();
}

/**
 * The data of each event of `answer`'s server-sent event stream, the results
 * of the command sent with `requestId`, until its `end` event, which says the
 * stream is whole, all within `bound`. Past the head, whatever keeps the
 * stream from its `end` leaves the command's outcome unknown: a stream that
 * ends without it, an `end` with no result before it, an `end` of a reason
 * other than `complete` (a newer server's), a connection lost, a result that
 * is no JSON or not shaped like one ({@link isResultShaped}), the bound
 * passing, an abort of the caller's own signal, whose reason is then the cause.
 * Each fails the read with a `wow.command.unknown` problem that carries
 * `requestId` (`requestIdOf`), so a retry with the same id is answered as the
 * duplicate of a commit that did happen. A 2xx answer that is no event stream
 * ({@link isEventStream}) is read whole instead, as one event's data
 * ({@link wholeResult}).
 */
export function commandResults<R>(
  answer: Answer,
  requestId: string,
  bound: AnswerBound,
): CommandResultStream<R> {
  let reader: ReadableStreamDefaultReader<JsonServerSentEvent<unknown>>;
  try {
    if (!isEventStream(answer.response))
      return wholeResult<R>(answer, requestId, bound);
    reader = eventsOf(
      answer,
      event => (event === END_EVENT ? {} : answer.numbers),
      event => event === END_EVENT || isStage(event),
    );
  } catch (error) {
    bound.clear();
    const why =
      "The command's answer has no readable body: whether it committed is unknown.";
    throw unanswered(bound, requestId, error, why, why);
  }
  /** The next result or `end`, past the events a newer server added. */
  async function read(): Promise<
    ReadableStreamReadResult<JsonServerSentEvent<unknown>>
  > {
    for (;;) {
      let next: ReadableStreamReadResult<JsonServerSentEvent<unknown>>;
      try {
        next = await reader.read();
      } catch (error) {
        bound.clear();
        throw unanswered(
          bound,
          requestId,
          error,
          `The command's event stream did not end within ${bound.ms} ms, its wait and a grace: whether it committed is unknown.`,
          "The command's event stream was lost, or sent what is no result, before its end event: whether it committed is unknown.",
        );
      }
      if (next.done || next.value.event === END_EVENT || isResult(next.value))
        return next;
    }
  }
  let emitted = false;
  return new ReadableStream<CommandResult<R>>({
    async pull(controller) {
      const next = await read();
      if (next.done) {
        bound.clear();
        throw unknownOutcome(
          "The command's event stream ended without its end event: whether it committed is unknown.",
          requestId,
        );
      }
      const { event, data } = next.value;
      if (event === END_EVENT) {
        bound.clear();
        // What may follow, a keep-alive, is not read.
        await reader.cancel().catch(() => undefined);
        const reason = (data as Record<string, unknown> | null)?.[
          StreamEvents.REASON
        ];
        // A reason a newer server added: this client cannot tell the stream whole.
        if (reason !== StreamEvents.COMPLETE)
          throw unknownOutcome(
            `The command's event stream ended for an unknown reason (${JSON.stringify(reason)}): whether it committed is unknown.`,
            requestId,
          );
        if (!emitted)
          throw unknownOutcome(
            "The command's event stream ended without a result: whether it committed is unknown.",
            requestId,
          );
        controller.close();
        return;
      }
      const shapeIssue = describeInvalidResultShape(data);
      if (shapeIssue !== undefined) {
        bound.clear();
        await reader.cancel().catch(() => undefined);
        throw unknownOutcome(
          `The command's event stream sent what is no result: whether it committed is unknown. ${shapeIssue}`,
          requestId,
        );
      }
      emitted = true;
      controller.enqueue(data as CommandResult<R>);
    },
    cancel(reason) {
      bound.clear();
      return reader.cancel(reason);
    },
  });
}

/** Trims RFC 9110 optional whitespace (SP and HTAB) alone, leaving controls intact. */
function trimOws(value: string): string {
  return value.replace(/^[ \t]+|[ \t]+$/g, '');
}

/** Whether `value` contains `,` outside a quoted-string parameter (multiple or folded headers). */
export function hasUnquotedComma(value: string): boolean {
  let quoted = false;
  let escaped = false;
  for (let i = 0; i < value.length; i++) {
    const ch = value[i];
    if (escaped) escaped = false;
    else if (quoted && ch === '\\') escaped = true;
    else if (ch === '"') quoted = !quoted;
    else if (!quoted && ch === ',') return true;
  }
  return false;
}

/**
 * The `Content-Type` media type of `response`, before any `;` parameter with
 * RFC 9110 OWS (`' '`, `'\t'`) trimmed; `undefined` when absent, blank, or
 * carrying multiple/comma-folded values (internal).
 */
export function mediaTypeOf(response: Response): string | undefined {
  const raw = response.headers.get('Content-Type');
  if (raw === null || hasUnquotedComma(raw)) return undefined;
  const type = trimOws(raw.split(';', 1)[0]);
  return type.length === 0 ? undefined : type;
}

/**
 * Whether `response` is a server-sent event stream: a single `Content-Type`
 * header whose media type (before any `;` parameter, RFC 9110 OWS trimmed) is
 * `text/event-stream`, case ignored (RFC 9110 §8.3.1; internal, the one test
 * of every reader that is given a 2xx answer it asked to be a stream).
 *
 * @param response - A 2xx answer to a request that accepts an event stream
 */
export function isEventStream(response: Response): boolean {
  return mediaTypeOf(response)?.toLowerCase() === 'text/event-stream';
}

/**
 * The command's result stream of a 2xx `answer` that is no event stream,
 * one JSON document sent whole (an intermediary's, a peer's): its body read
 * whole within `bound`, as the data of one event, with the answer's exact
 * numbers, as the Kotlin client reads it. A result is the stream's one
 * result, then the stream is whole. A body lost, or not read within the
 * bound or before the caller's own signal aborts, a body that is no JSON, and
 * JSON that is not shaped like a result ({@link isResultShaped}) fail the read
 * with `wow.command.unknown`, carrying `requestId`. The lock on the body is
 * released however the reading ends. Throws for a body read or locked before,
 * by an interceptor of the fetcher.
 */
function wholeResult<R>(
  answer: Answer,
  requestId: string,
  bound: AnswerBound,
): CommandResultStream<R> {
  if (answer.response.bodyUsed)
    throw new TypeError('The body was read before.');
  // Read through a reader of its own, so that a cancel reaches the body.
  const body = answer.response.body?.getReader();
  let locked = body !== undefined;
  const release = () => {
    locked = false;
    body?.releaseLock();
  };
  return new ReadableStream<CommandResult<R>>({
    async pull(controller) {
      let data: unknown;
      try {
        data = answer.read(await textOf(body));
      } catch (error) {
        throw unanswered(
          bound,
          requestId,
          error,
          `The command's answer did not come whole within ${bound.ms} ms, its wait and a grace: whether it committed is unknown.`,
          "The command's answer, no event stream, was lost or is no JSON: whether it committed is unknown.",
        );
      } finally {
        bound.clear();
        release();
      }
      const shapeIssue = describeInvalidResultShape(data);
      if (shapeIssue !== undefined)
        throw unknownOutcome(
          `The command's answer, no event stream, is no result: whether it committed is unknown. ${shapeIssue}`,
          requestId,
        );
      controller.enqueue(data as CommandResult<R>);
      controller.close();
    },
    cancel(reason) {
      bound.clear();
      // Nothing is left to cancel of a body read to its end and released.
      return locked ? body?.cancel(reason).finally(release) : undefined;
    },
  });
}

/** The whole text `body` reads, UTF-8; none for an answer with no body. */
async function textOf(
  body: ReadableStreamDefaultReader<Uint8Array> | undefined,
): Promise<string> {
  if (body === undefined) return '';
  const decoder = new TextDecoder();
  let text = '';
  for (;;) {
    const { done, value } = await body.read();
    if (done) return text + decoder.decode();
    text += decoder.decode(value, { stream: true });
  }
}

/**
 * The members a {@link CommandResult} requires (those without a default in
 * Kotlin's `CommandResult`), and each member's expected JSON kind.
 */
const REQUIRED_RESULT_FIELDS: readonly (readonly [
  string,
  'string' | 'object' | 'number',
])[] = [
  ['commandId', 'string'],
  ['requestId', 'string'],
  ['correlationId', 'string'],
  ['status', 'string'],
  ['ref', 'object'],
  ['hop', 'object'],
  ['function', 'object'],
  ['signalTime', 'number'],
];

/** The hint appended when a 2xx JSON body is not shaped like a result. */
const RESULT_FIXTURE_HINT =
  'In tests, use commandResultOf from @ahoo-wang/wow-client/testing.';

/** One field rule for {@link describeObjectShape} (internal). */
export type ShapeField = readonly [
  name: string,
  expected: string,
  valid: (value: unknown) => boolean,
  optional?: boolean,
];

/**
 * Why `data` is not a JSON object matching `fields`, or `undefined` when it
 * is: names only JSON value kinds and member names, never response values
 * (internal).
 */
export function describeObjectShape(
  data: unknown,
  fields: readonly ShapeField[],
): string | undefined {
  if (!isObject(data)) {
    return `expected a JSON object, got ${jsonKindOf(data)}.`;
  }
  const record = data as Record<string, unknown>;
  const missing: string[] = [];
  const wrongType: string[] = [];
  for (const [key, expected, valid, optional] of fields) {
    if (
      !Object.prototype.hasOwnProperty.call(record, key) ||
      record[key] === undefined
    ) {
      if (!optional) missing.push(key);
      continue;
    }
    const value = record[key];
    if (!valid(value)) {
      wrongType.push(`${key} (expected ${expected}, got ${jsonKindOf(value)})`);
    }
  }
  if (missing.length === 0 && wrongType.length === 0) return undefined;
  const parts: string[] = [];
  if (missing.length > 0) {
    parts.push(
      `missing required ${missing.length === 1 ? 'field' : 'fields'}: ${missing.join(', ')}`,
    );
  }
  if (wrongType.length > 0) {
    parts.push(
      `wrong-type ${wrongType.length === 1 ? 'field' : 'fields'}: ${wrongType.join(', ')}`,
    );
  }
  return `${parts.join('; ')}.`;
}

/**
 * Why `data` is not shaped like a {@link CommandResult}, or `undefined` when
 * it is: names only JSON value kinds and the required member names, never any
 * response values, so no payload data leaks into errors or logs.
 */
export function describeInvalidResultShape(data: unknown): string | undefined {
  if (isObject(data)) {
    const format = (data as Record<string, unknown>).format;
    if (typeof format === 'number' && format !== COMMAND_RESULT_FORMAT) {
      return `Unsupported result format (expected ${COMMAND_RESULT_FORMAT}). ${RESULT_FIXTURE_HINT}`;
    }
  }
  const fields: ShapeField[] = [
    ['format', 'number', value => typeof value === 'number', true],
    ...REQUIRED_RESULT_FIELDS.map(([key, expected]): ShapeField => [
      key,
      expected,
      expected === 'object' ? isObject : value => typeof value === expected,
    ]),
  ];
  const issue = describeObjectShape(data, fields);
  if (issue !== undefined) {
    return `${issue[0].toUpperCase()}${issue.slice(1)} ${RESULT_FIXTURE_HINT}`;
  }
  if (!isReadableResult(data)) {
    return `Invalid command result member shape or status/error/chain invariant. ${RESULT_FIXTURE_HINT}`;
  }
  return undefined;
}

/**
 * Whether `data` is shaped like a command's result: it holds, of the types
 * they have, the members the Kotlin client requires to read one
 * (`CommandResult`'s parameters without a default), so that a gateway's own
 * JSON (`{"status":"success","data":…}`) is no result here either.
 */
export function isResultShaped(data: unknown): boolean {
  return describeInvalidResultShape(data) === undefined;
}

/** The JSON kind of `value`, never its contents. */
function jsonKindOf(value: unknown): string {
  if (value === null) return 'null';
  if (Array.isArray(value)) return 'array';
  return typeof value;
}

/** Whether `value` is a JSON object. */
const isObject = (value: unknown): boolean =>
  typeof value === 'object' && value !== null && !Array.isArray(value);
