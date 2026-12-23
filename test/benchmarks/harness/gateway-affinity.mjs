/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
// The verdict of gateway-affinity.sh: `node gateway-affinity.mjs [--decided] <root>`. The root holds a directory
// `<round>-<arm>-postgres/fixed` a run, the arm roundrobin or affinity, its result.json and gateway.log. The threshold
// is the one gateway-affinity.sh states.
import { existsSync, readFileSync, readdirSync, realpathSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const CONTROL = 'roundrobin';
const CANDIDATE = 'affinity';
export const MIN_SAVING = 0.1;
export const MAX_FORWARDED = 0.05;
/** How far from the threshold each saving must lie for two rounds to settle the question. */
export const CLEAR_MARGIN = 0.05;

const median = (values) => {
  const sorted = [...values].sort((a, b) => a - b);
  const middle = sorted.length >> 1;
  return sorted.length % 2
    ? sorted[middle]
    : (sorted[middle - 1] + sorted[middle]) / 2;
};

/** The share of a gateway's commands that a node had to forward, from its log's last count: null before a command. */
export function forwarded(log) {
  const last = [
    ...log.matchAll(/^bench-gateway commands=(\d+) forwarded=(\d+)$/gm),
  ].at(-1);
  if (!last || last[1] === '0') return null;
  return Number(last[2]) / Number(last[1]);
}

/** One run: the CPU milliseconds a command cost all of Wow's processes, its failures, its latencies. */
export function readRun(result, gatewayLog) {
  const { results, resources } = result;
  const processes = Object.values(resources.processes ?? {});
  if (!processes.length || processes.some((it) => it.cpuSeconds == null))
    throw new Error('A run without the CPU of each process decides nothing.');
  const cpu = processes.reduce((sum, it) => sum + it.cpuSeconds, 0);
  return {
    cpuMs: (cpu * 1000) / results.ok,
    failed: results.failed,
    p50: results.latencyMs.p50,
    p99: results.latencyMs.p99,
    forwarded: gatewayLog == null ? null : forwarded(gatewayLog),
  };
}

/** The verdict on [rounds], each `{ control, candidate }`: whether affinity earns its place, and why not. */
export function verdict(rounds) {
  const savings = rounds.map(
    ({ control, candidate }) => 1 - candidate.cpuMs / control.cpuMs,
  );
  const reasons = [];
  if (rounds.some((it) => it.control.failed || it.candidate.failed))
    reasons.push('a run has failed commands');
  if (median(savings) < MIN_SAVING)
    reasons.push(
      `the median saving is below ${MIN_SAVING * 100}% of the CPU a command costs`,
    );
  if (savings.some((it) => it <= 0)) reasons.push('a round saves nothing');
  const shares = rounds
    .map((it) => it.candidate.forwarded)
    .filter((it) => it != null);
  if (shares.some((it) => it > MAX_FORWARDED))
    reasons.push(
      `more than ${MAX_FORWARDED * 100}% of the commands were forwarded`,
    );
  return { savings, median: median(savings), stays: !reasons.length, reasons };
}

/** Whether [rounds] settle the question already: every saving clear of the threshold on one side of it. */
export function decided(rounds) {
  const { savings } = verdict(rounds);
  return (
    savings.every((it) => it >= MIN_SAVING + CLEAR_MARGIN) ||
    savings.every((it) => it <= MIN_SAVING - CLEAR_MARGIN)
  );
}

const percent = (value) =>
  value == null ? '' : `${(value * 100).toFixed(1)}%`;

/**
 * The rounds under [root]; one without both arms throws. The control's nodes send no hint, so its gateway counts no
 * forward: its share is unknown, not zero.
 */
export function readRounds(root) {
  const read = (round, arm, counted) => {
    const run = join(root, `${round}-${arm}-postgres`, 'fixed');
    const log = join(run, 'gateway.log');
    return readRun(
      JSON.parse(readFileSync(join(run, 'result.json'), 'utf8')),
      counted && existsSync(log) ? readFileSync(log, 'utf8') : null,
    );
  };
  const numbers = [
    ...new Set(
      readdirSync(root)
        .filter((it) => /^\d+-/.test(it))
        .map((it) => Number(it.split('-')[0])),
    ),
  ].sort((a, b) => a - b);
  return numbers.map((round) => ({
    round,
    control: read(round, CONTROL, false),
    candidate: read(round, CANDIDATE, true),
  }));
}

export function render(rounds) {
  const { savings, median: middle, stays, reasons } = verdict(rounds);
  const lines = [
    `| Round | ${CONTROL} CPU ms | ${CANDIDATE} CPU ms | Saving | ${CONTROL} p50 / p99 ms | ${CANDIDATE} p50 / p99 ms | ${CANDIDATE} forwarded |`,
    '| --- | --- | --- | --- | --- | --- | --- |',
    ...rounds.map(({ round, control: a, candidate: b }, index) =>
      [
        '',
        round,
        a.cpuMs.toFixed(3),
        b.cpuMs.toFixed(3),
        percent(savings[index]),
        `${a.p50.toFixed(1)} / ${a.p99.toFixed(1)}`,
        `${b.p50.toFixed(1)} / ${b.p99.toFixed(1)}`,
        percent(b.forwarded),
        '',
      ]
        .join(' | ')
        .trim(),
    ),
    '',
    `Median saving ${percent(middle)}: ${CANDIDATE} ${stays ? 'meets' : 'misses'} the threshold${reasons.length ? ` (${reasons.join('; ')})` : ''}.`,
  ];
  return lines.join('\n');
}

// By the real path: under a symbolic link the two differ, and an answer left out would read as a settled one.
if (process.argv[1] && import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href) {
  const early = process.argv[2] === '--decided';
  const rounds = readRounds(process.argv[early ? 3 : 2]);
  if (early) process.exitCode = decided(rounds) ? 0 : 1;
  else console.log(render(rounds));
}
