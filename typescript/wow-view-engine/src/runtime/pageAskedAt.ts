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

import type { RecordProjection } from '../record/index.js';

/**
 * The clock moment each record projection's page was compiled at: later
 * summary-only refreshes (`executeSummaries`) resolve relative dates against
 * that same moment so crossing midnight keeps summaries aligned with the rows
 * already on screen.
 */
const pageAskedAt = new WeakMap<RecordProjection, number>();

/** Remembers the clock moment `view`'s page query was compiled at, by value. */
export function rememberPageAskedAt(view: RecordProjection, now: Date): void {
  pageAskedAt.set(view, now.getTime());
}

/** Reads an independent Date for `view`'s pinned moment, or `undefined`. */
export function pageAskedAtOf(view: RecordProjection): Date | undefined {
  const ms = pageAskedAt.get(view);
  return ms === undefined ? undefined : new Date(ms);
}

/** Carries a record projection's pinned moment across a drawn-only redraw. */
export function carryPageAskedAt(
  from: RecordProjection,
  to: RecordProjection,
): RecordProjection {
  const ms = pageAskedAt.get(from);
  if (ms !== undefined) pageAskedAt.set(to, ms);
  return to;
}
