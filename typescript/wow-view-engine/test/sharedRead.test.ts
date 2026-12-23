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
 * A read several callers share is nobody's alone: one that gives up leaves the
 * others waiting, and the read stops only when the last has gone.
 */

import { describe, expect, it, vi } from 'vitest';
import { listDatasetsCached, localSource } from '../src/index.js';

const gone = new Error('gone');

/** A read answered by hand, and the signals it was started with. */
function heldRead<T>() {
  const signals: AbortSignal[] = [];
  const answers: ((value: T) => void)[] = [];
  const read = (signal: AbortSignal) => {
    signals.push(signal);
    return new Promise<T>((resolve, reject) => {
      answers.push(resolve);
      signal.addEventListener('abort', () => reject(signal.reason as Error));
    });
  };
  return { signals, answers, read };
}

const READS = [
  [
    'the dataset directory',
    () => {
      const held = heldRead<Response>();
      const fetcher = {
        fetch: vi.fn((_url: string, init: { signal: AbortSignal }) =>
          held.read(init.signal),
        ),
      };
      return {
        signals: held.signals,
        answer: (at: number) =>
          held.answers[at]!(
            new Response(JSON.stringify({ datasets: [] }), {
              headers: { 'content-type': 'application/json' },
            }),
          ),
        ask: (signal?: AbortSignal) =>
          listDatasetsCached(fetcher as never, signal ? { signal } : {}).then(
            ({ datasets }) => datasets.length,
          ),
      };
    },
  ],
  [
    'the rows of a local source',
    () => {
      const held = heldRead<readonly object[]>();
      const source = localSource(
        options => held.read(options!.signal!) as Promise<never[]>,
      );
      return {
        signals: held.signals,
        answer: (at: number) => held.answers[at]!([]),
        ask: (signal?: AbortSignal) =>
          source
            .paged({} as never, signal ? { signal } : undefined)
            .then(page => page.list.length),
      };
    },
  ],
] as const;

describe.each(READS)('%s, read for several', (_what, made) => {
  it('is answered to the others when the first gives up', async () => {
    const { ask, answer, signals } = made();
    const first = new AbortController();
    const left = ask(first.signal);
    const stayed = ask();
    await vi.waitFor(() => expect(signals).toHaveLength(1));
    first.abort(gone);
    await expect(left).rejects.toBe(gone);
    expect(signals[0]!.aborted).toBe(false);
    answer(0);
    await expect(stayed).resolves.toBe(0);
    expect(signals).toHaveLength(1);
  });

  it('stops with its last caller, and is read again for the next', async () => {
    const { ask, answer, signals } = made();
    const callers = [new AbortController(), new AbortController()];
    const left = callers.map(caller => ask(caller.signal));
    await vi.waitFor(() => expect(signals).toHaveLength(1));
    const outcomes = Promise.allSettled(left);
    callers.forEach(caller => caller.abort(gone));
    // Asked in the same turn as the last one left: not handed the doomed read.
    const next = ask();
    expect((await outcomes).every(each => each.status === 'rejected')).toBe(
      true,
    );
    expect(signals[0]!.aborted).toBe(true);
    await vi.waitFor(() => expect(signals).toHaveLength(2));
    answer(1);
    await expect(next).resolves.toBe(0);
  });
});
