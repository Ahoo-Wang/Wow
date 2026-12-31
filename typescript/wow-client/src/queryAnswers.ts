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
  FrameworkErrorCodes,
  PROBLEM_TYPE_PREFIX,
  WowProblemError,
} from './problem.js';
import { sanitizeCause } from './sanitizeError.js';
import { describeObjectShape, type ShapeField } from './streams.js';

const BAD_GATEWAY = 502;

const isBoolean = (value: unknown): boolean => typeof value === 'boolean';
const isString = (value: unknown): boolean => typeof value === 'string';
const isFiniteNumber = (value: unknown): boolean =>
  typeof value === 'number' && Number.isFinite(value);

export const LIST_RESULT_FIELDS: readonly ShapeField[] = [
  ['list', 'array', Array.isArray],
  ['limited', 'boolean', isBoolean],
];

export const PAGED_LIST_FIELDS: readonly ShapeField[] = [
  ['list', 'array', Array.isArray],
  ['total', 'number or null', value => value === null || isFiniteNumber(value)],
  [
    'exact',
    'boolean or null',
    value => value === null || isBoolean(value),
    true,
  ],
];

export const CURSOR_PAGE_FIELDS: readonly ShapeField[] = [
  ['list', 'array', Array.isArray],
  ['nextCursor', 'string or null', value => value === null || isString(value)],
];

export const SINGLE_RECORD_FIELDS: readonly ShapeField[] = [];

export const COUNT_RESULT_FIELDS: readonly ShapeField[] = [
  ['count', 'number', isFiniteNumber],
  ['exact', 'boolean', isBoolean],
];

export const AGGREGATION_RESULT_FIELDS: readonly ShapeField[] = [
  ['rows', 'array', Array.isArray],
];

export const DESCRIPTOR_FIELDS: readonly ShapeField[] = [
  ['model', 'string', isString],
];

/**
 * Whether `error` is a 404 that answers "no match": a query that found no
 * record, or an aggregate that does not exist. A 404 of another code, or of
 * none (a route that does not exist), is a mistake the caller must hear of.
 */
export function isNoMatch(error: unknown): boolean {
  return (
    error instanceof WowProblemError &&
    error.status === 404 &&
    (error.code === FrameworkErrorCodes.QUERY_NOT_FOUND ||
      error.code === FrameworkErrorCodes.AGGREGATE_NOT_FOUND)
  );
}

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

/** `answer`'s JSON, checked to have `fields` (internal). */
export async function readQueryJson<T>(
  answer: Answer,
  operation: string,
  fields: readonly ShapeField[],
): Promise<T> {
  const data = await answer.json<unknown>().catch((error: unknown) => {
    // A connection lost past the head, or an abort, is told as it came.
    if (!(error instanceof SyntaxError)) throw sanitizeCause(error);
    throw invalidQueryAnswer(operation, 'body is not valid JSON.', error);
  });
  const issue = describeObjectShape(data, fields);
  if (issue !== undefined) {
    throw invalidQueryAnswer(operation, issue);
  }
  return data as T;
}
