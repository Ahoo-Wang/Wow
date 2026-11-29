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

import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import {
  SHARED_OWNER_ID,
  SYSTEM_OWNER_ID,
  SYSTEM_TENANT_ID,
} from '../src/paths.js';

/** The string constants of the Kotlin source at `path`, from this repository's root. */
function kotlinConstants(path: string): Map<string, string> {
  const source = readFileSync(
    new URL(`../../../${path}`, import.meta.url),
    'utf8',
  );
  return new Map(
    [...source.matchAll(/const val (\w+): String = "([^"]*)"/g)].map(
      ([, name, value]) => [name, value] as const,
    ),
  );
}

/**
 * The reserved ids the Kotlin `ViewStoreContext` of view-store-api holds: a
 * literal, or a constant of `Caller` (the platform's tenant).
 */
function kotlinReservedIds(): Record<string, string> {
  const caller = kotlinConstants(
    'api/api/src/main/kotlin/me/ahoo/wow/api/caller/Caller.kt',
  );
  const source = readFileSync(
    new URL(
      '../../../platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/ViewStoreContext.kt',
      import.meta.url,
    ),
    'utf8',
  );
  return Object.fromEntries(
    [
      ...source.matchAll(
        /const val (\w+_ID): String = (?:"([^"]*)"|Caller\.(\w+))/g,
      ),
    ].map(([, name, value, constant]) => [
      name,
      value ?? caller.get(constant!),
    ]),
  );
}

describe('the reserved ids', () => {
  it("are the service's, name for name", () => {
    expect({ SHARED_OWNER_ID, SYSTEM_OWNER_ID, SYSTEM_TENANT_ID }).toEqual(
      kotlinReservedIds(),
    );
  });
});
