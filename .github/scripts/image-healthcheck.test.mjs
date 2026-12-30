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
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';

const SERVERS = [
  {
    name: 'ops-server',
    dockerfile: 'platform/ops/ops-server/Dockerfile',
    config: 'platform/ops/ops-server/src/main/resources/application.yaml',
  },
  {
    name: 'view-store-server',
    dockerfile: 'platform/view-store/view-store-server/Dockerfile',
    config:
      'platform/view-store/view-store-server/src/main/resources/application.yaml',
  },
  {
    name: 'analytics-insights-server',
    dockerfile: 'platform/analytics/insights/server/Dockerfile',
    config:
      'platform/analytics/insights/server/src/main/resources/application.yaml',
  },
  {
    name: 'analytics-catalog-server',
    dockerfile: 'platform/analytics/catalog/server/Dockerfile',
    config:
      'platform/analytics/catalog/server/src/main/resources/application.yaml',
  },
];

function extractHealthcheckCmd(dockerfileText) {
  const match =
    /^HEALTHCHECK\s+[^\n]*\\\n\s*CMD\s+(\[[^\n]+\])$/m.exec(dockerfileText) ??
    /^HEALTHCHECK\s+[^\n]*\s+CMD\s+(\[[^\n]+\])$/m.exec(dockerfileText);
  assert.ok(match, 'Dockerfile must declare an exec-form HEALTHCHECK CMD');
  return JSON.parse(match[1]);
}

function configuredPort(configText) {
  const match = /^server:\n(?: {2}[^\n]+\n)* {2}port:\s*(\d+)\s*$/m.exec(
    configText,
  );
  assert.ok(match, 'application.yaml must configure server.port');
  return Number(match[1]);
}

function withServer(onConnection, fn) {
  return new Promise((resolve, reject) => {
    const sockets = [];
    const server = createServer(socket => {
      sockets.push(socket);
      // The check reads the status line alone, so it may reset the connection.
      socket.on('error', () => {});
      onConnection(socket);
    });
    server.listen(0, '127.0.0.1', async () => {
      const { port } = server.address();
      try {
        resolve(await fn(port));
      } catch (err) {
        reject(err);
      } finally {
        server.close();
        for (const socket of sockets) socket.destroy();
      }
    });
    server.on('error', reject);
  });
}

function runHealthcheck(cmd, port, configured) {
  assert.equal(cmd[0], 'bash');
  assert.equal(cmd[1], '-c');
  const script = cmd[2].replaceAll(
    `/dev/tcp/127.0.0.1/${configured}`,
    `/dev/tcp/127.0.0.1/${port}`,
  );
  assert.notEqual(
    script,
    cmd[2],
    `HEALTHCHECK must connect to 127.0.0.1:${configured}`,
  );
  // Not spawnSync: the server that answers the check runs on this process's event loop.
  return new Promise((resolve, reject) => {
    const child = spawn('bash', ['-c', script], {
      stdio: ['ignore', 'ignore', 'pipe'],
      timeout: 5000,
    });
    let stderr = '';
    child.stderr.setEncoding('utf8').on('data', chunk => {
      stderr += chunk;
    });
    child.on('error', reject);
    child.on('close', status => resolve({ status, stderr }));
  });
}

