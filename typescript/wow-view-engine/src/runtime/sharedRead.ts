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
 * One read that several callers wait on. No caller's signal is the read's:
 * one that gives up leaves the others waiting, and only when the last has
 * gone is the read itself aborted.
 */
export interface SharedRead<T> {
  /** The answer, or the reason `signal` aborted with, whichever is first. */
  join(signal?: AbortSignal): Promise<T>;
}

/**
 * Starts `read` for whoever joins. `onAbandoned` is told once every caller
 * has gone, before the read is aborted, so that nobody is handed it after.
 */
export function sharedRead<T>(
  read: (signal: AbortSignal) => Promise<T>,
  onAbandoned: () => void = () => {},
): SharedRead<T> {
  const reading = new AbortController();
  let waiting = 0;
  let isSettled = false;
  // One that throws rejects like any other.
  const answer = new Promise<T>(resolve => resolve(read(reading.signal)));
  const settled = () => {
    isSettled = true;
  };
  // Heard here too: its callers may all have gone by the time it fails.
  answer.then(settled, settled);
  return {
    join(signal) {
      waiting += 1;
      return new Promise<T>((resolve, reject) => {
        const leave = () => {
          waiting -= 1;
          reject(abortReason(signal!));
          if (waiting > 0 || isSettled) return;
          onAbandoned();
          reading.abort(signal!.reason);
        };
        if (signal?.aborted) {
          leave();
          return;
        }
        signal?.addEventListener('abort', leave, { once: true });
        const done = () => signal?.removeEventListener('abort', leave);
        answer.then(
          value => {
            done();
            resolve(value);
          },
          (error: unknown) => {
            done();
            reject(error);
          },
        );
      });
    },
  };
}

/** Why `signal` aborted, as an error. */
export function abortReason(signal: AbortSignal): Error {
  const reason: unknown = signal.reason;
  return reason instanceof Error
    ? reason
    : new DOMException('The operation was aborted.', 'AbortError');
}
