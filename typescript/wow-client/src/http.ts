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

import { Answer } from './answer.js';
import { Fetcher, fetcher as defaultFetcher } from '@ahoo-wang/fetcher';
import { marksNothing, stringifyJson, type TextNumbers } from './exactJson.js';
import {
  rememberRequestId,
  responseToWowProblemError,
  toWowProblemError,
} from './problem.js';
import { WowRequestError } from './requestError.js';
import { sanitizeCause } from './sanitizeError.js';

export type { Answer } from './answer.js';

/** The request and response headers of a Wow service's public port. */
export const WowHeaders = {
  /** The caller's id of the request: a retry with the same one is deduplicated. */
  REQUEST_ID: 'Wow-Request-Id',
  /** The wait plan (decision D99). */
  WAIT: 'Wow-Wait',
  /** How long to wait: `500ms`, `10s` or an ISO-8601 duration. */
  WAIT_TIMEOUT: 'Wow-Wait-Timeout',
  /** The scope to act in, for a caller allowed to act across scopes (decision D95). */
  SCOPE: 'Wow-Scope',
  /** The space, among the caller's own, to act in (decision D96). */
  SPACE: 'Wow-Space',
  /** The expected version of the aggregate, as an entity tag. */
  IF_MATCH: 'If-Match',
  /** The version, or descriptor version, a read already holds. */
  IF_NONE_MATCH: 'If-None-Match',
  /** The version of a state read, or of a query descriptor. */
  ETAG: 'ETag',
  /** The seconds after which a failed request may be retried. */
  RETRY_AFTER: 'Retry-After',
  /** The position a streamed list resumes after (decision D253). */
  LAST_EVENT_ID: 'Last-Event-ID',
  /** Set to `true` on snapshot query/descriptor answers while snapshots rebuild. */
  REBUILDING: 'Wow-Rebuilding',
} as const;

/** How a client reaches its service. */
export interface WowClientOptions {
  /**
   * The fetcher requests go through, with its base URL and interceptors
   * (authentication, say); the default fetcher when absent.
   */
  readonly fetcher?: Fetcher;
  /**
   * A path put before every route, such as a gateway's prefix; falls back to
   * the default set via {@link setWowClientOptions} or
   * {@link setDefaultWowClientOptions} when absent. A trailing `/` is dropped:
   * the base path and a route join with one `/`.
   */
  readonly basePath?: string;
  /**
   * How long, in milliseconds, the service waits for a command that states
   * no wait: its `wow.wait.default-timeout`, at most its
   * `wow.wait.max-timeout`. A command client bounds such a command's whole
   * answer by it and 5 seconds more, and rejects past it with
   * `wow.command.unknown`; a command with a plan (`wait` or `timeout`, or
   * `send`'s acceptance) states its wait and is bounded by that instead. Falls
   * back to the default set via {@link setWowClientOptions} or
   * {@link setDefaultWowClientOptions}, or a minute when absent, the default
   * `wow.wait.max-timeout`: a deployment whose services wait longer by
   * default sets it, or has each command state its wait.
   */
  readonly defaultWaitMs?: number;
  /**
   * The request header that selects one of the caller's own spaces when a
   * request sets {@link RequestOptions.space}: falls back to the default set
   * via {@link setWowClientOptions} or {@link setDefaultWowClientOptions}, or
   * `Wow-Space` by default, or the host's own space header such as
   * `'CoSec-Space-Id'` for a CoSec service.
   */
  readonly spaceHeader?: string;
}

/**
 * Default {@link WowClientOptions} attached to a {@link Fetcher}, applied
 * underneath any explicit per-client options passed to a client constructor.
 */
export type WowClientDefaults = Omit<WowClientOptions, 'fetcher'>;

/** Defaults attached to each Fetcher instance (internal). */
const fetcherDefaults = new WeakMap<Fetcher, WowClientDefaults>();

