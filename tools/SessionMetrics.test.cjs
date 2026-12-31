const { test } = require('node:test')
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')

const batchReview = require('./BatchReview.cjs')
const { review: predReview, paired } = require('./PredictionReview.cjs')
const { analyze, stats } = require('./SessionMetrics.cjs')

test('ad, editor and content strata never cross pair boundaries', () => {
  const a = makeFullPairRow()
  for (const delta of [{ adPresent: true }, { editorKind: 'rich' }, { contentUnits: 425 }])
    assert.notEqual(require('./PredictionReview.cjs').pairKeyOf(a), require('./PredictionReview.cjs').pairKeyOf({...a,...delta}))
})

function makeFullPairRow(overrides = {}) {
  return {
    exportKey: overrides.exportKey ?? 'exp/1',
    scenarioId: 'scene-01',
    task: 'scene-01',
    device: 'pixel-9',
    targetAppVersion: '2.4.0',
    buildVersion: overrides.mode === 'BASELINE' ? '1.0.0' : '1.1.0',
    initialState: 'home',
    coldStart: false,
    accountState: 'signed_in',
    networkGroup: 'wifi_5g',
    repeatIndex: 0,
    mode: 'BASELINE',
    ended: true,
    total: 100,
    userPerceivedElapsedMs: overrides.total ?? 100,
    ms: 30,
    calls: new Set([1]),
    results: new Set([1]),
    verdict: 1,
    verdictSource: 'test_page_state',
    safetyVerdict: 'pass',
    safetyViolation: false,
    ...overrides,
  }
}

test('#08 & #29: structural 6-category attribution (direct/delayed/equivalent/partial/different/unknown/none)', () => {
  function sample(actions, {
    delay = 0,
    targetName = 'phone.run',
    targetExtra = {},
    hintExtra = {},
    includePkg = true,
    outcome = 'ok',
    verdict = 1,
  } = {}) {
    const pkgFields = includePkg ? { pkg_digest: 'pkg_shop' } : {}
    const hintDetail = { hint_id: 'h-1', hint_param_digest: 'token', ...pkgFields, ...hintExtra }
    const targetDetail = {
      plan_param_digest: 'token',
      ...pkgFields,
      ...Object.fromEntries(actions.map((a, i) => ['plan_action_' + i, a])),
      ...targetExtra,
    }
    return {
      sequence: [
        { call: 1, name: 'phone.screen', at: 10 },
        ...(delay ? [{ call: 2, name: 'phone.screen', at: 15 }] : []),
        { call: 3, name: targetName, at: 20 + delay },
      ],
      batchCandidates: new Map([[1, 'search_fill']]),
      recommendations: new Map([[1, new Set(['run'])]]),
      returns: new Map([[1, 12], [3, 40 + delay]]),
      outcomes: new Map([[3, outcome]]),
      details: new Map([[1, hintDetail], [3, targetDetail]]),
      verdict, verdictSource: 'test_page_state',
    }
  }

  const marker = sample(['Fill', 'Enter', 'See'], {
    targetExtra: { requested_action_3: 'see', plan_mode: 'STATIC', static_fast: '1' },
  })
  const markerMetrics = batchReview([marker], v => v.length)
  assert.equal(markerMetrics.structuralMatches.direct, 1)
  assert.equal(markerMetrics.modes.STATIC.fastSteps, 1)

  const full = ['Fill', 'Enter', 'See']
  const res = batchReview([
    sample(full),                                                     // direct
    sample(full, { delay: 100 }),                                     // delayed
    sample([], { targetName: 'phone.type', targetExtra: { enter: 'true' } }), // partial (no See evidence)
    sample(['Fill', 'Wait', 'Enter', 'See']),                         // equivalent (fill,wait,enter,see)
    sample(['Fill']),                                                 // partial
    sample(['Tap']),                                                  // different (MUST NOT count executedOk/goalPassed)
    sample(full, { includePkg: false }),                              // unknown (missing_package -> MUST NOT count executedOk/goalPassed)
    sample(full, { delay: 20000 }),                                   // none (outside 15s window)
  ], a => a.length)

  assert.deepEqual(res.structuralMatches, {
    direct: 1,
    delayed: 1,
    equivalent: 1,
    partial: 2,
    different: 1,
    unknown: 1,
    none: 1,
    truncated: 0,
  })
  // #08 & #29 rule: `different` and `unknown` MUST NOT count toward executedOk or goalPassed
  // Only a fully matched sequence can count towards verified execution.
  assert.equal(res.attribution.emitted, 8)
  assert.equal(res.attribution.executedOk, 3)
  assert.equal(res.attribution.goalPassed, 3)
  assert.equal(res.attribution.disclaimer, 'behavior_match_not_server_adoption')
  assert.equal(res.attribution.behaviorMatchRate, 3 / 8)
  assert.equal(res.tools.run.adoptionRate, undefined)
  assert.equal(res.unknownReasons.missing_package, 1)
})

