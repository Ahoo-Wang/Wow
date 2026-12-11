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

import type { Positioned } from '@ahoo-wang/wow-client';

/**
 * The least time between two publishes while a stream is read: about one
 * frame, so the rows keep up with the screen while a long stream costs a
 * bounded number of renders.
 */
export const PUBLISH_INTERVAL_MS = 16;

/**
 * Reads a stream of rows to its end and resolves to every record, in order.
 *
 * While it reads, it hands the records received so far, and the position of
 * the last row that had one, to `publish`: the first
 * rows on the next macrotask, then at most once every
 * {@link PUBLISH_INTERVAL_MS}. Publishing by time, not by network chunk,
 * bounds how often a long stream renders and copies its rows: one render per
 * interval however many chunks arrive in it, and each `publish` still gets a
 * new array. It publishes the last rows before it
 * resolves or rejects, so the rows before a failure stay visible.
 *
 * `signal` aborting cancels the stream — a fake or already-buffered body
 * does not end with the request — and stops every later `publish`: a newer
 * query or an unmount has taken over, and its rows must not be overwritten.
 * The reader is always released, so the stream never stays locked.
 *
 * `reading` receives, as the read starts, the publish of the rows received
 * and not yet published: a reader that stops the stream on purpose, an
 * `abort()`, calls it before it aborts `signal`, so no row it had read is
 * lost.
 *
 * Internal: not exported from the package.
 */
/**
 * Monotonic milliseconds for pacing stream publishes, immune to wall-clock
 * steps; falls back to `Date.now()` where `performance.now` is absent (#8438).
 */
function nowMs(): number {
  return typeof globalThis.performance?.now === 'function'
    ? globalThis.performance.now()
    : Date.now();
}

export async function readStreamRows<R>(
  stream: ReadableStream<Positioned<R>>,
  signal: AbortSignal,
  publish: (rows: R[], position: string | undefined) => void,
  reading: (flush: () => void) => void,
): Promise<R[]> {
  const reader = stream.getReader();
  const rows: R[] = [];
  let position: string | undefined;
  let published = 0;
  let publishedAt = -Infinity;
  let timer: ReturnType<typeof setTimeout> | undefined;
  const flush = () => {
    if (timer !== undefined) clearTimeout(timer);
    timer = undefined;
    if (signal.aborted || published === rows.length) return;
    published = rows.length;
    publishedAt = nowMs();
    publish(rows.slice(), position);
  };
  const schedule = () => {
    if (timer !== undefined) return;
    const wait = Math.min(
      PUBLISH_INTERVAL_MS,
      Math.max(0, publishedAt + PUBLISH_INTERVAL_MS - nowMs()),
    );
    timer = setTimeout(flush, wait);
  };
  const cancel = () => {
    reader.cancel(signal.reason).catch(() => {
      // The stream had already failed; that failure is the one reported.
    });
  };
  if (signal.aborted) {
    cancel();
  } else {
    signal.addEventListener('abort', cancel, { once: true });
    reading(flush);
  }
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      rows.push(value.row);
      if (value.position !== undefined) position = value.position;
      schedule();
    }
    flush();
    return rows;
  } catch (error) {
    flush();
    throw error;
  } finally {
    if (timer !== undefined) clearTimeout(timer);
    signal.removeEventListener('abort', cancel);
    reader.releaseLock();
  }
}
