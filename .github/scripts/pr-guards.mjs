/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import {
  breakingSections,
  breakingSurfaceFiles,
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
const KEY_ROW = /^\| `(wow\.[^`]+)` \| `[^`]*` \| (.*?) \| /;

/** The lines a patch takes out or brings in, trimmed; none for a file GitHub gives no patch of. */
function lines({ patch = '' }, sign) {
  return patch
    .split('\n')
    .filter(line => line[0] === sign)
    .map(line => line.slice(1).trim());
}

/** What of `was` does not come back in `now`, each occurrence by itself. */
function gone(was, now) {
  const left = new Map();
  for (const line of now) left.set(line, (left.get(line) ?? 0) + 1);
  return was.filter(line => {
    const count = left.get(line) ?? 0;
    if (count > 0) left.set(line, count - 1);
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
      .flatMap(file => lines(file, sign))
      .filter(line => !/^(\*|\/\/|\/\*)/.test(line))
      .flatMap(line => [...line.matchAll(NAMED_DURATION)])
      .map(([, name, value]) => `${name} ${value}`);
  return gone(named('-'), named('+')).map(entry => {
    const [name, was] = entry.split(' ');
    return { name, was };
  });
}

/** The configuration keys that are new, and those whose default is another. */
export function changedKeys(files) {
  const rows = sign =>
    new Map(
      files
        .filter(({ filename }) => KEYS.test(filename))
        .flatMap(file => lines(file, sign))
        .flatMap(line => {
          const [, key, value] = KEY_ROW.exec(line) ?? [];
          return key ? [[key, value.replaceAll('`', '') || 'none']] : [];
        }),
    );
  const before = rows('-');
  const after = [...rows('+')];
  return {
    added: after.filter(([key]) => !before.has(key)).map(([key]) => key),
    defaults: after
      .filter(([key, now]) => before.has(key) && before.get(key) !== now)
      .map(([key]) => ({ name: key, was: before.get(key) })),
  };
}

/** The assertions and names of tests that stood before and do not come back. */
export function droppedAssertions(files) {
  const tests = files.filter(({ filename }) => TEST.test(filename));
  const kept = tests.flatMap(file => lines(file, '+'));
  return tests.flatMap(file =>
    gone(
      lines(file, '-').filter(line => ASSERTS.test(line)),
      kept,
    ).map(line => ({ file: file.filename, line })),
  );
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

/**
 * What the body has to say and does not, a line for each: of a duration or a
 * default that changed, what it guards against and the owner's word, or that it
 * guards nothing and why; of a new key, the issue with its gain.
 */
export function unsaidLimits(files, body) {
  const { added, defaults } = changedKeys(files);
  const limits = said(body, 'Limit');
  const keys = said(body, 'Key');
  return [
    ...[...changedDurations(files), ...defaults]
      .filter(
        ({ name }) =>
          !limits.some(
            text =>
              names(text, name) &&
              /guards nothing[,:.]? +[^\s<]|\bOwner: *[^\s<]/i.test(text),
          ),
      )
      .map(
        ({ name, was }) =>
          `Limit: ${name} ${was} -> <now>; guards <against what>; Owner: <link, or what and when>`,
      ),
    ...added
      .filter(key => !keys.some(text => names(text, key) && /#\d+/.test(text)))
      .map(key => `Key: ${key}; #<issue with the gain and how it is measured>`),
  ];
}

/**
 * The surface records that lose a line while the body says "None." of what
 * breaks and not a word more. That it breaks nobody may be so: then it says why.
 */
export function unexplainedBreaks(files, body) {
  const sections = breakingSections(body).map(text =>
    text.replace(/^\s*[-*]\s+\[ \].*(?:\n(?!\s*\n|\s*[-*#]).*)*/gm, '').trim(),
  );
  return sections.length > 0 &&
    sections.every(text => /^[*_]*(none|no|n\/?a)[*_]*\.?$/i.test(text))
    ? breakingSurfaceFiles(files)
    : [];
}

/**
 * How many changed lines of `files` differ from those of `read`, the same pull
 * request at the commit its review names. Merging the base in changes none.
 */
export function unreadLines(files, read) {
  const then = new Map(read.map(file => [file.filename, file]));
  return files.reduce((sum, file) => {
    const before = then.get(file.filename) ?? {};
    return (
      sum +
      ['-', '+'].reduce((count, sign) => {
        const [a, b] = [lines(before, sign), lines(file, sign)];
        return count + gone(a, b).length + gone(b, a).length;
      }, 0)
    );
  }, 0);
}

/** Whether the body says, for this very head, what the commits after the read one do. */
export function saysSince(body, head) {
  return said(body, 'Since').some(text => {
    const [commit] = /^[0-9a-f]{7,40}(?=[\s,;:]+[^\s<])/.exec(text) ?? [];
    return commit !== undefined && head.startsWith(commit);
  });
}