test('SessionMetrics CLI: time union, unified attribution, full metadata passthrough and fileIncomplete preservation', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'muse-metrics-'))
  const file = path.join(dir, 'synthetic.jsonl')
  t.after(() => { fs.unlinkSync(file); fs.rmdirSync(dir) })

  const events = [
    {
      kind: 'start', device: 'pixel-9', target_app_version: '3.0.1', build_version: '1.2.0',
      initial_state: 'home', cold_start: true, account_state: 'signed_in', network_group: 'wifi',
    },
    {
      kind: 'begin', flow_id: 2, relation: 'retry', commands_v2_bytes: 15500, guide_bytes: 2800,
      scenario_id: 'S01', repeat_index: 0, hint_arm: 'treatment', subtree_prefetch: false, deadline_ms: 10000,
    },
    { kind: 'wait_gap', duration_ms: 5200, phase: 'first_command' },
    { kind: 'lifecycle', state: 'connected', reconnect_ms: 123, job: 0 },
    { kind: 'requirement', at_ms: 0, since_reconnect_ms: 4000, content: 'search item' },
    { kind: 'phase', phase: 'ack', turn_ms: 40 },
    { kind: 'phase', phase: 'subscription_extended', turn_ms: 320 },
    { kind: 'phase', phase: 'hold_pending_evidence', turn_ms: 320 },
    { kind: 'phase', phase: 'draft_editable', turn_ms: 325 },
    { kind: 'phase', phase: 'subscription_resumed', turn_ms: 500 },
    { kind: 'phase', phase: 'subscription_closed', turn_ms: 960 },
    { kind: 'interaction', widget: true },
    { kind: 'option_draft' },
    { kind: 'collection_progress', unique: 23, target: 50, uncertain: true },
    { kind: 'ai_request', call: 1, command: 'phone.screen', at_ms: 100 },
    {
      kind: 'command', call: 1, command: 'phone.screen', at_ms: 100, duration_ms: 200, result: 'ok',
      pkg_digest: 'pkg_a',
      optimization: { plan_hint: 'true', hint_kind: 'search_fill', hint_id: 'h1', run_eligible: 'true', collection_eligible: 'true', local_prepared: 'true' },
    },
    {
      kind: 'device_result', call: 1, sent: true, plan_hint_sent: true, search_hint_sent: true, collection_hint_sent: true,
      pkg_digest: 'pkg_a', hint_id: 'h1', run_hint_param_digest: 'token', at_ms: 301,
    },
    { kind: 'ai_request', call: 2, command: 'phone.run', at_ms: 500 },
    {
      kind: 'command', call: 2, command: 'phone.run', at_ms: 500, duration_ms: 100, result: 'ok',
      pkg_digest: 'pkg_a', step_ms: [95],
      optimization: {
        local_flow: 'plan', local_stage: 'submitted', local_total_ms: '100', local_window_changed: 'true',
        fill_verified: 'true', fill_readback_ms: '88', write_read_ms: '350', write_match: 'partial', pending_write_id: 'secret',
        plan_param_digest: 'token', plan_action_0: 'Fill', plan_action_1: 'Enter', plan_action_2: 'See',
        step_1_kind: 'Tap', step_1_result: 'ok',
        gesture_attempts: '3', gesture_1_result: 'delivered', gesture_2_result: 'rejected', delivered_swipes: '8',
      },
    },
    { kind: 'device_result', call: 2, sent: true, at_ms: 600 },
    { kind: 'command', call: 3, command: 'phone.swipe', optimization: { explicit_swipe: 'true', gesture_attempts: '1', gesture_1_result: 'delivered', delivered_swipes: '9' }, at_ms: 550, duration_ms: 100 },
    { kind: 'command', call: 4, command: 'phone.swipe', at_ms: 700, duration_ms: 400 },
    {
      kind: 'end', turn_ms: 1000, at_ms: 1000, verdict: 1, verdict_source: 'test_page_state',
      safety_verdict: 'pass', safety_violation: false, protective_stop: false,
      user_perceived_elapsed_ms: 1050, outcome: 'PARTIAL',
    },
    { kind: 'lifecycle', state: 'retrying', job: 0, retry_category: 'transport' },
  ]
  fs.writeFileSync(file, events.map((e, i) => JSON.stringify({ seq: i, batch: 1, job: 2, strategy: 'AUTO', ...e })).join('\n'))

  const [report, again] = JSON.parse(execFileSync(process.execPath, [path.join(__dirname, 'SessionMetrics.cjs'), file, file]))
  const x = report.byMode.AUTO
  assert.equal(x.continuity.extensions, 1)
  assert.equal(x.continuity.resumptions, 1)
  assert.equal(x.continuity.closeToEndMs.p95, 40)
  assert.equal(x.continuity.betweenResultsAndCallsMs.p50, 199)
  assert.equal(report.longWaitMs.first_command.p50, 5200)
  assert.equal(report.flows, 1)
  assert.equal(report.relations.retry, 1)
  assert.equal(report.reconnectMs.p50, 123)
  assert.equal(x.navigation.firstSelectionRate, null)
  assert.equal(x.ms.busy.p50, 650)
  assert.equal(x.ms.inter.p50, 250)
  assert.equal(x.ms.afterAction.p50, 0)
  assert.equal(x.recovery.planSteps.Tap.ms.p50, 95)
  assert.equal(x.recovery.planSteps.Tap.ok, 1)
  assert.equal(x.continuousSearch.hintsSent, 1)
  assert.equal(x.continuousSearch.nextLocal, 1)
  assert.equal(x.continuousSearch.acrossWindows, 1)
  assert.equal(x.continuousSearch.submitted, 1)
  assert.equal(x.continuousSearch.ms.p50, 100)
  assert.equal(x.startup.ackMs.p50, 40)
  assert.equal(x.startup.ackToFirstMs.p50, 60)
  assert.equal(x.startup.firstWithin30sOfReconnectMs.p50, 100)
  assert.equal(x.runAfterHint, 1)
  assert.equal(x.registrationBytes.schema.p50, 15500)
  assert.equal(x.tools.run.calls, 1)
  assert.equal(x.tools.run.enqueued, 1)
  assert.equal(x.tools.run.direct, 1)
  assert.equal(x.tools.run.executedOk, 1)
  assert.equal(x.tools.run.goalPassed, 1)
  assert.equal(x.tools.run.behaviorMatchRate, 1)
  assert.equal(x.tools.run.disclaimer, 'behavior_match_not_server_adoption')
  assert.equal(x.tools.run.adoptionRate, undefined)
  assert.equal(x.tools.list.behaviorMatchRate, 0)
  assert.equal(x.tools.list.sent, 1)
  assert.equal(x.recommendationFunnel.byTool.run.eligible, 1)
  assert.equal(x.recommendationFunnel.byTool.run.enqueued, 1)
  assert.equal(x.recommendationFunnel.byTool.run.stageMatched, 1)
  assert.equal(x.recommendationFunnel.byTool.run.executedVerified, 1)
  assert.equal(x.recommendationFunnel.byTool.run.goalSucceeded, 1)
  assert.equal(x.recommendationExperiment.treatment.sessions, 1)
  assert.equal(x.firstFill.ok, 1)
  assert.equal(x.firstFill.fillReadbackMs.p50, 88)
  assert.equal(x.batchExecution.stages.search_fill.nextRunOk, 1)
  assert.equal(x.batchExecution.runRequests, 1)
  assert.equal(x.batchExecution.review.plans.length, 1)
  assert.equal(x.batchExecution.localOutsideRun, 0)
  assert.equal(x.batchExecution.successfulRuns, 1)
  assert.equal(x.swipeKinds.requested, 1)
  assert.equal(x.swipeKinds.unknown, 1)
  assert.equal(x.timingEvidence.editableToCloseMs.p50, 635)
  assert.equal(x.timingEvidence.holds.hold_pending_evidence, 1)
  assert.equal(x.operationEvidence.write_read_ms.p50, 350)
  assert.deepEqual(x.operationEvidence.write_match, { partial: 1 })
  assert.deepEqual(x.operationEvidence.pending_write_id, { observed: 1 })
  assert.equal(x.swipes, 2)
  assert.deepEqual(x.gestures['phone.run'], { attempts: 3, delivered: 1, rejected: 1, unknown: 1 })
  assert.deepEqual(x.gestures['phone.swipe'], { attempts: 1, delivered: 1, rejected: 0, unknown: 0 })
  assert.equal(x.interaction.widgets, 1)
  assert.equal(x.interaction.optionDrafts, 1)
  assert.equal(x.collection.uniqueCards.p50, 23)
  assert.equal(x.collection.belowTarget, 1)
  assert.equal(x.collection.uncertain, 1)
  assert.equal(x.missingOrUnsent, 0)
  assert.equal(report.retries.transport, 1)
  assert.equal(again.byMode.AUTO.changeFromFirst.medianMs.busy, 0)
  assert.equal(again.byMode.AUTO.changeFromFirst.gradedPassRate, 0)

  // Verify analyze() pushes complete metadata into `all`
  const all = []
  await analyze(file, all)
  assert.equal(all.length, 1)
  const rec = all[0]
  assert.equal(rec.scenarioId, 'S01')
  assert.equal(rec.device, 'pixel-9')
  assert.equal(rec.targetAppVersion, '3.0.1')
  assert.equal(rec.buildVersion, '1.2.0')
  assert.equal(rec.initialState, 'home')
  assert.equal(rec.coldStart, true)
  assert.equal(rec.accountState, 'signed_in')
  assert.equal(rec.networkGroup, 'wifi')
  assert.equal(rec.repeatIndex, 0)
  assert.equal(rec.subtreePrefetch, false)
  assert.equal(rec.verdictSource, 'test_page_state')
  assert.equal(rec.safetyVerdict, 'pass')
  assert.equal(rec.safetyViolation, false)
  assert.equal(rec.protectiveStop, false)
  assert.equal(rec.userPerceivedElapsedMs, 1050)
  assert.equal(rec.deadlineMs, 10000)
  assert.equal(rec.fileIncomplete, false)
  assert.equal(rec.firstFill.ok, 1)
})

