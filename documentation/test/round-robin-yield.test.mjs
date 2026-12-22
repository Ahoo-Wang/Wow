import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {test} from 'node:test'

// operate/performance.md gives what each added node yields behind a load balancer. `pnpm docs:reference` writes the two
// rates of each row from the benchmark report, but the ratio and the share per node beside them are typed by hand: a new
// report would leave them behind. So each is worked out again here from the rates the row prints, and the two rates must
// be of one series: the same store, scenario, connection pool and store machine, on one node and on several.
const RATE = /^<!-- perf:gcp-snapshot\/([^:\s]+):sustainable\.value -->([\d,.]+)\/s<!-- \/perf -->$/

/** The report's id of the one-node run a cluster's run is measured against. */
const oneNodeOf = (cluster) =>
    cluster.startsWith('scaling.')
        ? cluster.replace(/\.\d+\.\d+-node-(e\d)-rr$/, '.1.1-node-$1')
        : cluster.replace(/^(sweep\.[a-z]+)\.\d+\./, '$1.1.')

const rowsOf = (locale) => {
    const page = readFileSync(new URL(`../docs/${locale}/operate/performance.md`, import.meta.url), 'utf8')
    const section = page.split(/^#{2,3} .*\{#round-robin-yield\}$/m)[1]?.split(/^#{2,3} /m)[0]
    assert.ok(section, `${locale}: no section {#round-robin-yield}`)
    const rows = section
        .split('\n')
        .filter((line) => line.startsWith('|'))
        .slice(2)
        .map((line) => line.split('|').slice(1, -1).map((cell) => cell.trim()))
    return rows.map(([, scenario, nodes, oneNode, cluster, ratio, share]) => {
        const [one, many] = [oneNode, cluster].map((cell) => RATE.exec(cell ?? ''))
        assert.ok(one && many, `${locale}: not a pair of the report's rates: ${oneNode} | ${cluster}`)
        const rate = ([, , text]) => Number(text.replaceAll(',', ''))
        return {id: many[1], oneNodeId: one[1], times: rate(many) / rate(one), scenario, nodes: Number(nodes), ratio, share}
    })
}

for (const locale of ['en', 'zh'])
    test(`the ${locale} yield of each added node follows from the rates beside it`, () => {
        const rows = rowsOf(locale)
        assert.ok(rows.length > 0, 'the table has rows')
        for (const {id, oneNodeId, times, scenario, nodes, ratio, share} of rows) {
            assert.match(id, new RegExp(`\\.${nodes}\\.(${nodes}-node-)?${scenario.toLowerCase()}-`), 'the row names its run')
            assert.equal(oneNodeId, oneNodeOf(id), id)
            assert.deepEqual([ratio, share], [`${times.toFixed(2)}×`, `${Math.round((100 * times) / nodes)}%`], id)
        }
    })

test('both languages give the same yields', () => {
    assert.deepEqual(rowsOf('zh'), rowsOf('en'))
})
