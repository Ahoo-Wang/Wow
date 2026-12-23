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
  AGGREGATION_LIMITS,
  type AggregationQuery,
} from '@ahoo-wang/wow-client/dsl';

/** What a refused query breaks, as the service names it (`QueryViolation`). */
interface Violation {
  readonly path: string;
  readonly code: string;
  readonly message: string;
}

/**
 * A query the source refuses, shaped as the `WowProblemError` a query
 * client rejects with (its `problem`, `status`, `code` and `violations`),
 * which the engine reads by its shape: the engine speaks Wow's query
 * language alone and imports none of its clients.
 */
class QueryRefusal extends Error {
  override readonly name = 'QueryRefusal';
  readonly status = 400;
  readonly retry = 'none';
  readonly violations: readonly Violation[];
  readonly problem: Readonly<Record<string, unknown>>;

  constructor(
    readonly code: string,
    title: string,
    violation: Violation,
  ) {
    super(`[${code}] ${violation.message}`);
    this.violations = [violation];
    this.problem = {
      type: `urn:wow:error:${code}`,
      title,
      status: 400,
      code,
      detail: violation.message,
      retry: 'none',
      violations: this.violations,
    };
  }
}

/** A cursor the service did not issue (`QueryViolation.InvalidCursor`). */
export const invalidCursor = (): Error =>
  new QueryRefusal('wow.query.invalid', 'Invalid query', {
    path: 'cursor',
    code: 'invalid-cursor',
    message: 'Invalid cursor.',
  });

/**
 * The sorted groups `rows` a query is answered with. One that names both a
 * sort and a limit asks for a top N, and is cut to it; any other with more
 * groups than its limit, Wow's default when it names none, is refused as the
 * service refuses it (`QueryViolation.TooManyGroups`).
 */
export function withinLimit<T>(rows: T[], query: AggregationQuery): T[] {
  const limit = query.limit ?? AGGREGATION_LIMITS.DEFAULT_LIMIT;
  const topN = query.limit !== undefined && (query.sort ?? []).length > 0;
  if (topN || rows.length <= limit) return rows.slice(0, limit);
  throw new QueryRefusal('wow.query.too-many-groups', 'Too many groups', {
    path: 'limit',
    code: 'too-many-groups',
    message: `Aggregation has more than [${limit}] groups: name a sort and a limit for a top-N, or raise the limit.`,
  });
}