/**
 * Sets the default {@link WowClientOptions} (`basePath`, `defaultWaitMs`,
 * `spaceHeader`) for every client sending through `fetcher` — and any derived
 * fetcher created with `Object.create(fetcher)`. Explicit per-client options
 * passed to a client constructor take precedence field-by-field.
 *
 * Defaults are stored in a `WeakMap` keyed by `fetcher`, so separate
 * {@link Fetcher} instances (for multiple gateways, SSR requests, or tests)
 * stay isolated and are garbage-collected with their fetcher. Calling this
 * again replaces the previous defaults for `fetcher` (and, on a derived
 * fetcher, shadows any defaults inherited from its prototype chain wholesale;
 * pass `{}` to opt out of all inherited defaults). Passing `undefined` deletes
 * `fetcher`'s own entry, clearing its defaults — or, on a derived fetcher,
 * restoring inheritance from its prototype chain.
 *
 * @example
 * ```typescript
 * const service = new Fetcher({ baseURL: 'https://api.example.com' });
 * setWowClientOptions(service, { spaceHeader: 'CoSec-Space-Id' });
 * ```
 *
 * @param fetcher - The fetcher whose clients inherit these defaults
 * @param options - The default options, or `undefined` to clear `fetcher`'s own entry
 * @throws TypeError when `options.spaceHeader` is blank, contains whitespace,
 *   or names another header the client writes itself
 */
export function setWowClientOptions(
  fetcher: Fetcher,
  options?: WowClientDefaults,
): void {
  if (options === undefined) {
    fetcherDefaults.delete(fetcher);
    return;
  }
  if (options.spaceHeader !== undefined) {
    validateSpaceHeader(options.spaceHeader);
  }
  fetcherDefaults.set(
    fetcher,
    Object.freeze({
      ...(options.basePath === undefined ? {} : { basePath: options.basePath }),
      ...(options.defaultWaitMs === undefined
        ? {}
        : { defaultWaitMs: options.defaultWaitMs }),
      ...(options.spaceHeader === undefined
        ? {}
        : { spaceHeader: options.spaceHeader }),
    }),
  );
}

/**
 * Returns the default {@link WowClientOptions} resolved for `fetcher`, or for
 * `@ahoo-wang/fetcher`'s default fetcher when `fetcher` is omitted.
 *
 * When `fetcher` has no defaults registered directly on itself, lookup walks
 * its prototype chain (`Object.getPrototypeOf`) until a registered ancestor is
 * found, stopping before `Fetcher.prototype`, `Object.prototype`, or `null`.
 * This lets lightweight wrapper fetchers created via `Object.create(base)`
 * inherit `base`'s defaults dynamically unless shadowed by their own
 * {@link setWowClientOptions} entry.
 *
 * @param fetcher - The fetcher to inspect; the default fetcher when absent
 */
export function getWowClientOptions(
  fetcher: Fetcher = defaultFetcher,
): WowClientDefaults | undefined {
  let current: object | null = fetcher;
  while (
    current !== null &&
    current !== Fetcher.prototype &&
    current !== Object.prototype
  ) {
    const defaults = fetcherDefaults.get(current as Fetcher);
    if (defaults !== undefined) {
      return defaults;
    }
    current = Object.getPrototypeOf(current) as object | null;
  }
  return undefined;
}

/**
 * Sets the default {@link WowClientOptions} (`basePath`, `defaultWaitMs`,
 * `spaceHeader`) for clients that rely on `@ahoo-wang/fetcher`'s default
 * fetcher (constructed without `options.fetcher`), and any fetcher derived
 * from it via `Object.create`. Equivalent to calling
 * {@link setWowClientOptions} with the default fetcher.
 *
 * Explicit per-client options passed to a client constructor take precedence
 * field-by-field; separate {@link Fetcher} instances are unaffected. Pass
 * `undefined` to clear the defaults.
 *
 * @example
 * ```typescript
 * setDefaultWowClientOptions({ spaceHeader: 'CoSec-Space-Id' });
 * ```
 *
 * @param options - The default options, or `undefined` to clear them
 * @throws TypeError when `options.spaceHeader` is blank, contains whitespace,
 *   or names another header the client writes itself
 */
