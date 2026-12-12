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

import { existsSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, expectTypeOf, it } from 'vitest';
import * as errorsEntry from '../src/errors.js';
import * as rootEntry from '../src/index.js';
import { rememberRequestId } from '../src/problem.js';
import { commandResultOf } from '../src/testing.js';
import { CommandResultStatus, type RefusedResult } from '../src/wire.js';

describe('@ahoo-wang/wow-client/errors', () => {
  it('shares the exact class and function identities with the root entry', () => {
    expect(errorsEntry.WowProblemError).toBe(rootEntry.WowProblemError);
    expect(errorsEntry.CommandRejectedError).toBe(
      rootEntry.CommandRejectedError,
    );
    expect(errorsEntry.isWowProblemError).toBe(rootEntry.isWowProblemError);
    expect(errorsEntry.isCommandRejectedError).toBe(
      rootEntry.isCommandRejectedError,
    );
    expect(errorsEntry.isProblem).toBe(rootEntry.isProblem);
    expect(errorsEntry.readProblem).toBe(rootEntry.readProblem);
    expect(errorsEntry.toWowProblemError).toBe(rootEntry.toWowProblemError);
    expect(errorsEntry.retryOf).toBe(rootEntry.retryOf);
    expect(errorsEntry.requestIdOf).toBe(rootEntry.requestIdOf);
    expect(errorsEntry.FrameworkErrorCodes).toBe(rootEntry.FrameworkErrorCodes);
  });

  it('guards WowProblemError and CommandRejectedError without false positives', () => {
    const problemError = new rootEntry.WowProblemError({
      type: 'urn:wow:error:wow.command.busy',
      title: 'Command busy',
      status: 429,
      code: errorsEntry.FrameworkErrorCodes.COMMAND_BUSY,
    });
    const refused = commandResultOf(
      {
        type: { context: 'shop', name: 'order' },
        tenantId: 't1',
        id: 'o1',
      },
      {
        status: CommandResultStatus.REJECTED,
        error: {
          code: 'order.already-paid',
          message: 'Order already paid',
        },
      },
    ) as RefusedResult;
    const rejectedError = new rootEntry.CommandRejectedError(refused);

    expect(errorsEntry.isWowProblemError(problemError)).toBe(true);
    expect(errorsEntry.isWowProblemError(rejectedError)).toBe(false);
    expect(errorsEntry.isCommandRejectedError(rejectedError)).toBe(true);
    expect(errorsEntry.isCommandRejectedError(problemError)).toBe(false);

    // Narrowing works at the type level.
    const unknownValue: unknown = problemError;
    if (errorsEntry.isWowProblemError(unknownValue)) {
      expectTypeOf(unknownValue).toEqualTypeOf<errorsEntry.WowProblemError>();
      expect(unknownValue.status).toBe(429);
    }
    const unknownRejection: unknown = rejectedError;
    if (errorsEntry.isCommandRejectedError(unknownRejection)) {
      expectTypeOf(
        unknownRejection,
      ).toEqualTypeOf<errorsEntry.CommandRejectedError>();
      expect(unknownRejection.code).toBe('order.already-paid');
    }

    // Non-instances (duck-typed objects, wrapped causes, plain errors, primitives) are rejected.
    for (const value of [
      null,
      undefined,
      'WowProblemError',
      42,
      new Error('plain'),
      { name: 'WowProblemError', status: 500 },
      { name: 'CommandRejectedError', code: 'x' },
      { cause: problemError },
      { cause: rejectedError },
    ]) {
      expect(errorsEntry.isWowProblemError(value)).toBe(false);
      expect(errorsEntry.isCommandRejectedError(value)).toBe(false);
    }
  });

  it('shares the requestIdOf registry across root and /errors', () => {
    const networkError = new Error('connection reset');
    rememberRequestId(networkError, 'req-9053');
    expect(errorsEntry.requestIdOf(networkError)).toBe('req-9053');
    expect(rootEntry.requestIdOf(networkError)).toBe('req-9053');
  });

  it('builds dist/errors.es.js without pulling CommandClient, query clients, or fetcher packages', () => {
    const entryUrl = new URL('../dist/errors.es.js', import.meta.url);
    expect(existsSync(fileURLToPath(entryUrl))).toBe(true);

    const seen = new Set<string>();
    const pending: URL[] = [entryUrl];
    const contents: string[] = [];
    while (pending.length > 0) {
      const current = pending.pop()!;
      if (seen.has(current.href)) continue;
      seen.add(current.href);
      const code = readFileSync(current, 'utf8');
      contents.push(code);
      for (const [, relative] of code.matchAll(
        /(?:from\s*|require\()["'](\.\.?\/[^"']+)["']/g,
      )) {
        pending.push(new URL(relative, current));
      }
    }

    const combined = contents.join('\n');
    expect(combined).not.toMatch(/@ahoo-wang\/fetcher/);
    expect(combined).not.toMatch(/reflect-metadata/);
    for (const clientClass of [
      'CommandClient',
      'QueryModelClient',
      'SnapshotQueryClient',
      'EventQueryClient',
      'DatasetClient',
      'StateClient',
      'ServiceRoutes',
    ]) {
      expect(combined).not.toContain(clientClass);
    }
  });
});
