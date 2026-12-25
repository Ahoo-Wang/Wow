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

import { dequal } from 'dequal';
import { useState } from 'react';
import { toWowProblemError } from '@ahoo-wang/wow-client';

/**
 * `value`, or the one of an earlier render when that one has the same
 * content, so that an object rebuilt on every render keeps one identity
 * (internal).
 */
export function useContentStable<T>(value: T): T {
  const [kept, setKept] = useState(value);
  if (kept === value || dequal(kept, value)) return kept;
  setKept(value);
  return value;
}

/**
 * What a run failed with, as the hook reports it: the problem a Wow service
 * answered with when the failure carries one (a fetcher's `ExchangeError` of
 * a response that is not 2xx is read as its problem), else the error itself,
 * a value thrown that is not an `Error` wrapped in one (internal).
 */
export async function failureOf(thrown: unknown): Promise<Error> {
  const problem = await toWowProblemError(thrown);
  if (problem) return problem;
  return thrown instanceof Error
    ? thrown
    : new Error(String(thrown), { cause: thrown });
}
