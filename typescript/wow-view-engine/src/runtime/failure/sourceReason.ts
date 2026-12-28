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

import type { QueryViolation } from '@ahoo-wang/wow-client/dsl';

/**
 * What a source said went wrong: its reason in words, and — when it is a
 * Wow service that rejected a query — which rule the query broke and where.
 */
export interface SourceFailure {
  /** The reason, in the source's own words where it gave some. */
  reason: string;
  /**
   * The first violation of the problem that carries a stable `code`: a
   * query Wow rejected while decoding it (the JSON path) or admitting it
   * against its query model (the logical field path, `''` for the model).
   * Absent otherwise — a failure the service did not answer, a source that
   * is not Wow.
   */
  violation?: QueryViolation;
  /**
   * The problem's Wow `code`, as the service gave it, when it gave one, read
   * by wow-client's rule (`WowProblemError.code`): a gateway's own on a 5xx
   * or a 429 is none (#10541).
   */
  code?: string;
  /** The HTTP status the source answered with, when there was one. */
  status?: number;
  /**
   * The request never reached the service: the browser's fetch rejected
   * with a `TypeError` (「Failed to fetch」, 「Load failed」,
   * 「NetworkError when attempting to fetch resource.」), bare or as the
   * cause of an exchange that has no response, with no status and no
   * body. `reason` keeps the browser's words, which are English whatever
   * the reader's language, for the host; the reader is told the server
   * could not be reached.
   */
  unreachable?: true;
}

/**
 * One read per failure: the body of an exchange can be read once, and a
 * failure is asked for by the report to the host, by the Issue on screen, and
 * by `problemReason` alike.
 */
interface ReadOutcome {
  failure: SourceFailure;
  problemReason: string | null;
}

const READ = new WeakMap<object, Promise<ReadOutcome>>();

function readCached(error: unknown): Promise<ReadOutcome> {
  if (typeof error !== 'object' || error === null) return readOutcome(error);
  let read = READ.get(error);
  if (!read) {
    read = readOutcome(error);
    READ.set(error, read);
  }
  return read;
}

/**
 * What a source said went wrong, in its own words where it gave some.
 *
 * A source is the host's, and the engine words whatever it rejects with. A
 * Wow service rejects a query it refuses with an RFC 9457 problem whose
 * `detail` says why — `{ code: 'wow.query.invalid', detail: 'The query
 * failed admission.', violations: [...] }` — while the HTTP client's error
 * only says that the request failed, and names the URL it failed for: an
 * operator shown that learns nothing they can act on and something they
 * should not see. So a rejection that carries its problem (wow-client's
 * `WowProblemError`, read by its shape rather than its class) or its
 * exchange (fetcher's `ExchangeError`, whose body is asked for) is read for
 * the problem, and the service's words are the reason. Without either, the
 * status is all there is to say; anything else says what its message says.
 *
 * The problem's first violation with a `code` is the violation. It never
 * rejects, and it reads a failure once however often it is asked.
 */
export function sourceFailure(error: unknown): Promise<SourceFailure> {
  return readCached(error).then(outcome => outcome.failure);
}

/** The reason alone; see `sourceFailure`. */
export async function sourceReason(error: unknown): Promise<string> {
  return (await sourceFailure(error)).reason;
}

/**
 * Extracts a safe, structured service problem reason (`detail` / `title` /
 * service `code`) synchronously when `error` carries an RFC 9457 `.problem`
 * object; returns `null` for gateway non-problem JSON bodies and arbitrary
 * JS/network errors so raw `error.message` is never leaked.
 */
export function problemReasonSync(error: unknown): string | null {
  const problem = (error as { problem?: unknown } | null)?.problem;
  if (typeof problem !== 'object' || problem === null) return null;
  const status = statusOf(error) ?? statusOf(problem);
  return safeProblemReason(problem, status);
}

/**
 * Extracts a safe, structured service problem reason from the cached failure
 * read (`.problem` or `.exchange` response body); returns `null` for
 * unreachable network failures, non-problem gateway responses, and arbitrary
 * JS errors so raw `error.message` is never exposed to the UI.
 */
export async function problemReason(error: unknown): Promise<string | null> {
  return (await readCached(error)).problemReason;
}

/** The reason of an exchange that got no response: no words of the service's. */
const NO_RESPONSE = 'No response from the service';

