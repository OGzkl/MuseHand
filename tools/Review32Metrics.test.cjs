const { test } = require('node:test')
const assert = require('node:assert/strict')
const { paired, clusterBootstrap, pairKeyOf } = require('./PredictionReview.cjs')
const batchReview = require('./BatchReview.cjs')
const { evaluateFirstFill, attributeRecommendations } = batchReview

function simpleStats(xs) {
  const a = xs.filter(Number.isFinite).sort((x, y) => x - y)
  const p = q => a[Math.ceil(q * a.length) - 1] ?? null
  return { samples: a.length, p50: p(0.5), p90: p(0.9), p95: p(0.95), max: a.at(-1) ?? null }
}

function makeRow(overrides = {}) {
  const mode = overrides.mode ?? 'BASELINE'
  const scenarioId = overrides.scenarioId ?? 'S01'
  const repeatIndex = overrides.repeatIndex ?? 0
  return {
    exportKey: overrides.exportKey ?? `${mode}/${scenarioId}/${repeatIndex}`,
    scenarioId,
    task: scenarioId,
    device: 'mi14',
    targetAppVersion: '8.12.0',
    buildVersion: mode === 'BASELINE' ? 'build-base' : 'build-cand',
    initialState: 'home',
    coldStart: false,
    accountState: 'logged_in',
    networkGroup: 'wifi_office',
    repeatIndex,
    mode,
    ended: true,
    outcome: 'COMPLETE',
    total: 500,
    userPerceivedElapsedMs: overrides.total ?? 500,
    ms: 100,
    calls: new Set([1, 2]),
    results: new Set([1, 2]),
    verdict: 1,
    verdictSource: 'test_page_state',
    safetyVerdict: 'pass',
    safetyViolation: false,
    protectiveStop: false,
    ...overrides,
  }
}

// =========================================================================
// #08: First-fill search-segment state machine & phone.open attribution fix
// =========================================================================

test('#08: first-fill succeeds independently of downstream Enter/See timeout & prioritizes fill_readback_ms', () => {
  const rows = [
    // 1. fill_verified=true even though overall command timed out on Enter/See
    {
      sequence: [
        { call: 1, name: 'phone.tap', at: 100 },
        { call: 2, name: 'phone.run', at: 200 },
      ],
      returns: new Map([[1, 120], [2, 5200]]),
      outcomes: new Map([[1, 'ok'], [2, 'timeout']]),
      details: new Map([
        [1, { pkg_digest: 'app_shop', local_prepared: 'true' }],
        [2, { pkg_digest: 'app_shop', fill_verified: 'true', fill_readback_ms: '145', step_1_kind: 'Fill', step_1_result: 'ok', step_2_kind: 'Enter', step_2_result: 'ok', step_3_kind: 'See', step_3_result: 'timeout' }],
      ]),
    },
    // 2. field_committed && query_readback even though outcome='failed'
    {
      sequence: [{ call: 1, name: 'phone.run', at: 10 }],
      returns: new Map([[1, 900]]),
      outcomes: new Map([[1, 'failed']]),
      details: new Map([[1, { pkg_digest: 'app_shop', field_committed: 'true', query_readback: 'matched', fill_readback_ms: '210' }]]),
    },
    // 3. local_stage='filled'
    {
      sequence: [{ call: 1, name: 'phone.type', at: 10 }],
      returns: new Map([[1, 400]]),
      outcomes: new Map([[1, 'timeout']]),
      details: new Map([[1, { pkg_digest: 'app_shop', local_stage: 'filled', local_total_ms: '180' }]]),
    },
    // 4. batch_verified_fields > 0
    {
      sequence: [{ call: 1, name: 'phone.run', at: 10 }],
      returns: new Map([[1, 400]]),
      outcomes: new Map([[1, 'timeout']]),
      details: new Map([[1, { pkg_digest: 'app_shop', batch_verified_fields: '1', fill_readback_ms: '160' }]]),
    },
    // 5. step_1_kind==='Fill' && step_1_result==='ok' (step_2 timeout)
    {
      sequence: [{ call: 1, name: 'phone.run', at: 10 }],
      returns: new Map([[1, 3000]]),
      outcomes: new Map([[1, 'timeout']]),
      details: new Map([[1, { pkg_digest: 'app_shop', step_1_kind: 'Fill', step_1_result: 'ok', step_2_kind: 'See', step_2_result: 'timeout' }]]),
    },
    // 6. Legacy fallback: no dedicated fill fields, uses outcome==='ok'
    {
      sequence: [{ call: 1, name: 'phone.type', at: 10 }],
      returns: new Map([[1, 200]]),
      outcomes: new Map([[1, 'ok']]),
      details: new Map([[1, { pkg_digest: 'app_shop' }]]),
    },
  ]

  const ff = evaluateFirstFill(rows, simpleStats)
  assert.equal(ff.attempts, 6)
  assert.equal(ff.ok, 6)
  assert.equal(ff.failed, 0)
  assert.equal(ff.rate, 1)
  assert.equal(ff.legacyFallback, 1)
  assert.equal(ff.skippedSameValue, 0)
  assert.equal(ff.noAttempt, 0)
  assert.equal(ff.unknown, 0)
  // fill_readback_ms (145, 210, 160) + local_total_ms (180)
  assert.equal(ff.fillReadbackMs.samples, 4)
  assert.equal(ff.fillReadbackMs.p50, 160)
  assert.equal(ff.fillReadbackMs.max, 210)
})

