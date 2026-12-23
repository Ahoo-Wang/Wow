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
import { CommandResultStatus, Stage, type RefusedResult } from '../src/wire.js';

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
    expect(errorsEntry.httpStatusOf).toBe(rootEntry.httpStatusOf);
    expect(errorsEntry.problemOf).toBe(rootEntry.problemOf);
    expect(errorsEntry.violationsMessage).toBe(rootEntry.violationsMessage);
    expect(errorsEntry.isNotFoundProblem).toBe(rootEntry.isNotFoundProblem);
    expect(errorsEntry.settlesCommand).toBe(rootEntry.settlesCommand);
    expect(errorsEntry.failedAfterCommand).toBe(rootEntry.failedAfterCommand);
    expect(errorsEntry.extractWowError).toBe(rootEntry.extractWowError);
    expect(errorsEntry.partitionViolations).toBe(rootEntry.partitionViolations);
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

  describe('cause-chain error helpers', () => {
    const withCause = (
      message: string,
      cause: unknown,
    ): Error & { cause: unknown } =>
      Object.assign(new Error(message), { cause });

    const makeRefused = (
      status: CommandResultStatus,
      error?: {
        code: string;
        message: string;
        violations?: { path: string; code: string; message: string }[];
      },
    ): RefusedResult =>
      commandResultOf(
        {
          type: { context: 'shop', name: 'order' },
          tenantId: 't1',
          id: 'o1',
        },
        {
          status,
          ...(error ? { error } : {}),
        },
      ) as RefusedResult;

    it('httpStatusOf extracts status from WowProblemError, CommandRejectedError, responses, and nested causes', () => {
      const problemErr = new errorsEntry.WowProblemError({
        type: 'urn:wow:error:wow.query.not-found',
        title: 'Not found',
        status: 404,
        code: errorsEntry.FrameworkErrorCodes.QUERY_NOT_FOUND,
      });
      expect(errorsEntry.httpStatusOf(problemErr)).toBe(404);
      expectTypeOf(errorsEntry.httpStatusOf(problemErr)).toEqualTypeOf<
        number | undefined
      >();

      const wrapped = withCause('load failed', withCause('mid', problemErr));
      expect(errorsEntry.httpStatusOf(wrapped)).toBe(404);

      const rejectedWithProblem = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.invalid',
          message: 'Invalid',
        }),
        {
          problem: {
            type: 'urn:wow:error:order.invalid',
            title: 'Invalid',
            status: 422,
            code: 'order.invalid',
          },
        },
      );
      expect(errorsEntry.httpStatusOf(rejectedWithProblem)).toBe(422);

      const rejectedWithoutProblem = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.invalid',
          message: 'Invalid',
        }),
        { cause: { status: 409 } },
      );
      expect(errorsEntry.httpStatusOf(rejectedWithoutProblem)).toBe(409);

      expect(
        errorsEntry.httpStatusOf({ exchange: { response: { status: 503 } } }),
      ).toBe(503);
      expect(errorsEntry.httpStatusOf({ response: { status: 502 } })).toBe(502);
      expect(errorsEntry.httpStatusOf({ problem: { status: 400 } })).toBe(400);
      expect(
        errorsEntry.httpStatusOf({ exchange: { error: problemErr } }),
      ).toBe(404);

      // Non-finite statuses are ignored and walking continues.
      expect(
        errorsEntry.httpStatusOf({
          status: Number.NaN,
          cause: { status: 500 },
        }),
      ).toBe(500);
      expect(
        errorsEntry.httpStatusOf({ status: Number.POSITIVE_INFINITY }),
      ).toBeUndefined();
      expect(errorsEntry.httpStatusOf(null)).toBeUndefined();
      expect(errorsEntry.httpStatusOf(undefined)).toBeUndefined();
      expect(errorsEntry.httpStatusOf(404)).toBeUndefined();
      expect(errorsEntry.httpStatusOf('404')).toBeUndefined();
      expect(errorsEntry.httpStatusOf(new Error('plain'))).toBeUndefined();
    });

    it('problemOf extracts Problem from WowProblemError, CommandRejectedError, embedded problem, raw Problem, and causes', () => {
      const problem: errorsEntry.Problem = {
        type: 'urn:wow:error:wow.command.invalid',
        title: 'Invalid command',
        status: 400,
        code: errorsEntry.FrameworkErrorCodes.COMMAND_INVALID,
        detail: 'Amount must be positive',
      };
      const problemErr = new errorsEntry.WowProblemError(problem);
      expect(errorsEntry.problemOf(problemErr)).toEqual(problem);
      expectTypeOf(errorsEntry.problemOf(problemErr)).toEqualTypeOf<
        errorsEntry.Problem | undefined
      >();

      // Custom Error subclass carrying a numeric status does NOT shadow an inner Problem in cause.
      const outerWithStatus = Object.assign(withCause('outer', problemErr), {
        status: 400,
      });
      expect(errorsEntry.problemOf(outerWithStatus)).toEqual(problem);

      const rejectedWithProblem = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.invalid',
          message: 'Invalid',
        }),
        { problem },
      );
      expect(errorsEntry.problemOf(rejectedWithProblem)).toEqual(problem);

      const rejectedNoProblem = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.invalid',
          message: 'Invalid',
        }),
      );
      expect(errorsEntry.problemOf(rejectedNoProblem)).toBeUndefined();

      // Fetcher HttpStatusValidationError shape: an Error with `.problem`.
      const statusValidationErr = Object.assign(new Error('HTTP 400'), {
        problem,
      });
      expect(errorsEntry.problemOf(statusValidationErr)).toEqual(problem);

      // Raw Problem passed directly or inside cause / exchange.error.
      expect(errorsEntry.problemOf(problem)).toEqual(problem);
      expect(errorsEntry.problemOf({ exchange: { error: problem } })).toEqual(
        problem,
      );

      expect(errorsEntry.problemOf(new Error('plain'))).toBeUndefined();
      expect(errorsEntry.problemOf(null)).toBeUndefined();
      expect(errorsEntry.problemOf('problem')).toBeUndefined();
    });

    it('violationsMessage extracts, trims, deduplicates, and joins violation messages across all shapes', () => {
      const violations: errorsEntry.Violation[] = [
        { path: 'amount', code: 'min', message: '  Amount must be positive  ' },
        { path: 'total', code: 'min', message: 'Amount must be positive' },
        { path: 'blank', code: 'empty', message: '   ' },
        { path: 'currency', code: 'required', message: 'Currency is required' },
      ];

      expect(errorsEntry.violationsMessage(violations)).toBe(
        'Amount must be positive; Currency is required',
      );
      expect(errorsEntry.violationsMessage(violations, '；')).toBe(
        'Amount must be positive；Currency is required',
      );
      expectTypeOf(errorsEntry.violationsMessage(violations)).toEqualTypeOf<
        string | undefined
      >();

      const problemErr = new errorsEntry.WowProblemError({
        type: 'urn:wow:error:wow.command.invalid',
        title: 'Invalid',
        status: 400,
        code: errorsEntry.FrameworkErrorCodes.COMMAND_INVALID,
        violations,
      });
      expect(errorsEntry.violationsMessage(problemErr)).toBe(
        'Amount must be positive; Currency is required',
      );
      expect(
        errorsEntry.violationsMessage(withCause('wrapped', problemErr)),
      ).toBe('Amount must be positive; Currency is required');

      const rejectedWithProblemViolations =
        new errorsEntry.CommandRejectedError(
          makeRefused(CommandResultStatus.REJECTED, {
            code: 'order.invalid',
            message: 'Rejected',
            violations: [{ path: 'a', code: 'c', message: 'From result' }],
          }),
          {
            problem: {
              type: 'urn:wow:error:order.invalid',
              title: 'Invalid',
              status: 400,
              code: 'order.invalid',
              violations: [{ path: 'b', code: 'c', message: 'From problem' }],
            },
          },
        );
      expect(errorsEntry.violationsMessage(rejectedWithProblemViolations)).toBe(
        'From problem',
      );

      const rejectedResultOnly = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.invalid',
          message: 'Rejected',
          violations: [{ path: 'a', code: 'c', message: 'From result' }],
        }),
      );
      expect(errorsEntry.violationsMessage(rejectedResultOnly)).toBe(
        'From result',
      );

      const failedErr = new errorsEntry.CommandFailedError(
        makeRefused(CommandResultStatus.FAILED, {
          code: 'wow.command.failed',
          message: 'Failed',
          violations: [{ path: 'x', code: 'y', message: 'Failed field' }],
        }),
      );
      expect(errorsEntry.violationsMessage(failedErr)).toBe('Failed field');

      // Outer empty violations falls through to cause.
      expect(
        errorsEntry.violationsMessage({
          violations: [],
          cause: {
            problem: {
              violations: [{ path: 'p', code: 'c', message: 'Inner' }],
            },
          },
        }),
      ).toBe('Inner');
      expect(
        errorsEntry.violationsMessage({
          error: {
            violations: [{ path: 'p', code: 'c', message: 'From error' }],
          },
        }),
      ).toBe('From error');

      // Malformed / empty / blank entries return undefined.
      expect(errorsEntry.violationsMessage([])).toBeUndefined();
      expect(
        errorsEntry.violationsMessage([
          null,
          { message: '   ' },
          { message: 123 },
        ]),
      ).toBeUndefined();
      expect(errorsEntry.violationsMessage(new Error('none'))).toBeUndefined();
      expect(errorsEntry.violationsMessage(undefined)).toBeUndefined();
    });

    it('isNotFoundProblem recognizes 404, QUERY_NOT_FOUND, and AGGREGATE_NOT_FOUND along causes', () => {
      const queryNotFound = new errorsEntry.WowProblemError({
        type: 'urn:wow:error:wow.query.not-found',
        title: 'No matching record',
        status: 404,
        code: errorsEntry.FrameworkErrorCodes.QUERY_NOT_FOUND,
      });
      const aggregateNotFound = new errorsEntry.WowProblemError({
        type: 'urn:wow:error:wow.aggregate.not-found',
        title: 'Aggregate not found',
        status: 404,
        code: errorsEntry.FrameworkErrorCodes.AGGREGATE_NOT_FOUND,
      });
      const bare404 = new errorsEntry.WowProblemError({
        type: 'about:blank',
        title: 'Not Found',
        status: 404,
      });
      const rejectedNotFound = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: errorsEntry.FrameworkErrorCodes.AGGREGATE_NOT_FOUND,
          message: 'Missing',
        }),
      );
      const forbidden = new errorsEntry.WowProblemError({
        type: 'urn:wow:error:wow.auth.forbidden',
        title: 'Forbidden',
        status: 403,
        code: errorsEntry.FrameworkErrorCodes.AUTH_FORBIDDEN,
      });

      expect(errorsEntry.isNotFoundProblem(queryNotFound)).toBe(true);
      expect(errorsEntry.isNotFoundProblem(aggregateNotFound)).toBe(true);
      expect(errorsEntry.isNotFoundProblem(bare404)).toBe(true);
      expect(errorsEntry.isNotFoundProblem(rejectedNotFound)).toBe(true);
      expect(
        errorsEntry.isNotFoundProblem(withCause('outer', queryNotFound)),
      ).toBe(true);
      expect(
        errorsEntry.isNotFoundProblem(withCause('outer', rejectedNotFound)),
      ).toBe(true);
      expect(
        errorsEntry.isNotFoundProblem({
          problem: { code: errorsEntry.FrameworkErrorCodes.QUERY_NOT_FOUND },
        }),
      ).toBe(true);
      expect(
        errorsEntry.isNotFoundProblem({
          error: { code: errorsEntry.FrameworkErrorCodes.AGGREGATE_NOT_FOUND },
        }),
      ).toBe(true);
      expect(
        errorsEntry.isNotFoundProblem({
          exchange: { response: { status: 404 } },
        }),
      ).toBe(true);
      expect(
        errorsEntry.isNotFoundProblem({
          code: errorsEntry.FrameworkErrorCodes.QUERY_NOT_FOUND,
        }),
      ).toBe(true);

      expect(errorsEntry.isNotFoundProblem(forbidden)).toBe(false);
      expect(errorsEntry.isNotFoundProblem(new Error('network'))).toBe(false);
      expect(errorsEntry.isNotFoundProblem(null)).toBe(false);
      expect(errorsEntry.isNotFoundProblem(404)).toBe(false);
    });

    // Shared rows with Kotlin `ProblemsTest` (`PeerProblem.notTaken`).
    it.each<[boolean, string, number, Record<string, unknown>]>([
      [true, 'its own code', 422, { code: 'shop.full', retry: 'none' }],
      [true, 'a framework code', 409, { code: 'wow.command.request-voided' }],
      [true, 'its type alone', 400, { type: 'urn:wow:error:shop.full' }],
      [true, 'a code of http', 422, { code: 'http.down', retry: 'none' }],
      [false, 'a retry', 503, { code: 'shop.busy', retry: 'same-request' }],
      [false, 'an unknown outcome', 503, { code: 'wow.command.unknown' }],
      [false, 'a rate limit', 429, { code: 'wow.request.rate-limited' }],
      [false, 'no node reached', 503, { code: 'wow.peer.unavailable' }],
      [false, 'a 401', 401, { code: 'wow.auth.unauthenticated' }],
      [false, 'a 403', 403, { code: 'shop.closed', retry: 'none' }],
      [false, 'no code', 500, { retry: 'none' }],
      [false, "a gateway's code", 400, { code: 'Request.Invalid' }],
      [false, "a gateway's 404", 404, { code: 'NOT_FOUND' }],
      [false, "a gateway's 409", 409, { code: 'CONFLICT' }],
      [false, "a peer's status", 404, { code: 'http.404', retry: 'none' }],
    ])(
      'settlesCommand is %s for an answer with %s (#10541)',
      (settles, _what, status, members) => {
        const problem = { type: 'about:blank', title: 'x', status, ...members };
        expect(
          errorsEntry.settlesCommand(new errorsEntry.WowProblemError(problem)),
        ).toBe(settles);
      },
    );

    it("settlesCommand takes a command's result, unless it is one to the caller, and no lost answer (#10541)", () => {
      const refused = { code: 'shop.full', message: 'Full' };
      const rejected = makeRefused(CommandResultStatus.REJECTED, refused);
      const failed = makeRefused(CommandResultStatus.FAILED, refused);
      const { CommandFailedError, CommandRejectedError } = errorsEntry;
      const forbidden = { type: 'about:blank', title: 'x', status: 403 };
      expect(
        [
          new CommandRejectedError(rejected),
          new CommandFailedError(failed),
          new CommandRejectedError(rejected, { problem: forbidden }),
          new TypeError('Failed to fetch'),
          undefined,
        ].map(errorsEntry.settlesCommand),
      ).toEqual([true, true, false, false, false]);
    });

    const { FAILED, REJECTED } = CommandResultStatus;
    const HANDLED = { stage: Stage.HANDLED, context: 'shop' };
    const PARKED = errorsEntry.FrameworkErrorCodes.SUBSCRIPTION_PARKED;
    type Ended = Partial<RefusedResult> & { status: CommandResultStatus };
    it.each<[boolean, string, string, Ended]>([
      [true, 'held back, not committed yet', PARKED, { status: FAILED }],
      [true, 'parked', PARKED, { status: FAILED, hop: HANDLED }],
      [true, 'a handler', 'shop.down', { status: FAILED, hop: HANDLED }],
      [true, 'a handler', 'shop.no', { status: REJECTED, hop: HANDLED }],
      [true, "a saga's", 'shop.no', { status: REJECTED, commandId: 'c-2' }],
      [false, 'its own', 'shop.full', { status: REJECTED }],
      [false, 'its own', 'wow.command.failed', { status: FAILED }],
      // One of no correlation id says nothing of a saga.
      [false, 'its own', 'a.b', { status: FAILED, correlationId: undefined }],
    ])(
      'failedAfterCommand is %s for %s (%s), whose id settlesCommand keeps just then (#10541)',
      (after, _what, code, ended) => {
        const result = {
          ...makeRefused(ended.status, { code, message: 'Said' }),
          ...ended,
        } as RefusedResult;
        const problem = { type: 'about:blank', title: 'x', status: 500, code };
        const { CommandFailedError, CommandRejectedError } = errorsEntry;
        for (const error of [
          new errorsEntry.WowProblemError({
            ...problem,
            retry: 'none',
            result,
          }),
          result.status === REJECTED
            ? new CommandRejectedError(result)
            : new CommandFailedError(result),
        ]) {
          expect(errorsEntry.failedAfterCommand(error)).toBe(after);
          expect(errorsEntry.settlesCommand(error)).toBe(!after);
        }
      },
    );

    it('failedAfterCommand says nothing of an outcome that is unknown, nor of what holds no result', () => {
      const { WowProblemError } = errorsEntry;
      const problem = { type: 'about:blank', title: 'x', status: 504 };
      const ranOut = {
        ...makeRefused(FAILED, { code: 'wow.wait.timeout', message: 'x' }),
        hop: HANDLED,
      } as RefusedResult;
      const nothing = null as unknown as RefusedResult;
      expect(
        [
          new WowProblemError({
            ...problem,
            code: 'wow.wait.timeout',
            result: ranOut,
          }),
          new WowProblemError({ ...problem, code: 'wow.command.unknown' }),
          new WowProblemError({ ...problem, code: 'DOWN', result: nothing }),
          new TypeError('Failed to fetch'),
          undefined,
        ].map(errorsEntry.failedAfterCommand),
      ).toEqual([false, false, false, false, false]);
    });

    it('terminates safely on self-referential and mutual cause / exchange cycles', () => {
      const selfCycle: Record<string, unknown> = { message: 'loop' };
      selfCycle.cause = selfCycle;
      selfCycle.exchange = { error: selfCycle };

      const a: Record<string, unknown> = { name: 'A' };
      const b: Record<string, unknown> = { name: 'B', cause: a };
      a.cause = b;

      for (const cyclic of [selfCycle, a]) {
        expect(errorsEntry.httpStatusOf(cyclic)).toBeUndefined();
        expect(errorsEntry.problemOf(cyclic)).toBeUndefined();
        expect(errorsEntry.violationsMessage(cyclic)).toBeUndefined();
        expect(errorsEntry.isNotFoundProblem(cyclic)).toBe(false);
      }

      // Cycle containing a real problem still finds it without looping.
      const foundProblem: errorsEntry.Problem = {
        type: 'urn:wow:error:wow.query.not-found',
        title: 'Not found',
        status: 404,
        code: errorsEntry.FrameworkErrorCodes.QUERY_NOT_FOUND,
        violations: [{ path: 'id', code: 'missing', message: 'No such item' }],
      };
      const node1: Record<string, unknown> = {};
      const node2: Record<string, unknown> = {
        cause: node1,
        problem: foundProblem,
      };
      node1.cause = node2;

      expect(errorsEntry.httpStatusOf(node1)).toBe(404);
      expect(errorsEntry.problemOf(node1)).toEqual(foundProblem);
      expect(errorsEntry.violationsMessage(node1)).toBe('No such item');
      expect(errorsEntry.isNotFoundProblem(node1)).toBe(true);
    });

    it('extractWowError normalizes WowProblemError, CommandRejectedError, CommandFailedError, nested causes, and fallbacks', () => {
      const violations: errorsEntry.Violation[] = [
        { path: 'amount', code: 'min', message: 'Amount must be positive' },
      ];
      const problemErr = new errorsEntry.WowProblemError({
        type: 'urn:wow:error:wow.command.invalid',
        title: 'Invalid command',
        detail: 'Command failed validation',
        status: 400,
        code: errorsEntry.FrameworkErrorCodes.COMMAND_INVALID,
        violations,
      });
      expect(errorsEntry.extractWowError(problemErr)).toEqual({
        code: errorsEntry.FrameworkErrorCodes.COMMAND_INVALID,
        detail: 'Command failed validation',
        message: 'Command failed validation',
        status: 400,
        violations,
      });
      expectTypeOf(
        errorsEntry.extractWowError(problemErr),
      ).toEqualTypeOf<errorsEntry.ExtractedWowError>();

      // Wrapped inside a generic Error: inner Wow rejection wins over outer message.
      const rejected = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.insufficient-stock',
          message: 'Insufficient stock',
          violations: [
            {
              path: 'items[0].quantity',
              code: 'max',
              message: 'Exceeds stock',
            },
          ],
        }),
        {
          problem: {
            type: 'urn:wow:error:order.insufficient-stock',
            title: 'Rejected',
            status: 409,
            code: 'order.insufficient-stock',
          },
        },
      );
      expect(
        errorsEntry.extractWowError(withCause('submit failed', rejected)),
      ).toEqual({
        code: 'order.insufficient-stock',
        message: 'Insufficient stock',
        status: 409,
        violations: [
          { path: 'items[0].quantity', code: 'max', message: 'Exceeds stock' },
        ],
      });

      // Rejected with problem.detail overrides error.message.
      const rejectedWithDetail = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.invalid',
          message: 'Generic',
        }),
        {
          problem: {
            type: 'urn:wow:error:order.invalid',
            title: 'Invalid',
            detail: 'Detailed reason',
            status: 422,
            code: 'order.invalid',
            violations,
          },
        },
      );
      expect(errorsEntry.extractWowError(rejectedWithDetail)).toEqual({
        code: 'order.invalid',
        detail: 'Detailed reason',
        message: 'Detailed reason',
        status: 422,
        violations,
      });

      // CommandFailedError with and without error payload.
      const failed = new errorsEntry.CommandFailedError(
        makeRefused(CommandResultStatus.FAILED, {
          code: 'wow.storage.unavailable',
          message: 'Storage unavailable',
          violations,
        }),
      );
      expect(errorsEntry.extractWowError(failed)).toEqual({
        code: 'wow.storage.unavailable',
        message: 'Storage unavailable',
        violations,
      });
      const failedBare = new errorsEntry.CommandFailedError({
        ...makeRefused(CommandResultStatus.FAILED),
        error: null,
      });
      expect(errorsEntry.extractWowError(failedBare)).toMatchObject({
        code: errorsEntry.FrameworkErrorCodes.COMMAND_FAILED,
        violations: [],
      });
      expect(errorsEntry.extractWowError(failedBare).message).toContain(
        'failed the command',
      );

      // CommandRejectedError fallback branches: blank error.message -> problem.title -> error.message.
      const rejectedTitleFallback = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.locked',
          message: '   ',
        }),
        {
          problem: {
            type: 'urn:wow:error:order.locked',
            title: 'Order locked',
            status: 409,
            code: 'order.locked',
          },
        },
      );
      expect(errorsEntry.extractWowError(rejectedTitleFallback)).toEqual({
        code: 'order.locked',
        message: 'Order locked',
        status: 409,
        violations: [],
      });
      const rejectedMessageFallback = new errorsEntry.CommandRejectedError(
        makeRefused(CommandResultStatus.REJECTED, {
          code: 'order.locked',
          message: '   ',
        }),
      );
      expect(
        errorsEntry.extractWowError(rejectedMessageFallback).message,
      ).toContain('rejected the command');

      // WowProblemError fallback branches: title-only and blank title/detail -> Error.message.
      const problemTitleOnly = new errorsEntry.WowProblemError({
        type: 'urn:wow:error:wow.command.busy',
        title: 'Busy',
        status: 429,
        code: errorsEntry.FrameworkErrorCodes.COMMAND_BUSY,
      });
      expect(errorsEntry.extractWowError(problemTitleOnly)).toEqual({
        code: errorsEntry.FrameworkErrorCodes.COMMAND_BUSY,
        message: 'Busy',
        status: 429,
        violations: [],
      });
      const problemBlankText = new errorsEntry.WowProblemError({
        type: 'about:blank',
        title: '   ',
        status: 500,
      });
      expect(errorsEntry.extractWowError(problemBlankText)).toEqual({
        message: '500',
        status: 500,
        violations: [],
      });

      // Plain Problem with detail, nested .problem.detail/.problem.violations, and malformed violation entries.
      expect(
        errorsEntry.extractWowError({
          problem: {
            detail: 'Nested problem detail',
            violations: [
              null,
              { message: '   ' },
              { path: 123, code: null, message: 'Normalized violation' },
            ],
          },
        }),
      ).toEqual({
        detail: 'Nested problem detail',
        message: 'Normalized violation',
        violations: [{ path: '', code: '', message: 'Normalized violation' }],
      });
      expect(
        errorsEntry.extractWowError({
          problem: { detail: '   ', violations: [null, { message: '  ' }] },
          detail: 'Direct detail',
          type: 'urn:wow:error:order.expired',
          title: 'Expired',
          status: 410,
          code: 'order.expired',
        }),
      ).toEqual({
        code: 'order.expired',
        detail: 'Direct detail',
        message: 'Direct detail',
        status: 410,
        violations: [],
      });

      // Plain Problem, nested exchange.error, nested error object, violations-only, Error, string, and fallback.
      expect(
        errorsEntry.extractWowError({
          exchange: {
            error: {
              type: 'urn:wow:error:order.closed',
              title: 'Order closed',
              status: 409,
              code: 'order.closed',
            },
          },
        }),
      ).toEqual({
        code: 'order.closed',
        message: 'Order closed',
        status: 409,
        violations: [],
      });
      expect(
        errorsEntry.extractWowError({
          error: {
            code: 'custom.err',
            message: 'Nested message',
            violations: [{ path: 'x', code: 'bad', message: 'Bad x' }],
          },
        }),
      ).toEqual({
        code: 'custom.err',
        message: 'Nested message',
        violations: [{ path: 'x', code: 'bad', message: 'Bad x' }],
      });
      expect(
        errorsEntry.extractWowError({
          violations: [{ path: 'name', code: 'required', message: 'Required' }],
        }),
      ).toEqual({
        message: 'Required',
        violations: [{ path: 'name', code: 'required', message: 'Required' }],
      });
      expect(errorsEntry.extractWowError(new Error('Network offline'))).toEqual(
        {
          message: 'Network offline',
          violations: [],
        },
      );
      expect(errorsEntry.extractWowError('  Temporary failure  ')).toEqual({
        message: 'Temporary failure',
        violations: [],
      });
      expect(errorsEntry.extractWowError(null)).toEqual({
        message: 'Request failed',
        violations: [],
      });
      expect(errorsEntry.extractWowError(undefined, 'Save failed')).toEqual({
        message: 'Save failed',
        violations: [],
      });

      // Cycle-safe termination.
      const cyclic: Record<string, unknown> = { detail: '  ' };
      cyclic.cause = cyclic;
      expect(errorsEntry.extractWowError(cyclic, 'Fallback')).toEqual({
        message: 'Fallback',
        violations: [],
      });
    });

    it('partitionViolations separates fieldErrors, indexedErrors, and formErrors', () => {
      expect(errorsEntry.partitionViolations(undefined)).toEqual({
        fieldErrors: {},
        indexedErrors: [],
        formErrors: [],
      });
      expect(errorsEntry.partitionViolations([])).toEqual({
        fieldErrors: {},
        indexedErrors: [],
        formErrors: [],
      });

      const violations: errorsEntry.Violation[] = [
        { path: 'customerName', code: 'required', message: 'Name is required' },
        { path: 'customerName', code: 'required', message: 'Name is required' },
        { path: 'customerName', code: 'min', message: 'At least 2 chars' },
        { path: 'customerName', code: 'blank', message: '   ' },
        {
          path: 'items[0].quantity',
          code: 'min',
          message: 'Quantity must be positive',
        },
        {
          path: 'shipping.items.2.sku',
          code: 'required',
          message: 'SKU required',
        },
        { path: 'tags[1]', code: 'pattern', message: 'Invalid tag' },
        { path: 'unknownField', code: 'invalid', message: 'Unknown' },
        { path: 'otherList[0].code', code: 'invalid', message: 'Unknown list' },
        { path: '   ', code: 'cross-field', message: 'Totals do not match' },
      ];

      const partitioned = errorsEntry.partitionViolations(violations, [
        'customerName',
        'items',
        'shipping.items.sku',
        'tags',
      ]);
      expectTypeOf(
        partitioned,
      ).toEqualTypeOf<errorsEntry.PartitionedViolations>();
      expect(partitioned.fieldErrors).toEqual({
        customerName: ['Name is required', 'At least 2 chars'],
      });
      expect(partitioned.indexedErrors).toEqual([
        {
          field: 'items',
          index: 0,
          subPath: 'quantity',
          violation: violations[4],
        },
        {
          field: 'shipping.items',
          index: 2,
          subPath: 'sku',
          violation: violations[5],
        },
        {
          field: 'tags',
          index: 1,
          subPath: '',
          violation: violations[6],
        },
      ]);
      expect(partitioned.formErrors).toEqual([
        violations[7],
        violations[8],
        violations[9],
      ]);

      // Set input with explicit indexed field path routes directly to fieldErrors.
      const directIndexed = errorsEntry.partitionViolations(
        [{ path: 'items[0].quantity', code: 'min', message: 'Too small' }],
        new Set(['items[0].quantity']),
      );
      expect(directIndexed).toEqual({
        fieldErrors: { 'items[0].quantity': ['Too small'] },
        indexedErrors: [],
        formErrors: [],
      });

      // Without knownFields, every non-blank path is treated as known.
      const open = errorsEntry.partitionViolations([
        { path: 'title', code: 'required', message: 'Title required' },
        { path: 'rows[3].amount', code: 'min', message: 'Positive amount' },
        { path: '', code: 'form', message: 'Form error' },
      ]);
      expect(open.fieldErrors).toEqual({ title: ['Title required'] });
      expect(open.indexedErrors).toHaveLength(1);
      expect(open.indexedErrors[0]).toMatchObject({
        field: 'rows',
        index: 3,
        subPath: 'amount',
      });
      expect(open.formErrors).toEqual([
        { path: '', code: 'form', message: 'Form error' },
      ]);

      // Prototype-named violation paths never crash or mutate Object.prototype (#9897).
      const proto = errorsEntry.partitionViolations([
        { path: 'constructor', code: 'bad', message: 'Invalid constructor' },
        { path: 'constructor', code: 'bad', message: 'Invalid constructor' },
        { path: 'toString', code: 'bad', message: 'Invalid toString' },
        { path: '__proto__', code: 'bad', message: 'Invalid proto' },
      ]);
      expect(
        Object.prototype.hasOwnProperty.call(proto.fieldErrors, 'constructor'),
      ).toBe(true);
      expect(proto.fieldErrors.constructor).toEqual(['Invalid constructor']);
      expect(proto.fieldErrors.toString).toEqual(['Invalid toString']);
      expect(
        Object.prototype.hasOwnProperty.call(proto.fieldErrors, '__proto__'),
      ).toBe(true);
      expect(proto.fieldErrors['__proto__']).toEqual(['Invalid proto']);
      expect(Object.getPrototypeOf(proto.fieldErrors)).toBe(Object.prototype);
    });
  });
});
