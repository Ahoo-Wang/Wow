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
 * An event renamed with `@Alias`, as a client generated from the new contract
 * reads it (#7575): a node of the producer's earlier code answers the events
 * query under the former name until the last node is upgraded, and the
 * client knew the current name only, so the event narrowed to nothing and its
 * exact numbers were read rounded. The generated `<Aggregate>Event` union and
 * the exact-number marks know the event under each former name, named as
 * the Wow compiler's Manifest merger names an event's type
 * (`ManifestMerger.fullName`): a name alone takes the aggregate's prefix, a
 * full name is taken as it is.
 */

import { afterAll, describe, expect, it } from 'vitest';
import { removeDirectories, runGenerated } from '../support/generation';
import { manifest, schema } from '../support/manifestProbes';
import { generateCompiling, generateFailing } from '../support/probes';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

const KEY = '9007199254740993';

const DEFS = {
  'a.StockChanged': {
    type: 'object',
    required: ['quantity'],
    properties: { quantity: { type: 'integer', format: 'int64' } },
  },
  'a.Noted': { type: 'object', properties: { text: { type: 'string' } } },
};

/**
 * `StockChanged`, formerly `StockAdjusted` of this aggregate (listed alone
 * and in full: one name) and of the aggregate `box` it moved from (a full
 * former name), and `Noted`, which lists its own name: a name an event
 * claims twice is claimed once.
 */
const EVENTS = [
  {
    name: 'StockChanged',
    aliases: [
      'StockAdjusted',
      'probe.thing.StockAdjusted',
      'probe.box.StockAdjusted',
    ],
    revision: 1,
    schema: schema('a.StockChanged'),
  },
  { name: 'Noted', aliases: ['Noted'], revision: 1, schema: schema('a.Noted') },
];

/** The aggregate of {@link EVENTS}, with its events query. */
const AGGREGATE = {
  events: EVENTS,
  queries: [
    {
      model: 'events',
      routes: [{ method: 'POST', path: '/probe/thing/events/query' }],
    },
  ],
};

/** An events query's answer: one stream whose events are `names`, each a quantity past 2^53. */
const answer = (...names: string[]) =>
  `{"list":[{"events":[${names
    .map(name => `{"name":"${name}","revision":1,"body":{"quantity":${KEY}}}`)
    .join(',')}]}],"limited":false}`;

describe('an event renamed with an alias', () => {
  it("reads its exact numbers as text under a former name, the renamed event's marks", async () => {
    const generation = await generateCompiling(manifest(AGGREGATE, DEFS));
    directories.push(generation.dir);
    const printed = runGenerated(
      generation.output,
      `globalThis.fetch = async () =>
  new Response(${JSON.stringify(
    answer(
      'probe.thing.StockChanged',
      'probe.thing.StockAdjusted',
      'probe.box.StockAdjusted',
    ),
  )}, { headers: { 'Content-Type': 'application/json' } });
const { ProbeClient } = await import('./probe/index.js');
const probe = new ProbeClient({ fetcher: new Fetcher({ baseURL: 'http://probe', headers: {} }) });
const { list: [stream] } = await probe.thing.events.list({});
console.log(JSON.stringify(stream.events.map(event => event.body.quantity)));`,
    );
    expect(JSON.parse(printed)).toEqual([KEY, KEY, KEY]);
    const aggregate = generation.read('probe/thing/aggregate.ts');
    expect(aggregate).toContain(
      "'probe.thing.StockAdjusted': { quantity: true },",
    );
    expect(aggregate).toContain(
      "'probe.box.StockAdjusted': { quantity: true },",
    );
    for (const name of [
      'probe.thing.StockChanged',
      'probe.thing.StockAdjusted',
      'probe.box.StockAdjusted',
      'probe.thing.Noted',
    ])
      expect(aggregate.split(`CommittedEvent<'${name}',`), name).toHaveLength(
        2,
      );
  });

  it('narrows under a former name to the renamed event', async () => {
    const generation = await generateCompiling(
      manifest(AGGREGATE, DEFS),
      `import type { StockChanged, ThingEvent } from './out/index.js';
       declare const event: ThingEvent;
       if (
         event.name === 'probe.thing.StockAdjusted' ||
         event.name === 'probe.box.StockAdjusted'
       ) {
         const body: StockChanged = event.body;
         void body;
       }`,
    );
    directories.push(generation.dir);
  });

  it('is refused when two events of an aggregate claim one name, by their names or former ones', async () => {
    expect(
      await generateFailing(
        manifest(
          {
            events: [
              ...EVENTS,
              {
                name: 'Moved',
                aliases: ['probe.thing.Noted'],
                schema: schema('a.Noted'),
              },
            ],
          },
          DEFS,
        ),
      ),
    ).toContain(
      'probe.thing.Noted is claimed by probe.thing.Noted and probe.thing.Moved',
    );
  });
});