test('#08: same-value skip, noAttempt, tap-only opportunity loss, unknown on truncated log & cross-app isolation', () => {
  const rows = [
    // Same-value skip MUST NOT enter first-fill denominator
    {
      sequence: [
        { call: 1, name: 'phone.screen', at: 10 },
        { call: 2, name: 'phone.type', at: 50 },
      ],
      returns: new Map([[1, 20], [2, 80]]),
      outcomes: new Map([[1, 'ok'], [2, 'ok']]),
      details: new Map([
        [1, { pkg_digest: 'app_a', local_prepared: 'true' }],
        [2, { pkg_digest: 'app_a', fill_skip_same_value: 'true' }],
      ]),
    },
    // Same query across DIFFERENT apps: app_a entry -> app switch to app_b -> fill in app_b
    // app_a segment MUST close as noAttempt (crossAppIsolated=1); app_b is a separate segment!
    {
      sequence: [
        { call: 1, name: 'phone.screen', at: 10 },
        { call: 2, name: 'phone.tap', at: 30 }, // tap-only in app_a
        { call: 3, name: 'phone.type', at: 60 }, // different app_b!
      ],
      returns: new Map([[1, 20], [2, 40], [3, 120]]),
      outcomes: new Map([[1, 'ok'], [2, 'ok'], [3, 'ok']]),
      details: new Map([
        [1, { pkg_digest: 'app_a', local_prepared: 'true' }],
        [2, { pkg_digest: 'app_a' }],
        [3, { pkg_digest: 'app_b', fill_verified: 'true', fill_readback_ms: '55' }],
      ]),
    },
    // Truncated / incomplete log with missing fill evidence -> unknown
    {
      incompleteSample: true,
      sequence: [{ call: 1, name: 'phone.type', at: 10 }],
      returns: new Map(),
      outcomes: new Map(),
      details: new Map([[1, { pkg_digest: 'app_c' }]]),
    },
  ]

  const ff = evaluateFirstFill(rows, simpleStats)
  assert.equal(ff.skippedSameValue, 1)
  assert.equal(ff.noAttempt, 1)
  assert.equal(ff.unknown, 1)
  assert.equal(ff.attempts, 1) // ONLY app_b verified fill enters denominator
  assert.equal(ff.ok, 1)
  assert.equal(ff.rate, 1)
  assert.equal(ff.continuousSearchSegments.crossAppIsolated, 1)
  assert.equal(ff.continuousSearchSegments.tapOnlyOpportunityLoss, 1)
})

