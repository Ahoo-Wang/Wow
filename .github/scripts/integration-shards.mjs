/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

// Checks that ci.yml's check and integration shards run every module's checks
// and every integration test exactly once (ci.yml's scope job runs it):
//
//   node .github/scripts/integration-shards.mjs
//
// Every project of `integrationTestProjects` (build.gradle.kts) must be in
// the `projects` of exactly one shard of the `integration` job's matrix, and a
// shard may name no other project. A project in no shard would never run on a
// pull request; one in two would run twice. The `check` job's matrix must run
// each check shard of build.gradle.kts (`checkShards` and `rest`) once and no
// other: a shard left out would leave its modules unchecked. Codecov's
// after_n_builds (codecov.yml) must be the uploads of a full run: one per shard
// of each matrix, the `integration` flag's and the `jvm-unit` flag's, or
// Codecov would judge its statuses early or never.

/** The Gradle paths of `integrationTestProjects = includedProjects(...)`. */
export function gradleProjects(buildScript) {
  const list = /val integrationTestProjects = includedProjects\(([^)]*)\)/.exec(
    buildScript,
  );
  if (!list) {
    throw new Error('build.gradle.kts declares no integrationTestProjects');
  }
  return [...list[1].matchAll(/"(:[^"]+)"/g)].map(match => match[1]);
}

/** The text of ci.yml's job `name`, or undefined. */
function jobOf(workflow, name) {
  return workflow
    .split(new RegExp(`^ {2}${name}:$`, 'm'))[1]
    ?.split(/^ {2}\S/m)[0];
}

/**
 * The `shard: [a, b]` list of a job's matrix, or undefined. The check and integration matrices list their shards so
 * that the JDK legs (`java`) cross them; an `include` entry then adds a shard's own keys (`projects`, `publications`).
 */
