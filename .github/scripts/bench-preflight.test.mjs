/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
// The store preflight (test/benchmarks/harness/preflight.sh) checks each store a session uses on the install's own
// drivers, one source file a store: an install that carries PostgreSQL's driver and no MongoDB or Kafka client, as
// axon-server's does, is checked for PostgreSQL. One file for all three stores failed to compile on such an install,
// so every Axon session was refused before it started. The store is a stand-in driver the test compiles, which
// answers the check's one query with FAKE_SYSTEM_IDENTIFIER; docker is a function that names the session's.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

const HARNESS = join(import.meta.dirname, '../../test/benchmarks/harness');
const SESSION_ID = '7000000000000000001';

/** The JDK of the `java` on the PATH (its java.home), or null without one or without javac and jar beside it. */
function jdk() {
  const result = spawnSync('java', ['-XshowSettings:properties', '-version'], {
    encoding: 'utf8',
  });
  const home =
    result.status === 0
      ? /java\.home = (.+)/.exec(result.stderr)?.[1]?.trim()
      : undefined;
  if (!home) return null;
  const tools = ['javac', 'jar'].every(
    tool => spawnSync(join(home, 'bin', tool), ['--version']).status === 0,
  );
  return tools ? home : null;
}

const JAVA_HOME = jdk();

/** A JDBC driver for jdbc:postgresql: URLs whose every connection answers a query with FAKE_SYSTEM_IDENTIFIER. */
const FAKE_DRIVER = `
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.Properties;
import java.util.function.Function;
import java.util.logging.Logger;

public class FakePostgres implements Driver {
    static {
        try {
            DriverManager.registerDriver(new FakePostgres());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, Function<String, Object> answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
            (self, method, args) -> answer.apply(method.getName()));
    }

    public boolean acceptsURL(String url) { return url.startsWith("jdbc:postgresql:"); }

    public Connection connect(String url, Properties info) {
        if (!acceptsURL(url)) return null;
        String id = System.getenv("FAKE_SYSTEM_IDENTIFIER");
        ResultSet rows = proxy(ResultSet.class, name -> switch (name) {
            case "next" -> true;
            case "getString" -> id;
            default -> null;
        });
        Statement statement = proxy(Statement.class, name -> "executeQuery".equals(name) ? rows : null);
        return proxy(Connection.class, name -> "createStatement".equals(name) ? statement : null);
    }

    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
    public int getMajorVersion() { return 1; }
    public int getMinorVersion() { return 0; }
    public boolean jdbcCompliant() { return false; }
    public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
}
`;

/** An install whose lib/ holds the stand-in PostgreSQL driver alone: no MongoDB, BSON or Kafka class. */
function postgresOnlyInstall() {
  const dir = mkdtempSync(join(tmpdir(), 'bench-preflight-'));
  const classes = join(dir, 'classes');
  mkdirSync(join(classes, 'META-INF', 'services'), { recursive: true });
  mkdirSync(join(dir, 'install', 'lib'), { recursive: true });
  writeFileSync(join(dir, 'FakePostgres.java'), FAKE_DRIVER);
  writeFileSync(
    join(classes, 'META-INF', 'services', 'java.sql.Driver'),
    'FakePostgres\n',
  );
  for (const command of [
    ['javac', '-d', classes, join(dir, 'FakePostgres.java')],
    [
      'jar',
      'cf',
      join(dir, 'install', 'lib', 'fake-postgresql.jar'),
      '-C',
      classes,
      '.',
    ],
  ]) {
    const result = spawnSync(
      join(JAVA_HOME, 'bin', command[0]),
      command.slice(1),
      { encoding: 'utf8' },
    );
    assert.equal(result.status, 0, result.stderr);
  }
  return join(dir, 'install');
}

/** store_preflight for [store] on [install] without a bus, the store answering [answered]; its status and output. */
const preflight = (install, store, answered) =>
  spawnSync(
    'bash',
    [
      '-c',
      `set -euo pipefail
log() { echo "[bench] $*" >&2; }
opt() { case $1 in install) echo ${JSON.stringify(install)} ;; no-bus) echo true ;; *) echo "$2" ;; esac; }
uses_bus() { false; }
docker() { echo ${SESSION_ID}; }
REPO=/nonexistent
HARNESS=${JSON.stringify(HARNESS)}
MONGO_PORT=27017
JAVA_HOME=${JSON.stringify(JAVA_HOME ?? '')}
. "$HARNESS/preflight.sh"
store_preflight ${store}
echo passed`,
    ],
    {
      encoding: 'utf8',
      env: { ...process.env, FAKE_SYSTEM_IDENTIFIER: answered },
    },
  );

test(
  "an install with PostgreSQL's driver and no MongoDB or Kafka client is checked for PostgreSQL, and passes or is refused by what answers",
  {
    skip: !JAVA_HOME && 'no JDK (java, javac and jar) on the PATH',
    timeout: 120_000,
  },
  () => {
    const install = postgresOnlyInstall();
    const own = preflight(install, 'postgres', SESSION_ID);
    assert.equal(own.status, 0, own.stderr);
    assert.equal(own.stdout, 'passed\n');
    assert.doesNotMatch(own.stderr, /refused|not checked/);

    const other = preflight(install, 'postgres', '42');
    assert.equal(other.status, 2);
    assert.equal(other.stdout, '');
    assert.match(
      other.stderr,
      new RegExp(
        `store preflight refused: not this session's PostgreSQL: jdbc:postgresql://localhost:5432/transfer answers with system identifier 42, where the session's is ${SESSION_ID}`,
      ),
    );
  },
);
