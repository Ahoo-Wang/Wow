/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import {
  breakingSections,
  breakingSurfaceFiles,
  isBreakingBody,
  stripCodeFences,
} from './breaking-label.mjs';

// What a pull request loosens, and what its body says of it. #10628 made three
// guards against lost and stale data rarer in the name of speed, rewrote the
// test of one of them, and merged with a deep review that had read the code and
// was asked nothing else. These functions find what a text scan can find;
// pr-rules.mjs refuses, and the reader answers for the rest (CONTRIBUTING.md,
// "Who reviews").

/** Main code whose limits count: the published Kotlin modules. */
const KOTLIN =
  /^(api|core|backends|query|edge|compiler|host|extensions|migration|platform)\/.+\/src\/main\/.+\.kt$/;
const TEST = /\/src\/(test|\w+Test)\/|\.test\.tsx?$|^test\/tck[^/]*\//;
/** The pages written from the metadata: a row for each key, with its default. */
const KEYS =
  /^documentation\/docs\/en\/reference\/(module-)?configuration\.md$/;

// `val DEFAULT_RECHECK: Duration = 15.minutes`, `metadataTtl: Duration = Duration.ofMinutes(1)`.
const NAMED_DURATION =
  /\b(\w+)(?:: *(?:java\.time\.)?Duration\??)? *= *(\d[\d_]*\.(?:milliseconds|seconds|minutes|hours|days)|(?:java\.time\.)?Duration\.(?:ZERO|of(?:Millis|Seconds|Minutes|Hours|Days)\([\d_]+L?\)))/g;
