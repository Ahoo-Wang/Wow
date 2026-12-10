/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
// The sizing figures the performance pages lost with the Actions reports (#8744), measured on the Apple M5 Max
// through the suites of .github/scripts/bench.mjs, one item at a time:
// - light: E3 at fixed light rates on both stores (cliff-e3-pg, cliff-e3-mongo, unchanged);
// - cold: a million accounts, nothing cached (cold-pg, cold-mongo, unchanged);
// - sustainable: E2 and E4's sustainable rates by bisection (local capacity suites; E2 on PostgreSQL is a trial: no
//   suite of bench.mjs runs it there);
// - cost: open-loop runs at stated rates for each scenario on both stores, for the CPU per command split by
//   container and the store's commits and WAL bytes per command (local fixed suites);
// - e5: three nodes, E1 and E3 at fixed rates, steady and with node 2 stopped mid-measurement and restarted
//   (e5-pg, e5-mongo, unchanged), through a macOS reader of the host's processes (MACOS_PROCESSES); `e5-trial` is
//   e5-pg alone, the trial that shows the hand-over works on this host before the readings.
// No CPU sets (macOS has no taskset): the load generator, the node and the stores share the 18 cores.
//
//   node run.mjs <light|cold|sustainable|cost> <out>    the item's suites into <out>/<suite>/, then <out>/report.md
//
// WOW_REPO names the checkout measured, whose test/benchmarks builds the suites run.
import { spawnSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const repo = process.env.WOW_REPO;
if (!repo) throw new Error('Set WOW_REPO to the checkout measured.');
const { SUITES, runSuite, readSuites, renderReport } = await import(
  pathToFileURL(join(repo, '.github/scripts/bench.mjs')).href
);

const PG = SUITES['sustainable-pg'].arm;
const MONGO = SUITES['sustainable-mongo'].arm;

// The single-node sustainable rates of the M5 Max snapshot at 1e79800e1f (m5max-snapshot.md: uniform keys, closed
// loop, the highest step with p99 within 200 ms and no error). The stated rates below are shares of them, per store
// and scenario.
const SUSTAINABLE = {
  postgres: { E1: 40240.4, E3: 8946.7 },
  mongo: { E1: 27726.5, E3: 6496.1 },
};
// Two rates a scenario, so that the node's CPU per command and its fixed CPU (background work spread over fewer
// commands at a lower rate) come apart as a line through two points: 10% of the sustainable rate is light load, 30%
// a load still well inside it in open loop on this host.
const SHARES = [0.1, 0.3];
// E2 and E1-large have no snapshot figure: E1's shares, halved, since an E2 operation is a write and the read of it
// and an E1-large command carries a payload far larger than E1's. The mix (E1:50, E4-state:40, E4-list:10) writes
// half as much as E1 at a rate and reads the rest, so it takes E1's shares as they are.
const HALF = 0.5;
const rates = (store, scenario, factor = 1) =>
  SHARES.map(share =>
    Math.round((SUSTAINABLE[store][scenario] * share * factor) / 10) * 10,
  );
const runsOf = (arm, scenario, base, factor = 1) =>
  rates(arm.backend, base, factor).map(rate => ({ arm, rate, scenario }));

const capacity = (from, scenarios, answers) => ({
  ...SUITES[from],
  scenarios,
  answers,
});
const cost = (arm, runs, answers, extra = {}) => ({
  group: 'head',
  kind: 'fixed',
  distribution: 'uniform',
  runs,
  answers,
  ...extra,
});
const mixed = arm =>
  cost(
    arm,
    runsOf(arm, 'mixed', 'E1'),
    `The mix (${SUITES['mixed-pg'].mix}) at 10% and 30% of E1's sustainable rate on the M5 Max, ${arm.backend}.`,
    { scenario: 'mixed', mix: SUITES['mixed-pg'].mix },
  );

SUITES['m5max-capacity-sustainable-pg'] = capacity(
  'sustainable-pg',
  ['E4-state'],
  "E4's sustainable rate on PostgreSQL on the M5 Max, by bisection.",
);
SUITES['m5max-capacity-sustainable-mongo'] = capacity(
  'sustainable-mongo',
  ['E2', 'E4-state'],
  "E2's and E4's sustainable rates on MongoDB on the M5 Max, by bisection.",
);
SUITES['m5max-capacity-sustainable-pg-e2-trial'] = capacity(
  'sustainable-pg',
  ['E2'],
  "A trial: E2's sustainable rate on PostgreSQL, which no suite of bench.mjs runs.",
);
for (const arm of [PG, MONGO]) {
  const store = arm.backend === 'postgres' ? 'pg' : 'mongo';
  SUITES[`m5max-capacity-cost-${store}`] = cost(
    arm,
    [
      ...runsOf(arm, 'E1', 'E1'),
      ...runsOf(arm, 'E3', 'E3'),
      ...runsOf(arm, 'E1-large', 'E1', HALF),
      ...(store === 'mongo' ? runsOf(arm, 'E2', 'E1', HALF) : []),
    ],
    `E1, E3, E1-large${store === 'mongo' ? ' and E2' : ''} at stated rates on the M5 Max, ${arm.backend}: CPU per command by container, the store's commits and bytes per command.`,
  );
  SUITES[`m5max-capacity-cost-mixed-${store}`] = mixed(arm);
}
SUITES['m5max-capacity-cost-pg-e2-trial'] = cost(
  PG,
  runsOf(PG, 'E2', 'E1', HALF),
  'A trial: E2 at stated rates on PostgreSQL, which no suite of bench.mjs runs.',
);

// The hand-over helper's process functions (bench.mjs's HOST_PROCESSES reads /proc and uses mapfile, which macOS and
// its bash 3.2 lack), with ps, lsof and plain loops, in the same contract:
// - node_pid <port>: the pid of the node serving the port; nothing once the node is stopped (it has exited);
// - node_argv <pid>: its command line into ARGV, split at whitespace (`ps -o args=` prints it joined, so an argument
//   holding a space would split: the benchmark server's have none); empty for a node that has exited;
// - node_cwd <pid>: its working directory (lsof); nothing for a node that has exited;
// - signal <TERM|KILL|0> <pid>: kill; signal 0 fails once the node has exited, which is how the helper waits for a
//   stopped node to be gone before it restarts it.
// The helper reads the command line and the directory before it stops the node, so a stopped node's empty answers
// only end its waits.
const MACOS_PROCESSES = `
node_pid() { pgrep -f -- "--server.port=$1" | head -1; }
node_argv() { read -r -a ARGV <<<"$(ps -ww -o args= -p "$1")"; }
node_cwd() { lsof -a -p "$1" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p'; }
signal() { kill "-$1" "$2"; }
`;

const ITEMS = {
  light: ['cliff-e3-pg', 'cliff-e3-mongo'],
  cold: ['cold-pg', 'cold-mongo'],
  sustainable: [
    'm5max-capacity-sustainable-pg',
    'm5max-capacity-sustainable-mongo',
    'm5max-capacity-sustainable-pg-e2-trial',
  ],
  e5: ['e5-pg', 'e5-mongo'],
  'e5-trial': ['e5-pg'],
  cost: [
    'm5max-capacity-cost-pg',
    'm5max-capacity-cost-mongo',
    'm5max-capacity-cost-mixed-pg',
    'm5max-capacity-cost-mixed-mongo',
    'm5max-capacity-cost-pg-e2-trial',
  ],
};

const [item, out] = process.argv.slice(2);
if (!ITEMS[item] || !out) {
  throw new Error(`usage: run.mjs ${Object.keys(ITEMS).join('|')} <out>`);
}
const git = (...args) =>
  spawnSync('git', ['-C', repo, ...args], { encoding: 'utf8' }).stdout.trim();
const refs = {
  headRef: git('rev-parse', '--abbrev-ref', 'HEAD'),
  headSha: git('rev-parse', 'HEAD'),
  harness: 'local Apple M5 Max',
};

// A suite that throws does not stop the item's next one.
let failures = 0;
for (const name of ITEMS[item]) {
  console.log(`[run.mjs] ${new Date().toISOString()} suite ${name}`);
  try {
    const suite = runSuite(name, {
      // bench.sh behind the build check: an install that is not the tree's build stops the item, never a rebuild.
      benchPath: join(repo, 'test/benchmarks/results/reports/m5max-capacity/scripts/bench-guard.sh'),
      out: join(out, name),
      warmUp: 30,
      measure: 40,
      repeats: 2,
      fraction: 0.8,
      p99LimitMs: 200,
      mode: 'clean',
      processes: MACOS_PROCESSES,
      installs: {
        head: join(repo, 'test/benchmarks/server/build/install/benchmark-server'),
      },
      refs,
    });
    failures += suite.failures;
    console.log(
      `[run.mjs] ${new Date().toISOString()} suite ${name} done, ${suite.failures} failures`,
    );
  } catch (error) {
    failures += 1;
    console.log(`[run.mjs] suite ${name} threw: ${error.stack ?? error}`);
  }
}
const suites = readSuites(out);
if (suites.length > 0) {
  writeFileSync(
    join(out, 'report.md'),
    renderReport(suites, { ...refs, skipped: [], noise: {} }),
  );
}
process.exitCode = failures > 0 ? 1 : 0;
