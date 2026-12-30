const { test } = require('node:test')
const assert = require('node:assert/strict')
const { paired } = require('./PredictionReview.cjs')
const batchReview = require('./BatchReview.cjs')

function simpleStats(xs) {
  const a = xs.filter(Number.isFinite).sort((x, y) => x - y)
  const p = q => a[Math.ceil(q * a.length) - 1] ?? null
  return { samples: a.length, p50: p(0.5), p90: p(0.9), p95: p(0.95), max: a.at(-1) ?? null }
}

test('#31: 20/20 all-failing faster candidate MUST NOT pass gate', () => {
  const baseline = Array.from({ length: 20 }, (_, i) => ({
    exportKey: `b/${i}`, task: 'task-fail', mode: 'BASELINE', ended: true,
    total: 1000, ms: 200, calls: new Set(), results: new Set(), verdict: -1, repeatIndex: i,
  }))
  const candidate = Array.from({ length: 20 }, (_, i) => ({
    exportKey: `c/${i}`, task: 'task-fail', mode: 'AUTO', ended: true,
    total: 1, ms: 1, calls: new Set(), results: new Set(), verdict: -1, repeatIndex: i,
  }))
  const res = paired([...baseline, ...candidate], simpleStats).AUTO
  assert.notEqual(res.gate, 'pass')
  assert.equal(res.gate, 'insufficient_evidence')
  assert.equal(res.jointSuccess, 0)
  assert.equal(res.failureCostMs.samples, 20)
})

test('#28 & #30: incomplete samples excluded, order-invariant pairing, dedup exports & initialState isolation', () => {
  const make = (mode, i, total, init = 'home') => ({
    exportKey: `${mode}/${init}/${i}`, task: 'search', mode, initialState: init, repeatIndex: i,
    ended: true, total, ms: 50, calls: new Set([1]), results: new Set([1]), verdict: 1,
  })
  const rows = [
    ...Array.from({ length: 20 }, (_, i) => make('BASELINE', i, 500, 'home')),
    ...Array.from({ length: 20 }, (_, i) => make('AUTO', i, 400, 'home')),
    // Duplicate export of AUTO#0 must be deduplicated, not counted twice.
    make('AUTO', 0, 400, 'home'),
    // Mismatched initialState must not pair with 'home'.
    make('AUTO', 99, 10, 'settings'),
    // Incomplete sample (missing command / dropped) must exit speed comparison.
    { ...make('AUTO', 50, 5, 'home'), dropped: 2 },
    { ...make('BASELINE', 50, 500, 'home'), missingCommand: true },
  ]
  const forward = paired(rows, simpleStats).AUTO
  const reversed = paired([...rows].reverse(), simpleStats).AUTO
  assert.equal(forward.gate, 'pass')
  assert.equal(forward.jointSuccess, 20)
  assert.equal(forward.deduplicated, 1)
  assert.equal(forward.excludedIncomplete, 2)
  assert.deepEqual(forward.jointSuccessDeltaMs, reversed.jointSuccessDeltaMs)
  assert.equal(forward.gate, reversed.gate)
})

test('#29: 1-to-1 hint attribution blocks double-claim and cross-app attribution', () => {
  // Two hints followed by ONE phone.run: only one hint may claim it; the other counts as none.
  const twoHintsOneRun = {
    sequence: [
      { call: 1, name: 'phone.screen', at: 10 },
      { call: 2, name: 'phone.screen', at: 20 },
      { call: 3, name: 'phone.run', at: 30 },
    ],
    batchCandidates: new Map([[1, 'search_fill'], [2, 'search_fill']]),
    recommendations: new Map([[1, new Set(['run'])], [2, new Set(['run'])]]),
    returns: new Map([[1, 12], [2, 22], [3, 40]]),
    outcomes: new Map([[3, 'ok']]),
    details: new Map([[3, { plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See' }]]),
  }
  const r1 = batchReview([twoHintsOneRun], simpleStats)
  assert.equal(r1.structuralMatches.direct, 1)
  assert.equal(r1.structuralMatches.none, 1)
  assert.equal(r1.attribution.emitted, 2)
  assert.equal(r1.attribution.executedOk, 1)

  // Hint in app A, then phone.open switches app, then phone.run in app B: MUST NOT attribute!
  const crossApp = {
    sequence: [
      { call: 1, name: 'phone.screen', at: 10 },
      { call: 2, name: 'phone.open', at: 15 },
      { call: 3, name: 'phone.run', at: 30 },
    ],
    batchCandidates: new Map([[1, 'search_fill']]),
    recommendations: new Map([[1, new Set(['run'])]]),
    returns: new Map([[1, 12], [2, 18], [3, 40]]),
    outcomes: new Map([[3, 'ok']]),
    details: new Map([[3, { plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See' }]]),
  }
  const r2 = batchReview([crossApp], simpleStats)
  assert.equal(r2.structuralMatches.direct, 0)
  assert.equal(r2.structuralMatches.delayed, 0)
  assert.equal(r2.structuralMatches.none, 1)
})
