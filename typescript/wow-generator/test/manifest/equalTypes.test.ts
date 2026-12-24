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

import { afterAll, describe, expect, it } from 'vitest';
import { analyzeManifest } from '../../src/manifest/analyze';
import type { JsonSchema, ManifestDocument } from '../../src/manifest/document';
import type { ManifestModel } from '../../src/manifest/model';
import { generateCold, removeDirectories } from '../support/generation';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

const ref = (key: string) => `#/$defs/${key}`;

/** An aggregate whose command `Close` and event `Closed` are definitions of its own. */
function aggregate(context: string, name: string) {
  const owner = `${context}.${name}`;
  return {
    name,
    state: { schema: ref(owner) },
    snapshot: { enabled: true },
    commands: [
      {
        name: 'Close',
        aliases: [],
        schema: ref(`${owner}.Close`),
        creation: 'required',
        routes: [
          { method: 'POST', path: `/${context}/${name}/{id}/close` } as const,
        ],
      },
    ],
    events: [
      {
        name: 'Closed',
        aliases: [],
        revision: 1,
        schema: ref(`${owner}.Closed`),
      },
    ],
    queries: [],
  };
}

function shop(
  contexts: Readonly<Record<string, readonly string[]>>,
  $defs: Readonly<Record<string, JsonSchema>>,
): ManifestDocument {
  return {
    format: 1,
    service: { name: 'shop' },
    contexts: Object.entries(contexts).map(([name, aggregates]) => ({
      name,
      aggregates: aggregates.map(each => aggregate(name, each)),
      subscriptions: [],
      published: [],
      errors: [],
    })),
    errors: [],
    $defs,
  } as unknown as ManifestDocument;
}

const object = (
  properties: Readonly<Record<string, unknown>>,
  more: JsonSchema = {},
): JsonSchema => ({
  type: 'object',
  properties,
  required: Object.keys(properties),
  ...more,
});

const text = { type: 'string' };

/** The type each aggregate's command and event is, by `<context>.<aggregate>`. */
function types(model: ManifestModel): Record<string, [string, string]> {
  return Object.fromEntries(
    model.contexts.flatMap(context =>
      context.aggregates.map(each => [
        `${context.name}.${each.name}`,
        [each.commands[0].bodyType, each.events[0].type],
      ]),
    ),
  );
}

const names = (model: ManifestModel) =>
  model.types.map(type => `${type.file}#${type.name}`);

