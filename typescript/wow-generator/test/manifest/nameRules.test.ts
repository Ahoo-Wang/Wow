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
import type { ManifestDocument } from '../../src/manifest/document';
import {
  AGGREGATE_NAME_PATTERN,
  checkContexts,
  checkNames,
  CODE_SEGMENT_PATTERN,
  CONTEXT_NAME_PATTERN,
  FRAMEWORK_NAME_PATTERN,
  isAggregateName,
  isCode,
  isContextName,
  isFrameworkName,
  isName,
  isReservedAggregateName,
  NAME_PATTERN,
  RESERVED_AGGREGATE_NAMES,
} from '../../src/manifest/nameRules';
import { checkGeneratedNames } from '../../src/manifest/names';

interface Cases {
  readonly accepted: readonly string[];
  readonly refused: readonly string[];
}

/**
 * The cases the Kotlin `NameRules` and `ContextName` hold too (`:api`'s
 * `NameRulesTest` and `:manifest`'s `ContextNameTest` read this file): a rule
 * that changes on one side fails the other's test.
 */
const TABLE = JSON.parse(
  readFileSync(new URL('../fixtures/name-rules.json', import.meta.url), 'utf8'),
) as {
  readonly contextName: Cases & { readonly pattern: string };
  readonly name: Cases & { readonly pattern: string };
  readonly aggregateName: Cases & { readonly pattern: string };
  readonly code: Cases & { readonly segmentPattern: string };
  readonly frameworkName: Cases & { readonly pattern: string };
  readonly aggregatesOfOneName: {
    readonly collide: readonly (readonly [string, string])[];
    readonly apart: readonly (readonly [string, string])[];
  };
  readonly reservedAggregateNames: {
    readonly canonical: readonly string[];
    readonly reserved: readonly string[];
    readonly allowed: readonly string[];
  };
};

describe('the naming rules, as the Kotlin NameRules and ContextName hold them', () => {
  it.each([
    ["a context's name", TABLE.contextName, isContextName],
    ['a name', TABLE.name, isName],
    ["an aggregate's name", TABLE.aggregateName, isAggregateName],
    ['a code', TABLE.code, isCode],
    ["a name of the framework's own", TABLE.frameworkName, isFrameworkName],
  ] as const)(
    'accepts and refuses %s as the shared table says',
    (_, cases, rule) => {
      expect(cases.accepted.length).toBeGreaterThan(0);
      expect(cases.refused.length).toBeGreaterThan(0);
      expect(cases.accepted.filter(each => !rule(each))).toEqual([]);
      expect(cases.refused.filter(each => rule(each))).toEqual([]);
    },
  );

  it('spells the patterns as the shared table spells them', () => {
    expect(CONTEXT_NAME_PATTERN).toBe(TABLE.contextName.pattern);
    expect(NAME_PATTERN).toBe(TABLE.name.pattern);
    expect(AGGREGATE_NAME_PATTERN).toBe(TABLE.aggregateName.pattern);
    expect(CODE_SEGMENT_PATTERN).toBe(TABLE.code.segmentPattern);
    expect(FRAMEWORK_NAME_PATTERN).toBe(TABLE.frameworkName.pattern);
    expect(RESERVED_AGGREGATE_NAMES).toEqual(
      TABLE.reservedAggregateNames.canonical,
    );
  });

  it('refuses reserved aggregate names and accepts allowed ones as the shared table says', () => {
    expect(TABLE.reservedAggregateNames.reserved.length).toBeGreaterThan(0);
    expect(TABLE.reservedAggregateNames.allowed.length).toBeGreaterThan(0);
    expect(
      TABLE.reservedAggregateNames.reserved.filter(
        each => !isReservedAggregateName(each),
      ),
    ).toEqual([]);
    expect(
      TABLE.reservedAggregateNames.allowed.filter(isReservedAggregateName),
    ).toEqual([]);
  });
});

/** A Manifest of one context `shop` with the parts given. */
function shop(context: Record<string, unknown>): ManifestDocument {
  return {
    format: 1,
    contexts: [{ name: 'shop', ...context }],
  } as unknown as ManifestDocument;
}

const STATE = { schema: '#/$defs/a.State' };

/** The message `checkNames` refuses `manifest` with. */
function refusal(manifest: ManifestDocument): string {
  try {
    checkNames(manifest);
  } catch (error) {
    expect(error).toBeInstanceOf(GeneratorError);
    expect((error as GeneratorError).kind).toBe('specification');
    return (error as Error).message;
  }
  throw new Error('checkNames refused nothing');
}

