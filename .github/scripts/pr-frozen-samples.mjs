/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { compareVersions, parseVersion } from './project-version.mjs';

// Guards frozen wire/storage/HTTP compatibility samples under `frozen/` from
// edits, renames or removals once their release has shipped.
// Invoked by pr-safety.sh from the trusted base commit with `{pr, files}` on
// stdin; never checks out or executes pull request code.

/** The release that freezes what lies under `frozen/` outside a `<x.Y.0>/`. */
const FIRST_FROZEN = '10.0.0';

/** A path under a `frozen/`, with the `<x.Y.0>` right below it, if it has one. */
const FROZEN_SAMPLE = /(?:^|\/)frozen\/(?:(\d+\.\d+\.0)\/)?/;

const frozenMatch = ({ filename, previous_filename, status }) => {
  if (status === 'added' || status === 'copied') return undefined;
  const path =
    status === 'renamed' ? (previous_filename ?? filename) : filename;
  const match = FROZEN_SAMPLE.exec(path);
  return match
    ? { path, release: match[1] ?? FIRST_FROZEN, explicit: Boolean(match[1]) }
    : undefined;
};

/**
 * An error for each file under a `frozen/` that a pull request changes, renames
 * or removes once the base version is the release that froze it, or later:
 * `x.Y.0` for `frozen/<x.Y.0>/`, and 10.0.0 for a file right under `frozen/` or
 * in any other directory there. Its pre-releases may still change it. A new
 * file is always allowed, and a renamed one is judged by where it was.
 */
export function frozenSampleErrors(files, version) {
  const base = parseVersion(version);
  if (!base) throw new Error(`not a version: ${version}`);
  return files.flatMap(file => {
    const found = frozenMatch(file);
    if (!found || compareVersions(base, parseVersion(found.release)) < 0)
      return [];
    return found.explicit
      ? `${found.path}: frozen sample under frozen/${found.release}/ cannot be changed, renamed or removed once the base is ${found.release} or later (base is ${version}).`
      : `${found.path}: frozen sample under frozen/ cannot be changed, renamed or removed once the base is ${found.release} or later (base is ${version}). Put what is new under frozen/<x.Y.0>/ of the next minor, and point its test there.`;
  });
}

const printError = message =>
  console.log(
    `::error title=PR Safety::${message
      .replaceAll('%', '%25')
      .replaceAll('\r', '%0D')
      .replaceAll('\n', '%0A')}`,
  );

function main() {
  const { pr, files } = JSON.parse(readFileSync(0, 'utf8'));
  if (!files.some(frozenMatch)) return;
  try {
    const repository = pr.base.repo.full_name;
    const { content } = JSON.parse(
      execFileSync(
        'gh',
        [
          'api',
          `repos/${repository}/contents/gradle.properties?ref=${encodeURIComponent(pr.base.ref)}`,
        ],
        { encoding: 'utf8', maxBuffer: 1 << 24 },
      ),
    );
    if (typeof content !== 'string')
      throw new Error('base gradle.properties had no content');
    const text = Buffer.from(content, 'base64').toString('utf8');
    const match = /^version=(.*)$/m.exec(text);
    if (!match)
      throw new Error('base gradle.properties has no version property');
    for (const error of frozenSampleErrors(files, match[1].trim())) {
      printError(error);
      process.exitCode = 1;
    }
  } catch (error) {
    printError(
      `GitHub gave no base version, which says nothing of this change. Re-run this check. (${error.message})`,
    );
    process.exitCode = 1;
  }
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  main();
}
