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

// The dispatcher's endpoints that Google calls take a token of their invoker only for the endpoint the call reached.

import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { test } from 'node:test';
import { createServer } from '../gcp-ci/dispatcher/server.mjs';

test('POST /budget-alert takes its invoker token only for its own URL, not for the endpoint next door', async () => {
  const { privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
  });
  const realFetch = globalThis.fetch;
  let port = 0;
  const audiences = {
    own: () => `https://127.0.0.1:${port}/budget-alert`,
    next: () => `https://127.0.0.1:${port}/reconcile`,
    elsewhere: () => 'https://elsewhere.example.test/budget-alert',
  };
  globalThis.fetch = async url => {
    const u = new URL(String(url));
    if (u.host === 'oauth2.googleapis.com') {
      const token = u.searchParams.get('id_token');
      return new Response(
        JSON.stringify({
          aud: audiences[token](),
          email: 'budget@wow-ci.iam.gserviceaccount.com',
          email_verified: 'true',
        }),
        { status: 200 },
      );
    }
    return new Response('{}', { status: 200 });
  };
  const server = createServer({
    projectId: 'wow-ci',
    region: 'us-central1',
    runnerZones: ['us-central1-a'],
    subnetwork: 'subnetwork',
    runnerSaEmail: 'runner@wow-ci.iam.gserviceaccount.com',
    runnerImageFamily: 'wow-ci-runner',
    cacheReadUrl: 'http://10.128.0.10:8080/cache/',
    cacheWriteUrl: 'http://10.128.0.10:8081/cache/',
    allowedRepository: 'Ahoo-Wang/Wow',
    githubAppId: '1',
    githubAppInstallationId: '2',
    githubAppPrivateKey: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    githubWebhookSecret: 'secret',
    budgetInvokerSaEmail: 'budget@wow-ci.iam.gserviceaccount.com',
    reconcileInvokerSaEmail: '',
    budgetDisableThreshold: 0.9,
    maxConcurrentRunners: 4,
  });
  try {
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    port = server.address().port;
    // A budget well under the threshold: the push is only acknowledged.
    const data = Buffer.from(
      JSON.stringify({ costAmount: 1, budgetAmount: 100 }),
    ).toString('base64');
    const push = token =>
      realFetch(`http://127.0.0.1:${port}/budget-alert`, {
        method: 'POST',
        headers: { authorization: `Bearer ${token}` },
        body: JSON.stringify({ message: { data } }),
      }).then(response => response.status);
    assert.equal(await push('own'), 200);
    assert.equal(await push('next'), 401);
    assert.equal(await push('elsewhere'), 401);
  } finally {
    globalThis.fetch = realFetch;
    await new Promise(resolve => server.close(resolve));
  }
});
