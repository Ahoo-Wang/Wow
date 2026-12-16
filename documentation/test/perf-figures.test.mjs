import assert from 'node:assert/strict'
import {readdirSync, readFileSync, existsSync} from 'node:fs'
import {join} from 'node:path'
import {test} from 'node:test'
import {FIGURES, cpuModel, figureHtml, figuresOf} from '../docs/.vitepress/theme/perf-figures.mjs'

const REPORTS = join(import.meta.dirname, '../../test/benchmarks/results/reports')
const committed = Object.fromEntries(
    readdirSync(REPORTS)
        .filter(name => existsSync(join(REPORTS, name, 'headline.json')))
        .map(name => [name, JSON.parse(readFileSync(join(REPORTS, name, 'headline.json'), 'utf8'))]),
)

const step = (clients, value, p99Ms, failedShare = 0) => ({clients, value, p50Ms: 1, p99Ms, failedShare, refused: 0})
const sweep = (store, scenario, extra = {}) => ({
    id: `sweep.${store}.1.${scenario.toLowerCase()}-sweep`,
    kind: 'sweep',
    store,
    scenario,
    keys: 'uniform',
    commit: 'abc1234567',
    cpu: 'Apple M5 Max, 18 cores, 64 GB',
    jdk: '25.0.5+8',
    sustainable: {value: 900, clients: 16},
    steps: [step(1, 100, 3), step(16, 900, 40), step(256, 1200, 400, 0.3)],
    ...extra,
})
const synthetic = figures => ({'m5max-snapshot': {figures}})
const sweeps = [sweep('postgres', 'E1'), sweep('mongo', 'E1'), sweep('postgres', 'E3'), sweep('mongo', 'E3')]

test('every figure whose report is committed is drawn from the committed headlines, in both languages', () => {
    const drawn = []
    for (const [name, definition] of Object.entries(FIGURES)) {
        if (!committed[definition.report]) continue
        drawn.push(name)
        for (const locale of ['en', 'zh']) {
            const html = figureHtml(name, locale, committed)
            assert.match(html, /^<figure class="perf-figure"><.*<\/figure>$/s, `${name} ${locale}`)
            assert.match(html, /<svg class="perf-chart[ "]/)
            assert.match(html, /<table>/)
        }
    }
    assert.ok(drawn.includes('gcp-sweep'))
    assert.ok(drawn.includes('gcp-axon'))
})

test("a figure's caption names its build, CPU and JDK, in the page's language", () => {
    const html = figureHtml('m5max-sweep', 'en', synthetic(sweeps))
    assert.match(html, /<figcaption>Build abc1234567, Apple M5 Max, 18 cores, 64 GB, JDK 25\.0\.5\+8\.<\/figcaption>/)
    assert.match(figureHtml('m5max-sweep', 'zh', synthetic(sweeps)), /<figcaption>构建 abc1234567，/)
})

test('a CPU model is named as a reader names it', () => {
    assert.equal(cpuModel('AMD EPYC 9V74 80-Core Processor'), 'EPYC 9V74')
    assert.equal(cpuModel('Intel(R) Xeon(R) 6975P-C'), 'Xeon 6975P-C')
    assert.equal(cpuModel('INTEL(R) XEON(R) PLATINUM 8573C'), 'Xeon 8573C')
    assert.equal(cpuModel('Intel(R) Xeon(R) Platinum 8370C CPU @ 2.80GHz'), 'Xeon 8370C')
    assert.equal(cpuModel('Apple M5 Max, 18 cores, 64 GB'), 'Apple M5 Max, 18 cores, 64 GB')
})

