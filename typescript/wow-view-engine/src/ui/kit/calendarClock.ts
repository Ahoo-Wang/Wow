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
 * Reactive calendar boundaries read through `useSyncExternalStore` so the
 * React Compiler tracks them as state rather than caching a render-time
 * `clock.now()` call (#8206), and live pages redraw at midnight or New Year
 * without leaking or looping timers.
 */

import { useCallback, useSyncExternalStore } from 'react';
import type { RuntimeEnvironment } from '../../runtime/environment.js';
import { isoDay, msUntilNext, yearOf } from './displayTime.js';

/** Longest delay a 32-bit `setTimeout` accepts (~24.8 days). */
const MAX_TIMEOUT = 2_147_483_647;

/**
 * The current ISO calendar day (`YYYY-MM-DD`) in `timeZone`, followed until
 * `readAt`'s day turns. Arms one one-shot timer on `environment` only while
 * `readAt` is present and still falls on today; once the day turns (or when
 * `readAt` is null or already on another day), no timer is held.
 */
export function useReadingDay(
  readAt: number | null,
  environment: Pick<RuntimeEnvironment, 'now' | 'setTimeout' | 'clearTimeout'>,
  timeZone: string | undefined,
): string {
  const read = useCallback(
    () => isoDay(environment.now(), { timeZone }),
    [environment, timeZone],
  );
  const subscribe = useCallback(
    (onChange: () => void) => {
      if (readAt === null) return () => {};
      const readDay = isoDay(new Date(readAt), { timeZone });
      let timer: unknown;
      const arm = (now: Date) => {
        const delay = msUntilNext('day', now, timeZone);
        timer = environment.setTimeout(
          () => {
            timer = undefined;
            const at = environment.now();
            if (isoDay(at, { timeZone }) !== readDay) onChange();
            else if (at.getTime() > now.getTime()) arm(at);
          },
          Math.min(delay, MAX_TIMEOUT),
        );
      };
      const start = environment.now();
      if (isoDay(start, { timeZone }) === readDay) arm(start);
      return () => {
        if (timer !== undefined) environment.clearTimeout(timer);
      };
    },
    [readAt, environment, timeZone],
  );
  return useSyncExternalStore(subscribe, read, read);
}

/**
 * The current Gregorian year (`YYYY`) in `timeZone` on `clock` (or the system
 * clock). Never attaches a timer to `clock` (`ViewSurfaceProps.clock` exposes
 * only `now()`, and hosts expect zero runtime timers when auto-refresh is
 * off): redraws on re-render, on `visibilitychange`, and via a single
 * one-shot `globalThis.setTimeout` when the next New Year lies within one
 * 32-bit timer span (~24.8 days).
 */
export function useCalendarYear(
  clock: { now(): Date } | undefined,
  timeZone: string | undefined,
): string {
  const read = useCallback(
    () => yearOf(clock?.now() ?? new Date(), timeZone),
    [clock, timeZone],
  );
  const subscribe = useCallback(
    (onChange: () => void) => {
      const current = () => clock?.now() ?? new Date();
      const start = current();
      const initialYear = yearOf(start, timeZone);
      let timer: ReturnType<typeof globalThis.setTimeout> | undefined;
      document.addEventListener('visibilitychange', onChange);
      const arm = (now: Date) => {
        const delay = msUntilNext('year', now, timeZone);
        if (delay > MAX_TIMEOUT) return;
        timer = globalThis.setTimeout(() => {
          timer = undefined;
          const at = current();
          if (yearOf(at, timeZone) !== initialYear) onChange();
          else if (at.getTime() > now.getTime()) arm(at);
        }, delay);
      };
      arm(start);
      return () => {
        if (timer !== undefined) globalThis.clearTimeout(timer);
        document.removeEventListener('visibilitychange', onChange);
      };
    },
    [clock, timeZone],
  );
  return useSyncExternalStore(subscribe, read, read);
}
