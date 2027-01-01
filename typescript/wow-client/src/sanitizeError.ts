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

/**
 * Redacts fetcher and transport context (`exchange`, `request`, `response`,
 * `headers`, `attributes`, `fetcher`, `config`) from errors before they are
 * kept as an error's `cause` or rethrown, without mutating the original error
 * (#8458).
 *
 * @packageDocumentation
 */

import { WowRequestError } from './requestError.js';

/**
 * Properties on a fetcher or transport error that can carry request headers
 * (`Authorization`, `Cookie`, `Proxy-Authorization`, `CoSec-Identity`),
 * interceptor `attributes` (access and refresh tokens), or request bodies.
 */
const SENSITIVE_KEYS = [
  'exchange',
  'request',
  'response',
  'headers',
  'attributes',
  'fetcher',
  'config',
] as const;

function isSensitiveObject(value: object): boolean {
  if (
    value instanceof Map ||
    (typeof Headers !== 'undefined' && value instanceof Headers)
  ) {
    return true;
  }
  for (const key of SENSITIVE_KEYS) {
    if (key in value) return true;
  }
  return false;
}

function statusOf(record: Record<string, unknown>): number | undefined {
  if (typeof record.status === 'number') return record.status;
  const response = (
    record.exchange as { response?: { status?: unknown } } | undefined
  )?.response;
  if (typeof response?.status === 'number') return response.status;
  const direct = (record.response as { status?: unknown } | undefined)?.status;
  return typeof direct === 'number' ? direct : undefined;
}

/** Whether `value` carries a response, its own or its exchange's: a request was sent then. */
function hasResponse(value: unknown): boolean {
  const record = value as {
    response?: unknown;
    exchange?: { response?: unknown };
  } | null;
  return (
    record?.response !== undefined || record?.exchange?.response !== undefined
  );
}

/**
 * Returns a redacted copy of `error` that omits fetcher and transport objects
 * (`exchange`, `request`, `response`, `headers`, `attributes`, `fetcher`,
 * `config`) across the `cause` and `errors` chains, preserving `name`,
 * `message`, `stack`, and primitive `status` or `code` for debugging, without
 * mutating `error` in place. The copy of a {@link WowRequestError} is one too.
 *
 * An error that carries none of those properties anywhere in its chain is
 * returned as-is.
 */
export function sanitizeCause(error: unknown): unknown {
  return sanitize(error, new WeakSet<object>());
}

/**
 * The {@link WowRequestError} a request was refused with before it was sent
 * (internal), redacted: one an interceptor of the fetcher threw, as the
 * fetcher passes it on, itself or as its own error's `cause`. None once a
 * response began, which either of the two may carry, for the request was sent
 * then; nor for the reason `signal` was aborted with, which says nothing of it.
 *
 * @param error - What the fetcher rejected with
 * @param signal - The signal the request was sent with
 */
export function unsentRefusal(
  error: unknown,
  signal: AbortSignal | undefined,
): unknown {
  const thrown =
    error instanceof WowRequestError
      ? error
      : (error as { cause?: unknown } | null)?.cause;
  if (hasResponse(error) || hasResponse(thrown)) return undefined;
  return thrown instanceof WowRequestError && thrown !== signal?.reason
    ? sanitizeCause(thrown)
    : undefined;
}

/**
 * `error` of a request that may have been sent, redacted (internal): never
 * itself a {@link WowRequestError}, which says that nothing was.
 */
export function sentFailure(error: unknown): unknown {
  const failure = sanitizeCause(error);
  return failure instanceof WowRequestError
    ? Object.assign(new Error(failure.message), { cause: failure })
    : failure;
}

function sanitize(value: unknown, active: WeakSet<object>): unknown {
  if (typeof value !== 'object' || value === null) return value;
  if (active.has(value)) return undefined;
  active.add(value);
  try {
    const record = value as Record<string, unknown>;
    const sensitive = isSensitiveObject(value);
    const hasCause = 'cause' in value && record.cause !== undefined;
    const rawCause = hasCause ? record.cause : undefined;
    const cleanCause = hasCause ? sanitize(rawCause, active) : undefined;
    const rawErrors = Array.isArray(record.errors) ? record.errors : undefined;
    const cleanErrors = rawErrors?.map(item => sanitize(item, active));
    const errorsChanged =
      rawErrors !== undefined &&
      cleanErrors!.some((item, index) => item !== rawErrors[index]);
    if (!sensitive && cleanCause === rawCause && !errorsChanged) {
      return value;
    }
    const name =
      typeof record.name === 'string' && record.name !== ''
        ? record.name
        : 'Error';
    const message =
      typeof record.message === 'string' ? record.message : 'Request failed';
    const redacted: Error =
      value instanceof WowRequestError
        ? new WowRequestError(message)
        : new Error(message);
    redacted.name = name;
    if (typeof record.stack === 'string') {
      redacted.stack = record.stack;
    }
    const status = statusOf(record);
    const code =
      typeof record.code === 'string' || typeof record.code === 'number'
        ? record.code
        : undefined;
    const extra: Record<string, unknown> = {};
    if (status !== undefined) extra.status = status;
    if (code !== undefined) extra.code = code;
    if (cleanCause !== undefined) extra.cause = cleanCause;
    if (cleanErrors !== undefined) extra.errors = cleanErrors;
    return Object.assign(redacted, extra);
  } finally {
    active.delete(value);
  }
}