export function setDefaultWowClientOptions(options?: WowClientDefaults): void {
  setWowClientOptions(defaultFetcher, options);
}

/** Resolved client options after merging fetcher-scoped defaults (internal). */
export interface ResolvedClientOptions extends WowClientDefaults {
  readonly fetcher: Fetcher;
}

/**
 * Resolves `client` against any defaults attached to its fetcher (or an
 * ancestor in its prototype chain, or the default fetcher when
 * `client.fetcher` is omitted), with explicit per-client fields taking
 * precedence (internal).
 */
export function resolveClientOptions(
  client: WowClientOptions,
): ResolvedClientOptions {
  const fetcher = client.fetcher ?? defaultFetcher;
  const defaults = getWowClientOptions(fetcher);
  if (defaults === undefined) {
    return { ...client, fetcher };
  }
  return {
    fetcher,
    basePath: client.basePath ?? defaults.basePath,
    defaultWaitMs: client.defaultWaitMs ?? defaults.defaultWaitMs,
    spaceHeader: client.spaceHeader ?? defaults.spaceHeader,
  };
}

/**
 * The scope a caller allowed to act across scopes acts in: the `Wow-Scope`
 * header.
 *
 * - `tenantId`: the tenant to act in; the caller's own when absent. `'*'`, on
 *   a query route, reads every tenant.
 * - `ownerId` and `spaceId`: the scope to act in, as a whole. When both are
 *   absent, a node keeps the caller's own owner and space, so a target naming
 *   only a tenant acts there in them; a node of the release before reads a
 *   tenant alone as no owner and no space, so name the owner and space where
 *   such a node may answer. When either is given, it names the scope: a member
 *   it leaves out is none, and `null` names none outright. So
 *   `{ tenantId: 't2', ownerId: null, spaceId: null }` acts in `t2` with no
 *   owner and no space.
 *
 * A target naming exactly the caller's own tenant and scope is no target: the
 * service takes it as the caller's own request, which a caller not allowed to
 * act across scopes may send too. No id holds a control character or a line
 * or paragraph separator.
 */
export interface TargetScope {
  readonly tenantId?: string;
  readonly ownerId?: string | null;
  readonly spaceId?: string | null;
}

/**
 * An id as `Wow-Scope` writes it: a string when a string holds it (printable
 * ASCII), else an RFC 9651 Display String (#7700). One that holds a control
 * character (C0, DEL or C1) or a line or paragraph separator (U+2028, U+2029)
 * is no id a header names.
 */
function idOf(value: string): string {
  // eslint-disable-next-line no-control-regex -- the characters it refuses
  if (/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(value)) {
    throw new WowRequestError(
      'A Wow-Scope id holds no control character (C0, DEL or C1) and no line or paragraph separator (U+2028, U+2029).',
    );
  }
  return /^[\x20-\x7e]*$/.test(value)
    ? `"${value.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}"`
    : displayString(value);
}

/**
 * An id as an RFC 9651 Display String, `%"…"`: its UTF-8, `%`, `"` and every
 * byte outside printable ASCII written `%` and two lowercase hex digits.
 * UTF-16 that no UTF-8 encodes (an unpaired surrogate) is no id a header can
 * name.
 */
function displayString(value: string): string {
  if (
    /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(
      value,
    )
  ) {
    throw new WowRequestError(
      'A Wow-Scope id is well-formed UTF-16, which UTF-8 encodes.',
    );
  }
  let spelt = '%"';
  for (const byte of new TextEncoder().encode(value)) {
    spelt +=
      byte >= 0x20 && byte <= 0x7e && byte !== 0x25 && byte !== 0x22
        ? String.fromCharCode(byte)
        : `%${byte.toString(16).padStart(2, '0')}`;
  }
  return `${spelt}"`;
}