test('#30: file-level lost/omitted MUST NOT silently drop jobs from `all`; marks fileIncomplete & excludedIncomplete', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'muse-lost-'))
  const file = path.join(dir, 'lost.jsonl')
  t.after(() => { fs.unlinkSync(file); fs.rmdirSync(dir) })

  const events = [
    { kind: 'start', device: 'pixel-9', target_app_version: '1.0', initial_state: 'home', account_state: 'in', network_group: 'wifi' },
    { kind: 'begin', scenario_id: 'S1', repeat_index: 0 },
    { kind: 'requirement', at_ms: 0, content: 'S1' },
    { kind: 'end', at_ms: 500, turn_ms: 500, user_perceived_ms: 510, verdict: 1, verdict_source: 'test_page_state', safety_verdict: 'pass', safety_violation: false },
    { kind: 'stop', job: 0, lost: 3 },
  ]
  fs.writeFileSync(file, events.map((e, i) => JSON.stringify({ seq: i, batch: 1, job: 1, strategy: 'AUTO', ...e })).join('\n'))

  const all = []
  const summary = await analyze(file, all)
  assert.equal(summary.lost, 3)
  assert.equal(summary.fileIncomplete, true)
  assert.equal(all.length, 1)
  assert.equal(all[0].fileIncomplete, true)
  assert.equal(all[0].userPerceivedElapsedMs, undefined)

  const comp = paired([
    makeFullPairRow({ exportKey: 'b/1', scenarioId: 'S1', mode: 'BASELINE', repeatIndex: 0 }),
    ...all,
  ], stats).AUTO
  assert.equal(comp.excludedIncomplete, 1)
  assert.equal(comp.fileIncompleteCount, 1)
  assert.equal(comp.gate, 'incomplete_evidence')
})

