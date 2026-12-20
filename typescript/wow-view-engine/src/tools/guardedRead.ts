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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type { DataViewConfig } from '../model/index.js';
import type { ViewRuntime } from '../runtime/index.js';
import { heldConditions, leavesIn, withheldPaths } from './shownConditions.js';
import { toolError } from './text.js';

/**
 * `read`, or what a tool answers where it fails. A source's message may repeat
 * the query, so it is not handed on (the caller throws it as it is) where the
 * query holds a withheld value, or may (`runtime` absent: a board's).
 */
export async function guardedRead<T>(
  read: () => Promise<T>,
  runtime: ViewRuntime<DataViewConfig> | undefined,
  signal: AbortSignal,
): Promise<{ readonly value: T } | { readonly error: ToolJsonObject }> {
  try {
    return { value: await read() };
  } catch (error) {
    if (signal.aborted || (runtime && !holdsWithheld(runtime))) throw error;
    return {
      error: toolError('failed', 'The source refused or failed the read.', {
        hint: 'Its message may repeat a withheld value, so it is not shown. Retry once, or ask the user to look at the view.',
      }),
    };
  }
}

function holdsWithheld(runtime: ViewRuntime<DataViewConfig>): boolean {
  const withholds = withheldPaths(runtime.definition);
  return (
    heldConditions(runtime.getSnapshot().applied, withholds).length > 0 ||
    leavesIn(runtime.scopeFilter, withholds).length > 0
  );
}