describe('a Manifest holding a name the compiler refuses', () => {
  it('is refused naming the aggregate, the rule and that the Manifest did not come from the compiler', () => {
    expect(refusal(shop({ aggregates: [{ name: '1st', state: STATE }] }))).toBe(
      "The aggregate \"1st\" of the context shop is not a name: a name starts with a letter and holds only letters, digits, '_' and '-' ([A-Za-z][A-Za-z0-9_-]*), such as order-item; a dot separates a context, an aggregate and a type, and the generated contracts take an identifier from every name. The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it.",
    );
  });

  it('refuses an aggregate name with two separators in a row, naming the run and the rule', () => {
    expect(
      refusal(shop({ aggregates: [{ name: 'order__item', state: STATE }] })),
    ).toBe(
      "The aggregate \"order__item\" of the context shop has two separators in a row, which fold to the \"__\" that joins the context and the aggregate in the names of its storage: an aggregate's name holds no two of '_' and '-' in a row ([A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?). The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it.",
    );
    for (const name of TABLE.aggregateName.refused.filter(isName)) {
      expect(
        () => checkNames(shop({ aggregates: [{ name, state: STATE }] })),
        name,
      ).toThrow(GeneratorError);
    }
  });

  it('accepts partition and refuses reserved built-in aggregate names in any ASCII case', () => {
    for (const name of ['partition', 'Partition', 'PARTITION']) {
      expect(
        () => checkNames(shop({ aggregates: [{ name, state: STATE }] })),
        name,
      ).not.toThrow();
    }
    const reasons: Record<string, string> = {
      schedule: "used by the context's built-in job aggregate",
      snapshot: "used by the context's built-in snapshot rebuild aggregate",
    };
    for (const name of TABLE.reservedAggregateNames.reserved) {
      const canonical = name.toLowerCase();
      expect(
        refusal(shop({ aggregates: [{ name, state: STATE }] })),
        name,
      ).toBe(
        `The aggregate ${JSON.stringify(name)} of the context shop takes the reserved name ${JSON.stringify(canonical)} (${reasons[canonical]}). The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it.`,
      );
    }
  });

  it("is refused naming a command or an event of an aggregate, and a context's command", () => {
    const aggregate = (parts: Record<string, unknown>) =>
      shop({ aggregates: [{ name: 'cart', state: STATE, ...parts }] });
    expect(
      refusal(aggregate({ commands: [{ name: 'Put Item', schema: 'x' }] })),
    ).toContain(
      'The command "Put Item" of the aggregate cart of the context shop is not a name',
    );
    expect(
      refusal(aggregate({ events: [{ name: '', schema: 'x' }] })),
    ).toContain(
      'The event "" of the aggregate cart of the context shop is not a name',
    );
    expect(
      refusal(shop({ commands: [{ name: 'shop.Tick', schema: 'x' }] })),
    ).toContain('The command "shop.Tick" of the context shop is not a name');
  });

  it('is refused naming a command that takes a name the framework reserves and is no system command, as the Manifest merger refuses it', () => {
    // `ManifestMerger`: "command … takes a name the framework reserves
    // (wow.*)". Such a command reached the aggregate's client, which sends
    // it as `shop.cart.wow.shop.Pay` (#7513).
    const pay = { name: 'wow.shop.Pay', schema: 'x' };
    expect(
      refusal(
        shop({ aggregates: [{ name: 'cart', state: STATE, commands: [pay] }] }),
      ),
    ).toBe(
      'The command "wow.shop.Pay" of the aggregate cart of the context shop takes a name the framework reserves (wow.*), which only a system command may. The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it.',
    );
    for (const command of [pay, { ...pay, system: false }]) {
      expect(refusal(shop({ commands: [command] }))).toContain(
        'The command "wow.shop.Pay" of the context shop takes a name the framework reserves (wow.*)',
      );
    }
  });

  it("is refused naming a subscription whose processor's or handler's part is no name", () => {
    for (const name of ['Saga.', '.onPaid', 'Saga.on paid', '...', '']) {
      expect(refusal(shop({ subscriptions: [{ name }] })), name).toContain(
        `The subscription ${JSON.stringify(name)} of the context shop, a processor's name and a handler's joined by a dot, is not a name`,
      );
    }
  });

  it.each([
    ['shop.cart.', 'its last segment is empty (it ends in a dot)'],
    ['.closed', 'its first segment is empty (it starts with a dot)'],
    ['shop..closed', 'its segment 2 is empty (two dots in a row)'],
    ['shop.a b', 'its segment "a b" is not one'],
    ['', 'it is empty'],
  ])(
    'is refused naming the error code %j and what is wrong with it: %s',
    (code, fault) => {
      expect(refusal(shop({ errors: [{ code, status: 422 }] }))).toBe(
        `The error code ${JSON.stringify(code)} of the context shop is not a code: ${fault}; a code is segments joined by dots, each starting with a letter or a digit and holding only letters, digits, '_' and '-' ([A-Za-z0-9][A-Za-z0-9_-]*), such as shop.cart.out-of-stock. The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it.`,
      );
    },
  );

  it("takes the framework's own commands and events, and every name the rule accepts", () => {
    expect(() =>
      checkNames(
        shop({
          aggregates: [
            {
              name: 'order-item',
              state: STATE,
              commands: [
                { name: 'PlaceOrder', schema: 'x' },
                {
                  name: 'wow.lifecycle.DeleteAggregate',
                  schema: 'x',
                  system: true,
                },
              ],
              events: [
                { name: 'OrderPlaced', schema: 'x' },
                { name: 'wow.lifecycle.AggregateDeleted', schema: 'x' },
              ],
            },
          ],
          commands: [
            { name: 'wow.schedule.EnableJob', schema: 'x', system: true },
          ],
          subscriptions: [{ name: 'OrderSaga.onPlaced' }],
          errors: [{ code: 'shop.order-item.404', status: 404 }],
        }),
      ),
    ).not.toThrow();
    // A context that lists none of them has nothing to refuse.
    expect(() => checkNames(shop({}))).not.toThrow();
  });
});