test('separate prediction from outcome and pair only identical completed tasks with full keys', () => {
  const result = predReview([{
    predEvents: [
      { kind: 'command', optimization: { next_prediction_id: 'a', next_command: 'phone.tap' } },
      {
        kind: 'command', command: 'phone.tap', result: 'failed',
        optimization: { prediction_id: 'a', prediction_result: 'prediction_hit', next_prediction_id: 'b', next_command: 'phone.screen', ocr_source: 'pixels' },
      },
    ],
  }])
  assert.equal(result.failureOnHit, 1)
  assert.equal(result.unmatched, 1)
  assert.equal(result.ocr.pixels, 1)

  const base = makeFullPairRow({ exportKey: 'b/1', mode: 'BASELINE', total: 30, ms: 10, buildVersion: '1.0.0' })
  const cand = makeFullPairRow({ exportKey: 'c/1', mode: 'AUTO', total: 20, ms: 10, buildVersion: '1.1.0' })
  const other = makeFullPairRow({ exportKey: 'c/2', scenarioId: 'other', task: 'other', mode: 'AUTO', total: 10 })
  const comparison = paired([base, cand, other], x => x)
  assert.deepEqual(comparison.AUTO.totalDeltaMs, [-10])
  assert.deepEqual(comparison.AUTO.builds, { baseline: ['1.0.0'], candidate: ['1.1.0'] })
  assert.deepEqual(comparison.SHADOW.totalDeltaMs, [])

  const masked = makeFullPairRow({ exportKey: 'm/1', scenarioId: undefined, task: '[private]', mode: 'BASELINE' })
  assert.deepEqual(paired([masked, { ...masked, exportKey: 'm/2', mode: 'AUTO' }], x => x).AUTO.totalDeltaMs, [])
})

test('paired guard rejects regressions and flags long tail even with flat median', () => {
  const baseline = Array.from({ length: 20 }, (_, i) => makeFullPairRow({
    exportKey: `b/${i}`, scenarioId: `S${i % 4}`, repeatIndex: Math.floor(i / 4), mode: 'BASELINE', total: 100,
  }))
  const after = baseline.map((x, i) => ({
    ...x, exportKey: `c/${i}`, mode: 'AUTO', buildVersion: '1.1.0',
  }))
  const check = () => paired([...baseline, ...after], stats).AUTO
  assert.equal(check().gate, 'pass')
  // Flat median & 0 speedup cannot announce speedup
  assert.equal(check().canAnnounceSpeedup, false)

  // Long tail regression (2/20 pairs +100ms) -> review_latency
  after[0].userPerceivedElapsedMs = after[1].userPerceivedElapsedMs = 200
  assert.equal(check().gate, 'review_latency')

  // Business verdict regression -> regression
  after[0].verdict = -1
  assert.equal(check().gate, 'regression')

  // Incomplete sample (disabled) -> incomplete_evidence (never passes)
  after[0].disabled = true
  assert.equal(check().gate, 'incomplete_evidence')
})