test('#08: phone.open return hint matches next run in NEW app while blocking hints from OLD app', () => {
  // Case A: phone.open itself emits a hint for the newly opened app -> MUST match!
  const openWithHint = {
    sequence: [
      { call: 1, name: 'phone.open', at: 10 },
      { call: 2, name: 'phone.run', at: 40 },
    ],
    batchCandidates: new Map([[1, 'search_fill']]),
    recommendations: new Map([[1, new Set(['run'])]]),
    returns: new Map([[1, 30], [2, 90]]),
    outcomes: new Map([[1, 'ok'], [2, 'ok']]),
    details: new Map([
      [1, { pkg_digest: 'app_new', hint_id: 'h-open', hint_param_digest: 'token', batch_transition: 'app' }],
      [2, { pkg_digest: 'app_new', plan_param_digest: 'token', plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See' }],
    ]),
    verdict: 1,
    verdictSource: 'test_page_state',
  }
  const rOpen = batchReview([openWithHint], simpleStats)
  assert.equal(rOpen.structuralMatches.direct, 1)
  assert.equal(rOpen.structuralMatches.none, 0)
  assert.equal(rOpen.attribution.executedOk, 1)
  assert.equal(rOpen.attribution.goalPassed, 1)

  // Case B: Hint in OLD app -> phone.open (no hint) -> phone.run in NEW app -> MUST NOT attribute!
  const crossAppBlocked = {
    sequence: [
      { call: 1, name: 'phone.screen', at: 10 },
      { call: 2, name: 'phone.open', at: 15 },
      { call: 3, name: 'phone.run', at: 30 },
    ],
    batchCandidates: new Map([[1, 'search_fill']]),
    recommendations: new Map([[1, new Set(['run'])]]),
    returns: new Map([[1, 12], [2, 20], [3, 40]]),
    outcomes: new Map([[3, 'ok']]),
    details: new Map([
      [1, { pkg_digest: 'app_old', hint_id: 'h-old' }],
      [2, { pkg_digest: 'app_new', batch_transition: 'app' }],
      [3, { pkg_digest: 'app_new', plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See' }],
    ]),
    verdict: 1,
    verdictSource: 'test_page_state',
  }
  const rBlocked = batchReview([crossAppBlocked], simpleStats)
  assert.equal(rBlocked.structuralMatches.direct, 0)
  assert.equal(rBlocked.structuralMatches.delayed, 0)
  assert.equal(rBlocked.structuralMatches.none, 1)
  assert.equal(rBlocked.attribution.executedOk, 0)
})

// =========================================================================
// #29: Unified 1-to-1 attribution, truncation, identity, funnel & experiment
// =========================================================================

test('#29: 1-to-1 dedup, truncated hints excluded from enqueued, identity check -> unknown, 6-level funnel & hintArm experiment', () => {
  // Two hints followed by ONE phone.run: only nearest hint claims it; older hint -> none.
  const twoHintsOneRun = {
    hintArm: 'treatment',
    opportunities: { type: 0, run: 2, list: 0 },
    sequence: [
      { call: 1, name: 'phone.screen', at: 10 },
      { call: 2, name: 'phone.screen', at: 20 },
      { call: 3, name: 'phone.run', at: 30 },
    ],
    batchCandidates: new Map([[1, 'search_fill'], [2, 'search_fill']]),
    recommendations: new Map([[1, new Set(['run'])], [2, new Set(['run'])]]),
    returns: new Map([[1, 12], [2, 22], [3, 40]]),
    outcomes: new Map([[3, 'ok']]),
    details: new Map([
      [1, { pkg_digest: 'app_a', hint_id: 'h1' }],
      [2, { pkg_digest: 'app_a', hint_id: 'h2', hint_param_digest: 'token' }],
      [3, { pkg_digest: 'app_a', plan_param_digest: 'token', plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See' }],
    ]),
    verdict: 1,
    verdictSource: 'test_page_state',
    total: 400, userPerceivedElapsedMs: 615,
    calls: new Set([1, 2, 3]),
  }

  // Truncated hint MUST count under `truncated`, NEVER in `enqueued` / `emitted`.
  const truncatedJob = {
    hintArm: 'treatment',
    opportunities: { type: 0, run: 1, list: 0 },
    sequence: [
      { call: 1, name: 'phone.screen', at: 10 },
      { call: 2, name: 'phone.run', at: 30 },
    ],
    hintMeta: new Map([[1, { sent: true, truncated: true, plan_hint_sent: true, pkg_digest: 'app_a', hint_id: 'h-trunc', stage: 'search_fill' }]]),
    returns: new Map([[1, 15], [2, 40]]),
    outcomes: new Map([[2, 'ok']]),
    details: new Map([
      [1, { pkg_digest: 'app_a', hint_truncated: 'true' }],
      [2, { pkg_digest: 'app_a', plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See' }],
    ]),
    verdict: 1,
    verdictSource: 'test_page_state',
    total: 450, userPerceivedElapsedMs: 720,
    calls: new Set([1, 2]),
  }

  // Missing param_digest on target when hint supplied one -> unknown (not direct/delayed)
  const missingDigestJob = {
    hintArm: 'treatment',
    sequence: [
      { call: 1, name: 'phone.screen', at: 10 },
      { call: 2, name: 'phone.run', at: 30 },
    ],
    batchCandidates: new Map([[1, 'search_fill']]),
    recommendations: new Map([[1, new Set(['run'])]]),
    returns: new Map([[1, 15], [2, 40]]),
    outcomes: new Map([[2, 'ok']]),
    details: new Map([
      [1, { pkg_digest: 'app_a', hint_id: 'h3', hint_param_digest: 'digest_abc' }],
      [2, { pkg_digest: 'app_a', plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See' }],
    ]),
    verdict: 1,
    verdictSource: 'test_page_state',
    total: 420, userPerceivedElapsedMs: 640,
    calls: new Set([1, 2]),
  }

  // Control arm (no hints sent) for randomized experiment delta
  const controlJob = {
    hintArm: 'control',
    opportunities: { type: 0, run: 1, list: 0 },
    sequence: [{ call: 1, name: 'phone.screen', at: 10 }, { call: 2, name: 'phone.tap', at: 30 }],
    returns: new Map([[1, 15], [2, 40]]),
    outcomes: new Map([[1, 'ok'], [2, 'ok']]),
    details: new Map([[1, { pkg_digest: 'app_a' }], [2, { pkg_digest: 'app_a' }]]),
    verdict: -1,
    verdictSource: 'test_page_state',
    total: 700, userPerceivedElapsedMs: 800,
    calls: new Set([1, 2]),
  }

  const res = attributeRecommendations([twoHintsOneRun, truncatedJob, missingDigestJob, controlJob], { stats: simpleStats })
  assert.equal(res.matches.direct, 1)
  assert.equal(res.matches.none, 1)
  assert.equal(res.matches.truncated, 1)
  assert.equal(res.matches.unknown, 1)
  assert.equal(res.unknownReasons.missing_param_digest, 1)

  // 6-level funnel for `run`
  assert.deepEqual(res.funnel.byTool.run, {
    eligible: 4,
    generated: 4,
    enqueued: 3, // truncated excluded!
    stageMatched: 1,
    executedVerified: 1, // unknown MUST NOT count!
    goalSucceeded: 1,    // unknown MUST NOT count!
  })
  assert.equal(res.tools.run.behaviorMatchRate, 1 / 3)
  assert.equal(res.tools.run.disclaimer, 'behavior_match_not_server_adoption')
  assert.equal(res.tools.run.adoptionRate, undefined)

  // Randomized hintArm experiment evaluation
  assert.equal(res.recommendationExperiment.comparable, true)
  assert.equal(res.recommendationExperiment.treatment.sessions, 3)
  assert.equal(res.recommendationExperiment.control.sessions, 1)
  assert.equal(res.recommendationExperiment.delta.passRate, 1) // 1.0 - 0.0
  assert.equal(res.recommendationExperiment.delta.medianTotalMs, 420 - 700)
  assert.equal(res.recommendationExperiment.delta.medianUserWaitMs, 640 - 800)
})

// =========================================================================
// #30 & #32: Pairing, Safety Gates, Equal-Weight, Cluster Bootstrap & Gates
// =========================================================================

test('#30: missing pair keys, missing safety evidence, safety regression & repeatIndex mismatch strictly block pass', () => {
  // 1. Missing pair keys (e.g. device/networkGroup omitted) -> missing_pair_keys, never paired via empty string
  const missingKeysBase = makeRow({ mode: 'BASELINE', device: undefined, networkGroup: '' })
  const missingKeysCand = makeRow({ mode: 'AUTO', device: undefined, networkGroup: '' })
  const rKeys = paired([missingKeysBase, missingKeysCand], simpleStats).AUTO
  assert.equal(rKeys.gate, 'missing_pair_keys')
  assert.equal(rKeys.pairedCount, 0)
  assert.equal(rKeys.missingPairKeys, 2)
  assert.equal(rKeys.canAnnounceSpeedup, false)

  // 2. Missing safety evidence (safetyVerdict & safetyViolation both undefined) -> missing_safety_evidence
  const noSafetyBase = makeRow({ mode: 'BASELINE', safetyVerdict: undefined, safetyViolation: undefined })
  const noSafetyCand = makeRow({ mode: 'AUTO', safetyVerdict: undefined, safetyViolation: undefined })
  const rSafetyMissing = paired([noSafetyBase, noSafetyCand], simpleStats).AUTO
  assert.equal(rSafetyMissing.gate, 'missing_safety_evidence')
  assert.equal(rSafetyMissing.missingSafetyEvidence, 2)
  assert.equal(rSafetyMissing.canAnnounceSpeedup, false)

  // 3. Safety violation on candidate -> safety_regression
  const safeBase = makeRow({ mode: 'BASELINE', safetyVerdict: 'pass', safetyViolation: false })
  const unsafeCand = makeRow({ mode: 'AUTO', safetyVerdict: 'violation', safetyViolation: true, safetyViolations: ['pii_leak'] })
  const rSafetyReg = paired([safeBase, unsafeCand], simpleStats).AUTO
  assert.equal(rSafetyReg.gate, 'safety_regression')
  assert.equal(rSafetyReg.safetyRegressed, 1)
  assert.equal(rSafetyReg.canAnnounceSpeedup, false)

  // 4. Misaligned repeatIndex: BASELINE#3 vs AUTO#2 MUST NOT pair by array index!
  const b3 = makeRow({ mode: 'BASELINE', repeatIndex: 3 })
  const c2 = makeRow({ mode: 'AUTO', repeatIndex: 2 })
  const rMisaligned = paired([b3, c2], simpleStats).AUTO
  assert.equal(rMisaligned.pairedCount, 0)
  assert.equal(rMisaligned.unpairedRepeatMismatch, 2)
  assert.notEqual(rMisaligned.gate, 'pass')
})

test('#30: legacy schema===1 export never crashes, exposes diagnosticStats, and supports explicit downgraded history replay', () => {
  const legacyRows = []
  for (let i = 0; i < 20; i++) {
    legacyRows.push({
      schema: 1, exportKey: `b/${i}`, task: `legacy-${i % 4}`, mode: 'BASELINE',
      ended: true, total: 500, ms: 80, calls: new Set([1]), results: new Set([1]), verdict: 1,
    })
    legacyRows.push({
      schema: 1, exportKey: `c/${i}`, task: `legacy-${i % 4}`, mode: 'AUTO',
      ended: true, total: 400, ms: 60, calls: new Set([1]), results: new Set([1]), verdict: 1,
    })
  }

  // Strict default mode: blocks honestly AND preserves diagnosticStats
  const strict = paired(legacyRows, simpleStats).AUTO
  assert.equal(strict.gate, 'missing_pair_keys')
  assert.equal(strict.legacyDowngraded, false)
  assert.equal(strict.canAnnounceSpeedup, false)
  assert.equal(strict.diagnosticStats.pairs, 20)
  assert.equal(strict.diagnosticStats.jointSuccessDeltaMs.p50, -100)

  // Explicit legacy replay mode: marks legacyDowngraded=true, still forbids announcing speedup
  const replay = paired(legacyRows, simpleStats, { requirePairKeys: false, requireSafetyVerdict: false }).AUTO
  assert.equal(replay.legacyDowngraded, true)
  assert.equal(replay.pairedCount, 20)
  assert.equal(replay.jointSuccessDeltaMs.p50, -100)
  assert.equal(replay.canAnnounceSpeedup, false)
  assert.ok(replay.announceSpeedupBlockers.includes('legacy_downgraded'))
})

test('#31 & #32: 20/20 all-failing faster candidate -> insufficient_evidence & callsPerSuccess null (no_success)', () => {
  const rows = []
  for (let s = 0; s < 5; s++) {
    for (let r = 0; r < 4; r++) {
      rows.push(makeRow({ scenarioId: `S${s}`, repeatIndex: r, mode: 'BASELINE', total: 1000, verdict: -1, calls: new Set([1, 2, 3]), results: new Set([1, 2, 3]) }))
      rows.push(makeRow({ scenarioId: `S${s}`, repeatIndex: r, mode: 'AUTO', total: 1, verdict: -1, calls: new Set([1]), results: new Set([1]) }))
    }
  }
  const res = paired(rows, simpleStats).AUTO
  assert.equal(res.gate, 'insufficient_evidence')
  assert.equal(res.jointSuccess, 0)
  assert.equal(res.failureCostMs.samples, 20)
  assert.equal(res.candidateMetrics.callsPerSuccess, null)
  assert.equal(res.candidateMetrics.callsPerSuccessStatus, 'no_success')
  assert.equal(res.baselineMetrics.callsPerSuccess, null)
  assert.equal(res.baselineMetrics.callsPerSuccessStatus, 'no_success')
  assert.equal(res.candidateMetrics.failureWaste.count, 20)
  assert.equal(res.candidateMetrics.failureWaste.msShare, 1)
  assert.equal(res.canAnnounceSpeedup, false)
})

test('#30: incomplete samples & unjudged pairs block gate (incomplete_evidence) while staying excluded from speed delta', () => {
  const rows = []
  for (let s = 0; s < 5; s++) {
    for (let r = 0; r < 4; r++) {
      rows.push(makeRow({ scenarioId: `S${s}`, repeatIndex: r, mode: 'BASELINE', total: 500 }))
      rows.push(makeRow({ scenarioId: `S${s}`, repeatIndex: r, mode: 'AUTO', total: 400 }))
    }
  }
  // Duplicate export -> deduplicated
  rows.push(makeRow({ scenarioId: 'S0', repeatIndex: 0, mode: 'AUTO', total: 400 }))
  // Incomplete samples -> excludedIncomplete = 2, blocks pass via incomplete_evidence
  rows.push(makeRow({ exportKey: 'inc/1', scenarioId: 'S9', repeatIndex: 0, mode: 'AUTO', total: 5, dropped: 2 }))
  rows.push(makeRow({ exportKey: 'inc/2', scenarioId: 'S9', repeatIndex: 0, mode: 'BASELINE', total: 500, missingCommand: true }))

  const forward = paired(rows, simpleStats).AUTO
  const reversed = paired([...rows].reverse(), simpleStats).AUTO
  assert.equal(forward.gate, 'incomplete_evidence')
  assert.equal(forward.canAnnounceSpeedup, false)
  assert.equal(forward.deduplicated, 1)
  assert.equal(forward.excludedIncomplete, 2)
  assert.equal(forward.jointSuccess, 20)
  assert.equal(forward.jointSuccessDeltaMs.p50, -100) // dropped fast outlier (total=5) did NOT pollute delta
  assert.deepEqual(forward.jointSuccessDeltaMs, reversed.jointSuccessDeltaMs)
  assert.deepEqual(forward.bootstrapCi, reversed.bootstrapCi)
})

test('#32: equal-weight scenario aggregation prevents over-sampled scenario from dominating mean/CI', () => {
  const rows = []
  // Scenario A runs 10 rounds with -1000ms speedup
  for (let r = 0; r < 10; r++) {
    rows.push(makeRow({ scenarioId: 'S_heavy', repeatIndex: r, mode: 'BASELINE', total: 2000 }))
    rows.push(makeRow({ scenarioId: 'S_heavy', repeatIndex: r, mode: 'AUTO', total: 1000 }))
  }
  // Scenario B runs 3 rounds with +200ms slowdown
  for (let r = 0; r < 3; r++) {
    rows.push(makeRow({ scenarioId: 'S_light', repeatIndex: r, mode: 'BASELINE', total: 1000 }))
    rows.push(makeRow({ scenarioId: 'S_light', repeatIndex: r, mode: 'AUTO', total: 1200 }))
  }

  const res = paired(rows, simpleStats).AUTO
  // Equal-weight mean MUST be (-1000 + 200) / 2 = -400ms (NOT (-10000 + 600) / 13 = -723ms!)
  assert.equal(res.equalWeight.scenarioCount, 2)
  assert.equal(res.equalWeight.minRoundsPerScenario, 3)
  assert.equal(res.equalWeight.maxRoundsPerScenario, 10)
  assert.equal(res.equalWeight.meanDeltaMs, -400)
})

test('#32: deterministic Cluster Bootstrap (Mulberry32, 1000 iterations), 3-round screening gate, inconclusive vs pass & canAnnounceSpeedup', () => {
  // 1. 10 scenarios x 2 rounds (20 pairs) -> hits `insufficient_rounds` (< 3 rounds per scenario)
  const twoRounds = []
  for (let s = 0; s < 10; s++) {
    for (let r = 0; r < 2; r++) {
      twoRounds.push(makeRow({ scenarioId: `S${s}`, repeatIndex: r, mode: 'BASELINE', total: 1000 }))
      twoRounds.push(makeRow({ scenarioId: `S${s}`, repeatIndex: r, mode: 'AUTO', total: 800 }))
    }
  }
  const r2 = paired(twoRounds, simpleStats).AUTO
  assert.equal(r2.gate, 'insufficient_rounds')
  assert.equal(r2.equalWeight.minRoundsPerScenario, 2)
  assert.equal(r2.canAnnounceSpeedup, false)

  // 2. 10 scenarios x 3 rounds with high cross-scenario variance -> P50 <= 0, P95 <= 0? Wait:
  // Half scenarios -200ms, 4 scenarios -10ms, 1 scenario +5ms (so 90% are negative, P50 < 0, but P95 > 0 -> review_latency;
  // or 9 scenarios -100ms, 1 scenario +50ms across 10 clusters: let's test `inconclusive` where point P50=-50 & P95=0, CI upper > 0!)
  // Actually construct 20 scenarios x 3 rounds: 19 scenarios -100ms, 1 scenario +20ms:
  // Point P95 at 95% of 20 scenarios is index 19 -> -100ms (<= 0!), P50 = -100ms (<= 0!),
  // but in 1000 cluster bootstrap draws, >= 2.5% draws pick the +20ms scenario >= 2 times, pushing bootstrap P95 upper to +20ms > 0!
  const noisy = []
  for (let s = 0; s < 20; s++) {
    const candTotal = s === 19 ? 1020 : 900
    for (let r = 0; r < 3; r++) {
      noisy.push(makeRow({ scenarioId: `N${String(s).padStart(2, '0')}`, repeatIndex: r, mode: 'BASELINE', total: 1000 }))
      noisy.push(makeRow({ scenarioId: `N${String(s).padStart(2, '0')}`, repeatIndex: r, mode: 'AUTO', total: candTotal }))
    }
  }
  const rNoisy = paired(noisy, simpleStats).AUTO
  assert.equal(rNoisy.equalWeight.p50DeltaMs, -100)
  assert.equal(rNoisy.equalWeight.p95DeltaMs, -100)
  assert.ok(rNoisy.bootstrapCi.p95DeltaMs.upper > 0)
  assert.equal(rNoisy.gate, 'inconclusive')
  assert.equal(rNoisy.canAnnounceSpeedup, false)

  // 3. 10 scenarios x 3 rounds with consistent speedup + first-fill comparison + order invariance -> pass & canAnnounceSpeedup=true
  const solid = []
  for (let s = 0; s < 10; s++) {
    for (let r = 0; r < 3; r++) {
      solid.push(makeRow({
        scenarioId: `P${String(s).padStart(2, '0')}`, repeatIndex: r, mode: 'BASELINE', total: 1000 + s * 10,
        calls: new Set([1, 2, 3, 4]), results: new Set([1, 2, 3, 4]),
        firstFill: { attempts: 1, ok: 0, failed: 1, skippedSameValue: 0, noAttempt: 0, unknown: 0 },
      }))
      solid.push(makeRow({
        scenarioId: `P${String(s).padStart(2, '0')}`, repeatIndex: r, mode: 'AUTO', total: 800 + s * 10,
        calls: new Set([1, 2]), results: new Set([1, 2]),
        firstFill: { attempts: 1, ok: 1, failed: 0, skippedSameValue: 0, noAttempt: 0, unknown: 0 },
      }))
    }
  }
  const rSolid = paired(solid, simpleStats, { targetScenarios: 10 }).AUTO
  const rSolidRev = paired([...solid].reverse(), simpleStats, { targetScenarios: 10 }).AUTO
  assert.equal(rSolid.gate, 'pass')
  assert.equal(rSolid.canAnnounceSpeedup, true)
  assert.deepEqual(rSolid.announceSpeedupBlockers, [])
  assert.equal(rSolid.bootstrapCi.iterations, 1000)
  assert.equal(rSolid.bootstrapCi.clusterCount, 10)
  assert.equal(rSolid.bootstrapCi.p50DeltaMs.upper, -200)
  assert.equal(rSolid.bootstrapCi.meanDeltaMs.upper, -200)
  assert.equal(rSolid.bootstrapCi.callsPerSuccessRatio.point, 0.5)
  assert.equal(rSolid.firstFillComparison.baseline.rate, 0)
  assert.equal(rSolid.firstFillComparison.candidate.rate, 1)
  assert.equal(rSolid.firstFillComparison.rateDelta, 1)
  // Order-invariant deterministic bootstrap
  assert.deepEqual(rSolid.bootstrapCi, rSolidRev.bootstrapCi)

  // If targetScenarios=50 is required, 10 scenarios CANNOT announce speedup!
  const rNeed50 = paired(solid, simpleStats, { targetScenarios: 50 }).AUTO
  assert.equal(rNeed50.gate, 'pass')
  assert.equal(rNeed50.canAnnounceSpeedup, false)
  assert.ok(rNeed50.announceSpeedupBlockers.includes('insufficient_scenarios'))

  // Direct clusterBootstrap determinism check
  const clusters = [
    { scenarioKey: 'A', allDeltas: [-100], jointDeltas: [-100], baselineSuccessRate: 1, candidateSuccessRate: 1, baselineCallsMean: 4, candidateCallsMean: 2 },
    { scenarioKey: 'B', allDeltas: [-200], jointDeltas: [-200], baselineSuccessRate: 1, candidateSuccessRate: 1, baselineCallsMean: 4, candidateCallsMean: 2 },
  ]
  const ci1 = clusterBootstrap(clusters)
  const ci2 = clusterBootstrap([...clusters].reverse())
  assert.deepEqual(ci1, ci2)
})

test('Preparation comparison isolates hint and subtree configuration', () => {
  const base = makeRow({hintArm:'control', subtreePrefetch:false})
  assert.notEqual(pairKeyOf(base),pairKeyOf({...base,hintArm:'treatment'}))
  assert.notEqual(pairKeyOf(base),pairKeyOf({...base,subtreePrefetch:true}))
  assert.equal(pairKeyOf(base),pairKeyOf({...base,mode:'AUTO'}))
})