async function readOutcome(error: unknown): Promise<ReadOutcome> {
  // A rejection that carries its problem (a `WowProblemError`) names its
  // code and its status; an exchange's body is the service's problem.
  const problem = (error as { problem?: unknown } | null)?.problem;
  let problemStatus: number | undefined;
  if (typeof problem === 'object' && problem !== null) {
    problemStatus = statusOf(error) ?? statusOf(problem);
    const told = toldFailure(problem, problemStatus);
    if (told) {
      return {
        failure: told,
        problemReason: safeProblemReason(problem, problemStatus),
      };
    }
  }
  const exchange = exchangeOf(error);
  if (exchange) {
    const status = statusOf(exchange.response);
    const body = await bodyOf(exchange);
    const answered = toldFailure(body, status);
    if (answered) {
      return {
        failure: answered,
        problemReason: safeProblemReason(body, status),
      };
    }
    if (status !== undefined) {
      return {
        failure: { reason: `HTTP ${status}`, status },
        problemReason: null,
      };
    }
    // An exchange that got no response — a timeout, a network failure the
    // fetcher wrapped — has nothing of the service's to say, and its message
    // names the request's URL (#9903): the view says it got no answer, and
    // the message is the host's (`onError`), never the reason shown — fetch's
    // own `TypeError` beneath it names none, and stays the reason.
    if (exchange.response === null || exchange.response === undefined) {
      const cause = (error as { cause?: unknown }).cause;
      if (isRequestRefusal(cause)) {
        return {
          failure: {
            reason: cause instanceof Error ? cause.message : NO_RESPONSE,
          },
          problemReason: null,
        };
      }
      return {
        failure: {
          reason: cause instanceof TypeError ? cause.message : NO_RESPONSE,
          unreachable: true,
        },
        problemReason: null,
      };
    }
  }
  // A problem without words, a gateway's over HTTP/2, still has its status.
  if (problemStatus !== undefined) {
    return {
      failure: { reason: `HTTP ${problemStatus}`, status: problemStatus },
      problemReason: null,
    };
  }
  const reason = error instanceof Error ? error.message : String(error);
  return {
    failure: isNetworkFailure(error)
      ? { reason, unreachable: true }
      : { reason },
    problemReason: null,
  };
}

/**
 * Whether `error` is `wow-client`'s pre-send {@link WowRequestError}, which
 * extends `TypeError` under its own `name` so nothing that was refused before
 * sending is read as fetch's network failure (#10573).
 */
function isRequestRefusal(error: unknown): boolean {
  return (
    typeof error === 'object' &&
    error !== null &&
    (error as { name?: unknown }).name === 'WowRequestError'
  );
}

/**
 * Whether a failure with no status and no body is fetch's own: the fetch
 * standard rejects a request that got no response with a `TypeError`, and
 * fetcher's `ExchangeError` carries it as its `cause`. A `WowRequestError`
 * refused by `wow-client` before sending is never one (#10573).
 */
function isNetworkFailure(error: unknown): boolean {
  if (isRequestRefusal(error)) return false;
  if (error instanceof TypeError) return true;
  const cause = (error as { cause?: unknown } | null)?.cause;
  return cause instanceof TypeError && !isRequestRefusal(cause);
}

function statusOf(holder: unknown): number | undefined {
  const status = (holder as { status?: unknown } | null | undefined)?.status;
  return typeof status === 'number' ? status : undefined;
}

/** What of an HTTP exchange a reason is read from. */
interface ExchangeLike {
  extractResult?(): Promise<unknown>;
  response?: { status?: unknown } | null;
}

function exchangeOf(error: unknown): ExchangeLike | null {
  if (typeof error !== 'object' || error === null || !('exchange' in error))
    return null;
  const { exchange } = error;
  return typeof exchange === 'object' && exchange !== null ? exchange : null;
}

/** The body the service answered with, or `null` when there is none to read. */
async function bodyOf(exchange: ExchangeLike): Promise<unknown> {
  if (typeof exchange.extractResult !== 'function') return null;
  try {
    return await exchange.extractResult();
  } catch {
    // No body to read — or not one a reason is in. The status says the rest.
    return null;
  }
}

/** The prefix of a problem's `type` that names a Wow code. */
const WOW_TYPE = 'urn:wow:error:';

/**
 * The code of a problem, by wow-client's rule (`WowProblemError.code`): its
 * `code`, else the one its `type` names. On a 5xx or a 429 it is the
 * service's only when it is a framework one or stands beside a `type` of
 * Wow's or a `retry`; any other is a gateway's own word, which says nothing
 * of what the service did (#10541). The rule is written again because the
 * engine imports nothing of wow-client's but its DSL
 * (`test/architecture.test.ts`); `test/sourceReason.test.ts` holds the two
 * to one reading.
 */
