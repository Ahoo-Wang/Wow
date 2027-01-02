/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

// Shared path-glob matcher for repo-hygiene.mjs and patch-coverage.mjs.
// Kept as one helper instead of `node:path`'s `posix.matchesGlob` because
// `matchesGlob` skips dot-segments under `*` and `**` (e.g. `documentation/**`
// misses `documentation/docs/.vitepress/...`), whereas repository ignore,
// labeler and Codecov globs match dot-directories.

/** A glob as a regular expression's source: `**\/` zero or more segments, `**` any path, `*` within a segment. */
export function globSource(glob) {
  let source = '';
  for (let i = 0; i < glob.length; i++) {
    const c = glob[i];
    if (c === '*' && glob[i + 1] === '*') {
      if ((i === 0 || glob[i - 1] === '/') && glob[i + 2] === '/') {
        source += '(?:.*/)?';
        i += 2;
      } else {
        source += '.*';
        i++;
      }
    } else if (c === '*') source += '[^/]*';
    else if (c === '?') source += '[^/]';
    else source += c.replace(/[.+^${}()|[\]\\]/g, '\\$&');
  }
  return source;
}

/** Compiles a path glob to a RegExp matching either the whole path (`exact: true`) or a path/directory prefix. */
export function globRegExp(glob, { exact = false } = {}) {
  return new RegExp(`^${globSource(glob)}${exact ? '$' : '(?:/|$)'}`);
}