export function matrixShards(job) {
  const list = /^\s+(?:#\s*all-shards|shard): \[([^\]]*)\]/m.exec(job)?.[1];
  return list
    ?.split(',')
    .map(shard => shard.trim())
    .filter(Boolean);
}

/** The shards of the `integration` job's matrix: `{ shard, projects }`, from its `include` or `INTEGRATION_PROJECTS_*` entries. */
export function workflowShards(workflow) {
  const job = jobOf(workflow, 'integration');
  if (!job) {
    throw new Error('ci.yml has no integration job');
  }
  const fromInclude = [
    ...job.matchAll(/- shard: (\S+)\n\s+projects: ([^\n]+)/g),
  ].map(([, shard, projects]) => ({
    shard,
    projects: projects.trim().split(/\s+/),
  }));
  if (fromInclude.length > 0) return fromInclude;
  return [
    ...job.matchAll(
      /INTEGRATION_PROJECTS_([a-z0-9_]+):\s*['"]?([^'"\n]+)['"]?/g,
    ),
  ].map(([, key, projects]) => ({
    shard: key.replaceAll('_', '-'),
    projects: projects.trim().split(/\s+/),
  }));
}

/**
 * Whether the integration matrix's `shard` list and its `include` entries name the same shards: a listed shard with
 * no entry would run no project, and an entry with no listed shard a leg of its own without the JDK legs.
 */
export function integrationListProblems(workflow) {
  const listed = matrixShards(jobOf(workflow, 'integration') ?? '');
  if (!listed) return ['the integration matrix lists no shards'];
  const entries = workflowShards(workflow).map(({ shard }) => shard);
  return [
    ...listed
      .filter(shard => !entries.includes(shard))
      .map(
        shard => `the integration matrix lists ${shard}, which has no projects`,
      ),
    ...entries
      .filter(shard => !listed.includes(shard))
      .map(
        shard =>
          `the integration matrix gives projects to ${shard}, which it does not list`,
      ),
  ];
}

/** The `after_n_builds` of the `flag` in codecov.yml, or undefined. */
/** The check shards build.gradle.kts declares (`checkShards`), and `rest`, which takes every other module. */
export function gradleCheckShards(buildScript) {
  const block = /val checkShards = mapOf\(([\s\S]*?)\n\)/.exec(buildScript);
  if (!block) {
    throw new Error('build.gradle.kts declares no checkShards');
  }
  return [
    ...[...block[1].matchAll(/"([\w-]+)" to includedProjects\(/g)].map(
      match => match[1],
    ),
    'rest',
  ];
}

/** The shards of ci.yml's check matrix: its `shard` list, else its `include` entries. */
export function workflowCheckShards(workflow) {
  const job = jobOf(workflow, 'check');
  if (!job) {
    throw new Error('ci.yml has no check job');
  }
  return (
    matrixShards(job) ??
    [...job.matchAll(/- shard: (\S+)/g)].map(match => match[1])
  );
}

/** Whether ci.yml's check matrix runs each shard of build.gradle.kts once, and no other. */
export function checkShardProblems(gradleShards, workflowShards) {
  const problems = [];
  for (const shard of gradleShards) {
    const runs = workflowShards.filter(it => it === shard).length;
    if (runs !== 1) {
      problems.push(
        `the check shard ${shard} runs ${runs} times in the check matrix`,
      );
    }
  }
  for (const shard of new Set(workflowShards)) {
    if (!gradleShards.includes(shard)) {
      problems.push(
        `the check matrix's shard ${shard} is not a check shard of build.gradle.kts`,
      );
    }
  }
  return problems;
}

export function codecovBuilds(codecov, flag) {
  const builds = new RegExp(
    `- name: ${flag}\\n\\s+after_n_builds: (\\d+)`,
  ).exec(codecov)?.[1];
  return builds === undefined ? undefined : Number(builds);
}

/** What is wrong with `shards` as a partition of `projects`; empty when nothing is. */
export function shardProblems(projects, shards) {
  const problems = [];
  if (shards.length === 0) {
    problems.push('the integration matrix has no shards');
  }
  const shardsOf = new Map(projects.map(project => [project, []]));
  for (const { shard, projects: shardProjects } of shards) {
    for (const project of shardProjects) {
      if (!shardsOf.has(project)) {
        problems.push(
          `${project} (shard ${shard}) is not in integrationTestProjects`,
        );
      } else {
        shardsOf.get(project).push(shard);
      }
    }
  }
  for (const [project, owners] of shardsOf) {
    if (owners.length === 0) {
      problems.push(`${project} is in no shard`);
    } else if (owners.length > 1) {
      problems.push(
        `${project} is in ${owners.length} shards: ${owners.join(', ')}`,
      );
    }
  }
  return problems;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const projects = gradleProjects(readFileSync('build.gradle.kts', 'utf8'));
  const shards = workflowShards(
    readFileSync('.github/workflows/ci.yml', 'utf8'),
  );
  const workflow = readFileSync('.github/workflows/ci.yml', 'utf8');
  const checkShards = workflowCheckShards(workflow);
  const problems = [
    ...shardProblems(projects, shards),
    ...integrationListProblems(workflow),
    ...checkShardProblems(
      gradleCheckShards(readFileSync('build.gradle.kts', 'utf8')),
      checkShards,
    ),
  ];
  const codecov = readFileSync('codecov.yml', 'utf8');
  const expected = {
    'jvm-unit': checkShards.length,
    integration: shards.length,
  };
  for (const [flag, builds] of Object.entries(expected)) {
    const actual = codecovBuilds(codecov, flag);
    if (actual !== builds) {
      problems.push(
        `codecov.yml: the ${flag} flag's after_n_builds is ${actual}, not ${builds}`,
      );
    }
  }
  for (const { shard, projects: shardProjects } of shards) {
    console.log(`${shard}: ${shardProjects.join(' ')}`);
  }
  if (problems.length > 0) {
    for (const problem of problems) {
      console.error(`::error file=.github/workflows/ci.yml::${problem}`);
    }
    process.exit(1);
  }
  console.log(
    `${projects.length} integration test projects, each in exactly one of ${shards.length} shards; check shards ${checkShards.join(', ')}; Codecov waits for ${shards.length} integration uploads and ${checkShards.length} unit uploads`,
  );
}