/** A member of the scope: an id ({@link idOf}), none as RFC 8941's false. */
function scopeMember(
  key: 'owner' | 'space',
  value: string | null | undefined,
): string | undefined {
  if (value === undefined) return undefined;
  return `${key}=${value === null ? '?0' : idOf(value)}`;
}

/**
 * A target scope as the `Wow-Scope` header spells it, an RFC 8941
 * dictionary: `tenant="t1", owner="u1", space="s1"`. A member that is `null`
 * is none, `?0` (`owner=?0, space=?0` for no owner and no space), and one
 * that is absent is left out. An id outside printable ASCII is an RFC 9651
 * Display String: `owner=%"%e5%bc%a0%e4%b8%89"` for `张三`. A tenant of `'*'`
 * is every tenant, the bare token `tenant=*`.
 *
 * @param scope - The scope; at least one of its members is set
 */
export function formatScope(scope: TargetScope): string {
  const members = [
    scope.tenantId === undefined
      ? undefined
      : `tenant=${scope.tenantId === '*' ? '*' : idOf(scope.tenantId)}`,
    scopeMember('owner', scope.ownerId),
    scopeMember('space', scope.spaceId),
  ].filter(member => member !== undefined);
  if (members.length === 0) {
    throw new WowRequestError('Wow-Scope names a tenant, an owner or a space.');
  }
  return members.join(', ');
}

/** What every request may carry beside its own parameters. */
export interface RequestOptions {
  /**
   * The scope to act in (`Wow-Scope`), for a caller allowed to: a tenant
   * alone keeps the caller's own owner and space, as {@link TargetScope}
   * says.
   */
  readonly scope?: TargetScope;
  /**
   * The space to act in, among the caller's own: sent in
   * {@link WowClientOptions.spaceHeader} (`Wow-Space` by default, or
   * `CoSec-Space-Id` for a CoSec host).
   */
  readonly space?: string;
  /**
   * More headers: the request facts the service records, say. A header the
   * client writes itself from a request's own fields (`Wow-Request-Id`,
   * `Wow-Wait`, `Wow-Wait-Timeout`, `Wow-Scope`, `Wow-Space`,
   * {@link WowClientOptions.spaceHeader}, `If-Match`, `If-None-Match`,
   * `Last-Event-ID`), in any case, is refused with a `TypeError` before
   * anything is sent: set the field instead, so that what is sent is what the
   * client reports (`requestIdOf`) and bounds.
   */
  readonly headers?: Readonly<Record<string, string>>;
  /** Cancels the request. */
  readonly signal?: AbortSignal;
  /**
   * Per-call attributes forwarded to the underlying `@ahoo-wang/fetcher`
   * exchange (`exchange.attributes`), for interceptors such as error-toast
   * suppression or tracing metadata.
   */
  readonly attributes?:
    Readonly<Record<string, unknown>> | ReadonlyMap<string, unknown>;
  /**
   * Reads each number of the answer that a `number` does not hold, an integer
   * past ±(2^53 − 1) or a decimal a double would change, as its digits, a
   * string, wherever it stands. Without it only the fields the client knows
   * to be such numbers are read so, and any other is rounded. The problem of
   * a refused request is read alike with it and without. For a reader
   * that has no types of the answer, such as an assistant's tool: a generated
   * type may say `number` where this answers a string.
   */
  readonly wideNumbersAsText?: boolean;
}

/**
 * The exact numbers ({@link TextNumbers}) of one call: of the body it writes
 * and of the JSON it reads back.
 */
export interface CallNumbers {
  readonly body?: TextNumbers;
  readonly answer?: TextNumbers;
}

