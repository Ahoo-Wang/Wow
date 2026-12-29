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
 * The store's limits on a view are one rule on both sides of the port: the
 * view store server's `ViewConfigs` is the source, and the model's
 * constants mirror it, read off the Kotlin source here so the two cannot
 * drift. The engine refuses past them before sending, and `MemoryViewStore`
 * as the server does (the port's conformance suite).
 */

import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import {
  MAX_VIEW_CONFIG_BYTES,
  MAX_VIEW_TITLE_LENGTH,
  type ViewConfig,
} from '../src/index.js';
import { configBytes, titleProblem } from '../src/model/instance.js';
import {
  MAX_PREFERENCE_ENTRIES,
  MAX_PREFERENCES_BYTES,
  MAX_VIEW_ID_LENGTH,
  MAX_VIEW_PANELS,
} from '../src/store/memoryViewRules.js';

// The view store service's ViewConfigs.kt, ViewPreferences.kt, and fake stand-in.
const VIEW_CONFIGS = resolve(
  dirname(fileURLToPath(import.meta.url)),
  '../../../platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/view/ViewConfigs.kt',
);
const VIEW_PREFERENCES = resolve(
  dirname(fileURLToPath(import.meta.url)),
  '../../../platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/preferences/ViewPreferences.kt',
);
const FAKE_VIEW_STORE = resolve(
  dirname(fileURLToPath(import.meta.url)),
  '../../wow-view-store/test/support/fakeViewStore.ts',
);

/** A `const val` of the Kotlin object, evaluated as the product it is written as. */
function kotlinConstant(source: string, name: string): number {
  const found = new RegExp(`const val ${name} = ([\\d_ *]+)\\n`).exec(source);
  if (!found) throw new Error(`Kotlin source declares no ${name}`);
  return found[1]
    .split('*')
    .map(factor => Number(factor.trim().replace(/_/g, '')))
    .reduce((product, factor) => product * factor, 1);
}

/** A `const NAME = ...;` numeric constant in a TypeScript file. */
function tsConstant(source: string, name: string): number {
  const found = new RegExp(`const ${name} = ([\\d_ *]+);`).exec(source);
  if (!found) throw new Error(`TypeScript source declares no ${name}`);
  return found[1]
    .split('*')
    .map(factor => Number(factor.trim().replace(/_/g, '')))
    .reduce((product, factor) => product * factor, 1);
}

describe("the store's limits on a view", () => {
  const source = readFileSync(VIEW_CONFIGS, 'utf8');
  const preferencesSource = readFileSync(VIEW_PREFERENCES, 'utf8');
  const fakeSource = readFileSync(FAKE_VIEW_STORE, 'utf8');

  it("are the server's own", () => {
    expect(MAX_VIEW_TITLE_LENGTH).toBe(
      kotlinConstant(source, 'MAX_TITLE_LENGTH'),
    );
    expect(MAX_VIEW_CONFIG_BYTES).toBe(
      kotlinConstant(source, 'MAX_CONFIG_BYTES'),
    );
    expect(MAX_VIEW_ID_LENGTH).toBe(kotlinConstant(source, 'MAX_ID_LENGTH'));
    expect(MAX_VIEW_PANELS).toBe(kotlinConstant(source, 'MAX_PANELS'));
    expect(MAX_PREFERENCE_ENTRIES).toBe(
      kotlinConstant(preferencesSource, 'MAX_PREFERENCE_ENTRIES'),
    );
    expect(MAX_PREFERENCES_BYTES).toBe(
      kotlinConstant(preferencesSource, 'MAX_PREFERENCES_BYTES'),
    );
    expect(tsConstant(fakeSource, 'MAX_ID_LENGTH')).toBe(MAX_VIEW_ID_LENGTH);
    expect(tsConstant(fakeSource, 'MAX_PREFERENCE_ENTRIES')).toBe(
      MAX_PREFERENCE_ENTRIES,
    );
    expect(tsConstant(fakeSource, 'MAX_PREFERENCES_BYTES')).toBe(
      MAX_PREFERENCES_BYTES,
    );
  });

  it('judge a title as stored, trimmed', () => {
    expect(titleProblem('   ')).toBe('empty');
    expect(titleProblem(` ${'x'.repeat(MAX_VIEW_TITLE_LENGTH)} `)).toBeNull();
    expect(titleProblem('x'.repeat(MAX_VIEW_TITLE_LENGTH + 1))).toBe(
      'too-long',
    );
  });

  it('count a config in UTF-8 bytes of its JSON, as the server does', () => {
    const config = { kind: 'record', note: 'é中😀' } as unknown as ViewConfig;
    expect(configBytes(config)).toBe(
      new TextEncoder().encode(JSON.stringify(config)).length,
    );
  });
});