test('published platform Dockerfiles set -XX:MaxRAMPercentage=75.0 and HTTP readiness HEALTHCHECK', async () => {
  for (const { name, dockerfile, config } of SERVERS) {
    const text = readFileSync(join(ROOT, dockerfile), 'utf8');
    const port = configuredPort(readFileSync(join(ROOT, config), 'utf8'));

    assert.match(
      text,
      /^ENV JAVA_OPTS="[^"]*-XX:MaxRAMPercentage=75\.0[^"]*-XX:\+ExitOnOutOfMemoryError[^"]*"$/m,
      `${name}: JAVA_OPTS must include -XX:MaxRAMPercentage=75.0 and -XX:+ExitOnOutOfMemoryError`,
    );
    assert.doesNotMatch(
      text,
      /has no actuator/i,
      `${name}: stale comment claiming server has no actuator`,
    );
    const cmd = extractHealthcheckCmd(text);
    assert.match(
      cmd[2],
      /GET \/actuator\/health\/readiness HTTP\/1\.1/,
      `${name}: HEALTHCHECK must query /actuator/health/readiness over HTTP`,
    );

    // 200 OK passes.
    let seenRequest = '';
    await withServer(
      socket => {
        socket.once('data', chunk => {
          seenRequest = chunk.toString('utf8');
          socket.end(
            'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n{"status":"UP"}',
          );
        });
      },
      async testPort => {
        const res = await runHealthcheck(cmd, testPort, port);
        assert.equal(res.status, 0, `${name}: 200 must succeed: ${res.stderr}`);
        assert.match(
          seenRequest,
          /^GET \/actuator\/health\/readiness HTTP\/1\.1\r\n/,
        );
      },
    );

    // Non-200 HTTP responses fail.
    for (const statusLine of [
      'HTTP/1.1 503 Service Unavailable',
      'HTTP/1.1 404 Not Found',
      'HTTP/1.1 401 Unauthorized',
    ]) {
      await withServer(
        socket => {
          socket.once('data', () => {
            socket.end(`${statusLine}\r\nConnection: close\r\n\r\n`);
          });
        },
        async testPort => {
          const res = await runHealthcheck(cmd, testPort, port);
          assert.notEqual(
            res.status,
            0,
            `${name}: ${statusLine} must fail healthcheck`,
          );
        },
      );
    }

    // Immediate close without bytes and garbage response fail.
    await withServer(
      socket => socket.end(),
      async testPort => {
        const res = await runHealthcheck(cmd, testPort, port);
        assert.notEqual(res.status, 0);
      },
    );
    await withServer(
      socket => {
        socket.once('data', () => socket.end('NOT_HTTP 200 OK\r\n'));
      },
      async testPort => {
        const res = await runHealthcheck(cmd, testPort, port);
        assert.notEqual(res.status, 0);
      },
    );

    // Hung socket (accepts TCP, never replies) fails by itself, not by the
    // test's timeout, whose kill leaves no exit status.
    await withServer(
      () => {},
      async testPort => {
        const res = await runHealthcheck(cmd, testPort, port);
        assert.equal(
          res.status,
          1,
          `${name}: hung TCP socket must fail healthcheck`,
        );
      },
    );

    // Connection refused fails.
    const closedPort = await withServer(
      () => {},
      async p => p,
    );
    const refused = await runHealthcheck(cmd, closedPort, port);
    assert.notEqual(refused.status, 0);
  }
});

test('package-deploy.yml npm-smoke pins full Node.js versions and rc-drill aligns HELM_VERSION with ci.yml', () => {
  const pkgDeploy = readFileSync(
    join(ROOT, '.github/workflows/package-deploy.yml'),
    'utf8',
  );
  const smoke = /^ {2}npm-smoke:\n(?:(?: {4}.*)?\n)+/m.exec(pkgDeploy)?.[0];
  assert.ok(smoke, 'package-deploy.yml has no npm-smoke job');
  const matrixMatch = /node-version:\s*\[([^\]]+)\]/.exec(smoke);
  assert.ok(matrixMatch, 'npm-smoke has no node-version matrix');
  const versions = matrixMatch[1]
    .split(',')
    .map(v => v.trim().replace(/^['"]|['"]$/g, ''));
  assert.ok(versions.length >= 2, 'npm-smoke tests at least two Node versions');
  for (const version of versions) {
    assert.match(
      version,
      /^\d+\.\d+\.\d+$/,
      `npm-smoke node-version must be pinned to x.y.z, got ${version}`,
    );
  }

  const versionsEnv = readFileSync(
    join(ROOT, 'test/rc-drill/versions.env'),
    'utf8',
  );
  const drillHelm = /^HELM_VERSION=(v\d+\.\d+\.\d+)$/m.exec(versionsEnv)?.[1];
  assert.ok(drillHelm, 'test/rc-drill/versions.env has no HELM_VERSION');
  const ciYml = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const ciHelm =
    /helm-kind:[\s\S]*?azure\/setup-helm@[\s\S]*?version:\s*(v\d+\.\d+\.\d+)/.exec(
      ciYml,
    )?.[1];
  assert.ok(ciHelm, 'ci.yml helm-kind has no azure/setup-helm version');
  assert.equal(
    drillHelm,
    ciHelm,
    `test/rc-drill/versions.env HELM_VERSION (${drillHelm}) must match ci.yml helm-kind (${ciHelm})`,
  );
});