/** One request of a client. */
export interface Call {
  readonly method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  readonly path: string;
  readonly query?: Readonly<Record<string, string | number | undefined>>;
  readonly headers?: Readonly<Record<string, string | undefined>>;
  readonly body?: unknown;
  /**
   * Its exact numbers, required of every call: a call with none says so
   * (`{}`), so no way of reading or writing JSON leaves them out.
   */
  readonly numbers: CallNumbers;
  readonly options?: RequestOptions;
  /** Answers a 304 rather than rejecting with it. */
  readonly notModified?: boolean;
  /**
   * The controller the request is sent with, in place of a signal: fetcher 5
   * applies its `timeout` only when no `signal` is given (and aborts this
   * controller on timeout), while fetcher 8 combines its own timeout signal
   * without mutating it (internal; a command's bound and Manifest read).
   */
  readonly abortController?: AbortController;
}

function queryString(
  query: Readonly<Record<string, string | number | undefined>> | undefined,
): string {
  if (!query) return '';
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(query)) {
    if (value !== undefined) params.append(name, String(value));
  }
  const text = params.toString();
  return text ? `?${text}` : '';
}

/**
 * The headers the client writes from a request's own fields, lower-cased,
 * with the field that sets each (internal).
 */
const OWN_HEADERS: ReadonlyMap<string, string> = new Map([
  [WowHeaders.REQUEST_ID.toLowerCase(), 'requestId'],
  [WowHeaders.WAIT.toLowerCase(), 'wait'],
  [WowHeaders.WAIT_TIMEOUT.toLowerCase(), 'timeout, or its plan within()'],
  [WowHeaders.SCOPE.toLowerCase(), "scope, or a command's targetScope"],
  [WowHeaders.SPACE.toLowerCase(), 'space'],
  [WowHeaders.IF_MATCH.toLowerCase(), 'expectedVersion'],
  [
    WowHeaders.IF_NONE_MATCH.toLowerCase(),
    'ifNoneMatch, or the version describe() holds',
  ],
  [WowHeaders.LAST_EVENT_ID.toLowerCase(), 'resume.lastEventId'],
]);

/**
 * Validates a configured own-space header name, refusing a blank name, one
 * with whitespace, or another header the client writes itself (internal).
 */
function validateSpaceHeader(header: string): string {
  if (header.trim() === '' || /\s/.test(header)) {
    throw new WowRequestError(
      `WowClientOptions.spaceHeader [${header}] must be a non-empty header name without whitespace.`,
    );
  }
  const lower = header.toLowerCase();
  if (lower !== WowHeaders.SPACE.toLowerCase() && OWN_HEADERS.has(lower)) {
    throw new WowRequestError(
      `WowClientOptions.spaceHeader [${header}] cannot name another header the client writes itself.`,
    );
  }
  return header;
}

/**
 * Resolves the client's own-space header ({@link WowClientOptions.spaceHeader},
 * `Wow-Space` by default) and refuses a blank name, one with whitespace, or
 * another header the client writes itself (internal).
 */
function resolveSpaceHeader(client: WowClientOptions): string {
  const header = client.spaceHeader;
  return header === undefined ? WowHeaders.SPACE : validateSpaceHeader(header);
}

/**
 * Refuses `headers` that name a header the client writes itself
 * ({@link OWN_HEADERS} and the configured `spaceHeader`): spread over the
 * client's own, it would replace the request id or the wait the client reports
 * and bounds.
 *
 * @throws TypeError naming the header and the field that sets it
 */
function checkHeaders(
  headers: Readonly<Record<string, string>> | undefined,
  spaceHeader: string,
): void {
  const spaceLower = spaceHeader.toLowerCase();
  for (const name of Object.keys(headers ?? {})) {
    const lower = name.toLowerCase();
    const field = lower === spaceLower ? 'space' : OWN_HEADERS.get(lower);
    if (field !== undefined) {
      throw new WowRequestError(
        `The header ${name} is the client's own: set the request's ${field} instead of passing it in headers.`,
      );
    }
  }
}

/** An HTTP field name: an RFC 9110 token. */
const FIELD_NAME = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/;

