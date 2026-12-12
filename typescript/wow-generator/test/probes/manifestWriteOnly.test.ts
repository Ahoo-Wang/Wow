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
 * Probes of a write-only property (#9007): no read answers it, so the types
 * of what a read answers (a state, an event's body, a route's answer, the
 * state's query paths) leave it out, at any depth, while what a caller sends
 * keeps it, under the name it has always had.
 */

import { afterAll, describe, expect, it } from 'vitest';
import { removeDirectories } from '../support/generation';
import { generateCompiling, sharedGeneration } from '../support/probes';
import { manifest, schema } from '../support/manifestProbes';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

const secret = { type: 'string', writeOnly: true };
const ref = (key: string) => ({ $ref: schema(key) });

const document = manifest(
  {
    state: { schema: schema('a.VaultState') },
    commands: [
      {
        name: 'AddCard',
        schema: schema('a.AddCard'),
        routes: [{ method: 'POST', path: '/probe/thing/{id}/card' }],
      },
    ],
    events: [{ name: 'CardAdded', schema: schema('a.CardAdded') }],
  },
  {
    'a.VaultState': {
      type: 'object',
      required: [
        'id',
        'secret',
        'profile',
        'credential',
        'pin',
        'code',
        'card',
        'holder',
        'mixed',
      ],
      properties: {
        id: { type: 'string' },
        // Required and write-only, on the property itself.
        secret,
        // Nested in an inline object.
        profile: {
          type: 'object',
          required: ['name', 'token'],
          properties: { name: { type: 'string' }, token: secret },
        },
        // Inside a definition only a read reaches.
        credential: ref('a.Credential'),
        // The mark on the definition a `$ref` refers to.
        pin: ref('a.Pin'),
        // The mark on the one alternative but null.
        code: { anyOf: [secret, { type: 'null' }] },
        // A definition a caller sends too.
        card: ref('a.Card'),
        // In an `allOf` member, as an unwrapped member is written.
        holder: ref('a.Holder'),
        // A name one part marks and another declares plain.
        mixed: ref('a.Mixed'),
      },
    },
    'a.Credential': {
      type: 'object',
      required: ['user', 'password'],
      properties: { user: { type: 'string' }, password: secret },
    },
    'a.Pin': { type: 'string', writeOnly: true },
    'a.Card': {
      type: 'object',
      required: ['last4', 'number'],
      properties: { last4: { type: 'string' }, number: secret },
    },
    'a.Holder': {
      type: 'object',
      required: ['label'],
      properties: { label: { type: 'string' } },
      allOf: [
        {
          type: 'object',
          required: ['hidden', 'shown'],
          properties: { hidden: secret, shown: { type: 'string' } },
        },
      ],
    },
    'a.Mixed': {
      allOf: [
        { type: 'object', properties: { x: secret } },
        {
          type: 'object',
          required: ['x', 'y'],
          properties: { x: { type: 'string' }, y: { type: 'string' } },
        },
      ],
    },
    'a.AddCard': {
      type: 'object',
      required: ['card', 'otp'],
      properties: { card: ref('a.Card'), otp: secret },
    },
    'a.CardAdded': {
      type: 'object',
      required: ['card', 'otp'],
      properties: { card: ref('a.Card'), otp: secret },
    },
  },
  {
    routes: [
      {
        name: 'pay',
        route: { method: 'POST', path: '/probe/pay' },
        request: {
          type: 'object',
          required: ['amount', 'otp'],
          properties: { amount: { type: 'string' }, otp: secret },
        },
        response: {
          type: 'object',
          required: ['id', 'otp'],
          properties: { id: { type: 'string' }, otp: secret },
        },
      },
    ],
  },
);

const consumer = `
import type { Card, CardRead, ThingStateField, VaultState } from './out/index.js';
import { ProbeRoutes, ThingCommandClient } from './out/index.js';
declare const state: VaultState;
const commands = new ThingCommandClient();
// What a caller sends keeps the property, required, under its name.
void commands.addCard('t', { card: { last4: '4242', number: 'n' }, otp: 'o' });
// @ts-expect-error the body still requires it
void commands.addCard('t', { card: { last4: '4242' }, otp: 'o' });
const sent: Card = { last4: '4242', number: 'n' };
void sent;
void new ProbeRoutes().pay({ amount: '1', otp: 'o' });
// What a read answers does not hold it.
const read: CardRead = state.card;
void read;
// @ts-expect-error no read answers a write-only property
void state.secret;
// @ts-expect-error nor one nested in an inline object
void state.profile.token;
// @ts-expect-error nor one of a definition a caller sends too
void state.card.number;
// @ts-expect-error nor a path below one
const field: ThingStateField = 'state.secret';
void field;
void new ProbeRoutes()
  .pay({ amount: '1', otp: 'o' })
  // @ts-expect-error nor a route's answer
  .then(answer => answer.otp);
`;

const generated = sharedGeneration(() => generateCompiling(document));

describe('A write-only property in what a read answers', () => {
  it('is left out of a state, at any depth, and of a definition only a read reaches, under its own name', async () => {
    const types = (await generated()).read('probe/types.ts');
    expect(types).toContain(
      'export interface VaultState {\n  id: string;\n  profile: { name: string; };\n  credential: Credential;\n  card: CardRead;\n  holder: Holder;\n  mixed: Mixed;\n}',
    );
    expect(types).toContain(
      'export interface Credential {\n  user: string;\n}',
    );
    expect(types).not.toContain('CredentialRead');
  });

  it('is left out of every allOf part when any part marks it', async () => {
    const types = (await generated()).read('probe/types.ts');
    expect(types).toContain(
      'export type Holder = { label: string; } & { shown: string; };',
    );
    expect(types).toContain('export type Mixed = { y: string; };');
  });

  it('keeps a definition a caller sends under its name, and declares what a read answers of it beside it', async () => {
    const { read } = await generated();
    const types = read('probe/types.ts');
    expect(types).toContain(
      'export interface Card {\n  last4: string;\n  number: string;\n}',
    );
    expect(types).toContain(
      '/**\n * What a read answers for `Card`: its write-only properties, at any depth, which no read answers, left out.\n * - key: `a.Card`\n */\nexport interface CardRead {\n  last4: string;\n}',
    );
    expect(types).toContain(
      'export interface AddCard {\n  card: Card;\n  otp: string;\n}',
    );
    expect(types).toContain(
      'export interface CardAdded {\n  card: CardRead;\n}',
    );
    expect(types).not.toContain('AddCardRead');
    expect(read('probe/thing/commandClient.ts')).toContain(
      'addCard(id: string, body: AddCard, options?: CommandOptions)',
    );
  });

  it('is no state path a query takes, nor is anything below it', async () => {
    const aggregate = (await generated()).read('probe/thing/aggregate.ts');
    const field = /export type ThingStateField = ([^;]*);/.exec(aggregate)![1];
    for (const path of [
      'state.secret',
      'state.profile.token',
      'state.credential.password',
      'state.pin',
      'state.code',
      'state.card.number',
    ]) {
      expect(field).not.toContain(`'${path}'`);
    }
    for (const path of [
      'state.id',
      'state.profile.name',
      'state.credential.user',
      'state.card.last4',
    ]) {
      expect(field).toContain(`'${path}'`);
    }
  });

  it("is left out of a route's answer and kept in its request", async () => {
    const routes = (await generated()).read('probe/routes.ts');
    expect(routes).toContain(
      'pay(body: { amount: string; otp: string; }, options?: ServiceRouteOptions): Promise<{ id: string; }>',
    );
  });

  it('type-checks a consumer that sends it and reads without it', async () => {
    await generateCompiling(document, consumer);
  });
});

/** A definition that holds a read-only and a write-only property, sent and read, and the names its read may take. */
const both = manifest(
  {
    state: { schema: schema('a.LockerState') },
    queries: [{ model: 'snapshot', routes: [] }],
    commands: [
      {
        name: 'AddCard',
        schema: schema('a.AddCard'),
        routes: [{ method: 'POST', path: '/probe/thing/{id}/card' }],
      },
    ],
  },
  {
    'a.LockerState': {
      type: 'object',
      required: ['card', 'own', 'pin', 'wrapped', 'marked'],
      properties: {
        card: ref('a.Card'),
        own: ref('a.CardRead'),
        pin: ref('a.Pin'),
        wrapped: ref('a.Wrapped'),
        marked: ref('a.Marked'),
      },
    },
    'a.Card': {
      type: 'object',
      required: ['id', 'last4', 'number'],
      properties: {
        id: { type: 'string', readOnly: true },
        last4: { type: 'string' },
        number: secret,
      },
    },
    // A type of the service's own whose name the read of Card would take.
    'a.CardRead': {
      type: 'object',
      required: ['raw'],
      properties: { raw: { type: 'string' } },
    },
    // Sent and read, and no read answers any of its properties.
    'a.Pin': {
      type: 'object',
      required: ['pin'],
      properties: { pin: secret },
    },
    // An inline part marks a name its referenced part declares plain.
    'a.Wrapped': {
      allOf: [ref('a.Base'), { type: 'object', properties: { x: secret } }],
    },
    'a.Base': {
      type: 'object',
      required: ['x', 'y'],
      properties: { x: { type: 'string' }, y: { type: 'string' } },
    },
    // The referenced part marks a name the inline part declares plain.
    'a.Marked': {
      allOf: [
        ref('a.MarkBase'),
        {
          type: 'object',
          required: ['z'],
          properties: { z: { type: 'string' } },
        },
      ],
    },
    'a.MarkBase': {
      type: 'object',
      required: ['w'],
      properties: { w: { type: 'string' }, z: secret },
    },
    'a.AddCard': {
      type: 'object',
      required: ['card', 'pin'],
      properties: { card: ref('a.Card'), pin: ref('a.Pin') },
    },
  },
);

const bothConsumer = `
import type { Card, CardInput, CardRead2, LockerState } from './out/index.js';
import { ThingCommandClient, ThingSnapshotQueryClient } from './out/index.js';
declare const state: LockerState;
const commands = new ThingCommandClient();
// The body takes the input: its read-only property optional, its write-only one required.
void commands.addCard('t', { card: { last4: '4242', number: 'n' }, pin: { pin: 'p' } });
// @ts-expect-error the body requires the write-only property
void commands.addCard('t', { card: { last4: '4242' }, pin: { pin: 'p' } });
const input: CardInput = { last4: '4242', number: 'n' };
// The type of the name holds both, required, as before.
const named: Card = { id: 'i', last4: '4242', number: 'n' };
// A state's property is the read: its read-only property required, its write-only one gone.
const read: CardRead2 = state.card;
const answered: CardRead2 = { id: 'i', last4: '4242' };
// @ts-expect-error no read answers it
void state.card.number;
// @ts-expect-error nor the name a referenced part declares plain and an inline part marks
void state.wrapped.x;
const y: string = state.wrapped.y;
const w: string = state.marked.w;
// A query answers the state, its properties typed as a read answers them.
void new ThingSnapshotQueryClient()
  .single({} as never)
  .then(snapshot => {
    const card: CardRead2 | undefined = snapshot?.state.card;
    return card;
  });
void [input, named, read, answered, y, w];
`;

const bothGenerated = sharedGeneration(() => generateCompiling(both));

describe('A write-only property beside a read-only one, in what is sent and read', () => {
  it('keeps the name for what is sent, takes the input for the body and the read for a state', async () => {
    const { read } = await bothGenerated();
    const types = read('probe/types.ts');
    expect(types).toContain(
      'export interface Card {\n  readonly id: string;\n  last4: string;\n  number: string;\n}',
    );
    expect(types).toContain(
      'export interface CardInput {\n  readonly id?: string;\n  last4: string;\n  number: string;\n}',
    );
    expect(types).toContain(
      'export interface CardRead2 {\n  readonly id: string;\n  last4: string;\n}',
    );
    expect(types).toContain('export interface CardRead {\n  raw: string;\n}');
    expect(types).toContain(
      'export interface AddCardInput {\n  card: CardInput;\n  pin: Pin;\n}',
    );
    expect(types).toContain(
      'export interface LockerState {\n  card: CardRead2;\n  own: CardRead;\n  pin: PinRead;\n  wrapped: Wrapped;\n  marked: Marked;\n}',
    );
    expect(read('probe/thing/commandClient.ts')).toContain(
      'addCard(id: string, body: AddCardInput, options?: CommandOptions)',
    );
    expect(read('probe/thing/queryClient.ts')).toContain(
      'extends SnapshotQueryClient<LockerState, ThingStateField, ThingAccess>',
    );
  });

  it('reads a type of no property a read answers as an empty object', async () => {
    const types = (await bothGenerated()).read('probe/types.ts');
    expect(types).toContain('export interface Pin {\n  pin: string;\n}');
    expect(types).toContain('export type PinRead = Record<string, never>;');
  });

  it('leaves a name one part marks out of every other part, a referenced one too', async () => {
    const types = (await bothGenerated()).read('probe/types.ts');
    expect(types).toContain(
      "export type Wrapped = globalThis.Omit<Base, 'x'>;",
    );
    expect(types).toContain('export type Marked = MarkBase;');
    expect(types).toContain('export interface MarkBase {\n  w: string;\n}');
  });

  it('type-checks a consumer of the three types', async () => {
    await generateCompiling(both, bothConsumer);
  });
});

describe('A state and an event whose body a caller sends too', () => {
  const sentAndRead = manifest(
    {
      state: { schema: schema('a.Profile') },
      queries: [{ model: 'snapshot', routes: [] }],
      commands: [
        {
          name: 'Replace',
          schema: schema('a.Profile'),
          routes: [{ method: 'POST', path: '/probe/thing/{id}/replace' }],
        },
      ],
      events: [{ name: 'Replaced', schema: schema('a.Profile') }],
    },
    {
      'a.Profile': {
        type: 'object',
        required: ['name', 'pin'],
        properties: { name: { type: 'string' }, pin: secret },
      },
    },
  );

  it('types the state and the event by the read, and the body by the name', async () => {
    const { read } = await generateCompiling(sentAndRead);
    expect(read('probe/types.ts')).toContain(
      'export interface ProfileRead {\n  name: string;\n}',
    );
    expect(read('probe/thing/queryClient.ts')).toContain(
      'extends SnapshotQueryClient<ProfileRead, ThingStateField, ThingAccess>',
    );
    const aggregate = read('probe/thing/aggregate.ts');
    expect(aggregate).toMatch(/'probe\.thing\.Replaced', ProfileRead/);
    expect(aggregate).not.toMatch(/'probe\.thing\.Replaced', Profile\b/);
    expect(read('probe/thing/commandClient.ts')).toContain(
      'replace(id: string, body: Profile, options?: CommandOptions)',
    );
  });
});
