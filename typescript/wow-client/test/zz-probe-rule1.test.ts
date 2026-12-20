import { appendFileSync } from 'node:fs';
const log = (...a: unknown[]) => appendFileSync('/private/tmp/claude-501/s/951039649932/scratchpad/reader-t1b3/rule1.log', a.map(String).join(' ') + '\n');
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  CommandResultStatus,
  isCommandFailedError,
  isWowProblemError,
  requestIdOf,
  type RoutingManifest,
} from '../src/index.js';
import { extractWowError } from '../src/errors.js';
import { commandResultOf } from '../src/testing.js';
import { stubFetch, testFetcher, jsonResponse, sseResponse, sseRows } from './fixtures/fetchStub.js';
import { problemResponse } from './fixtures/clients.js';

afterEach(() => vi.unstubAllGlobals());

const MANIFEST: RoutingManifest = {
  format: 1,
  contexts: [{ name: 'shop', aggregates: [{ name: 'order', commands: [
    { name: 'CreateOrder', routes: [{ method: 'POST', path: '/shop/order/create' }] },
  ] }] }],
};

const failedWith = (code: string) => commandResultOf(
  { type: { context: 'shop', name: 'order' }, id: 'order-1', tenantId: 't1' },
  { requestId: 'req-1', commandId: 'cmd-1', status: CommandResultStatus.FAILED,
    error: { code, message: 'm' } },
);

const client = (respond: () => Response) => {
  stubFetch(respond);
  return new CommandClient({ fetcher: testFetcher() }, { manifest: MANIFEST });
};

describe('probe rule 1', () => {
  it('P1 wait timeout (504, failed result) with throwOnFailed', async () => {
    const e: any = await client(() => problemResponse(504, 'wow.wait.timeout',
      { result: failedWith('wow.wait.timeout'), retry: 'same-request' }, { 'Retry-After': '2' }))
      .wait({ command: 'shop.order.CreateOrder', body: {}, throwOnFailed: true }).catch(x => x);
    log('P1', e.constructor.name, 'retry=', e.retry, 'retryAfterMs=', e.retryAfterMs,
      'isWowProblemError=', isWowProblemError(e), 'cause.retry=', e.cause?.retry, 'code=', e.code,
      'requestIdOf=', requestIdOf(e), 'msg=', e.message);
    log('P1 extract', JSON.stringify(extractWowError(e)));
  });
  it('P1b same without the flag', async () => {
    const e: any = await client(() => problemResponse(504, 'wow.wait.timeout',
      { result: failedWith('wow.wait.timeout'), retry: 'same-request' }, { 'Retry-After': '2' }))
      .wait({ command: 'shop.order.CreateOrder', body: {} }).catch(x => x);
    log('P1b', e.constructor.name, 'retry=', e.retry, 'retryAfterMs=', e.retryAfterMs);
    log('P1b extract', JSON.stringify(extractWowError(e)));
  });
  it('P2 busy (429, failed result) with throwOnFailed', async () => {
    const e: any = await client(() => problemResponse(429, 'wow.command.busy',
      { result: failedWith('wow.command.busy'), retry: 'same-request' }))
      .send({ command: 'shop.order.CreateOrder', body: {}, throwOnFailed: true }).catch(x => x);
    log('P2', e.constructor.name, 'retry=', e.retry, 'code=', e.code);
  });
  it('P3 malformed result (no ref) with throwOnFailed', async () => {
    const e: any = await client(() => problemResponse(500, 'wow.command.failed',
      { result: { status: 'failed', requestId: 'r' } }))
      .wait({ command: 'shop.order.CreateOrder', body: {}, throwOnFailed: true }).catch(x => x);
    log('P3', e.constructor.name, e.message, 'requestIdOf=', requestIdOf(e));
  });
  it('P4 2xx failed without the flag', async () => {
    const r: any = await client(() => jsonResponse(failedWith('shop.order.boom'), 200))
      .wait({ command: 'shop.order.CreateOrder', body: {} }).catch(x => x);
    log('P4 resolved? ', !(r instanceof Error), r?.status);
  });
  it('P5 stream admission refusal with failed result and throwOnFailed', async () => {
    const e: any = await client(() => problemResponse(429, 'wow.command.busy',
      { result: failedWith('wow.command.busy') }))
      .stream({ command: 'shop.order.CreateOrder', body: {}, throwOnFailed: true }).catch(x => x);
    log('P5', e?.constructor?.name);
  });
});
