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
import { GeneratorError } from '../../src/api/errors';
import { analyzeManifest } from '../../src/manifest/analyze';
import { validateManifest } from '../../src/manifest/document';
import { manifest } from '../support/manifestProbes';
import { generateCompiling } from '../support/probes';

interface WaitHopHandler {
  readonly name: string;
  readonly events: readonly string[];
}

interface WaitHopSubscription {
  readonly name: string;
  readonly kind: 'projection' | 'reactor' | 'saga';
  readonly events: readonly string[];
  readonly handlers?: readonly WaitHopHandler[];
  readonly rejected?: readonly string[];
  readonly committed?: readonly string[];
}

interface WaitHopCase {
  readonly name: string;
  readonly subscriptions: readonly WaitHopSubscription[];
  readonly hops: readonly string[];
}

/**
 * Shared conformance table of subscriptions and the `handled` wait hops they
 * produce (`:manifest-tools`'s `ContractWaitHopsTest` reads this same file).
 */
const TABLE = JSON.parse(
  readFileSync(new URL('../fixtures/wait-hops.json', import.meta.url), 'utf8'),
) as { readonly cases: readonly WaitHopCase[] };

const EMPTY = { 'a.Empty': { type: 'object', properties: {} } };

function subscriptionsOf(
  subscriptions: readonly WaitHopSubscription[],
): readonly Record<string, unknown>[] {
  return subscriptions.map(subscription => ({
    name: subscription.name,
    kind: subscription.kind,
    source: { events: subscription.events },
    function: { name: subscription.name, processor: subscription.name },
    ...(subscription.handlers ? { handlers: subscription.handlers } : {}),
    ...(subscription.rejected ? { rejected: subscription.rejected } : {}),
    ...(subscription.committed ? { committed: subscription.committed } : {}),
  }));
}

describe('wait hops from subscriptions (#10690), shared with Kotlin ContractSources', () => {
  it.each(TABLE.cases)('$name', row => {
    const document = validateManifest(
      manifest({}, EMPTY, {
        subscriptions: subscriptionsOf(row.subscriptions),
      }),
      'wait-hops.json',
    );
    const { model } = analyzeManifest(document);
    expect(model.contexts[0]?.subscriptions).toEqual(row.hops);
  });

  it('compiles Wait.handled for both a shared saga subscription and its member handlers', async () => {
    const shared = TABLE.cases.find(row => row.name.includes('mixed context'))!;
    const { read } = await generateCompiling(
      manifest({}, EMPTY, {
        subscriptions: subscriptionsOf(shared.subscriptions),
      }),
      `import { WaitPlan } from '@ahoo-wang/wow-client';
       import { ProbeContract, type ProbeSubscription } from './out/index.js';
       const groupHop: ProbeSubscription = 'OrderProcessSaga.stock';
       const memberHop: ProbeSubscription = 'OrderProcessSaga.onOrderCancelled';
       const plainHop: ProbeSubscription = 'OrderProjection.onOrderSubmitted';
       void WaitPlan.of(
         ProbeContract.Wait.handled(groupHop),
         ProbeContract.Wait.handled(memberHop),
         ProbeContract.Wait.handled(plainHop),
       );
       // @ts-expect-error @OnRejected handler alone is not a wait hop
       const rejectedOnly: ProbeSubscription = 'OrderProcessSaga.onReserveRejected';
       void rejectedOnly;`,
    );
    const contract = read('probe/contract.ts');
    expect(contract).toContain(
      "export type ProbeSubscription = 'OrderProcessSaga.onOrderCancelled' | 'OrderProcessSaga.onOrderSubmitted' | 'OrderProcessSaga.stock' | 'OrderProjection.onOrderSubmitted';",
    );
  });

  it('refuses malformed subscription handlers and invalid handler names', () => {
    expect(() =>
      validateManifest(
        manifest({}, EMPTY, {
          subscriptions: [
            {
              name: 'OrderProcessSaga.stock',
              kind: 'saga',
              handlers: [{}],
            },
          ],
        }),
        'bad-handlers.json',
      ),
    ).toThrow(GeneratorError);

    expect(() =>
      analyzeManifest(
        validateManifest(
          manifest({}, EMPTY, {
            subscriptions: [
              {
                name: 'OrderProcessSaga.stock',
                kind: 'saga',
                handlers: [{ name: 'bad handler name', events: [] }],
              },
            ],
          }),
          'bad-handler-name.json',
        ),
      ),
    ).toThrow(GeneratorError);
  });
});