/**
 * Refuses, before anything is sent, a header `fetch` would refuse to send
 * (#9883): a name that is no token, or a value holding a control
 * character other than a tab, or a code point above U+00FF. `fetch` throws on these before the request
 * leaves, which a sender would otherwise take for a transport failure after
 * sending, an outcome unknown and worth retrying, when every retry fails
 * alike. Scope ids outside ASCII are sent spelt (`formatScope`); a space,
 * a request id or a caller's header is sent as given, so it must be a value
 * a header can hold.
 */
function checkHeaderValues(headers: Readonly<Record<string, string>>): void {
  for (const [name, value] of Object.entries(headers)) {
    if (!FIELD_NAME.test(name)) {
      throw new WowRequestError(
        `The header name ${JSON.stringify(name)} is not a token a request can carry: nothing was sent.`,
      );
    }
    // RFC 9110's field-value: HTAB, visible ASCII, SP and obs-text.
    if (/[^\t\x20-\x7e\x80-\xff]/u.test(value)) {
      throw new WowRequestError(
        `The header ${name} holds a control character or a character beyond Latin-1, which a request cannot carry: nothing was sent.`,
      );
    }
  }
}

const UNWRITABLE_BODY =
  'The request body cannot be written as JSON (a bigint, or an object that holds itself): nothing was sent.';

/**
 * Refuses, before anything is sent, a body JSON cannot write (a `bigint`
 * no text number marks, a cycle): the fetcher would throw on it after the
 * call left the client's hands, which reads as an unknown outcome.
 */
function checkBodyWrites(body: unknown): void {
  try {
    JSON.stringify(body);
  } catch {
    throw new WowRequestError(UNWRITABLE_BODY);
  }
}

/**
 * Writes an exact-number body as JSON before sending, wrapping any
 * serialization failure other than `WowRequestError` as {@link WowRequestError}
 * so the caller knows nothing was sent (#10573).
 */
function writeExactBody(body: unknown, marks: TextNumbers | undefined): string {
  try {
    return stringifyJson(body, marks);
  } catch (error) {
    if (error instanceof WowRequestError) throw error;
    throw new WowRequestError(UNWRITABLE_BODY);
  }
}

/** A validated request ready to hand to its fetcher (internal). */
export interface PreparedCall {
  readonly fetcher: Fetcher;
  readonly url: string;
  readonly init: {
    readonly method: Call['method'];
    readonly headers: Record<string, string>;
    readonly body?: string | object;
    readonly signal?: AbortSignal;
    readonly abortController?: AbortController;
  };
  readonly fetchOptions?: {
    readonly attributes: Record<string, unknown> | Map<string, unknown>;
  };
  readonly answerNumbers: TextNumbers | undefined;
  readonly wideNumbersAsText: boolean;
  readonly notModified: boolean;
}

/**
 * `basePath` without its trailing `/` (internal): every path starts with its
 * own `/`, so the two join with one, and a base path of `/` never makes a URL
 * start with `//`, which a fetcher takes for another host.
 */
function basePathOf(basePath: string | undefined): string {
  return basePath === undefined ? '' : basePath.replace(/\/+$/, '');
}

/** The URL of `path` with `query` under `basePath`, before the fetcher's own base URL. */
function targetOf(
  basePath: string | undefined,
  path: string,
  query: Call['query'],
): string {
  return `${basePathOf(basePath)}${path}${queryString(query)}`;
}

/**
 * The URL a call of `client` to `path` with `query` is sent to, before the
 * fetcher's own base URL (internal): what a confirmation shows of a request
 * it is about to send.
 *
 * @param client - The client's options
 * @param path - The route's path, its variables filled
 * @param query - Its query parameters
 */
export function requestTarget(
  client: WowClientOptions,
  path: string,
  query?: Call['query'],
): string {
  return targetOf(resolveClientOptions(client).basePath, path, query);
}

