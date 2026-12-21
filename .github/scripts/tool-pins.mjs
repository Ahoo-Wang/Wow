#!/usr/bin/env node
/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { ROOT } from './project-version.mjs';

// The package managers the release and CI install are pinned by their
// tarball's SHA-512, not by version alone (D654):
//
// - npm-deploy (package-deploy.yml) installs npm's CLI at NPM_VERSION from the
//   tarball `npm pack` fetched, and only when its SHA-512 is NPM_INTEGRITY.
// - The root package.json names pnpm as `pnpm@<version>+sha512.<hex>`, which
//   Corepack and pnpm check when they install it. pnpm/action-setup reads the
//   version alone, so this check is the pin in CI.
//
// Renovate moves NPM_VERSION and pnpm's version, and pnpm's hash with it, but
// it cannot move NPM_INTEGRITY: on every pull request that changes a pin, CI
// runs `node .github/scripts/tool-pins.mjs`, which compares each pin with the
// SHA-512 the npm registry gives that version, so a bump lands only with its
// hash.

export const REGISTRY = 'https://registry.npmjs.org';

/** The two pins, as the files hold them. */
export function readPins(root = ROOT) {
  const deploy = readFileSync(
    join(root, '.github/workflows/package-deploy.yml'),
    'utf8',
  );
  const npmVersion = /^ {6}NPM_VERSION: (\S+)$/m.exec(deploy)?.[1];
  const npmIntegrity = /^ {6}NPM_INTEGRITY: (\S+)$/m.exec(deploy)?.[1];
  const { packageManager } = JSON.parse(
    readFileSync(join(root, 'package.json'), 'utf8'),
  );
  const pnpm = /^pnpm@([^+]+)\+sha512\.([0-9a-f]{128})$/.exec(
    packageManager ?? '',
  );
  if (!npmVersion || !npmIntegrity)
    throw new Error(
      'package-deploy.yml: npm-deploy names no NPM_VERSION and NPM_INTEGRITY',
    );
  if (!pnpm)
    throw new Error(
      `package.json: packageManager '${packageManager}' is not pnpm@<version>+sha512.<hex>`,
    );
  return [
    { name: 'npm', version: npmVersion, integrity: npmIntegrity },
    {
      name: 'pnpm',
      version: pnpm[1],
      integrity: `sha512-${Buffer.from(pnpm[2], 'hex').toString('base64')}`,
    },
  ];
}

/** The SHA-512 integrity the registry gives `name@version`'s tarball. */
export async function registryIntegrity(
  name,
  version,
  { fetch = globalThis.fetch, attempts = 3, delayMs = 2_000 } = {},
) {
  let last;
  for (let attempt = 1; attempt <= attempts; attempt++) {
    try {
      const res = await fetch(`${REGISTRY}/${name}/${version}`, {
        headers: { accept: 'application/json' },
        signal: AbortSignal.timeout(30_000),
      });
      if (res.ok) {
        const integrity = (await res.json())?.dist?.integrity;
        if (/^sha512-/.test(integrity ?? '')) return integrity;
        throw new Error(`${name}@${version}: the registry gives no SHA-512`);
      }
      last = new Error(
        `${name}@${version}: the registry answered ${res.status}`,
      );
      if (res.status < 500 && res.status !== 429) throw last;
    } catch (error) {
      last = error;
      if (/gives no SHA-512|answered 4(?!29)/.test(error.message)) throw error;
    }
    if (attempt < attempts)
      await new Promise(done => setTimeout(done, delayMs));
  }
  throw last;
}

/** The pins that differ from the registry, each as a line saying how. */
export async function check(pins, options) {
  const problems = [];
  for (const { name, version, integrity } of pins) {
    const expected = await registryIntegrity(name, version, options);
    if (expected !== integrity)
      problems.push(
        `${name}@${version} is pinned at ${integrity}, but its tarball is ${expected}`,
      );
  }
  return problems;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  try {
    const pins = readPins();
    const problems = await check(pins);
    if (problems.length > 0) {
      console.error(
        `tool-pins: ${problems.join('; ')}. Update the pin with the version (NPM_INTEGRITY in package-deploy.yml; the hash in package.json's packageManager).`,
      );
      process.exit(1);
    }
    console.log(
      `tool-pins: ${pins.map(({ name, version }) => `${name}@${version}`).join(', ')} match the registry.`,
    );
  } catch (error) {
    console.error(`tool-pins: ${error.message}`);
    process.exit(1);
  }
}
