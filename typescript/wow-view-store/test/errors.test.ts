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
  CommandRejectedError,
  CommandResultStatus,
  readProblem,
  Stage,
  WowProblemError,
  WowRequestError,
} from '@ahoo-wang/wow-client';
import { commandResultOf } from '@ahoo-wang/wow-client/testing';
import { ViewStoreError } from '@ahoo-wang/wow-view-engine';
import {
  boardTitles,
  Failure,
  failureOf,
  guard,
  request,
} from '../src/errors.js';
import { Remembered } from '../src/remembered.js';
import { refusedAt } from './support.js';

function answered(status: number, code?: string): Failure {
  return new Failure(
    new Error('failed'),
    new WowProblemError({
      type: code ? `urn:wow:error:${code}` : 'about:blank',
      title: 'Failed',
      status,
      ...(code === undefined ? {} : { code }),
    }),
  );
}

describe('the V10 store reads a failure', () => {
  it.each([
    ['wow.aggregate.version-mismatch', 412, 'CONFLICT'],
    ['wow.command.request-id-reused', 409, 'CONFLICT'],
    ['wow.aggregate.not-found', 404, 'NOT_FOUND'],
    ['wow.query.not-found', 404, 'NOT_FOUND'],
    ['wow.aggregate.deleted', 410, 'NOT_FOUND'],
    ['view-store.not-found', 404, 'NOT_FOUND'],
    ['wow.auth.unauthenticated', 401, 'FORBIDDEN'],
    ['wow.auth.forbidden', 403, 'FORBIDDEN'],
    ['wow.aggregate.forbidden', 403, 'FORBIDDEN'],
    ['view-store.system-view-read-only', 403, 'FORBIDDEN'],
    ['view-store.invalid', 400, 'INVALID'],
    ['view-store.app-required', 400, 'INVALID'],
    ['view-store.owner-required', 400, 'INVALID'],
    ['view-store.referenced-by-shared-dashboard', 409, 'INVALID'],
    ['wow.query.malformed', 400, 'INVALID'],
    ['wow.command.contended', 409, 'UNAVAILABLE'],
    ['wow.wait.timeout', 504, 'UNAVAILABLE'],
  ])('%s (%i) as %s, by its code', (code, status, port) => {
    expect(answered(status, code).code).toBe(port);
  });

  it.each([
    [400, 'INVALID'],
    [413, 'INVALID'],
    [422, 'INVALID'],
    [401, 'FORBIDDEN'],
    [403, 'FORBIDDEN'],
    [410, 'NOT_FOUND'],
    [409, 'CONFLICT'],
    [412, 'CONFLICT'],
    [500, 'UNAVAILABLE'],
    [502, 'UNAVAILABLE'],
  ])(
    'an answer without a known code by its status: %i as %s',
    (status, port) => {
      expect(answered(status).code).toBe(port);
      expect(answered(status, 'later.unknown-code').code).toBe(port);
    },
  );

  it('reads a 404 without a code as a route the service does not serve', () => {
    expect(answered(404).code).toBe('UNSUPPORTED');
    // A gateway's own code is none of the service's (#10541).
    const routeless = { type: 'about:blank', title: 'x', status: 404 };
    expect(
      new Failure(
        new Error('failed'),
        new WowProblemError({ ...routeless, code: 'NOT_FOUND' }),
      ).code,
    ).toBe('UNSUPPORTED');
    expect(answered(404, 'later.unknown-code').code).toBe('NOT_FOUND');
  });

  it.each<[number, object, true | undefined]>([
    [400, { code: 'Request.Invalid' }, true],
    [404, { code: 'NOT_FOUND' }, true],
    [413, {}, true],
    [422, {}, true],
    [401, { code: 'wow.auth.unauthenticated' }, true],
    // At admission, before the request id is looked up, and past it.
    [400, refusedAt(Stage.ACCEPTED, 'wow.command.invalid'), true],
    [403, refusedAt(Stage.ACCEPTED, 'wow.auth.forbidden'), true],
    [400, refusedAt(Stage.COMMITTED, 'view-store.invalid'), undefined],
    [403, refusedAt(Stage.COMMITTED, 'wow.aggregate.forbidden'), undefined],
    // Each may have been carried out: a lost forward, a gateway's, a route's that threw.
    [503, { code: 'wow.command.unknown' }, undefined],
    [504, { code: 'wow.wait.timeout' }, undefined],
    [502, { code: 'BAD_GATEWAY' }, undefined],
    [500, { type: 'about:blank', retry: 'none' }, undefined],
    // Each committed nothing: a closing node, a store out of reach, contended writers, a busy node and a rate limit,
    // CoSec's among them.
    // The aggregate's rejection that asks for a new request settles the write (#10749).
    [
      409,
      {
        ...refusedAt(Stage.COMMITTED, 'view-store.busy'),
        retry: 'new-request',
      },
      undefined,
    ],
    [503, { code: 'wow.node.closing' }, true],
    [503, { code: 'wow.storage.unavailable' }, true],
    [409, { code: 'wow.command.contended' }, true],
    [429, { code: 'wow.command.busy' }, true],
    [429, { code: 'wow.request.rate-limited', retry: 'new-request' }, true],
    [429, { code: 'TOO_MANY_REQUESTS' }, true],
  ])(
    'says when a %i %j says nothing of an earlier attempt (#10541, #10749)',
    async (status, members, undecided) => {
      const body = JSON.stringify(members);
      const read = await failureOf(
        new WowProblemError(await readProblem(new Response(body, { status }))),
      );
      expect(read.toStoreError().undecided).toBe(undecided);
    },
  );

  it('reads answers given after the command’s own commit as UNAVAILABLE (#10972)', async () => {
    const baseRef = {
      type: { context: 'view-store', name: 'view' },
      tenantId: 't1',
      id: 'v1',
    };
    const handler = refusedAt(Stage.HANDLED, 'view-store.invalid');
    const derived = {
      code: 'wow.auth.forbidden',
      retry: 'none',
      result: commandResultOf(baseRef, {
        commandId: 'command-2',
        correlationId: 'command-1',
        status: CommandResultStatus.REJECTED,
        hop: { stage: Stage.COMMITTED, context: 'view-store' },
        error: { code: 'wow.auth.forbidden', message: 'No' },
      }),
    };
    const laterStage = refusedAt('settled' as Stage, 'view-store.invalid');

    for (const [status, members] of [
      [400, handler],
      [403, derived],
      [400, laterStage],
    ] as const) {
      const read = await failureOf(
        new WowProblemError(
          await readProblem(new Response(JSON.stringify(members), { status })),
        ),
      );
      const error = read.toStoreError();
      expect(error).toMatchObject({ code: 'UNAVAILABLE', reachable: true });
      expect(error.undecided).toBeUndefined();
    }

    const handledRejection = await failureOf(
      new CommandRejectedError(handler.result),
    );
    expect(handledRejection.toStoreError()).toMatchObject({
      code: 'UNAVAILABLE',
      reachable: true,
    });
    expect(handledRejection.toStoreError().undecided).toBeUndefined();
  });

  it('carries a settled refusal across chains in after(), except onto an answer that may have committed (#10972)', async () => {
    const read = async (status: number, members: object) =>
      failureOf(
        new WowProblemError(
          await readProblem(new Response(JSON.stringify(members), { status })),
        ),
      );
    const committed = await read(
      404,
      refusedAt(Stage.COMMITTED, 'wow.aggregate.not-found'),
    );
    const admission = await read(
      403,
      refusedAt(Stage.ACCEPTED, 'wow.auth.forbidden'),
    );
    const closing = await read(503, { code: 'wow.node.closing' });
    const handler = await read(
      400,
      refusedAt(Stage.HANDLED, 'view-store.invalid'),
    );

    const step2 = admission.after(committed);
    expect(closing.after(step2).toStoreError().undecided).toBe(false);
    expect(admission.after(step2).toStoreError().undecided).toBeUndefined();

    const afterHandler = handler.after(committed);
    expect(afterHandler.toStoreError()).toMatchObject({
      code: 'UNAVAILABLE',
      reachable: true,
    });
    expect(afterHandler.toStoreError().undecided).toBeUndefined();
    // Taking nothing over from `committed` leaves a closing node after it undecided.
    expect(closing.after(afterHandler).toStoreError().undecided).toBe(true);

    // A pre-send WowRequestError sent nothing, so a prior settled refusal holds (#11178).
    const requestError = await failureOf(new WowRequestError('bad request id'));
    const afterCommitted = requestError.after(committed);
    expect(afterCommitted.toStoreError()).toMatchObject({
      code: 'INVALID',
      message: 'bad request id',
    });
    expect(afterCommitted.toStoreError().undecided).toBeUndefined();
    expect(afterCommitted.toStoreError().reachable).toBeUndefined();
    expect(requestError.after(step2).toStoreError().undecided).toBeUndefined();
    expect(closing.after(afterCommitted).toStoreError().undecided).toBe(false);
    expect(requestError.after(admission).toStoreError().undecided).toBe(true);
    expect(requestError.after(afterHandler).toStoreError().undecided).toBe(
      true,
    );
  });

  it('reads a pre-send WowRequestError as INVALID and undecided, never UNAVAILABLE (#11178)', async () => {
    const cause = new WowRequestError('bad request id');
    const failed = await failureOf(cause);
    expect(failed.code).toBe('INVALID');
    expect(failed.reached).toBe(false);
    expect(failed.message).toBe('bad request id');
    expect(failed.held()).toEqual({ cause, undecided: true });

    const viaRequest = await guard(() =>
      request(() => Promise.reject(cause)),
    ).catch((error: unknown) => error);
    const viaGuard = await guard(() => Promise.reject(cause)).catch(
      (error: unknown) => error,
    );
    for (const error of [viaRequest, viaGuard]) {
      expect(error).toBeInstanceOf(ViewStoreError);
      expect(error).toMatchObject({
        code: 'INVALID',
        message: 'bad request id',
        cause,
        undecided: true,
      });
      expect((error as ViewStoreError).reachable).toBeUndefined();
      expect((error as ViewStoreError).detail).toBeUndefined();
    }
  });

  it('holds the problem’s code and whether the service answered', () => {
    expect(answered(503, 'wow.storage.unavailable').held()).toMatchObject({
      detail: { code: 'wow.storage.unavailable' },
      reachable: true,
    });
    const unreached = new Failure(new TypeError('Failed to fetch'));
    expect(unreached.code).toBe('UNAVAILABLE');
    expect(unreached.held()).toEqual({ cause: unreached.cause });
    expect(unreached.message).toBe(
      'The view store could not be reached: TypeError: Failed to fetch',
    );
    expect(new Failure('down').message).toBe(
      'The view store could not be reached: down',
    );
    expect(new Failure({ message: 'odd' }).message).toBe(
      'The view store could not be reached: odd',
    );
  });

  it('reads a rejection by its problem, else by its code as a conflict', async () => {
    const result = {
      ...commandResultOf(
        {
          type: { context: 'view-store', name: 'view' },
          tenantId: 't',
          id: 'v1',
        },
        { status: CommandResultStatus.REJECTED },
      ),
      error: { code: 'view-store.app-required', message: 'no app' },
    };
    const problem = answered(400, 'view-store.app-required').problem!;
    const withProblem = await failureOf(
      new CommandRejectedError(result, {
        problem: problem.problem,
        cause: problem,
      }),
    );
    expect(withProblem.problem).toBe(problem);
    expect(withProblem.code).toBe('INVALID');
    const without = await failureOf(new CommandRejectedError(result));
    expect(without.problem).toBeUndefined();
    expect(without.problemCode).toBe('view-store.app-required');
    expect(without.toStoreError()).not.toHaveProperty('undecided');
    expect(without.reached).toBe(true);
    expect(without.message).toContain('rejected the command');
  });

  it('keeps a failure it already read', async () => {
    const failure = answered(400);
    expect(await failureOf(failure)).toBe(failure);
  });

  it('does not treat Object.prototype names as known problem codes (#9889)', () => {
    expect(answered(400, 'constructor').code).toBe('INVALID');
    expect(answered(403, 'toString').code).toBe('FORBIDDEN');
  });

  it('passes a body that did not parse to the guard, which reads it as answered', async () => {
    const parsing = request(async () => JSON.parse('<html>'));
    await expect(parsing).rejects.toBeInstanceOf(SyntaxError);
    await expect(
      guard(() => request(async () => JSON.parse('<html>'))),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE', reachable: true });
    await expect(
      guard(async () => {
        throw 'odd';
      }),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE', message: 'odd' });
    const own = new ViewStoreError('FORBIDDEN', 'no');
    await expect(guard(async () => Promise.reject(own))).rejects.toBe(own);
  });
});

describe('boardTitles', () => {
  it('reads the titles of the boards the claim refusal names', () => {
    expect(
      boardTitles({
        boards: [
          { id: 'b1', title: 'Ops' },
          { id: 'b2', title: 'Daily (team) "x" (y)' },
          { id: 'b3', title: ' ' },
          { id: 'b4' },
          { title: 7 },
          null,
          'b5',
        ],
      }),
    ).toEqual(['Ops', 'Daily (team) "x" (y)', 'b3', 'b4']);
    expect(boardTitles(undefined)).toEqual([]);
    expect(boardTitles({})).toEqual([]);
    expect(boardTitles({ boards: 'Ops' })).toEqual([]);
  });
});

describe('Remembered', () => {
  it('forgets the oldest entry past its limit', () => {
    const remembered = new Remembered<number>(2);
    remembered.set('a', 1);
    remembered.set('b', 2);
    remembered.set('a', 3);
    remembered.set('c', 4);
    expect(remembered.has('b')).toBe(false);
    expect(remembered.get('a')).toBe(3);
    expect(remembered.get('c')).toBe(4);
  });
});