function codeOf(body: object, status = 0): string | undefined {
  const { code, type, retry } = body as Record<string, unknown>;
  const named =
    typeof type === 'string' && type.startsWith(WOW_TYPE)
      ? type.slice(WOW_TYPE.length)
      : undefined;
  const read = typeof code === 'string' ? code : named;
  const service =
    named !== undefined ||
    typeof retry === 'string' ||
    read?.startsWith('wow.') === true;
  return service || (status < 500 && status !== 429) ? read : undefined;
}

/**
 * User-facing reason from a structured RFC 9457 problem body: never falls back
 * to a gateway's raw `code`, and on 5xx / 429 accepts `detail` or `title` only
 * when the body carries an RFC 9457 shape (`type`, numeric `status`, a Wow
 * service `code`, or `retry`) so gateway proxy JSON like `{ code: 'ECONNREFUSED',
 * title: 'connect ECONNREFUSED 10.0.0.4:8080' }` is never surfaced (#9930).
 */
function safeProblemReason(
  body: unknown,
  status: number | undefined,
): string | null {
  if (typeof body !== 'object' || body === null || Array.isArray(body))
    return null;
  const record = body as Record<string, unknown>;
  const { detail, title, type, retry } = record;
  const bodyStatus =
    typeof record.status === 'number' ? record.status : undefined;
  const effectiveStatus = status ?? bodyStatus;
  const own = codeOf(body, effectiveStatus);
  const isGatewayStatus =
    effectiveStatus !== undefined &&
    (effectiveStatus >= 500 || effectiveStatus === 429);
  const hasProblemShape =
    (typeof type === 'string' && type.trim() !== '') ||
    bodyStatus !== undefined ||
    own !== undefined ||
    typeof retry === 'string';
  if (isGatewayStatus && !hasProblemShape) return null;
  const reason = [detail, title, own]
    .map(text => (typeof text === 'string' ? text.trim() : ''))
    .find(Boolean);
  return reason ?? null;
}

/**
 * The service's own words and violation from a problem, if it gives some:
 * its `detail`, else its `title`, else its `code`.
 */
function toldFailure(
  body: unknown,
  status: number | undefined,
): SourceFailure | null {
  if (typeof body !== 'object' || body === null) return null;
  const { detail, title, code, violations } = body as Record<string, unknown>;
  const own = codeOf(body, status);
  const reason = [detail, title, code, own]
    .map(text => (typeof text === 'string' ? text.trim() : ''))
    .find(Boolean);
  if (!reason) return null;
  const violation = violationOf(violations, reason);
  return {
    reason,
    ...(violation ? { violation } : {}),
    ...(own ? { code: own } : {}),
    ...(status !== undefined ? { status } : {}),
  };
}

/**
 * Whether the source refused the reader rather than the query: HTTP 403, or
 * a Wow code that names a refusal (`wow.auth.forbidden`,
 * `wow.aggregate.forbidden`, `wow.call.command-forbidden`, and any it adds
 * ending in `forbidden`). `wow.aggregate.deleted` is not one: it is 410, the
 * aggregate is gone, and asking again is no use for another reason.
 */
export function isForbiddenFailure(failure: SourceFailure): boolean {
  if (failure.status === 403) return true;
  return /[.-]forbidden$/.test(failure.code ?? '');
}

/**
 * Whether a dataset is temporarily unavailable (Wow's `DATASET_UNAVAILABLE`
 * / `provisional` cold-start state): neutral retryable state rather than an
 * unexpected failure. Read by the code first: Wow answers 409 for other codes
 * too (`wow.query.indexes-unsettled`, an operator's problem), which keep the
 * service's own reason (#9901). Only a 409 with no code is taken for one.
 */
export function isDatasetUnavailableFailure(failure: SourceFailure): boolean {
  const code = (failure.code ?? '').toLowerCase();
  if (code === '') return failure.status === 409;
  return (
    code.includes('dataset-unavailable') ||
    code.includes('dataset_unavailable') ||
    code.includes('provisional')
  );
}

function violationOf(
  violations: unknown,
  reason: string,
): QueryViolation | undefined {
  if (!Array.isArray(violations)) return undefined;
  for (const entry of violations as unknown[]) {
    if (typeof entry !== 'object' || entry === null) continue;
    const { code, path, message } = entry as Record<string, unknown>;
    if (typeof code !== 'string' || !code) continue;
    return {
      code,
      path: typeof path === 'string' ? path : '',
      message:
        typeof message === 'string' && message.trim() ? message.trim() : reason,
    };
  }
  return undefined;
}
