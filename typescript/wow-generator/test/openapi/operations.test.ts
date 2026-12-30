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

import { describe, expect, it } from 'vitest';
import {
  inPathOrder,
  operationEndpointComparator,
  type OperationEndpoint,
} from '../../src/openapi/operations';

describe('operations', () => {
  describe('operationEndpointComparator', () => {
    it('should return 0 when both operations have no operationId, path, or method', () => {
      const left: OperationEndpoint = {
        method: '' as OperationEndpoint['method'],
        operation: { responses: {} },
        path: '',
      };
      const right: OperationEndpoint = {
        method: '' as OperationEndpoint['method'],
        operation: { responses: {} },
        path: '',
      };

      const result = operationEndpointComparator(left, right);
      expect(result).toBe(0);
    });

    it('should compare by operationId when both operations have operationId', () => {
      const left: OperationEndpoint = {
        method: 'get',
        operation: { operationId: 'getUser', responses: {} },
        path: '/users',
      };
      const right: OperationEndpoint = {
        method: 'get',
        operation: { operationId: 'createUser', responses: {} },
        path: '/users',
      };

      const result = operationEndpointComparator(left, right);
      expect(result).toBeGreaterThan(0); // 'getUser' > 'createUser'
    });

    it('should return negative when left operationId comes before right operationId', () => {
      const left: OperationEndpoint = {
        method: 'get',
        operation: { operationId: 'createUser', responses: {} },
        path: '/users',
      };
      const right: OperationEndpoint = {
        method: 'get',
        operation: { operationId: 'getUser', responses: {} },
        path: '/users',
      };

      const result = operationEndpointComparator(left, right);
      expect(result).toBeLessThan(0); // 'createUser' < 'getUser'
    });

    it('should compare by path when neither operation has operationId but both have path', () => {
      const left: OperationEndpoint = {
        method: 'get',
        operation: { responses: {} },
        path: '/users',
      };
      const right: OperationEndpoint = {
        method: 'get',
        operation: { responses: {} },
        path: '/posts',
      };

      const result = operationEndpointComparator(left, right);
      expect(result).toBeGreaterThan(0); // '/users' > '/posts'
    });

    it('should compare by method when neither operation has operationId or path but both have method', () => {
      const left: OperationEndpoint = {
        method: 'post',
        operation: { responses: {} },
        path: '',
      };
      const right: OperationEndpoint = {
        method: 'get',
        operation: { responses: {} },
        path: '',
      };

      const result = operationEndpointComparator(left, right);
      expect(result).toBeGreaterThan(0); // 'post' > 'get'
    });

    it('should prioritize operationId over path and method', () => {
      const left: OperationEndpoint = {
        method: 'get',
        operation: { operationId: 'getUser', responses: {} },
        path: '/users',
      };
      const right: OperationEndpoint = {
        method: 'post',
        operation: { responses: {} },
        path: '/posts',
      };

      const result = operationEndpointComparator(left, right);
      // Should compare by operationId, not by path or method
      expect(result).toBeGreaterThan(0); // 'getUser' > undefined operationId
    });

    it('should prioritize path over method when no operationId', () => {
      const left: OperationEndpoint = {
        method: 'get',
        operation: { responses: {} },
        path: '/users',
      };
      const right: OperationEndpoint = {
        method: 'post',
        operation: { responses: {} },
        path: '/posts',
      };

      const result = operationEndpointComparator(left, right);
      // Should compare by path, not by method
      expect(result).toBeGreaterThan(0); // '/users' > '/posts'
    });

    it('should handle undefined operationId gracefully', () => {
      const left: OperationEndpoint = {
        method: 'get',
        operation: { operationId: 'getUser', responses: {} },
        path: '/users',
      };
      const right: OperationEndpoint = {
        method: 'get',
        operation: { responses: {} },
        path: '/users',
      };

      const result = operationEndpointComparator(left, right);
      expect(result).toBe(0);
    });

    it('should handle empty strings as equivalent to undefined', () => {
      const left: OperationEndpoint = {
        method: 'get',
        operation: { operationId: '', responses: {} },
        path: '/users',
      };
      const right: OperationEndpoint = {
        method: 'get',
        operation: { responses: {} },
        path: '/posts',
      };

      const result = operationEndpointComparator(left, right);
      // Both have no operationId (empty string is falsy), so compare by path
      expect(result).toBeGreaterThan(0); // '/users' > '/posts'
    });
  });

  describe('inPathOrder', () => {
    it('orders parameters as the path holds them, the ones it does not hold last in their order', () => {
      const names = (path: string, parameters: string[]) =>
        inPathOrder(
          path,
          parameters.map(name => ({ name })),
        ).map(({ name }) => name);
      expect(
        names('/cart/{id}/{customerId}/{mockEnum}', [
          'customerId',
          'id',
          'mockEnum',
        ]),
      ).toEqual(['id', 'customerId', 'mockEnum']);
      expect(names('/a/{b}', ['x', 'b', 'y'])).toEqual(['b', 'x', 'y']);
      expect(names('/a/{idx}/{id}', ['id', 'idx'])).toEqual(['idx', 'id']);
    });
  });
});
