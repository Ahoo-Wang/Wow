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
import { checkGeneratedNames } from '../../src/manifest/names';

type Pairs = readonly (readonly [string, string])[];

/**
 * The cases the Kotlin contract holds too (`:manifest-tools`'
 * `ContractCodesAndCaseTest` reads this file): two error codes of one
 * constant, and two aggregates whose generated names are apart only by case,
 * by the side where the two are files.
 */
const TABLE = JSON.parse(
  readFileSync(new URL('../fixtures/name-rules.json', import.meta.url), 'utf8'),
) as {
  readonly codesOfOneConstant: {
    readonly collide: Pairs;
    readonly apart: Pairs;
  };
  readonly apartOnlyByCase: {
    readonly both: Pairs;
    readonly kotlinOnly: Pairs;
    readonly typeScriptOnly: Pairs;
  };
};

const STATE = { schema: '#/$defs/a.State' };

/** A Manifest of the contexts named, each holding the aggregates named. */
function manifest(
  contexts: Record<string, readonly string[]>,
  codes: readonly string[] = [],
): ManifestDocument {
  return {
    format: 1,
    contexts: Object.entries(contexts).map(([name, aggregates]) => ({
      name,
      aggregates: aggregates.map(each => ({ name: each, state: STATE })),
      errors: codes.map(code => ({ code, status: 422 })),
    })),
  } as unknown as ManifestDocument;
}

/** The message `checkGeneratedNames` refuses `document` with. */
function refusal(document: ManifestDocument): string {
  try {
    checkGeneratedNames(document);
  } catch (error) {
    expect(error).toBeInstanceOf(GeneratorError);
    expect((error as GeneratorError).kind).toBe('specification');
    return (error as Error).message;
  }
  throw new Error('checkGeneratedNames refused nothing');
}

describe('two error codes of one constant, as the Kotlin contract refuses them', () => {
  it("names both codes and the constant of an aggregate's Errors", () => {
    expect(
      refusal(
        manifest({ shop: ['order'] }, [
          'shop.order.invalid-item',
          'shop.order.invalid_item',
        ]),
      ),
    ).toBe(
      'In shop, the error code shop.order.invalid-item and the error code shop.order.invalid_item both generate ShopContract.Order.Errors.INVALID_ITEM: give one of them another code.',
    );
  });

  it("names both codes and the constant of the context's Errors, and an aggregate's by its member of the contract", () => {
    expect(
      refusal(
        manifest({ shop: ['order'] }, ['shop.out-of-stock', 'shop.outOfStock']),
      ),
    ).toBe(
      'In shop, the error code shop.out-of-stock and the error code shop.outOfStock both generate ShopContract.Errors.OUT_OF_STOCK: give one of them another code.',
    );
    expect(
      refusal(
        manifest({ shop: ['errors'] }, ['shop.errors.a-b', 'shop.errors.a_b']),
      ),
    ).toContain('both generate ShopContract.ErrorsAggregate.Errors.A_B:');
  });

  it.each(TABLE.codesOfOneConstant.collide)(
    'refuses %j beside %j',
    (first, second) => {
      expect(refusal(manifest({ shop: ['order'] }, [first, second]))).toMatch(
        new RegExp(
          `^In shop, the error code ${first} and the error code ${second} both generate ShopContract\\.\\S+: give one of them another code\\.$`,
        ),
      );
    },
  );

  it.each(TABLE.codesOfOneConstant.apart)(
    'takes %j beside %j',
    (first, second) => {
      expect(() =>
        checkGeneratedNames(manifest({ shop: ['order'] }, [first, second])),
      ).not.toThrow();
    },
  );

  it('refuses two codes of one constant of a context that lists no aggregate', () => {
    const document = {
      format: 1,
      contexts: [
        {
          name: 'shop',
          errors: [
            { code: 'shop.sold-out', status: 409 },
            { code: 'shop.soldOut', status: 409 },
          ],
        },
      ],
    } as unknown as ManifestDocument;
    expect(refusal(document)).toContain(
      'both generate ShopContract.Errors.SOLD_OUT: give one of them another code.',
    );
  });

  it('takes one code listed twice', () => {
    expect(() =>
      checkGeneratedNames(
        manifest({ shop: ['order'] }, ['shop.closed', 'shop.closed']),
      ),
    ).not.toThrow();
  });
});

describe('two directories apart only by case', () => {
  it('refuses two aggregates of one context, naming both and their directories', () => {
    expect(refusal(manifest({ shop: ['orderItem', 'orderitem'] }))).toBe(
      'The directories shop/orderItem of the aggregate orderItem and shop/orderitem of the aggregate orderitem are apart only by case, and are one directory on a file system that folds case: name one of them otherwise (@Name).',
    );
  });

  it('refuses two contexts, naming both, and takes aggregates of one name in two contexts', () => {
    expect(refusal(manifest({ shopAdmin: ['order'], shopadmin: [] }))).toBe(
      'The directories shopAdmin of the context shopAdmin and shopadmin of the context shopadmin are apart only by case, and are one directory on a file system that folds case: name one of the contexts otherwise.',
    );
    expect(() =>
      checkGeneratedNames(manifest({ shop: ['order'], billing: ['order'] })),
    ).not.toThrow();
  });

  it.each([
    ...TABLE.apartOnlyByCase.both,
    ...TABLE.apartOnlyByCase.typeScriptOnly,
  ])('refuses the aggregates %j and %j', (first, second) => {
    expect(refusal(manifest({ shop: [first, second] }))).toContain(
      `The directories shop/${first} of the aggregate ${first} and shop/${second} of the aggregate ${second} are apart only by case`,
    );
  });

  it.each(TABLE.apartOnlyByCase.kotlinOnly)(
    'takes the aggregates %j and %j, whose directories differ by more than case',
    (first, second) => {
      expect(() =>
        checkGeneratedNames(manifest({ shop: [first, second] })),
      ).not.toThrow();
    },
  );
});