/**
 * Validates `call`'s options and headers and builds its URL, headers and body
 * without invoking the fetcher (internal). Any error thrown here happened
 * before anything was sent.
 */
export function prepareCall(
  client: WowClientOptions,
  call: Call,
): PreparedCall {
  const resolved = resolveClientOptions(client);
  const options = call.options ?? {};
  const spaceHeader = resolveSpaceHeader(resolved);
  checkHeaders(options.headers, spaceHeader);
  const headers: Record<string, string> = {};
  for (const [name, value] of Object.entries({
    ...call.headers,
    ...(options.scope === undefined
      ? {}
      : { [WowHeaders.SCOPE]: formatScope(options.scope) }),
    ...(options.space === undefined ? {} : { [spaceHeader]: options.space }),
    ...options.headers,
  })) {
    if (value !== undefined) headers[name] = value;
  }
  checkHeaderValues(headers);
  // A body with exact numbers goes as its own JSON text, those numbers unquoted.
  const exact = call.body !== undefined && !marksNothing(call.numbers.body);
  // Every body says it is JSON, whatever the fetcher adds: a service answers
  // one with no Content-Type 415, as it answers one of another type. So does
  // every POST without a body: a service answers a body-less POST of a command
  // or a service route with no Content-Type 415 too, since a browser sends one
  // cross-site without a preflight. A DELETE without a body goes untyped.
  if (call.body !== undefined || call.method === 'POST') {
    headers['Content-Type'] = 'application/json';
  }
  if (call.body !== undefined && !exact) checkBodyWrites(call.body);
  const url = targetOf(resolved.basePath, call.path, call.query);
  const body =
    call.body === undefined
      ? undefined
      : exact
        ? writeExactBody(call.body, call.numbers.body)
        : (call.body as object);
  const fetchOptions =
    options.attributes === undefined
      ? undefined
      : {
          attributes:
            options.attributes instanceof Map
              ? new Map(options.attributes)
              : { ...options.attributes },
        };
  return {
    fetcher: resolved.fetcher,
    url,
    init: {
      method: call.method,
      headers,
      ...(body === undefined ? {} : { body }),
      ...(options.signal === undefined ? {} : { signal: options.signal }),
      ...(call.abortController === undefined
        ? {}
        : { abortController: call.abortController }),
    },
    ...(fetchOptions === undefined ? {} : { fetchOptions }),
    answerNumbers: call.numbers.answer,
    wideNumbersAsText: options.wideNumbersAsText === true,
    notModified: call.notModified === true,
  };
}

/**
 * Sends a {@link PreparedCall} through its fetcher and answers its response;
 * a response that is not 2xx rejects with a {@link WowProblemError}, and any
 * other failure is redacted so fetcher exchanges never leak through thrown
 * errors (internal).
 */
export async function executeCall(prepared: PreparedCall): Promise<Answer> {
  let response: Response;
  try {
    response =
      prepared.fetchOptions === undefined
        ? await prepared.fetcher.fetch(prepared.url, prepared.init)
        : await prepared.fetcher.fetch(
            prepared.url,
            prepared.init,
            prepared.fetchOptions,
          );
  } catch (error) {
    const errorResponse = (error as { exchange?: { response?: Response } })
      ?.exchange?.response;
    if (prepared.notModified && errorResponse?.status === 304) {
      return new Answer(errorResponse, undefined);
    }
    throw (await toWowProblemError(error)) ?? sanitizeCause(error);
  }
  if (response.ok) {
    return new Answer(
      response,
      prepared.answerNumbers,
      prepared.wideNumbersAsText,
    );
  }
  if (prepared.notModified && response.status === 304) {
    return new Answer(response, undefined);
  }
  throw await responseToWowProblemError(response);
}

/**
 * Sends one request through the client's fetcher and answers its response;
 * a response that is not 2xx rejects with a {@link WowProblemError}.
 *
 * @param client - The client's options
 * @param call - The request
 */
