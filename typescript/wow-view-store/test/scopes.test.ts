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
import { formatScope } from '@ahoo-wang/wow-client';
import { describe, expect, it } from 'vitest';
import { SHARED_SCOPE, SYSTEM_SCOPE } from '../src/wire.js';

/**
 * The `Wow-Scope` spellings the JVM reads, written by `TypeScriptScopeSpellingsTest`
 * of `:api` into wow-client's fixtures: what the node reads each header as.
 */
const fixture = JSON.parse(
  readFileSync(
    new URL(
      '../../wow-client/test/fixtures/scope-spellings.json',
      import.meta.url,
    ),
    'utf8',
  ),
) as {
  spellings: { name: string; header: string; reads: unknown }[];
};

function spelling(name: string) {
  const found = fixture.spellings.find(it => it.name === name);
  if (found === undefined) throw new Error(`No spelling named '${name}'.`);
  return found;
}

describe('the reserved scopes the store acts in', () => {
  // Each names an owner, so a header that names neither an owner nor a space
  // keeping the caller's own (#7498) leaves them as they were.
  it('names the shared views’ owner, with no space, in the caller’s tenant', () => {
    const shared = spelling('view store: the shared views');
    expect(formatScope(SHARED_SCOPE)).toBe(shared.header);
    expect(shared.reads).toEqual({
      tenantId: null,
      scope: { ownerId: '(shared)', spaceId: null },
    });
  });

  it('names the stored system views’ tenant and owner, with no space', () => {
    const system = spelling('view store: the stored system views');
    expect(formatScope(SYSTEM_SCOPE)).toBe(system.header);
    expect(system.reads).toEqual({
      tenantId: '(platform)',
      scope: { ownerId: '(system)', spaceId: null },
    });
  });
});