describe('equal definitions of one simple name', () => {
  const reason = { $ref: ref('shop.Reason') };

  it('are one type, however many aggregates have one, and a different one is a type of its own', () => {
    const { model } = analyzeManifest(
      shop(
        { shop: ['cart', 'order', 'refund'] },
        {
          'shop.cart': object({ id: text }),
          'shop.order': object({ total: text }),
          'shop.refund': object({ amount: text }),
          'shop.Reason': object({ why: text }),
          'shop.cart.Close': object({ reason }),
          'shop.order.Close': object({ reason }),
          'shop.refund.Close': object({ reason, note: text }),
          'shop.cart.Closed': object({ reason }),
          'shop.order.Closed': object({ reason }),
          'shop.refund.Closed': object({ reason }),
        },
      ),
    );
    expect(types(model)).toEqual({
      'shop.cart': ['CartClose', 'Closed'],
      'shop.order': ['CartClose', 'Closed'],
      'shop.refund': ['RefundClose', 'Closed'],
    });
    expect(names(model)).toEqual([
      'shop/types.ts#CartClose',
      'shop/types.ts#CartState',
      'shop/types.ts#Closed',
      'shop/types.ts#OrderState',
      'shop/types.ts#Reason',
      'shop/types.ts#RefundClose',
      'shop/types.ts#RefundState',
    ]);
  });

  it('differ by their words, which the type is documented with', () => {
    const { model } = analyzeManifest(
      shop(
        { shop: ['cart', 'order'] },
        {
          'shop.cart': object({ id: text }),
          'shop.order': object({ total: text }),
          'shop.cart.Close': object({}, { description: 'Closes the cart.' }),
          'shop.order.Close': object({}, { description: 'Closes the order.' }),
          'shop.cart.Closed': object({}),
          'shop.order.Closed': object({}),
        },
      ),
    );
    expect(types(model)).toEqual({
      'shop.cart': ['CartClose', 'Closed'],
      'shop.order': ['OrderClose', 'Closed'],
    });
  });

  it('are one type with the words of those that have some', () => {
    const definitions = (last: JsonSchema) => ({
      'shop.cart': object({ last: { $ref: ref('shop.Close') } }),
      'shop.order': object({ total: text }),
      // The class's own key, which a value holds: only an aggregate's entry describes a command.
      'shop.Close': object({ why: text }),
      'shop.cart.Close': object({ why: text }, { description: 'Closes it.' }),
      'shop.order.Close': object({ why: text }, last),
      'shop.cart.Closed': object({}),
      'shop.order.Closed': object({}),
    });
    const { model } = analyzeManifest(
      shop(
        { shop: ['cart', 'order'] },
        definitions({ description: 'Closes it.' }),
      ),
    );
    expect(types(model)).toEqual({
      'shop.cart': ['Close', 'Closed'],
      'shop.order': ['Close', 'Closed'],
    });
    expect(names(model).filter(name => name.endsWith('Close'))).toEqual([
      'shop/types.ts#Close',
    ]);
    expect(
      model.types.find(type => type.name === 'Close')?.description,
    ).toEqual('Closes it.');

    // Words that differ are two types, and the one without any is neither.
    const told = analyzeManifest(
      shop(
        { shop: ['cart', 'order'] },
        definitions({ description: 'Closes the order.' }),
      ),
    ).model;
    expect(types(told)).toEqual({
      'shop.cart': ['CartClose', 'Closed'],
      'shop.order': ['OrderClose', 'Closed'],
    });
    expect(names(told)).toContain('shop/types.ts#ShopClose');
  });

  it('take the words of what is as they are, whatever another of the name refers to', () => {
    const { model } = analyzeManifest(
      shop(
        { shop: ['cart', 'order'] },
        {
          'shop.cart': object({ last: { $ref: ref('shop.Close') } }),
          'shop.order': object({ total: text }),
          'shop.Close': object({ why: { $ref: ref('shop.Reason') } }),
          'shop.cart.Close': object(
            { why: { $ref: ref('shop.Reason') } },
            { description: 'Closes it.' },
          ),
          'shop.order.Close': object(
            { why: { $ref: ref('billing.Reason') } },
            { description: 'Closes the order.' },
          ),
          'shop.Reason': object({ code: text }),
          'billing.Reason': object({ note: text }),
          'shop.cart.Closed': object({}),
          'shop.order.Closed': object({}),
        },
      ),
    );
    expect(types(model)).toEqual({
      'shop.cart': ['ShopClose', 'Closed'],
      'shop.order': ['OrderClose', 'Closed'],
    });
  });

  it('may refer to themselves and to each other', async () => {
    const tree = (context: string, leaf: JsonSchema = text) => ({
      [`${context}.Tree`]: object({
        children: { type: 'array', items: { $ref: ref(`${context}.Tree`) } },
        root: { $ref: ref(`${context}.Root`) },
      }),
      [`${context}.Root`]: object({
        tree: { $ref: ref(`${context}.Tree`) },
        leaf,
      }),
    });
    const document = (leaf?: JsonSchema) =>
      shop(
        { shop: ['cart'], billing: ['invoice'] },
        {
          'shop.cart': object({ tree: { $ref: ref('shop.Tree') } }),
          'shop.cart.Close': object({}),
          'shop.cart.Closed': object({}),
          'billing.invoice': object({ tree: { $ref: ref('billing.Tree') } }),
          'billing.invoice.Close': object({}),
          'billing.invoice.Closed': object({}),
          ...tree('shop'),
          ...tree('billing', leaf),
        },
      );
    const named = (manifest: ManifestDocument) =>
      names(analyzeManifest(manifest).model).filter(name =>
        /(Tree|Root)$/.test(name),
      );
    expect(named(document())).toEqual([
      'shop/types.ts#Root',
      'shop/types.ts#Tree',
    ]);
    // What one of them holds two steps away tells the two trees apart.
    expect(named(document({ type: 'boolean' }))).toEqual([
      'billing/types.ts#BillingRoot',
      'billing/types.ts#BillingTree',
      'shop/types.ts#ShopRoot',
      'shop/types.ts#ShopTree',
    ]);
    const generated = await generateCold(document(), directories);
    expect(generated.errors).toEqual([]);
  });

  it('are found through what they refer to, across contexts, whatever classes write them', async () => {
    const definitions = (named: (type: string) => JsonSchema) => ({
      ...Object.fromEntries(
        ['shop', 'billing'].flatMap(context => [
          [
            `${context}.Money`,
            object({ cents: text }, named(`${context}.Money`)),
          ],
          [
            `${context}.Price`,
            object(
              { money: { $ref: ref(`${context}.Money`) } },
              named(`${context}.Price`),
            ),
          ],
        ]),
      ),
      'shop.cart': object({ price: { $ref: ref('shop.Price') } }),
      'shop.cart.Close': object({ price: { $ref: ref('shop.Price') } }),
      'shop.cart.Closed': object({ price: { $ref: ref('shop.Price') } }),
      'billing.invoice': object({ price: { $ref: ref('billing.Price') } }),
      'billing.invoice.Close': object({
        price: { $ref: ref('billing.Price') },
      }),
      'billing.invoice.Closed': object({
        price: { $ref: ref('billing.Price') },
      }),
    });
    const contexts = { shop: ['cart'], billing: ['invoice'] };
    // The public port's document, and a contract's, which names each class and
    // says how some of them are read.
    const open = shop(
      contexts,
      definitions(() => ({})),
    );
    const contract = shop(
      contexts,
      definitions(type => ({
        'x-wow-class': `com.acme.${type}`,
        ...(type === 'shop.Money' && {
          'x-wow-given-up': ['scale'],
          'x-wow-json-alias': { cents: ['amount'] },
          'x-wow-json-reader': 'partial',
        }),
      })),
    );
    const { model } = analyzeManifest(open);
    expect(analyzeManifest(contract).model).toEqual(model);
    expect(names(model)).toEqual([
      'billing/types.ts#InvoiceState',
      'shop/types.ts#CartState',
      'shop/types.ts#Close',
      'shop/types.ts#Closed',
      'shop/types.ts#Money',
      'shop/types.ts#Price',
    ]);
    const generated = await generateCold(open, directories);
    expect(generated.errors).toEqual([]);
  });

  it('are what a service route takes and answers too', async () => {
    const reply = object({ kind: { $ref: ref('billing.Kind') } });
    const document = shop(
      { shop: ['cart'], billing: [] },
      {
        'shop.cart': object({ kind: { $ref: ref('shop.Kind') } }),
        'shop.cart.Close': object({ kind: { $ref: ref('shop.Kind') } }),
        'shop.cart.Closed': object({}),
        'shop.Kind': { type: 'string', enum: ['A', 'B'] },
        'billing.Kind': { type: 'string', enum: ['A', 'B'] },
        'billing.Close': reply,
      },
    );
    const context = {
      ...document.contexts[1],
      routes: [
        {
          name: 'settle',
          route: { method: 'POST', path: '/billing/settle/{kind}' },
          parameters: [
            { name: 'kind', in: 'path', schema: { $ref: ref('billing.Kind') } },
          ],
          request: { $ref: ref('billing.Close') },
          response: { type: 'array', items: { $ref: ref('billing.Kind') } },
        },
        {
          name: 'open',
          route: { method: 'GET', path: '/billing/open' },
        },
      ],
    };
    const manifest = {
      ...document,
      contexts: [document.contexts[0], context],
    } as unknown as ManifestDocument;
    const { model, warnings } = analyzeManifest(manifest);
    expect(warnings).toEqual([]);
    expect(names(model).filter(name => /#(Kind|Close|.*Kind)$/.test(name)))
      // The contexts come in the document's order: the shop's declares both.
      .toEqual(['shop/types.ts#Close', 'shop/types.ts#Kind']);
    const [settle, open] = model.contexts[1].routes;
    expect(JSON.stringify(settle)).toContain('Kind[]');
    expect(JSON.stringify(settle)).toContain('"Close"');
    expect(open.name).toBe('open');
    const generated = await generateCold(manifest, directories);
    expect(generated.errors).toEqual([]);
  });

  it('are written and read as every one of them is', () => {
    const secret = object(
      { note: text, pin: { type: 'string', writeOnly: true } },
      {},
    );
    const { model } = analyzeManifest(
      shop(
        { shop: ['cart', 'order'] },
        {
          'shop.cart': object({ last: { $ref: ref('shop.order.Close') } }),
          'shop.order': object({ total: text }),
          'shop.cart.Close': secret,
          'shop.order.Close': secret,
          'shop.cart.Closed': object({}),
          'shop.order.Closed': object({}),
        },
      ),
    );
    // Both send it, and the cart's state reads it back without its pin.
    expect(names(model)).toContain('shop/types.ts#Close');
    expect(names(model)).toContain('shop/types.ts#CloseRead');
    expect(types(model)['shop.order'][0]).toBe('Close');
  });
});
