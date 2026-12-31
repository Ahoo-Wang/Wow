/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { stripCodeFences } from './breaking-label.mjs';
import {
  changedDurations,
  droppedAssertions,
  saidSince,
  unexplainedBreaks,
  unreadLines,
  unsaidLimits,
} from './pr-guards.mjs';
import {
  CHARTS,
  compareVersions,
  parseVersion,
  readProjectVersion,
} from './project-version.mjs';

// PR Safety holds on every pull request: the review line of its body
// (CONTRIBUTING.md, "Who reviews"), and that it is of the code that merges; what the
// body says of a limit, a default or a key it changes, and of a break
// (pr-guards.mjs); and that no rule file or design page over its limit grows.
//
// pr-safety.sh runs this from the base commit, with `{pr, files}` on stdin as
// GitHub answered them. The pull request is never checked out or run: its body
// and its paths are only compared, and escaped before they are printed.

/** Published main code, as AGENTS.md names it: its changed lines count. */
const MAIN =
  /^(api|core|backends|query|edge|compiler|host|extensions|migration|platform|typescript\/wow-[^/]+|test\/(matrix|tck[^/]*|test-[^/]+))\/(.+\/)?src\/(?!test\/|\w+Test\/|testFixtures\/)/;

/** The paths that ask for a review whatever the size of the change. */
export const PATHS = {
  // Published main code that cannot be taken back (stored structures, message
  // formats, REST) or goes wrong unseen (access, queries, concurrency). Whole
  // modules: naming their packages one by one spared no pull request and forgot
  // some.
  main: [
    /^(api|core|backends|query|edge|migration|platform)\/.+\/src\/main\//,
    /^extensions\/(gateway-affinity|models)\//,
    /^host\/spring-boot\/.+\/(query|security)\//,
    /^compiler\/compiler\/.+\/route\//,
    /^typescript\/(wow-client\/src|wow-view-engine\/src\/(analysis|filter|record))\//,
    /(access|authoriz|mask|sensitiv|redact|withh)[^/]*$/i,
  ],
  // From 10.0.0 on, what is published and the configuration keys.
  from10: [
    /\/api\/[^/]+\.api$/,
    /^typescript\/[^/]+\/test\/(api|surface)\//,
    /\/spring-configuration-metadata\.json$/,
  ],
  // Workflows that publish or hold a secret.
  publishing: [
    /^\.github\/workflows\/(chart-deploy|documentation-deploy|gitee-sync|image-deploy|package-deploy|renovate)\.yml$/,
  ],
  ci: [
    // What starts with a capital in .github is for people, such as a template.
    /^\.github\/[^A-Z]/,
    /^(bom|build-logic|config|deploy|gradle|scripts)\//,
    /^[^/]+$/,
    /\.gradle\.kts$/,
    /\/(Dockerfile|\w+\.config\.[jt]s|tsconfig[^/]*\.json)$/,
    // Limits, coverage exclusions, exception lists, check scripts.
    /^test\/(architecture|mutations)\//,
    /^typescript\/[^/]+\/scripts\//,
    /^documentation\/designs\/(constitution|principles|exceptions)\.md$/,
  ],
};

/**
 * What nobody has to read: tests and stories beside their source, generated
 * code, and documents (an API report is none, nor what stands above the rules).
 */
const SKIPPED =
  /\.(test|stories)\.tsx?$|\/generated\/|(?<!\.api|\/constitution|\/principles|\/exceptions)\.md$/;

/** One fixed version: a range such as `1.+` or `1.x` takes what comes later. */
const VERSION = String.raw`v?\d+(?:\.\d+)*(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?(?:\+[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?`;
/**
 * One of three parts, for what npm or an action reads: to them `24` and `3.10`
 * are ranges too.
 */
const SEMVER = String.raw`\d+\.\d+\.\d+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?(?:\+[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?`;
/**
 * What a `~>` of Terraform moves to: `~> 6.50` takes every later minor and
 * `~> 6.50.0` patches alone, so each keeps its number of parts.
 */
const PESSIMISTIC = [String.raw`\d+\.\d+`, SEMVER];
const SHA256 = '[0-9a-f]{64}';
/** An image's name, up to its tag. */
const NAME = String.raw`[\w./:-]+:`;
/** A step or a job of a workflow, up to the version of the action it runs. */
const USES = String.raw`\s+(?:- )?uses: [\w.-]+(?:/[\w.-]+)+@`;

