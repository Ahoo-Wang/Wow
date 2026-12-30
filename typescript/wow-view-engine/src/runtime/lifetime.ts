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
 * How long an answer is still wanted: a read, a probe or an export is asked
 * for the caller of the moment, and what comes back for one who is gone is
 * nobody's.
 *
 * It imports nothing, so any layer may stand on it.
 */

/**
 * The span one caller's work belongs to. `renew` ends it and starts the next
 * at once: what was asked under the old `signal` is aborted, and what is asked
 * from then on runs under a new one. It is never latched: an engine told to
 * forget its caller, or disposed and used again (React StrictMode), goes on.
 */
export class Lifetime {
  private current = new AbortController();

  /** The span in force now: taken before the first wait, and held through it. */
  get signal(): AbortSignal {
    return this.current.signal;
  }

  /** Ends the span in force for `reason`, the next one already begun. */
  renew(reason: unknown): void {
    const ended = this.current;
    this.current = new AbortController();
    ended.abort(reason);
  }
}

/**
 * `promise`, left by whoever's `signal` aborts: the work goes on for the
 * others waiting on it.
 */
export function waitedBy<T>(
  promise: Promise<T>,
  signal?: AbortSignal,
): Promise<T> {
  if (!signal) return promise;
  return new Promise<T>((resolve, reject) => {
    const leave = () => reject(signal.reason as Error);
    if (signal.aborted) {
      // Left before it was waited for: its failure is nobody's here.
      promise.catch(() => {});
      leave();
      return;
    }
    signal.addEventListener('abort', leave, { once: true });
    promise.then(resolve, reject).finally(() => {
      signal.removeEventListener('abort', leave);
    });
  });
}

/**
 * `read`, for a command that is its caller's alone: `stillCalling`
 * (`WriteLedger.begin`) is asked as soon as it settles, whichever way. A
 * store that ends an earlier caller's reads refuses them with an abort, which
 * says nothing of the command, so its own refusal goes first; to a caller who
 * is still asking, the store's error is the answer, as it came.
 */
export async function readFor<T>(
  stillCalling: () => void,
  read: Promise<T>,
): Promise<T> {
  try {
    return await read;
  } finally {
    stillCalling();
  }
}

/** What work asked for an earlier caller ends with. */
export function callerChangedAbort(): DOMException {
  return new DOMException('The caller changed.', 'AbortError');
}
