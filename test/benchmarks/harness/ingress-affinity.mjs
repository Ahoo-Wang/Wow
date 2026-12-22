/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
// The verdict of ingress-affinity.sh: `node ingress-affinity.mjs <suite root> <control> <candidate>`. The root holds a
// directory `<round>-<arm>-postgres/fixed` a run, its result.json and, behind a gateway, gateway.log. The thresholds
// are the ones ingress-affinity.sh states.
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

export const MIN_SAVING = 0.1;
export const MAX_FORWARDED = 0.05;
/** How far from the threshold each saving must lie for two rounds to settle a suite. */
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

/** The verdict on [rounds], each `{ control, candidate }`: whether the candidate stays, and why not. */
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

/** Whether [rounds] settle the suite already: every saving clear of the threshold on one side of it. */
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
 * The rounds under [root] of the arms [control] and [candidate]; a round without both throws. The control's nodes send
 * no hint, so its gateway counts no forward: its share is unknown, not zero.
 */
export function readRounds(root, control, candidate) {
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
    control: read(round, control, false),
    candidate: read(round, candidate, true),
  }));
}

export function render(rounds, control, candidate) {
  const { savings, median: middle, stays, reasons } = verdict(rounds);
  const lines = [
    `| Round | ${control} CPU ms | ${candidate} CPU ms | Saving | ${control} p50 / p99 ms | ${candidate} p50 / p99 ms | ${candidate} forwarded |`,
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
    `Median saving ${percent(middle)}: ${candidate} ${stays ? 'meets' : 'misses'} the threshold${reasons.length ? ` (${reasons.join('; ')})` : ''}.`,
  ];
  return lines.join('\n');
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  const early = process.argv[2] === '--decided';
  const [root, control, candidate] = process.argv.slice(early ? 3 : 2);
  const rounds = readRounds(root, control, candidate);
  if (early) process.exitCode = decided(rounds) ? 0 : 1;
  else console.log(render(rounds, control, candidate));
}
