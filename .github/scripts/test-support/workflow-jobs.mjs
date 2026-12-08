/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { ROOT } from '../project-version.mjs';

// Reads the workflows under .github/workflows as text, for the tests that hold
// their wiring (package-deploy.test.mjs) and the no-cache rule
// (workflow-caches.test.mjs). Test support only: repo-hygiene.mjs's check for
// CI scripts nothing runs reads .github/scripts/*.mjs alone, and never counts
// a test as a caller.

/**
 * A workflow's jobs, read from its text: each job's lines (comments left out),
 * its direct needs and its steps.
 */
export function workflowJobs(file) {
  const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
  return Object.fromEntries(
    [
      ...text
        .slice(text.indexOf('\njobs:\n'))
        // A job's name may carry a comment; its lines are indented by four or
        // more, and a comment line inside it may be indented by anything.
        .matchAll(/^ {2}([\w-]+):[ \t]*(?:#.*)?\n((?:(?: {4}.*| *#.*)?\n)+)/gm),
    ].map(([, name, lines]) => {
      // Comments are not what a job does.
      const body = lines.replace(/^ *#.*\n/gm, '');
      // `needs: x`, `needs: [a, b]` (on one line or over several), or a block
      // list (`- a`).
      const needs =
        /^ {4}needs:(?:\s*\[([^\]]*)\]|[ \t]*([\w-]+)[ \t]*$|[ \t]*\n((?: {6}- .*\n)+))/m.exec(
          body,
        );
      return [
        name,
        {
          body,
          needs: needs
            ? (needs[1] ?? needs[2] ?? needs[3].replace(/^ {6}- /gm, ','))
                .split(/[,\n]/)
                .map(need => need.trim())
                .filter(Boolean)
            : [],
          steps: body.split(/^ {6}- /m).slice(1),
        },
      ];
    }),
  );
}
/**
 * A `permissions:` key's value at `indent` (a job's: 4; the workflow's: 0),
 * on its line and the lines below it, without trailing comments; undefined
 * when the key is absent.
 */
export function permissionsOf(text, indent) {
  const block = new RegExp(
    `^ {${indent}}permissions:(.*(?:\\n {${indent + 2},}\\S.*)*)`,
    'm',
  ).exec(text);
  return block?.[1].replace(/[ \t]+#.*$/gm, '');
}
/**
 * Whether a job's token can change something: it holds a secret or the
 * inherited secrets, or is granted a write in any form (`contents: write`,
 * `id-token: write`, `write-all`, a flow mapping).
 */
export const canWrite = body =>
  /secrets[.:]/.test(body) || /write/.test(permissionsOf(body, 4) ?? '');
/**
 * The writers of a workflow's jobs (in the release workflow: the holders,
 * admission, release-notes, and the callers of image-deploy.yml and
 * chart-deploy.yml).
 */
export const writersOf = workflow =>
  Object.keys(workflow).filter(name => canWrite(workflow[name].body));

/**
 * A workflow's triggers, the keys of its `on:`: `on: x`, `on: [a, b]`, or a
 * block whose keys sit two spaces in, comment lines at any indentation
 * included. A form it does not read (`"on":`, a flow mapping) throws, so a
 * row built on it fails rather than passes.
 */
export function triggersOf(file) {
  const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
  if (/^["']on["']:/m.test(text))
    throw new Error(`${file}: a quoted "on:" is not read`);
  const on = /^on:[ \t]*(.*)\n((?:(?: {2}.*| *#.*)?\n)*)/m.exec(text);
  if (!on) throw new Error(`${file}: no on:`);
  const inline = on[1].replace(/\s+#.*$/, '').trim();
  if (inline.startsWith('#') || inline === '') {
    // Keys two spaces in, or a list (`- x`) two spaces in; any other content
    // (keys four spaces in, a list of mappings) is not read, and throws.
    const block = on[2].replace(/^ *#.*\n/gm, '');
    const triggers = [
      ...block.matchAll(/^ {2}(?:- )?([\w-]+):?[ \t]*(?:#.*)?$/gm),
    ].map(([, trigger]) => trigger);
    if (triggers.length === 0 && block.trim())
      throw new Error(`${file}: an on: block that is not read`);
    return triggers;
  }
  if (inline.startsWith('{'))
    throw new Error(`${file}: a flow-mapping on: is not read`);
  return inline
    .replace(/[[\]]/g, '')
    .split(',')
    .map(trigger => trigger.trim())
    .filter(Boolean);
}
