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

// A copy of the ops console's read of several answers (see #9160): each app
// keeps its own, as an app a reader copies shows the whole of what it does.

/**
 * One answer of a read made of several: its rows, in the read's order, and
 * where the next answer starts (`undefined` when this one is the last).
 */
export interface PageAnswer<T, K> {
  rows: readonly T[];
  next: K | undefined;
}

/** What a read of several answers holds: its rows, and whether it stopped before the end. */
export interface PagesRead<T> {
  rows: T[];
  /** The read stopped at its bound, or at an answer that named more and held none, before the last row. */
  cut: boolean;
}

/**
 * Reads every answer of `page`, each starting where the one before said the
 * next starts, until one is the last, at most `bound` requests. A request
 * that fails fails the read as a whole, so no part of a list is taken for the
 * list; `signal` stops the requests not yet sent. A read that reaches its
 * bound, or an answer that names more and holds no row to start past, is
 * `cut`: its rows are the first ones in the read's order.
 */
export async function readPages<T, K>(
  page: (after: K | undefined, signal?: AbortSignal) => Promise<PageAnswer<T, K>>,
  bound: number,
  signal?: AbortSignal,
): Promise<PagesRead<T>> {
  const rows: T[] = [];
  let after: K | undefined;
  for (let request = 0; request < bound; request += 1) {
    signal?.throwIfAborted();
    const answer = await page(after, signal);
    rows.push(...answer.rows);
    if (answer.next === undefined) return { rows, cut: false };
    if (answer.rows.length === 0) return { rows, cut: true };
    after = answer.next;
  }
  return { rows, cut: true };
}
