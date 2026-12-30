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

import type { Operation } from '@ahoo-wang/fetcher-openapi';
import { describe, expect, it } from 'vitest';
import { resolveMethodName } from '../../src/analysis/clientNames';

/** An operation of the document, given what its name is read from. */
function operation(members: Record<string, string>): Operation {
  return { responses: {}, ...members };
}

describe('client names', () => {
  describe('resolveMethodName', () => {
    it.each([
      ['getUserProfile', 'getUserProfile'],
      ['delete_user_by_id', 'deleteUserById'],
      ['get_user_by_id', 'getUserById'],
      ['getUser_1', 'getUser1'],
      ['users.list', 'list'],
      ['user.getProfile', 'getProfile'],
      ['example.cart.add_cart_item', 'addCartItem'],
      ['create', 'create'],
      ['1st-step', '_1stStep'],
      ['thing.toJSON', 'toJson'],
    ])('names %s %s', (operationId, methodName) => {
      expect(resolveMethodName(operation({ operationId }))).toBe(methodName);
    });

    it('prefers the configured name, then x-fetcher-method', () => {
      const named = operation({
        'x-fetcher-method': 'customMethod',
        operationId: 'user.getProfile',
      });
      expect(resolveMethodName(named)).toBe('customMethod');
      expect(resolveMethodName(named, 'configured')).toBe('configured');
    });

    it('accepts a reserved word, which may name a method', () => {
      expect(
        resolveMethodName(operation({ 'x-fetcher-method': 'delete' })),
      ).toBe('delete');
    });

    it('rejects an explicit name that is not a method name', () => {
      expect(() =>
        resolveMethodName(
          operation({
            operationId: 'users.list',
            'x-fetcher-method': 'list users',
          }),
        ),
      ).toThrow(
        'x-fetcher-method of users.list is "list users", which is not a valid method name.',
      );
    });

    it('returns undefined without an operationId', () => {
      expect(resolveMethodName(operation({}))).toBeUndefined();
    });
  });
});