/** A line with a version, digest or commit. What it captures has to stay. */
const pin = (before, moves, after = '') =>
  new RegExp(`^(${before})(?:${moves})(${after})$`);
/** One with an image by tag and digest. Its name and variant (`-alpine`) stay. */
const image = (before, after = '') =>
  new RegExp(
    String.raw`^(${before}(?:[a-z]+-)?)v?\d+(?:\.\d+)*((?:-[a-z][\w.-]*)?)@sha256:${SHA256}(${after})$`,
  );

/**
 * The lines `pnpm set-version` writes (project-version.mjs). It writes each
 * nested package.json too: no list has those, and what one takes in shows in
 * pnpm-lock.yaml.
 */
const RELEASED = [
  [/^gradle\.properties$/, [pin('version=', VERSION)]],
  ...CHARTS.map(chart => [
    new RegExp(`^${chart.replaceAll('.', String.raw`\.`)}$`),
    [pin('(?:version|appVersion): ', VERSION)],
  ]),
];

/**
 * The lines Renovate moves: a file, its pins, and what may come or go alone
 * beside one of these pins that moves.
 */
const PINS = [
  [
    /^\.github\/workflows\/[^/]+\.yml$/,
    [
      // Two patterns, so that a commit never becomes a tag. A tag such as `v7`
      // moves with each release, so one has all three parts.
      pin(USES, `[0-9a-f]{40} # ${VERSION}`),
      pin(USES, `v?${SEMVER}`),
      pin(String.raw`\s+(?:node|python)-version: ['"]?`, SEMVER, `['"]?`),
      // Helm and kind name their releases with a `v`, which has to stay.
      pin(String.raw`\s+version: ['"]?v?`, SEMVER, `['"]?`),
      pin(String.raw`\s+[A-Z0-9_]+_VERSION: ['"]?`, SEMVER, `['"]?`),
      image(
        String.raw`\s+(?:renovate-image: |driver-opts: image=|[A-Z0-9_]+_IMAGE: )${NAME}`,
      ),
    ],
  ],
  [
    // A lockfile holds no pin, whatever one of its lines looks like.
    /^(?!pnpm-lock\.yaml$).+\.ya?ml$/,
    [
      image(String.raw`\s+(?:- )?image: ${NAME}`),
      image(String.raw`\s+newTag: `),
    ],
  ],
  [
    /(^|\/)Dockerfile$/,
    [
      image(
        String.raw`FROM (?:--platform=\S+ )?${NAME}`,
        String.raw`(?: AS [\w-]+)?`,
      ),
      image(`ARG [A-Z_]*IMAGE=${NAME}`),
    ],
  ],
  [
    /\.(sh|env)$/,
    [
      pin('[A-Z0-9_]+_VERSION="?(?:[a-z]+-)?', VERSION, '"?'),
      pin('[A-Z0-9_]+_SHA256="?', SHA256, '"?'),
      image(`[A-Z0-9_]*IMAGE=${NAME}`),
    ],
  ],
  [
    /^\.github\/gcp-ci\/.+\.tf$/,
    [
      pin(String.raw`\s+(?:required_)?version\s+= ">= `, VERSION, '"'),
      ...PESSIMISTIC.map(parts =>
        pin(String.raw`\s+(?:required_)?version\s+= "~> `, parts, '"'),
      ),
      pin(String.raw`\s+temurin\d+_version\s+= "jdk-`, VERSION, '"'),
      pin(String.raw`\s+\w+_sha256\s+= "`, SHA256, '"'),
      image(String.raw`\s+\w+_image\s+= "${NAME}`, '"'),
    ],
  ],
  [
    /^\.github\/gcp-ci\/.+\/\.terraform\.lock\.hcl$/,
    [
      pin('  version     = "', VERSION, '"'),
      ...PESSIMISTIC.map(parts => pin('  constraints = "~> ', parts, '"')),
    ],
    // One hash for each platform a provider is built for.
    /^ {4}"(h1:[\w+/]{43}=|zh:[0-9a-f]{64})",$/,
  ],
  [
    /^gradle\/libs\.versions\.toml$/,
    [pin(String.raw`[\w.-]+ = "`, VERSION, '"')],
  ],
  [
    /^gradle\/wrapper\/gradle-wrapper\.properties$/,
    [
      pin('distributionSha256Sum=', SHA256),
      pin(
        String.raw`distributionUrl=https\\://services\.gradle\.org/distributions/gradle-`,
        VERSION,
        String.raw`-(?:bin|all)\.zip`,
      ),
    ],
  ],
  // Two spaces: the `peers` catalog, indented by four, is a published contract.
  [
    /^pnpm-workspace\.yaml$/,
    [pin(String.raw`  (?:'[^']+'|[\w@/.-]+): '?[~^]?`, SEMVER, `'?`)],
  ],
  [
    /^package\.json$/,
    [
      pin('  "packageManager": "pnpm@', SEMVER, '",?'),
      // Four spaces: a dependency. Its name stays, and so does its `^`.
      pin(String.raw`    "(?:@[\w.-]+/)?[\w.-]+": "[~^]?`, SEMVER, '",?'),
    ],
  ],
];

