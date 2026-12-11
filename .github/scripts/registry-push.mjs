/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { appendFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import {
  CHART,
  CHART_REGISTRIES,
  IMAGE_REGISTRIES,
  registryReader,
} from './release-published.mjs';

// What a push of a release's image or chart may do, from what the registries
// already hold at the version: a version, once pushed, is never replaced by
// other bytes (#8453).
//
//   node .github/scripts/registry-push.mjs image <name> --version <v>
//   node .github/scripts/registry-push.mjs chart --version <v>
//
// It reads each registry's version tag anonymously by default, as a user's
// `docker pull` or `helm pull` does; when DOCKERHUB_USERNAME and
// DOCKERHUB_TOKEN are set in the environment, Docker Hub's token request uses
// Basic auth to `https://auth.docker.io/token` so shared runners do not hit
// anonymous 429 rate limits (#8854). GHCR is the source: an image
// is built once and pushed there, then that index is copied to the others; the
// chart is pushed there first, and Docker Hub gets a carbon copy of its
// manifest. So:
//
// - absent everywhere: build (or package) and push, as a first run does;
// - on GHCR at a digest: no build; every other registry must be absent or at
//   that digest, and the copies (re)point the tags at it, which changes nothing
//   for a tag already there and finishes the copies a failed run left;
// - on another registry at another digest, or on another registry but not on
//   GHCR: refused, since no run can make those bytes the same again.
//
// Only a 200 with a digest or a clean 404 is an answer; anything else (a
// refused token, a 5xx after the reader's retries) refuses the push. The plan
// is written to GITHUB_OUTPUT when it is set: `build` (true/false), `source`
// (GHCR's digest, empty when building) and, for each registry, `<key>` (true
// when it still needs the version).

/** Why a refused anonymous read may be a repository never pushed. */
export const NEW_REPOSITORY =
  'An anonymous read cannot tell a repository not yet created, or private, from one it may not read: before a release first carries a new image or chart, create its repository on every registry without any release version and make it public (typescript/RELEASING.md), so the release reads 404 and builds the version itself';

/** The registries' output keys, by name. */
export const KEYS = {
  GHCR: 'ghcr',
  'Docker Hub': 'dockerhub',
  Aliyun: 'aliyun',
};

/**
 * The push plan for one artifact from its reads, one per registry in order,
 * GHCR first: `{ build, source, missing }`, `missing` naming the registries
 * that do not have the version yet. Throws the reason a push is refused.
 */
export function pushPlan(what, reads) {
  for (const { registry, status, digest } of reads)
    if (!(status === 404 || (status === 200 && digest)))
      throw new Error(
        `${registry}: ${what} answered ${status}${status === 200 ? ' with no digest' : ''}; neither present with a digest nor absent, so nothing is pushed${status === 401 || status === 403 ? `. ${NEW_REPOSITORY}` : ''}`,
      );
  const [source, ...copies] = reads;
  const present = copies.filter(({ status }) => status === 200);
  if (source.status === 404) {
    if (present.length > 0)
      throw new Error(
        `${what} is absent on ${source.registry} but present on ${present.map(({ registry, digest }) => `${registry} at ${digest}`).join(', ')}: ${source.registry} is the source, and a build cannot make the same bytes; restore ${source.registry} from it by hand`,
      );
    return {
      build: true,
      source: undefined,
      missing: reads.map(({ registry }) => registry),
    };
  }
  const other = present.filter(({ digest }) => digest !== source.digest);
  if (other.length > 0)
    throw new Error(
      `${what} is ${source.digest} on ${source.registry} but ${other.map(({ registry, digest }) => `${digest} on ${registry}`).join(', ')}: a version is never replaced, so nothing is pushed`,
    );
  return {
    build: false,
    source: source.digest,
    missing: copies
      .filter(({ status }) => status === 404)
      .map(({ registry }) => registry),
  };
}

/** Reads one artifact's version tag on each of `registries`. */
export async function readTags(registries, name, version, reader) {
  const reads = [];
  for (const registry of registries) {
    let read;
    try {
      read = await reader.manifest(
        registry.host,
        `${registry.namespace}/${name}`,
        version,
        { head: true },
      );
    } catch (error) {
      // A refused token (GHCR answers 403 for a repository it does not
      // know) or a read that failed after the reader's retries: no answer.
      throw new Error(
        `${registry.name}: ${name}:${version} could not be read (${error.message}), so nothing is pushed${/refused an anonymous token/.test(error.message) ? `. ${NEW_REPOSITORY}` : ''}`,
        { cause: error },
      );
    }
    const { status, digest } = read;
    reads.push({
      registry: registry.name,
      status,
      ...(digest ? { digest } : {}),
    });
  }
  return reads;
}

/** The plan as GITHUB_OUTPUT lines. */
export function outputLines(plan, registries) {
  return [
    `build=${plan.build}`,
    `source=${plan.source ?? ''}`,
    ...registries.map(
      ({ name }) => `${KEYS[name]}=${plan.missing.includes(name)}`,
    ),
  ];
}

/** The arguments: `image <name> --version <v>` or `chart --version <v>`. */
export function parseArgs(args) {
  const [kind, ...rest] = args;
  const name = kind === 'image' ? rest.shift() : CHART;
  const at = rest.indexOf('--version');
  const version = at === -1 ? undefined : rest[at + 1];
  if (
    !['image', 'chart'].includes(kind) ||
    !name ||
    name.startsWith('--') ||
    !version
  )
    throw new Error(
      'registry-push.mjs image <name> --version <v> | chart --version <v>',
    );
  return {
    kind,
    name,
    version,
    registries: kind === 'image' ? IMAGE_REGISTRIES : CHART_REGISTRIES,
  };
}

/** Docker Hub credentials from the environment, when both are set. */
export function dockerHubCredentials(env = process.env) {
  const username = env.DOCKERHUB_USERNAME;
  const token = env.DOCKERHUB_TOKEN;
  if (
    typeof username === 'string' &&
    username.trim().length > 0 &&
    typeof token === 'string' &&
    token.trim().length > 0
  )
    return { username, token };
  return undefined;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const { kind, name, version, registries } = parseArgs(process.argv.slice(2));
  const reads = await readTags(
    registries,
    name,
    version,
    registryReader({ dockerHub: dockerHubCredentials() }),
  );
  for (const { registry, status, digest } of reads)
    console.log(
      `${registry}: ${name}:${version} ${status === 200 ? (digest ?? 'with no digest') : status === 404 ? 'absent (404)' : `answered ${status}`}`,
    );
  const plan = pushPlan(`${kind} ${name}:${version}`, reads);
  const lines = outputLines(plan, registries);
  console.log(lines.join('\n'));
  if (process.env.GITHUB_OUTPUT)
    appendFileSync(process.env.GITHUB_OUTPUT, `${lines.join('\n')}\n`);
}