export async function send(
  client: WowClientOptions,
  call: Call,
): Promise<Answer> {
  return executeCall(prepareCall(client, call));
}

/**
 * `value` as one segment of a path, percent-encoded (internal). An empty
 * value, `.` and `..` are refused before anything is sent: the URL a request
 * goes to resolves a dot segment away (`%2e` too), so the request would reach
 * another route than the one it names, and an empty one leaves its segment
 * empty, a route no service has.
 *
 * @param value - The path variable's value
 * @param what - What names it in the error, such as `The aggregate id`
 * @throws TypeError for an empty value, `.`, `..` or text that is not
 *   well-formed (a lone surrogate)
 */
export function pathSegment(value: string, what: string): string {
  if (value === '' || value === '.' || value === '..') {
    throw new WowRequestError(
      `${what} [${value}] cannot be sent in a path: it is empty or a relative segment, which the URL resolves away.`,
    );
  }
  try {
    return encodeURIComponent(value);
  } catch {
    throw new WowRequestError(
      `${what} cannot be sent in a path: it is not well-formed text (it holds a lone surrogate).`,
    );
  }
}

/**
 * The path of an aggregate type's routes, `/{context}/{aggregate}`, each name
 * one segment, percent-encoded (internal): a name is the type's, never a
 * path, so a `/`, `?` or `#` in it stays inside its segment, and the request
 * never reaches another route or another origin.
 *
 * @param type - The aggregate type
 * @throws TypeError when the context or the name is empty, `.` or `..`
 */
export function typePath(type: {
  readonly context: string;
  readonly name: string;
}): string {
  return `/${pathSegment(type.context, 'The context')}/${pathSegment(type.name, 'The aggregate name')}`;
}

/**
 * A new request id (`Wow-Request-Id`): a UUIDv7 (RFC 9562), the Unix
 * milliseconds it was made in, then random bits. The client generates one
 * for a command or service route call sent without; generate it first to
 * retry with it however the request fails.
 *
 * The time comes first so that ids sort by when they were made, as the
 * Kotlin client's do: the service keeps a unique index on the request id,
 * and ids that arrive in order insert at its end rather than at a random
 * page. Ids made within one millisecond share its prefix and order among
 * themselves at random, which keeps them on the same page without a counter
 * shared across calls.
 *
 * The random bits come from `crypto.getRandomValues`, which a page served
 * over plain HTTP has too (it lacks only `randomUUID`), else from
 * `Math.random`.
 */
export function newRequestId(): string {
  const bytes = new Uint8Array(16);
  const crypto = globalThis.crypto;
  if (typeof crypto?.getRandomValues === 'function') {
    crypto.getRandomValues(bytes);
  } else {
    for (let index = 0; index < bytes.length; index++) {
      bytes[index] = Math.floor(Math.random() * 256);
    }
  }
  // The 48-bit timestamp, big-endian, in the first six bytes.
  let time = Date.now();
  for (let index = 5; index >= 0; index--) {
    bytes[index] = time % 256;
    time = Math.floor(time / 256);
  }
  bytes[6] = (bytes[6] & 0x0f) | 0x70;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0'));
  return [
    hex.slice(0, 4),
    hex.slice(4, 6),
    hex.slice(6, 8),
    hex.slice(8, 10),
    hex.slice(10, 16),
  ]
    .map(group => group.join(''))
    .join('-');
}

/** Sends with the request id `requestId`, which a failure carries (internal). */
export async function withRequestId<T>(
  requestId: string,
  sending: () => Promise<T>,
): Promise<T> {
  try {
    return await sending();
  } catch (error) {
    rememberRequestId(error, requestId);
    throw error;
  }
}

/** The entity tag of a response without its quotes or weak marker. */
export function entityTag(response: Response): string | undefined {
  const tag = response.headers.get(WowHeaders.ETAG);
  return tag === null ? undefined : tag.replace(/^W\//, '').replace(/"/g, '');
}
