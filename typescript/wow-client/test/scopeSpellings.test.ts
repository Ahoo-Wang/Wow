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
import { formatScope, type TargetScope } from '../src/http.js';

/** What the node reads a `Wow-Scope` as: a `scope` of `null` is the sender's own. */
interface Reading {
  readonly tenantId: string | null;
  readonly scope: { ownerId: string | null; spaceId: string | null } | null;
  readonly crossTenant?: string | readonly string[];
}

/**
 * The `Wow-Scope` spellings of the targets a client names and what the node
 * reads each as, written by `TypeScriptScopeSpellingsTest` of `:api` from
 * `ScopeHeader`. Regenerate it, never edit it:
 * `./gradlew :api:test --tests "*TypeScriptScopeSpellingsTest" --rerun -Dwow-test.snapshot.update=true`.
 */
const fixture = JSON.parse(
  readFileSync(
    new URL('./fixtures/scope-spellings.json', import.meta.url),
    'utf8',
  ),
) as {
  spellings: {
    name: string;
    target: TargetScope;
    header: string;
    reads: Reading;
  }[];
  refusals: { name: string; target: TargetScope | null; header: string }[];
};

function spelling(name: string) {
  const found = fixture.spellings.find(it => it.name === name);
  if (found === undefined) throw new Error(`No spelling named '${name}'.`);
  return found;
}

describe('Wow-Scope as the node reads it', () => {
  it.each(fixture.spellings.map(it => [it.name, it] as const))(
    'writes %s as the node spells it',
    (_, { target, header }) => {
      expect(formatScope(target)).toBe(header);
    },
  );

  // Only a refusal with a target reaches the writer: an id holding a control
  // character or a line separator. The three spellings of `*` the node refuses
  // have none (the client writes a tenant of '*' as the bare token), so they are
  // held on the Kotlin side alone, by `TypeScriptScopeSpellingsTest`.
  it.each(
    fixture.refusals
      .filter(it => it.target !== null)
      .map(it => [it.name, it.target as TargetScope] as const),
  )('refuses to write %s, which the node refuses to read', (_, target) => {
    expect(() => formatScope(target)).toThrow(TypeError);
  });

  it('keeps the caller’s own owner and space for a tenant alone (#7498)', () => {
    const alone = spelling(
      "a tenant alone keeps the sender's own owner and space",
    );
    expect(alone.target).toEqual({ tenantId: 't2' });
    expect(alone.reads).toEqual({ tenantId: 't2', scope: null });
    // `null` names none: the meaning a tenant alone had before #7498.
    expect(spelling('a tenant with no owner and no space').reads).toEqual({
      tenantId: 't2',
      scope: { ownerId: null, spaceId: null },
    });
  });

  it('reads every tenant in the caller’s own owner and space unless it names none', () => {
    expect(
      spelling(
        "every tenant on a query route, in the sender's own owner and space",
      ).reads,
    ).toEqual({ tenantId: null, scope: null, crossTenant: '*' });
    expect(
      spelling('every tenant on a query route, with no owner and no space')
        .reads.scope,
    ).toEqual({ ownerId: null, spaceId: null });
  });
});
