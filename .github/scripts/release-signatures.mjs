#!/usr/bin/env node
/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { pathToFileURL } from 'node:url';
import {
  CHART,
  IMAGE_REGISTRIES,
  IMAGES,
  registryReader,
} from './release-published.mjs';

// The release notes' section on the signatures (#8453): the digest of each
// image and of the chart, read anonymously from GHCR once image-check and
// chart-check found one digest on every registry, and the `cosign verify`
// line that checks each. A digest with no signature tag on GHCR or Docker Hub
// gives no section, so the release page never names a signature that is not
// there (the tag's presence, not its identity: the push job verified that). package-deploy.yml's release-notes job adds it to
// the notes of the GitHub release:
//
//   node .github/scripts/release-signatures.mjs --version <v>
//
// image-deploy.yml and chart-deploy.yml sign keyless: the certificate names
// the workflow that signed at the release's tag (its job_workflow_ref) and
// GitHub's OIDC issuer.

export const HEADING = '## Verify the images and the chart';
export const REPOSITORY = 'Ahoo-Wang/Wow';
export const ISSUER = 'https://token.actions.githubusercontent.com';
const GHCR = IMAGE_REGISTRIES[0];
/** Where image-deploy.yml and chart-deploy.yml sign: Aliyun is not signed. */
export const SIGNED_REGISTRIES = IMAGE_REGISTRIES.slice(0, 2);

/** The tag of cosign's legacy signature of `digest`. */
export function signatureTag(digest) {
  return `${digest.replace(':', '-')}.sig`;
}

/** The certificate identity of a release's signatures made by `workflow`. */
export function identity(workflow, version) {
  return `https://github.com/${REPOSITORY}/.github/workflows/${workflow}@refs/tags/v${version}`;
}

/** The `cosign verify` command of `reference` signed by `workflow`. */
export function verifyCommand(workflow, version, reference) {
  return [
    'cosign verify \\',
    `  --certificate-identity ${identity(workflow, version)} \\`,
    `  --certificate-oidc-issuer ${ISSUER} \\`,
    `  ${reference}`,
  ].join('\n');
}

/**
 * The section, from `digests`: a Map of each name of IMAGES and CHART to its
 * digest on GHCR.
 */
export function signatureNotes(version, digests) {
  const ghcr = name => `${GHCR.host}/${GHCR.namespace}/${name}`;
  const rows = [
    ...IMAGES.map(image => `| \`${image}\` | \`${digests.get(image)}\` |`),
    `| \`${CHART}\` (Helm chart) | \`${digests.get(CHART)}\` |`,
  ];
  const [first] = IMAGES;
  return [
    HEADING,
    '',
    `Every image and the Helm chart are signed keyless with Sigstore on GHCR and Docker Hub by the release's own workflows at \`v${version}\`. Their digests, one on every registry:`,
    '',
    '| Artifact | Digest |',
    '|---|---|',
    ...rows,
    '',
    `An image, here \`${first}\` (the same for each, by its name and digest):`,
    '',
    '```bash',
    verifyCommand(
      'image-deploy.yml',
      version,
      `${ghcr(first)}@${digests.get(first)}`,
    ),
    '```',
    '',
    'The chart:',
    '',
    '```bash',
    verifyCommand(
      'chart-deploy.yml',
      version,
      `${ghcr(CHART)}@${digests.get(CHART)}`,
    ),
    '```',
    '',
    `Docker Hub (\`docker.io/ahoowang/\`) holds the same signatures. Aliyun's copies are not signed: pull them by the digest above, which the signature on GHCR or Docker Hub covers. An image's signature is of its index, the digest a tag resolves to; verify that digest, not a single platform's.`,
    '',
  ].join('\n');
}

/**
 * Each image's and the chart's digest on GHCR, read anonymously, each with its
 * signature tag on GHCR and Docker Hub.
 */
export async function readDigests(version, reader = registryReader()) {
  const digests = new Map();
  for (const name of [...IMAGES, CHART]) {
    const read = await reader.manifest(
      GHCR.host,
      `${GHCR.namespace}/${name}`,
      version,
      { head: true },
    );
    if (read.status !== 200 || !/^sha256:[0-9a-f]{64}$/.test(read.digest ?? ''))
      throw new Error(
        `${GHCR.host}/${GHCR.namespace}/${name}:${version} gave no digest (${read.status})`,
      );
    for (const registry of SIGNED_REGISTRIES) {
      const repository = `${registry.namespace}/${name}`;
      const tag = signatureTag(read.digest);
      const signature = await reader.manifest(registry.host, repository, tag, {
        head: true,
      });
      if (signature.status !== 200)
        throw new Error(
          `${registry.host}/${repository}@${read.digest} is not signed: its ${tag} is ${signature.status}`,
        );
    }
    digests.set(name, read.digest);
  }
  return digests;
}

/** `--version <v>`, a release's version without its `v`. */
export function parseArgs(args) {
  if (
    args.length !== 2 ||
    args[0] !== '--version' ||
    !/^\d+\.\d+\.\d+(?:-[\w.]+)?$/.test(args[1])
  )
    throw new Error(
      `release-signatures.mjs --version <x.y.z[-pre]>, not ${args.join(' ')}`,
    );
  return { version: args[1] };
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  try {
    const { version } = parseArgs(process.argv.slice(2));
    process.stdout.write(signatureNotes(version, await readDigests(version)));
  } catch (error) {
    console.error(`release-signatures: ${error.message}`);
    process.exit(1);
  }
}
