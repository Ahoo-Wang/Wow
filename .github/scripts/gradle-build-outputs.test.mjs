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
import { spawnSync } from 'node:child_process';
import {
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  utimesSync,
  writeFileSync,
} from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { basename, join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';

// A job's build outputs are pruned to what its build used and saved only when they changed, and no trouble on the way
// fails the job or loses an entry it needs.

const SCRIPT = join(ROOT, '.github/scripts/gradle-build-outputs.sh');
const PRUNE = join(ROOT, '.github/gradle/prune-build-cache.init.gradle');
const JOURNAL = 'caches/journal-1/file-access.properties';
const LOCK = 'build-cache-1.lock';
const [A, B, C] = ['a', 'b', 'c'].map(digit => digit.repeat(32));

// Logs its arguments; `--stop` exits STOP_EXIT, and a prune exits PRUNE_EXIT or deletes the entry PRUNED.
const GRADLEW = `#!/usr/bin/env bash
echo "$*" >> "$GRADLEW_LOG"
case " $* " in
  *" --stop "*) exit "\${STOP_EXIT:-0}" ;;
  *" -I "*)
    [ "\${PRUNE_EXIT:-0}" = 0 ] || exit "$PRUNE_EXIT"
    [ -z "\${PRUNED:-}" ] || rm -f "$GRADLE_USER_HOME/caches/build-cache-1/$PRUNED"
    ;;
esac
`;

/**
 * Runs [body] on a Gradle home whose build cache holds [files], with a journal unless [journal] is false, and with a
 * wrapper that only logs, or this repository's own when [real].
 */
function withHome({ files = [], journal = true, real = false }, body) {
  const dir = mkdtempSync(join(tmpdir(), 'gradle-build-outputs-'));
  try {
    const checkout = join(dir, 'checkout');
    const home = join(dir, 'home');
    const cache = join(home, 'caches/build-cache-1');
    const log = join(dir, 'gradlew.log');
    const output = join(dir, 'output');
    mkdirSync(checkout);
    mkdirSync(cache, { recursive: true });
    writeFileSync(join(checkout, 'gradlew'), GRADLEW, { mode: 0o755 });
    const add = name => writeFileSync(join(cache, name), 'x');
    files.forEach(add);
    if (journal) {
      mkdirSync(join(home, JOURNAL, '..'), { recursive: true });
      writeFileSync(join(home, JOURNAL), 'inceptionTimestamp=1\n');
    }
    // Run as the workflow runs it, so the script must be executable.
    const run = (args, env = {}) => {
      rmSync(output, { force: true });
      const result = spawnSync(SCRIPT, args, {
        cwd: real ? ROOT : checkout,
        env: {
          ...process.env,
          GRADLE_USER_HOME: home,
          RUNNER_TEMP: join(dir, 'temp'),
          GITHUB_OUTPUT: output,
          GRADLEW_LOG: log,
          JOB_STATUS: 'success',
          RESTORED_KEY: 'key',
          ...env,
        },
        encoding: 'utf8',
      });
      return {
        status: result.status,
        stdout: result.stdout,
        stderr: result.stderr,
        output: existsSync(output) ? readFileSync(output, 'utf8') : '',
      };
    };
    const succeed = (command, env) => {
      const result = run([command], env);
      assert.equal(result.status, 0, result.stdout + result.stderr);
      return result;
    };
    body({
      dir,
      home,
      cache,
      add,
      run,
      mark: () => succeed('mark'),
      stage: env => succeed('stage', env),
      calls: () =>
        existsSync(log) ? readFileSync(log, 'utf8').trim().split('\n') : [],
      names: () => {
        const found = readdirSync(cache).sort();
        return found.filter(name => /^[0-9a-f]{32}$/.test(name));
      },
    });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('mark creates the journal only when there is none', () => {
  withHome({ files: [A] }, f => {
    f.mark();
    assert.deepEqual(f.calls(), []);
  });
  withHome({ files: [A], journal: false }, f => {
    f.mark();
    const calls = f.calls();
    assert.equal(calls.length, 1);
    assert.ok(
      calls[0].endsWith(
        ' --no-daemon --no-scan --build-cache -DGRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE=true noop',
      ),
      calls[0],
    );
    assert.doesNotMatch(calls[0], / -I /);
  });
});

test('a successful job prunes between two stops, drops the locks and reports the change', () => {
  withHome({ files: [A, 'gc.properties', LOCK] }, f => {
    f.mark();
    f.add(B);
    assert.equal(f.stage({ PRUNED: A }).output, 'changed=true\n');
    const calls = f.calls();
    assert.equal(calls.length, 3);
    assert.equal(calls[0], '--stop');
    const prune = ` -I ${PRUNE} -Dwow.build-cache.since=`;
    assert.ok(calls[1].includes(prune), calls[1]);
    assert.match(calls[1].split(prune)[1], /^\d+000 /);
    assert.equal(calls[2], '--stop');
    assert.deepEqual(f.names(), [B]);
    assert.deepEqual(readdirSync(f.cache).sort(), [B, 'gc.properties']);
  });
});

test('the same entries are saved only when none were restored', () => {
  withHome({ files: [A] }, f => {
    f.mark();
    assert.equal(f.stage().output, 'changed=false\n');
    assert.equal(f.stage({ RESTORED_KEY: '' }).output, 'changed=true\n');
  });
});

test('a failed job keeps every entry', () => {
  withHome({ files: [A] }, f => {
    f.mark();
    f.add(B);
    const { output } = f.stage({ JOB_STATUS: 'failure', PRUNED: A });
    assert.equal(output, 'changed=true\n');
    assert.deepEqual(f.calls(), ['--stop']);
    assert.deepEqual(f.names(), [A, B]);
  });
});

test('trouble warns, keeps the entries and never fails the job', () => {
  for (const trouble of ['PRUNE_EXIT', 'STOP_EXIT']) {
    withHome({ files: [A, LOCK] }, f => {
      f.mark();
      f.add(B);
      const { stdout, output } = f.stage({ [trouble]: '1', PRUNED: A });
      assert.match(stdout, /::warning /, trouble);
      assert.equal(output, 'changed=true\n', trouble);
      assert.deepEqual(f.names(), [A, B], trouble);
      // A daemon that did not stop may still hold its locks.
      assert.equal(
        existsSync(join(f.cache, LOCK)),
        trouble === 'STOP_EXIT',
        trouble,
      );
    });
  }
});

test('nothing is saved without a mark, without entries, or when pruning empties the cache', () => {
  withHome({ files: [A] }, f => {
    const { stdout, output } = f.stage({ RESTORED_KEY: '' });
    assert.match(stdout, /::warning /);
    assert.equal(output, 'changed=false\n');
  });
  withHome({}, f => {
    f.mark();
    assert.equal(f.stage({ RESTORED_KEY: '' }).output, 'changed=false\n');
  });
  withHome({ files: [A] }, f => {
    f.mark();
    const { stdout, output } = f.stage({ PRUNED: A });
    assert.match(stdout, /::warning /);
    assert.equal(output, 'changed=false\n');
  });
});

test('invalid command prints usage and exits 2', () => {
  withHome({}, f => {
    for (const args of [[], ['save']]) {
      const result = f.run(args);
      assert.equal(result.status, 2);
      assert.match(result.stderr, /^usage: gradle-build-outputs\.sh /);
    }
    assert.deepEqual(f.calls(), []);
  });
});

/** Copies this machine's Gradle distribution, when it has one, so that the wrapper does not download it into [home]. */
function copyDistribution(home) {
  const wrapper = readFileSync(
    join(ROOT, 'gradle/wrapper/gradle-wrapper.properties'),
    'utf8',
  );
  const url = /^distributionUrl=(.+)$/m.exec(wrapper)[1].trim();
  const dist = join('wrapper/dists', basename(url, '.zip'));
  // Empty counts as unset, as in the script.
  const user = process.env.GRADLE_USER_HOME || join(homedir(), '.gradle');
  if (existsSync(join(user, dist)))
    cpSync(join(user, dist), join(home, dist), {
      recursive: true,
      dereference: true,
    });
}

const GEN = `@CacheableTask
abstract class Gen extends DefaultTask {
    @Input
    abstract Property<String> getText()

    @OutputFile
    abstract RegularFileProperty getOut()

    @TaskAction
    void generate() {
        out.get().asFile.text = text.get()
    }
}

tasks.register('gen', Gen) {
    text = providers.gradleProperty('text')
    out = layout.buildDirectory.file('gen.txt')
}
`;

// What the stub cannot show: that Gradle's own record of used entries, read through its internal setter, prunes what
// this build did not use and keeps what it did. The home is the test's own and no daemon outlives a build, so no other
// build on the machine is touched.
const java = spawnSync('java', ['-version']).status === 0;
test(
  'Gradle prunes the entries the last build did not use, and keeps the one it did',
  {
    skip: !java && !process.env.CI && 'no java on the PATH to run Gradle with',
    timeout: 600_000,
  },
  () => {
    assert.ok(
      java,
      'java is required on the PATH in CI to run the real-Gradle prune test',
    );
    withHome({ files: [C], journal: false, real: true }, f => {
      utimesSync(join(f.cache, C), 1, 1);
      copyDistribution(f.home);
      const project = join(f.dir, 'project');
      mkdirSync(project);
      writeFileSync(
        join(project, 'settings.gradle'),
        "rootProject.name = 'gen'\n",
      );
      writeFileSync(join(project, 'build.gradle'), GEN);
      /** A job of main that builds [text] from a clean checkout: its log, and what its stage step said. */
      const job = text => {
        f.mark();
        rmSync(join(project, 'build'), { recursive: true, force: true });
        const build = spawnSync(
          './gradlew',
          [
            '-p',
            project,
            '--no-daemon',
            '--build-cache',
            '--console=plain',
            `-Ptext=${text}`,
            'gen',
          ],
          {
            cwd: ROOT,
            env: { ...process.env, GRADLE_USER_HOME: f.home },
            encoding: 'utf8',
          },
        );
        assert.equal(build.status, 0, build.stdout + build.stderr);
        return { log: build.stdout, staged: f.stage() };
      };

      const first = job('one');
      assert.equal(first.staged.output, 'changed=true\n', first.staged.stdout);
      assert.equal(f.names().length, 1, first.staged.stdout);
      const [one] = f.names();
      assert.notEqual(one, C);

      const same = job('one');
      assert.match(same.log, /:gen FROM-CACHE/);
      assert.equal(same.staged.output, 'changed=false\n', same.staged.stdout);
      assert.deepEqual(f.names(), [one]);

      const changed = job('two');
      assert.equal(
        changed.staged.output,
        'changed=true\n',
        changed.staged.stdout,
      );
      assert.equal(f.names().length, 1, changed.staged.stdout);
      assert.notEqual(f.names()[0], one);
    });
  },
);
