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

import type { ViewInstance } from '../model/index.js';
import {
  MemoryViewStore,
  type MemoryViewStoreOptions,
} from './MemoryViewStore.js';

/** Options for {@link ephemeralViewStore} (Tier 0 in-memory store). */
export interface EphemeralViewStoreOptions extends Omit<
  MemoryViewStoreOptions,
  'snapshot'
> {
  /** Initial view instances seeded into memory (alias of `instances`). */
  readonly seed?: readonly ViewInstance[];
}

/**
 * Tier 0 client `ViewStore`: purely in-memory with zero browser storage or
 * backend requirement, ideal for embedded L1 widgets (`<QuickAnalysis />`,
 * `<QuickTable />`), SSR, and tests (D623/D624 §6.4).
 */
export function ephemeralViewStore(
  options: EphemeralViewStoreOptions = {},
): MemoryViewStore {
  const { seed, instances, ...rest } = options;
  const merged = instances ?? (seed ? [...seed] : undefined);
  return new MemoryViewStore({
    ...rest,
    ...(merged ? { instances: merged } : {}),
  });
}