/**
 * Whether a change of a file moves the versions, digests and commits that
 * `places` names, each on its own line, and does nothing else. A patch that
 * GitHub leaves out or cuts off does not tell, so such a file is read, and so
 * is a new, a renamed and a removed one.
 */
function onlyVersions(
  places,
  { filename, status, patch = '', additions, deletions },
) {
  const rows = places.filter(([path]) => path.test(filename));
  const pins = rows.flatMap(([, lines]) => lines);
  /** What of a line has to stay; undefined when it holds no pin. */
  const kept = line => {
    const n = pins.findIndex(pattern => pattern.test(line));
    return n < 0 ? undefined : [n, ...pins[n].exec(line).slice(1)].join('\0');
  };
  const count = [0, 0];
  // Of each hunk: how many lines go and come that may do so alone, and the other
  // removed and added lines of each place, unchanged ones between them. A brace
  // ends it as well, since two providers that move together share a hunk.
  const hunks = [];
  const next = () => hunks.push({ alone: [0, 0], blocks: [[[], []]] });
  next();
  for (const line of patch.split('\n')) {
    if (line[0] === '\\') continue; // "\ No newline at end of file"
    const sign = ['-', '+'].indexOf(line[0]);
    if (sign < 0) {
      if (/^(?:@@| \})/.test(line)) next();
      else hunks.at(-1).blocks.push([[], []]);
      continue;
    }
    count[sign]++;
    const text = line.slice(1);
    const { alone, blocks } = hunks.at(-1);
    if (rows.some(([, , pattern]) => pattern?.test(text))) alone[sign]++;
    else blocks.at(-1)[sign].push(text);
  }
  return (
    status === 'modified' &&
    additions + deletions > 0 &&
    count[0] === deletions &&
    count[1] === additions &&
    hunks.every(({ alone: [gone, come], blocks }) => {
      const moved = blocks.some(([was, now]) =>
        was.some((line, n) => line !== now[n]),
      );
      return (
        // What stands alone comes with a pin that moves, and never only goes.
        (gone + come === 0 || (moved && (gone === 0 || come > 0))) &&
        blocks.every(
          ([was, now]) =>
            was.length === now.length &&
            was.every((line, n) => {
              const same = kept(line);
              return same !== undefined && same === kept(now[n]);
            }),
        )
      );
    })
  );
}

/** The reasons that lower a level, in the words a refusal prints. */
export const LOWERED = ['only a move', 'only a rename', 'only comments'];

const LEVELS = ['none', 'quick', 'deep'];

/**
 * The review a pull request asks for (CONTRIBUTING.md, "Who reviews"), from
 * GitHub's list of its files, and whether its body has it: a `verdict` of pass,
 * lowered or refused. `version` is the base's.
 */