test('a sweep draws a line a store, marks and names its sustainable step, the 200 ms line and its refused steps hollow', () => {
    const html = figureHtml('m5max-sweep', 'en', synthetic(sweeps))
    assert.equal(html.match(/<polyline class="perf-line perf-series-1"/g).length, 2)
    assert.equal(html.match(/<polyline class="perf-line perf-series-2"/g).length, 2)
    assert.equal(html.match(/<circle class="perf-dot perf-best perf-series-/g).length, 4)
    assert.equal(html.match(/sustainable: PostgreSQL 900\.0\/s · MongoDB 900\.0\/s</g).length, 2)
    assert.equal(html.match(/>200 ms</g).length, 2)
    assert.equal(html.match(/perf-dot perf-series-\d perf-hollow/g).length, 4)
    assert.match(html, /<title>PostgreSQL, 256 clients: 1,200\.0\/s, p99 400 ms, 30\.0% refused<\/title>/)
    assert.equal(html.match(/<tr><td>/g).length, 12, 'one table row a step')
})

test("a sweep's legend shows each marker as the plot draws it, and its ticks are round and grouped", () => {
    const html = figureHtml('m5max-sweep', 'en', synthetic(sweeps))
    const legend = html.match(/<p class="perf-legend">.*?<\/p>/)[0]
    assert.match(legend, /<circle class="perf-dot perf-best perf-neutral" cx="8" cy="8" r="6"\/><\/svg>sustainable step</)
    assert.match(legend, /<circle class="perf-dot perf-hollow perf-neutral" cx="8" cy="8" r="4"\/><\/svg>more than 1% refused</)
    assert.equal(html.match(/<p class="perf-key-line"><svg class="perf-glyph"[^>]*><circle class="perf-dot perf-best perf-neutral"/g).length, 2)
    const ticks = [...html.matchAll(/text-anchor="middle">([^<]*)<\/text>/g)].map(m => m[1]).slice(0, 4)
    assert.deepEqual(ticks, ['0', '500', '1K', '1.5K'], 'a step of 1, 2 or 5 times a power of ten')
    assert.match(html, />1,000<\/text>/)
})

test('a ratio draws each case in its A/A band, a level case hollow and a lower bound with ≥', () => {
    const ratio = (measure, extra) => ({
        id: `axon.m5max-axon-peak-e1.e1.${measure}`,
        kind: 'ratio',
        measure,
        suite: 'm5max-axon-peak-e1',
        scenario: 'E1',
        keys: 'uniform',
        lo: 1.1,
        hi: 1.3,
        bound: '',
        band: 0.05,
        verdict: 'wow higher',
        comparable: true,
        wow: [200, 210],
        axon: [100, 110],
        commit: 'abc1234567',
        cpu: 'Apple M5 Max, 18 cores, 64 GB',
        jdk: '25.0.5+8',
        ...extra,
    })
    const headlines = {
        'm5max-axon': {
            figures: [
                ratio('peak', {bound: '≥', id: 'p'}),
                ratio('sustainable', {verdict: 'level (within the A/A spread)', wow: [210, 200], axon: [110, 100], id: 's'}),
                ratio('peak', {comparable: false, id: 'x'}),
            ],
        },
    }
    const original = FIGURES['m5max-axon'].rows
    FIGURES['m5max-axon'].rows = ['p', 's', 'x']
    try {
        const html = figureHtml('m5max-axon', 'en', headlines)
        assert.match(html, /<svg class="perf-chart perf-wide"[\s\S]*<svg class="perf-chart perf-narrow"/, 'a wide and a narrow layout')
        const narrow = html.match(/<svg class="perf-chart perf-narrow"[\s\S]*?<\/svg>/)[0]
        const labels = [...narrow.matchAll(/<text class="perf-tick" x="12" y="([\d.]+)"/g)].map(m => Number(m[1]))
        const verticals = [...narrow.matchAll(/<line class="perf-(?:grid|axis)" x1="[\d.]+" x2="[\d.]+" y1="([\d.]+)" y2="([\d.]+)"/g)]
        assert.equal(labels.length, 3)
        for (const [, y1, y2] of verticals)
            for (const y of labels) assert.ok(Number(y1) > y + 2 || Number(y2) < y - 14, `a line from ${y1} to ${y2} crosses a label at ${y}`)
        for (const layout of html.match(/<svg class="perf-chart perf-(?:wide|narrow)"[\s\S]*?<\/svg>/g)) {
            const values = [...layout.matchAll(/<text class="perf-label" x="([\d.]+)" y="([\d.]+)"[^>]*>([^<]*)</g)]
            const lines = [...layout.matchAll(/<line class="perf-(?:grid|axis)" x1="([\d.]+)" x2="[\d.]+" y1="([\d.]+)" y2="([\d.]+)"/g)]
            for (const [, vx, vy, content] of values)
                for (const [, lx, y1, y2] of lines) {
                    const crossesRow = Number(y1) <= Number(vy) && Number(y2) >= Number(vy) - 10
                    const withinText = Number(lx) >= Number(vx) && Number(lx) <= Number(vx) + content.length * 6.5
                    assert.ok(!(crossesRow && withinText), `a line at ${lx} crosses the value ${content}`)
                }
        }
        assert.equal(html.match(/>E1, sustainable</g).length, 3, "each layout labels the case, and so does the table")
        assert.match(html, />≥ 1\.10–1\.30</)
        assert.equal(html.match(/perf-dot perf-series-1 perf-hollow/g).length, 4, 'the level case, in each layout')
        assert.equal(html.match(/<rect class="perf-band/g).length, 4, 'no band for a case not compared, in each layout')
        assert.match(html, />not compared: a data check failed</)
        assert.match(html, /<td>E1, peak<\/td><td>≥ 1\.10–1\.30<\/td><td>±5\.0%<\/td><td>wow higher<\/td><td>205\.0<\/td><td>105\.0<\/td>/)
        assert.match(html, /<td>E1, sustainable<\/td><td>1\.10–1\.30<\/td><td>±5\.0%<\/td><td>level \(within the A\/A spread\)<\/td><td>205\.0<\/td><td>105\.0<\/td>/)
    } finally {
        FIGURES['m5max-axon'].rows = original
    }
})

test('a figure the report does not hold, or one that mixes builds, CPUs or JDKs, stops the build', () => {
    assert.throws(() => figureHtml('no-such', 'en', committed), /no performance figure named no-such/)
    assert.throws(() => figureHtml('m5max-sweep', 'fr', synthetic(sweeps)), /no words for the locale fr/)
    assert.throws(() => figureHtml('m5max-sweep', 'en', {}), /no headline for the report m5max-snapshot/)
    assert.throws(() => figureHtml('m5max-sweep', 'en', synthetic(sweeps.slice(1))), /holds no figure sweep\.postgres\.1\.e1-sweep/)
    for (const [field, value] of [['commit', 'def7654321'], ['cpu', 'AMD EPYC 7763'], ['jdk', '21.0.9+10']]) {
        const mixed = [sweep('postgres', 'E1', {[field]: value}), ...sweeps.slice(1)]
        assert.throws(() => figureHtml('m5max-sweep', 'en', synthetic(mixed)), new RegExp(`differ in ${field}`))
    }
    assert.deepEqual(figuresOf(synthetic(sweeps), 'm5max-snapshot', [sweeps[1].id], 'n'), [sweeps[1]])
})

test("no grid line crosses a committed ratio figure's case name or value, in either layout", () => {
    for (const name of ['gcp-axon'])
        for (const layout of figureHtml(name, 'en', committed).match(/<svg class="perf-chart perf-(?:wide|narrow)"[\s\S]*?<\/svg>/g)) {
            const narrow = layout.includes('perf-narrow')
            const texts = [
                ...[...layout.matchAll(/<text class="perf-label" x="([\d.]+)" y="([\d.]+)"[^>]*>([^<]*)</g)],
                ...(narrow ? [...layout.matchAll(/<text class="perf-tick" x="12" y="([\d.]+)"[^>]*>([^<]*)</g)].map(m => [m[0], '12', m[1], m[2]]) : []),
            ]
            const lines = [...layout.matchAll(/<line class="perf-(?:grid|axis)" x1="([\d.]+)" x2="[\d.]+" y1="([\d.]+)" y2="([\d.]+)"/g)]
            assert.ok(texts.length > 0 && lines.length > 0)
            for (const [, tx, ty, content] of texts)
                for (const [, lx, y1, y2] of lines) {
                    const crossesRow = Number(y1) <= Number(ty) && Number(y2) >= Number(ty) - 10
                    const withinText = Number(lx) >= Number(tx) && Number(lx) <= Number(tx) + content.length * 6.5
                    assert.ok(!(crossesRow && withinText), `${name}: a line at ${lx} crosses "${content}"`)
                }
        }
})

test('gcp-sweep renders 1-node and 3-node multi-VM saturation panels, multi-node table, and GCP metadata in EN and ZH', () => {
    const gcpSweep = (store, nodes, scenario, peak, sustain) => ({
        id: `sweep.${store}.${nodes}.${scenario.toLowerCase()}-sweep`,
        kind: 'sweep',
        store,
        nodes,
        scenario,
        keys: 'uniform',
        commit: 'a1b2c3d4e5',
        cpu: 'Intel(R) Xeon(R) Platinum 8481C',
        jdk: '25.0.5+8',
        sustainable: {value: sustain, clients: 256},
        steps: [
            step(16, sustain * 0.4, 6),
            step(256, sustain, 45),
            step(2048, peak, 360, 0.08),
        ],
    })
    const headlines = {
        'gcp-snapshot': {
            schema: 'wow-headline/1',
            report: 'gcp-snapshot',
            environment: 'gcp',
            metadata: {
                topology: 'multi-vm',
                machines: {load: 'c3-highcpu-22', app: 'c3-standard-8', store: 'c3-standard-8-lssd'},
                storage: 'Local NVMe SSD',
                vpcRttMs: 0.23,
                pool: 10,
            },
            figures: [
                gcpSweep('postgres', 1, 'E1', 31200, 24800),
                gcpSweep('mongo', 1, 'E1', 26500, 21400),
                gcpSweep('postgres', 1, 'E3', 9800, 8100),
                gcpSweep('mongo', 1, 'E3', 9400, 7700),
                gcpSweep('postgres', 3, 'E1', 54100, 45200),
                gcpSweep('mongo', 3, 'E1', 42800, 35900),
                gcpSweep('postgres', 3, 'E3', 18200, 15100),
                gcpSweep('mongo', 3, 'E3', 16400, 13600),
            ],
        },
    }
    const en = figureHtml('gcp-sweep', 'en', headlines)
    assert.equal(en.match(/<div class="perf-panel">/g).length, 4, '1-node and 3-node panels for E1 and E3')
    assert.equal(en.match(/<polyline class="perf-line perf-series-1"/g).length, 4)
    assert.equal(en.match(/<polyline class="perf-line perf-series-2"/g).length, 4)
    assert.match(en, />E1 \(1 node\)</)
    assert.match(en, />E3 \(1 node\)</)
    assert.match(en, />E1 \(3 nodes\)</)
    assert.match(en, />E3 \(3 nodes\)</)
    assert.match(en, /<th>Nodes<\/th>/)
    assert.match(
        en,
        /<figcaption>Build a1b2c3d4e5, Xeon 8481C, JDK 25\.0\.5\+8\. Dedicated GCP VMs \(load c3-highcpu-22, app c3-standard-8, store c3-standard-8-lssd\), Local NVMe SSD, VPC RTT 0\.23 ms, pool 10\.<\/figcaption>/,
    )

    const zh = figureHtml('gcp-sweep', 'zh', headlines)
    assert.match(zh, />E1（1 节点）</)
    assert.match(zh, />E3（3 节点）</)
    assert.match(zh, /<th>节点<\/th>/)
    assert.match(zh, /。GCP 独立虚拟机/)
    assert.doesNotMatch(zh, /。 /)
})

test('gcp-axon renders all 10 ratio cases (including E3 Zipf) with GCP metadata in EN and ZH, with no overlapping grid lines', () => {
    const ratio = (suite, slug, scenario, keys, measure, lo, hi, extra = {}) => ({
        id: `axon.${suite}.${slug}.${measure}`,
        kind: 'ratio',
        measure,
        suite,
        scenario,
        keys,
        lo,
        hi,
        bound: '',
        band: 0.04,
        verdict: 'wow higher',
        comparable: true,
        wow: [24000, 24400],
        axon: [4000, 4100],
        commit: 'a1b2c3d4e5',
        cpu: 'Intel(R) Xeon(R) Platinum 8481C',
        jdk: '25.0.5+8',
        ...extra,
    })
    const headlines = {
        'gcp-axon': {
            schema: 'wow-headline/1',
            report: 'gcp-axon',
            environment: 'gcp',
            metadata: {
                topology: 'T4',
                machines: {load: 'c3-highcpu-22', app: 'c3-standard-8', store: 'c3-standard-8-lssd'},
                storage: 'Local NVMe SSD',
                vpcRttMs: 0.23,
                pool: 10,
            },
            figures: [
                ratio('gcp-axon-peak-e1', 'e1', 'E1', 'uniform', 'peak', 5.8, 6.1),
                ratio('gcp-axon-peak-e1', 'e1', 'E1', 'uniform', 'sustainable', 5.4, 5.7),
                ratio('gcp-axon-peak-e3', 'e3', 'E3', 'uniform', 'peak', 5.1, 5.5),
                ratio('gcp-axon-peak-e3', 'e3', 'E3', 'uniform', 'sustainable', 4.6, 5.0),
                ratio('gcp-axon-pool-32-e1', 'e1', 'E1', 'uniform', 'peak', 3.1, 3.4),
                ratio('gcp-axon-pool-32-e3', 'e3', 'E3', 'uniform', 'peak', 3.2, 3.6),
                ratio('gcp-axon-contention-e1-zipf', 'e1-zipf', 'E1', 'zipf', 'peak', 4.9, 5.2, {bound: '≥'}),
                ratio('gcp-axon-contention-e1-hot', 'e1-hot', 'E1', 'hot', 'peak', 12.1, 13.0, {bound: '≥'}),
                ratio('gcp-axon-contention-e3-zipf', 'e3-zipf', 'E3', 'zipf', 'peak', 0.89, 1.0, {
                    bound: '~',
                    band: 0.061,
                    verdict: 'undetermined (both lower bounds)',
                }),
                ratio('gcp-axon-contention-e3-zipf', 'e3-zipf', 'E3', 'zipf', 'sustainable', 0.82, 0.83, {
                    band: 0.011,
                    verdict: 'axon higher',
                }),
            ],
        },
    }
    for (const locale of ['en', 'zh']) {
        const html = figureHtml('gcp-axon', locale, headlines)
        assert.match(html, /<svg class="perf-chart perf-wide"[\s\S]*<svg class="perf-chart perf-narrow"/)
        assert.match(html, /Xeon 8481C/)
        assert.match(html, /VPC RTT 0\.23 ms/)
        assert.equal(html.match(/<tr><td>/g).length, 10)
        assert.match(html, />~0\.89–1\.00</)
        assert.match(html, />0\.82–0\.83</)
        assert.match(html, /<td>axon higher<\/td>/)
        if (locale === 'en') {
            assert.match(html, /pool 10 unless labeled pool 32\.<\/figcaption>/)
        } else {
            assert.match(html, /<td>E1，Zipf 键，峰值<\/td>/)
            assert.doesNotMatch(html, /，Zipf 键, 峰值/)
            assert.match(html, /。GCP 独立虚拟机/)
            assert.doesNotMatch(html, /。 /)
            assert.match(html, /除标明连接池 32 外均为连接池 10。<\/figcaption>/)
        }
        for (const layout of html.match(/<svg class="perf-chart perf-(?:wide|narrow)"[\s\S]*?<\/svg>/g)) {
            const narrow = layout.includes('perf-narrow')
            const texts = [
                ...[...layout.matchAll(/<text class="perf-label" x="([\d.]+)" y="([\d.]+)"[^>]*>([^<]*)</g)],
                ...(narrow ? [...layout.matchAll(/<text class="perf-tick" x="12" y="([\d.]+)"[^>]*>([^<]*)</g)].map(m => [m[0], '12', m[1], m[2]]) : []),
            ]
            const lines = [...layout.matchAll(/<line class="perf-(?:grid|axis)" x1="([\d.]+)" x2="[\d.]+" y1="([\d.]+)" y2="([\d.]+)"/g)]
            for (const [, tx, ty, content] of texts)
                for (const [, lx, y1, y2] of lines) {
                    const crossesRow = Number(y1) <= Number(ty) && Number(y2) >= Number(ty) - 10
                    const withinText = Number(lx) >= Number(tx) && Number(lx) <= Number(tx) + content.length * 6.5
                    assert.ok(!(crossesRow && withinText), `gcp-axon (${locale}): a line at ${lx} crosses "${content}"`)
                }
        }
    }
})