const ASSERTS =
  /\.assert\(\)|\bassert\w*[(<]|\bexpect\(|\bfun `|^(?:it|test)(?:\.\w+)*\(/;
const KEY_ROW = /^\| `(wow\.[^`]+)` \| (?:([^|`]+) \| )?`[^`]*` \| (.*?) \| /;

/** The lines a patch takes out or brings in; none for a file GitHub gives no patch of. */
const lines = ({ patch = '' }, sign) =>
  patch
    .split('\n')
    .filter(line => line[0] === sign)
    .map(line => line.slice(1).trim());

/** What of `was` does not come back in `now`, each occurrence by itself; `of` is what counts of an entry. */
function gone(was, now, of = entry => entry) {
  const left = new Map();
  for (const entry of now) left.set(of(entry), (left.get(of(entry)) ?? 0) + 1);
  return was.filter(entry => {
    const count = left.get(of(entry)) ?? 0;
    if (count > 0) left.set(of(entry), count - 1);
    return count === 0;
  });
}

/**
 * The durations that main code names with their value and that lose it: another
 * value, another name, or gone. One that only moves is none.
 */
export function changedDurations(files) {
  const named = sign =>
    files
      .filter(({ filename }) => KOTLIN.test(filename))
      .flatMap(file =>
        lines(file, sign)
          .filter(line => !/^(\*|\/\/|\/\*)/.test(line))
          .flatMap(line => [...line.matchAll(NAMED_DURATION)])
          .map(([, name, was]) => ({ name, was, file: file.filename })),
      );
  return gone(named('-'), named('+'), ({ name, was }) => `${name} ${was}`);
}

/** The configuration keys that are new, and those whose default is another. */
export function changedKeys(files) {
  const rows = sign =>
    new Map(
      files
        .filter(({ filename }) => KEYS.test(filename))
        .flatMap(file => lines(file, sign))
        .flatMap(line => {
          const [, key, level, value] = KEY_ROW.exec(line) ?? [];
          return key
            ? [
                [
                  key,
                  {
                    level: level?.trim() ?? 'Promised',
                    value: value.replaceAll('`', '') || 'none',
                  },
                ],
              ]
            : [];
        }),
    );
  const before = rows('-');
  const after = [...rows('+')];
  return {
    added: after.filter(([key]) => !before.has(key)).map(([key]) => key),
    defaults: after
      .filter(
        ([key, now]) => before.has(key) && before.get(key).value !== now.value,
      )
      .map(([key, now]) => {
        const wasLevel = before.get(key).level;
        const level =
          wasLevel === now.level
            ? now.level
            : wasLevel === 'Promised' || now.level === 'Promised'
              ? 'Promised'
              : now.level;
        return { name: key, was: before.get(key).value, level };
      }),
  };
}

/** The assertions and names of tests that stood before and do not come back. */
export function droppedAssertions(files) {
  const asserted = sign =>
    files
      .filter(({ filename }) => TEST.test(filename))
      .flatMap(file =>
        lines(file, sign)
          .filter(line => ASSERTS.test(line))
          .map(line => ({ file: file.filename, line })),
      );
  return gone(asserted('-'), asserted('+'), ({ line }) => line);
}

/** The body's lines that start with one of `words`, without what a comment or a fence hides. */
function said(body, words) {
  return [
    ...stripCodeFences((body ?? '').replace(/\r\n?/g, '\n'))
      .replace(/<!--[\s\S]*?-->|[*`]/g, '')
      .matchAll(new RegExp(`^[ \\t>-]*(?:${words}):[ \\t]*(.*)$`, 'gim')),
  ].map(([, text]) => text);
}

const names = (text, name) =>
  text.split(/[\s,;:]+/).some(word => word === name);

/** Normalized identifier (lowercase, dashes/underscores removed) for matching a key leaf to its Kotlin property. */
const flatName = value => value.toLowerCase().replace(/[-_]/g, '');

const ISO_DURATION =
  /^P(?:(\d+(?:\.\d+)?)D)?(?:T(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?)?$/;
const KOTLIN_DURATION =
  /^(\d[\d_]*)\.(milliseconds|seconds|minutes|hours|days)$/;
const JAVA_DURATION =
  /^(?:java\.time\.)?Duration\.(ZERO|of(Millis|Seconds|Minutes|Hours|Days)\(([\d_]+)L?\))$/;
const UNIT_MS = {
  milliseconds: 1,
  Millis: 1,
  seconds: 1000,
  Seconds: 1000,
  minutes: 60_000,
  Minutes: 60_000,
  hours: 3_600_000,
  Hours: 3_600_000,
  days: 86_400_000,
  Days: 86_400_000,
};

/** Parses an ISO-8601 duration or Kotlin/Java Duration literal into milliseconds, or null when unparseable. */
function durationMillis(expr) {
  if (!expr) return null;
  const iso = ISO_DURATION.exec(expr);
  if (iso && (iso[1] || iso[2] || iso[3] || iso[4])) {
    return Math.round(
      Number(iso[1] ?? 0) * 86_400_000 +
        Number(iso[2] ?? 0) * 3_600_000 +
        Number(iso[3] ?? 0) * 60_000 +
        Number(iso[4] ?? 0) * 1000,
    );
  }
  const kt = KOTLIN_DURATION.exec(expr);
  if (kt) return Number(kt[1].replaceAll('_', '')) * UNIT_MS[kt[2]];
  const jv = JAVA_DURATION.exec(expr);
  if (jv) {
    if (jv[1] === 'ZERO') return 0;
    return Number(jv[3].replaceAll('_', '')) * UNIT_MS[jv[2]];
  }
  return null;
}

/**
 * Whether a changed Kotlin Duration `{ name, was, file }` is the default declaration of a changed Tuning key:
 * its leaf name matches (`<leaf>` or `default<leaf>`), its old duration equals the key's old default, and its file
 * path matches one of the key's prefix segments (so unrelated durations sharing a leaf name such as `ttl` stay guarded).
 */
function isTuningKeyDuration(duration, tuningKey) {
  const parts = tuningKey.name.split('.');
  const leaf = flatName(parts.at(-1));
  const durName = flatName(duration.name);
  if (durName !== leaf && durName !== `default${leaf}`) return false;
  const durMs = durationMillis(duration.was);
  const keyMs = durationMillis(tuningKey.was);
  if (durMs === null || keyMs === null || durMs !== keyMs) return false;
  const flatFile = flatName(duration.file);
  const prefixSegments = parts
    .slice(1, -1)
    .map(seg => {
      const flat = flatName(seg);
      return flat.length > 3 ? flat.replace(/s$/, '') : flat;
    })
    .filter(seg => seg.length >= 3);
  return prefixSegments.some(seg => flatFile.includes(seg));
}

/**
 * What the body has to say and does not, a line for each: of a duration or a
 * Promised/Experimental default that is not what it was, what it guards against
 * and the owner's word, or that it guards nothing, or more than before, and
 * why; of a Tuning default change, a `Default:` line for the release notes (no
 * owner word needed, also covering its own Kotlin Duration declaration); of a
 * new key, the issue with its gain. A line speaks for every place of its name.
 */
export function unsaidLimits(files, body) {
  const { added, defaults } = changedKeys(files);
  const limits = said(body, 'Limit');
  const defaultNotes = said(body, 'Default');
  const keys = said(body, 'Key');
  const tuningDefaults = defaults.filter(({ level }) => level === 'Tuning');
  const strictDefaults = defaults.filter(({ level }) => level !== 'Tuning');
  const hasLimit = name =>
    limits.some(
      text =>
        names(text, name) &&
        /\b(guards nothing|tightens)[,:.]? +[^\s<]|\bOwner: *[^\s<]/i.test(
          text,
        ),
    );
  const hasDefault = name =>
    hasLimit(name) ||
    defaultNotes.some(
      text => names(text, name) && /-> *[^\s<][^;]*; +[^\s<]/.test(text),
    );
  return [
    ...[
      ...changedDurations(files).filter(
        duration =>
          !tuningDefaults.some(key => isTuningKeyDuration(duration, key)),
      ),
      ...strictDefaults,
    ]
      .filter(({ name }) => !hasLimit(name))
      .map(
        ({ name, was }) =>
          `Limit: ${name} ${was} -> <now>; guards <against what>; Owner: <link, or what and when>`,
      ),
    ...tuningDefaults
      .filter(({ name }) => !hasDefault(name))
      .map(
        ({ name, was }) =>
          `Default: ${name} ${was} -> <now>; <effect for release notes>`,
      ),
    ...added
      .filter(
        key =>
          !keys.some(
            text => names(text, key) && /(#|\/issues\/)\d+/.test(text),
          ),
      )
      .map(key => `Key: ${key}; #<issue with the gain and how it is measured>`),
  ];
}

/**
 * The surface records that lose a line while the body says nothing of what
 * breaks, or only that nothing does. That may be so: then it says why.
 */
export function unexplainedBreaks(files, body) {
  if (isBreakingBody(body)) return [];
  const explained = breakingSections(body)
    // The template's box, left empty, with the lines it wraps to.
    .map(text =>
      text
        .replace(/^\s*[-*]\s+\[ \].*(?:\n(?!\s*\n|\s*[-*#]).*)*/gm, '')
        .trim(),
    )
    .some(
      text =>
        !/^[*_]*(?:none|no|n\/?a)?(?:[ \t]+breaking[ \t]+changes?)?[*_]*\.?$/i.test(
          text,
        ),
    );
  return explained ? [] : breakingSurfaceFiles(files);
}

/**
 * How many changed lines of `files` are not as in `read`, the same pull request
 * at another commit: another line, another order, indent or place among the
 * lines around it, or a file whose change is gone. Merging the base in changes
 * none, unless the base changed those lines too. Of a file without a patch only
 * its blob tells.
 */
export function unreadLines(files, read) {
  const then = new Map(read.map(file => [file.filename, file]));
  const now = new Set(files.map(({ filename }) => filename));
  const body = ({ patch = '' }) =>
    patch.split('\n').filter(line => !line.startsWith('@@'));
  const changed = file => body(file).filter(line => /^[-+]/.test(line));
  const size = file => file.additions + file.deletions || 1;
  return (
    files.reduce((sum, file) => {
      const before = then.get(file.filename);
      if (before === undefined) return sum + size(file);
      if (file.patch === undefined || before.patch === undefined)
        return sum + (file.sha === before.sha ? 0 : size(file));
      if (body(before).join('\n') === body(file).join('\n')) return sum;
      const [a, b] = [changed(before), changed(file)];
      return sum + Math.max(1, gone(a, b).length + gone(b, a).length);
    }, 0) +
    read
      .filter(({ filename }) => !now.has(filename))
      .reduce((sum, file) => sum + size(file), 0)
  );
}

/** The commits of which the body says what followed the read one. */
export function saidSince(body) {
  return said(body, 'Since').flatMap(
    text => /^[0-9a-f]{7,40}(?=[\s,;:]+[^\s<])/.exec(text) ?? [],
  );
}