export function review({ files, body, bot }, version) {
  const matching = (patterns, of) =>
    of.filter(({ filename, previous_filename = '' }) =>
      [filename, previous_filename].some(
        path => !SKIPPED.test(path) && patterns.some(p => p.test(path)),
      ),
    );
  // A release is exempt for the version it writes, and a dependency bot for the
  // pins it moves. Only the name of its branch tells a bot, so whatever else
  // that branch changes is read as anyone's.
  const places = bot ? [...RELEASED, ...PINS] : RELEASED;
  const judged = files.filter(file => !onlyVersions(places, file));
  const main = matching([MAIN], judged);
  const lines = main.reduce((sum, f) => sum + f.additions + f.deletions, 0);
  const grown = main.reduce((sum, f) => sum + f.additions - f.deletions, 0);
  const asks = [
    [
      lines > 300 ? 'deep' : lines > 100 ? 'quick' : 'none',
      `${lines} changed lines of published main code`,
      main,
    ],
    [
      'deep',
      'a workflow that publishes or holds a secret',
      matching(PATHS.publishing, judged),
    ],
    [
      'quick',
      'what cannot be taken back or goes wrong unseen',
      matching(PATHS.main, main).concat(
        version.startsWith('10.0.0-') ? [] : matching(PATHS.from10, judged),
      ),
    ],
    [
      'quick',
      'CI, build, deployment, or a check and its limits',
      matching(PATHS.ci, judged),
    ],
  ].filter(([, , asking]) => asking.length > 0);
  const level =
    LEVELS.findLast(name => asks.some(([asked]) => asked === name)) ?? 'none';

  // The lines of the body that start with "Review:", without what a comment
  // hides. The last one stands, but a quick review with a finding of medium or
  // above has become a deep one, whatever a later line says.
  const said = [
    ...stripCodeFences((body ?? '').replace(/\r\n?/g, '\n'))
      .replace(/<!--[\s\S]*?-->|[*_`]/g, '')
      .matchAll(/^[ \t\d.>#-]*Review:(.*)$/gim),
  ].map(([, words]) => words.trim().toLowerCase());
  const line = said.at(-1);
  const READ = /^(quick|deep) [0-9a-f]{7,40},? (\d+)\b/;
  const [, given] = READ.exec(line) ?? [];
  const [, commit] = /^\w+ ([0-9a-f]+)/.exec(given ? line : '') ?? [];
  // A line that takes an earlier one's place does not take its findings back.
  const findings =
    given && Math.max(...said.map(words => Number(READ.exec(words)?.[2] ?? 0)));
  const needed = said.some(words => /^quick [0-9a-f]+,? 0*[1-9]/.test(words))
    ? 'deep'
    : level;
  // The reader is gone by the time a patrol asks what was found, and 0 findings
  // do not tell what was read from what was not: a line that counts something,
  // and every one of a deep review, says where the report is.
  const linked = said.every(words => {
    const [, read, count = 0] = READ.exec(words) ?? [];
    return (
      (read !== 'deep' && !Number(count)) ||
      /https:\/\/\S+|\bbelow\b/.test(words)
    );
  });
  const lowered = new RegExp(`^none,? (${LOWERED.join('|')})([.:]|$)`);
  const verdict =
    linked &&
    (needed === 'none' || LEVELS.indexOf(given) >= LEVELS.indexOf(needed))
      ? 'pass'
      : needed === level && linked && lowered.test(line)
        ? 'lowered'
        : 'refused';

  const because = asks
    .filter(([asked]) => asked === level)
    .map(([, why, asking]) => {
      const paths = asking.slice(0, 5).map(({ filename }) => filename);
      if (asking.length > 5) paths.push(`and ${asking.length - 5} more`);
      return `- ${why}: ${paths.join(', ')}`;
    });
  const message = {
    pass: [],
    lowered: [
      `"Review: ${line}" takes the place of a ${level} review, and the patrol reads each. What asks for it:`,
      ...because,
    ],
    refused:
      linked || LEVELS.indexOf(given) < LEVELS.indexOf(needed)
        ? [
            `This change asks for a ${level} review (CONTRIBUTING.md, "Who reviews"):`,
            ...because,
            line === undefined
              ? 'Its body has no line that starts with "Review:", outside comments.'
              : `Its body says "Review: ${line}".`,
            needed === level
              ? 'Once somebody who did not write it has read it, the body carries:'
              : 'Its quick review found something of medium or above, so a deep one follows, and the body then carries:',
            `Review: ${needed} <commit> <findings of medium or above> <link to the report, or "below"${needed === 'deep' ? '' : ', when there are any'}>`,
            'A change that is nothing but a move, a rename or comments carries one of these instead:',
            ...LOWERED.map(reason => `Review: none ${reason}`),
          ]
        : [
            'The line of a deep review, at 0 findings too, and any line that counts one of medium or above, ends with the link to the report on the pull request, or with "below" when the report stands in the body: nobody can ask the reader later what was read.',
            `Review: ${given ?? needed} <commit> <findings of medium or above> <link>`,
          ],
  }[verdict].join('\n');
  // `findings` and `commit`, the one that was read, are undefined when nobody else read it.
  return { level, lines, grown, verdict, message, findings, commit };
}

/**
 * Whether a change of this file is for somebody else to read, and so to read
 * again. One that leaves a guarded directory is, by its old name.
 */
const isRead = file =>
  !onlyVersions(RELEASED, file) &&
  [file.filename, file.previous_filename]
    .filter(Boolean)
    .some(
      name =>
        !SKIPPED.test(name) &&
        [MAIN, ...PATHS.publishing, ...PATHS.ci].some(path => path.test(name)),
    );

/** KiB a rule file or a design page may have; the first that matches counts. */
const LIMITS = [
  // What is longer goes unread: one tool stops at 32 KiB from the root down to
  // where it works (16 + 8 + 8), another at 24,000 bytes of a file.
  [16, /^(AGENTS|CONTRIBUTING|(typescript\/)?RELEASING)\.md$/],
  [16, /^test\/benchmarks\/README\.md$/],
  [8, /\/AGENTS\.md$|^\.github\/RULES\.md$/],
  // The table in documentation/designs/README.md.
  [6, /^documentation\/designs\/constitution\.md$/],
  [4, /^documentation\/designs\/exceptions\.md$/],
  [26, /^documentation\/designs\/principles\.md$/],
  [20, /^documentation\/designs\/00-[^/]+\.md$/],
  [15, /^documentation\/designs\/\d\d-[^/]+\.md$/],
];

/** The bytes `path` may have; undefined when it has no limit. */
export function limitOf(path) {
  const limit = LIMITS.find(([, pattern]) => pattern.test(path));
  return limit && limit[0] * 1024;
}

/**
 * An error for each file a pull request makes larger that ends over its limit.
 * One that is over it already stops nobody else, and may shrink step by step.
 * `before` and `after` hold every file's bytes, at the merge base and the head.
 */
export function sizeErrors(files, before, after) {
  return files.flatMap(({ filename, previous_filename = filename }) => {
    const limit = limitOf(filename);
    const was = before[previous_filename] ?? 0;
    const now = after[filename];
    if (!(now > limit && now > was)) return [];
    return `${filename} may have ${limit} bytes, and this pull request takes it from ${was} to ${now}. Take out what a check already holds or another page already says.`;
  });
}

/** The release that freezes what lies under `frozen/` outside a `<x.Y.0>/`. */
const FIRST_FROZEN = '10.0.0';

/** A path under a `frozen/`, with the `<x.Y.0>` right below it, if it has one. */
const FROZEN_SAMPLE = /(?:^|\/)frozen\/(?:(\d+\.\d+\.0)\/)?/;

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
  return files.flatMap(({ filename, previous_filename, status }) => {
    if (status === 'added' || status === 'copied') return [];
    const path =
      status === 'renamed' ? (previous_filename ?? filename) : filename;
    const match = FROZEN_SAMPLE.exec(path);
    if (!match) return [];
    const release = match[1] ?? FIRST_FROZEN;
    if (compareVersions(base, parseVersion(release)) < 0) return [];
    return match[1]
      ? `${path}: frozen sample under frozen/${release}/ cannot be changed, renamed or removed once the base is ${release} or later (base is ${version}).`
      : `${path}: frozen sample under frozen/ cannot be changed, renamed or removed once the base is ${release} or later (base is ${version}). Put what is new under frozen/<x.Y.0>/ of the next minor, and point its test there.`;
  });
}

function main() {
  const { pr, files } = JSON.parse(readFileSync(0, 'utf8'));
  const { base, head } = pr;
  const repository = base.repo.full_name;
  const print = (kind, message) =>
    console.log(
      `::${kind} title=PR Safety::${message
        .replaceAll('%', '%25')
        .replaceAll('\r', '%0D')
        .replaceAll('\n', '%0A')}`,
    );
  const refuse = message => {
    print('error', message);
    process.exitCode = 1;
  };

  // Renovate runs under the owner's account, so its branch tells it, and a fork
  // may give its own the same name.
  const bot =
    head.repo?.full_name === repository &&
    /^(renovate|dependabot)\//.test(head.ref);
  const version = readProjectVersion();
  const { level, lines, verdict, message, commit } = review(
    { files, body: pr.body, bot },
    version,
  );
  console.log(
    `Review: ${level}, with ${lines} changed lines of published main code: ${verdict}`,
  );
  if (verdict === 'refused') refuse(message);
  if (verdict === 'lowered') print('warning', message);

  const github = path =>
    JSON.parse(
      execFileSync('gh', ['api', `repos/${repository}/${path}`], {
        encoding: 'utf8',
        maxBuffer: 1 << 28,
      }),
    );
  const compare = (from, to) =>
    github(`compare/${encodeURIComponent(from)}...${to}?per_page=1`);
  /** What only GitHub can tell; an answer that does not come lets nothing pass. */
  const asking = (what, ask) => {
    try {
      ask();
    } catch (error) {
      refuse(
        `GitHub gave no ${what}, which says nothing of this change. Re-run this check. (${error.message})`,
      );
    }
  };

  if (
    files.some(
      ({ filename, previous_filename }) =>
        FROZEN_SAMPLE.test(filename) ||
        (previous_filename && FROZEN_SAMPLE.test(previous_filename)),
    )
  )
    asking('base version', () => {
      const { content } = github(
        `contents/gradle.properties?ref=${encodeURIComponent(base.ref)}`,
      );
      const text = Buffer.from(content, 'base64').toString('utf8');
      const match = /^version=(.*)$/m.exec(text);
      if (!match)
        throw new Error('base gradle.properties has no version property');
      frozenSampleErrors(files, match[1].trim()).forEach(refuse);
    });

  const unsaid = unsaidLimits(files, pr.body);
  const where = new Set(
    changedDurations(files).map(({ file }) => file.split('/').at(-1)),
  );
  if (unsaid.length > 0)
    refuse(
      [
        'A named duration or the default of a key is not what it was, or a key is new (CONTRIBUTING.md, "Body"). The body has to carry these, with the angle brackets filled in. In place of the last two parts one may say "guards nothing, <why>" or "tightens, <why>":',
        ...unsaid,
        ...(where.size > 0
          ? [`The durations stand in ${[...where].join(', ')}.`]
          : []),
      ].join('\n'),
    );
  const breaks = unexplainedBreaks(files, pr.body);
  if (breaks.length > 0)
    refuse(
      [
        'These files lose a line of the public surface, and the body says nothing of it under "## Breaking". Say what breaks, or after "None." why that breaks nobody:',
        ...breaks.map(({ file, lines: [first] }) => `- ${file}: ${first}`),
      ].join('\n'),
    );
  const dropped = droppedAssertions(files);
  if (dropped.length > 0)
    print(
      'notice',
      [
        `${dropped.length} assertions or names of tests that stood before do not come back. The reader says of each whether it held a guard (CONTRIBUTING.md, "Who reviews"):`,
        ...dropped
          .slice(0, 30)
          .map(({ file, line }) => `- ${file.split('/').at(-1)}: ${line}`),
        ...(dropped.length > 30 ? [`and ${dropped.length - 30} more`] : []),
      ].join('\n'),
    );
  if (commit && !head.sha.startsWith(commit))
    asking('comparison', () => {
      /** The lines that are not as they were `at` a commit; undefined when GitHub does not know it. */
      const unreadSince = at => {
        try {
          const now = files.filter(isRead);
          const from = new Map(
            now.map(file => [file.filename, file.previous_filename ?? '']),
          );
          // GitHub gives the first 300 files: one it leaves out counts as not
          // read. So does one that has come from another file since, however
          // alike the two are.
          const then = compare(base.ref, at)
            .files.filter(isRead)
            .filter(
              ({ filename, previous_filename }) =>
                !from.has(filename) ||
                from.get(filename) === (previous_filename ?? ''),
            );
          return unreadLines(now, then);
        } catch (error) {
          if (/HTTP 4(04|22)/.test(error.stderr ?? '')) return undefined;
          throw error;
        }
      };
      const unread = unreadSince(commit);
      if (unread === undefined) {
        refuse(
          `The review names ${commit}, a commit GitHub does not know. Name the one that was read as it stands on this branch.`,
        );
        return;
      }
      if (unread === 0) return;
      const since = saidSince(pr.body);
      if (since.some(at => head.sha.startsWith(at))) return;
      // What it was last said of may have had the base merged in since.
      if (since.length > 0 && unreadSince(since.at(-1)) === 0) return;
      refuse(
        [
          `${unread} changed lines of main code, a workflow or a build are not as they were at ${commit}, which the review names. Have them read again; or, when they only repair its findings, the body says so for this very code:`,
          `Since: ${head.sha.slice(0, 10)} <what the commits after the read one do>`,
        ].join('\n'),
      );
    });

  if (files.some(({ filename }) => limitOf(filename)))
    asking('file sizes', () => {
      const sizes = tree => {
        const { tree: blobs, truncated } = github(
          `git/trees/${tree}?recursive=1`,
        );
        if (truncated) throw new Error(`the tree of ${tree} is cut off`);
        return Object.fromEntries(blobs.map(({ path, size }) => [path, size]));
      };
      // By the branch: a pull request's base commit stays behind it.
      const { merge_base_commit: fork } = compare(base.ref, head.sha);
      sizeErrors(files, sizes(fork.sha), sizes(head.sha)).forEach(refuse);
    });
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  main();
}