/** The message `checkContexts` refuses `manifest` with. */
function contextsRefusal(manifest: ManifestDocument): string {
  try {
    checkContexts(manifest);
  } catch (error) {
    expect(error).toBeInstanceOf(GeneratorError);
    expect((error as GeneratorError).kind).toBe('specification');
    return (error as Error).message;
  }
  throw new Error('checkContexts refused nothing');
}

/** A Manifest of the contexts named, each holding the aggregates named. */
function contextsOf(
  ...entries: (readonly [string, readonly string[]])[]
): ManifestDocument {
  return {
    format: 1,
    contexts: entries.map(([name, aggregates]) => ({
      name,
      aggregates: aggregates.map(aggregate => ({
        name: aggregate,
        state: STATE,
      })),
    })),
  } as unknown as ManifestDocument;
}

describe("a Manifest's contexts, as the Kotlin reader refuses them", () => {
  it("refuses a context's name the compiler refuses, naming it and the rule", () => {
    expect(contextsRefusal(contextsOf(['eShop', []]))).toBe(
      "The context \"eShop\" is not a context's name: a context's name is lower-case letters, digits and '-', starting with a letter, each '-' between two letters or digits ([a-z][a-z0-9]*(?:-[a-z0-9]+)*), such as eshop-catalog; a dot separates the context from the aggregate in type names such as context.aggregate.Command, and \"__\" in the names of its storage, where '-' is read as '_'. The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it.",
    );
    for (const name of TABLE.contextName.refused) {
      expect(() => checkContexts(contextsOf([name, []])), name).toThrow(
        GeneratorError,
      );
    }
  });

  it('refuses a context listed twice, naming it', () => {
    expect(
      contextsRefusal(contextsOf(['shop', ['cart']], ['shop', ['order']])),
    ).toBe(
      'The context shop is listed twice: a context is listed once in a Manifest, and an aggregate once in its context, as the Wow build writes them. Correct what wrote this Manifest.',
    );
  });

  it('refuses an aggregate listed twice in one context, naming it and its context', () => {
    expect(
      contextsRefusal(
        contextsOf(['other', ['cart']], ['shop', ['cart', 'order', 'cart']]),
      ),
    ).toBe(
      'The aggregate cart of the context shop is listed twice: a context is listed once in a Manifest, and an aggregate once in its context, as the Wow build writes them. Correct what wrote this Manifest.',
    );
  });

  it('names a repeated aggregate as written, whatever characters its name holds', () => {
    // A name is put in the message as it is: `$&` in a string replacement
    // would have stood for the text it replaced.
    expect(contextsRefusal(contextsOf(['shop', ['a$&b', 'a$&b']]))).toBe(
      'The aggregate a$&b of the context shop is listed twice: a context is listed once in a Manifest, and an aggregate once in its context, as the Wow build writes them. Correct what wrote this Manifest.',
    );
  });

  it('takes the names the rule accepts, and one aggregate name in two contexts', () => {
    expect(() =>
      checkContexts(
        contextsOf(
          ...TABLE.contextName.accepted.map(
            name => [name, ['cart', 'order']] as const,
          ),
        ),
      ),
    ).not.toThrow();
    expect(() => checkContexts(contextsOf())).not.toThrow();
  });
});

describe('two aggregates of one generated name, as the Kotlin contract refuses them', () => {
  /** A Manifest of the context `shop` holding the two aggregates named. */
  const pair = (names: readonly [string, string]) =>
    shop({ aggregates: names.map(name => ({ name, state: STATE })) });

  it.each(TABLE.aggregatesOfOneName.collide)(
    'refuses %j beside %j, naming the context and both',
    (first, second) => {
      expect(() => checkNames(pair([first, second]))).not.toThrow();
      expect(() => checkGeneratedNames(pair([first, second]))).toThrow(
        new RegExp(
          `^In shop, the aggregate ${first} and the aggregate ${second} both generate \\S+: name one of them otherwise \\(@Name\\)\\.$`,
        ),
      );
    },
  );

  it.each(TABLE.aggregatesOfOneName.apart)(
    'takes %j beside %j',
    (first, second) => {
      expect(() => checkGeneratedNames(pair([first, second]))).not.toThrow();
    },
  );

  it("names the contract's member two aggregates share when no declaration of theirs is one (errors, errors-aggregate)", () => {
    // Before, both were written as the member `ErrorsAggregate` of the
    // contract, one object literal holding the key twice.
    expect(() =>
      checkGeneratedNames(pair(['errors', 'errors-aggregate'])),
    ).toThrow(
      'In shop, the aggregate errors and the aggregate errors-aggregate both generate ShopContract.ErrorsAggregate: name one of them otherwise (@Name).',
    );
  });
});
