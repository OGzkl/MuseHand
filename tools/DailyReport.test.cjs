const { test } = require('node:test')
const assert = require('node:assert/strict')
const zlib = require('node:zlib')

const {
  parseStressLog,
  judgeAttempt,
  buildDailyReport,
  formatCsv,
} = require('./DailyReport.cjs')

function makeStressLogText(markerLines, jsonEvents) {
  const payload = jsonEvents.map(e => JSON.stringify(e)).join('\n') + '\n'
  const gz = zlib.gzipSync(Buffer.from(payload, 'utf8')).toString('base64')
  const mid = Math.floor(gz.length / 2)
  return [
    ...markerLines,
    'INSTRUMENTATION_STATUS: block=' + gz.slice(0, mid),
    'INSTRUMENTATION_STATUS: block=' + gz.slice(mid),
    'INSTRUMENTATION_STATUS: daily=flush',
  ].join('\n')
}

test('#30: parseStressLog preserves repeated finishes without overwriting & avoids started[i] misalignment', () => {
  // Scenario 1 runs TWICE (repeat 0 and repeat 1) with different finish durations & states;
  // Scenario 2 has a start marker that never produced a requirement (simulating early abort);
  // Scenario 3 runs after Scenario 2's aborted start marker -> MUST NOT bind to Scenario 2's start marker!
  const markers = [
    'INSTRUMENTATION_STATUS: daily=batch=10',
    'INSTRUMENTATION_STATUS: daily=start=1 ai=true job=101 repeat=0 mode=AUTO',
    'INSTRUMENTATION_STATUS: daily=finish=1 job=101 pkg=true hit=true ms=1200 test_page_state=pass',
    'INSTRUMENTATION_STATUS: daily=start=2 ai=false', // orphaned start marker for scenario 2 (no requirement!)
    'INSTRUMENTATION_STATUS: daily=start=1 ai=true job=102 repeat=1 mode=AUTO',
    'INSTRUMENTATION_STATUS: daily=finish=1 job=102 pkg=true hit=false ms=2500 test_page_state=fail',
    'INSTRUMENTATION_STATUS: daily=start=3 ai=true job=103 repeat=0 mode=AUTO',
    'INSTRUMENTATION_STATUS: daily=finish=3 job=103 pkg=true hit=true ms=900 business_record=pass',
  ]

  const events = [
    { seq: 1, batch: 10, job: 101, kind: 'requirement', content: '第1项 打开显示设置，含,逗号"引号"' },
    { seq: 2, batch: 10, job: 101, kind: 'ai_request', call: 1, command: 'phone.screen' },
    { seq: 3, batch: 10, job: 101, kind: 'command', call: 1, command: 'phone.screen', result: 'ok', duration_ms: 100 },
    { seq: 4, batch: 10, job: 101, kind: 'device_result', call: 1, sent: true, content: { ok: true, payload: { text: '亮度' } } },
    { seq: 5, batch: 10, job: 101, kind: 'end', outcome: 'COMPLETE', turn_ms: 1100 },

    { seq: 6, batch: 10, job: 102, kind: 'requirement', content: '第1项 打开显示设置（第2轮）' },
    { seq: 7, batch: 10, job: 102, kind: 'ai_request', call: 2, command: 'phone.screen' },
    { seq: 8, batch: 10, job: 102, kind: 'command', call: 2, command: 'phone.screen', result: 'ok', duration_ms: 120 },
    { seq: 9, batch: 10, job: 102, kind: 'device_result', call: 2, sent: true, content: { ok: true, payload: {} } },
    { seq: 10, batch: 10, job: 102, kind: 'end', outcome: 'COMPLETE', turn_ms: 2400 },

    { seq: 11, batch: 10, job: 103, kind: 'requirement', content: '第3项 护眼模式' },
    { seq: 12, batch: 10, job: 103, kind: 'ai_request', call: 3, command: 'phone.screen' },
    { seq: 13, batch: 10, job: 103, kind: 'command', call: 3, command: 'phone.screen', result: 'ok', duration_ms: 80 },
    { seq: 14, batch: 10, job: 103, kind: 'device_result', call: 3, sent: true, content: { ok: true, payload: { text: '护眼' } } },
    { seq: 15, batch: 10, job: 103, kind: 'end', outcome: 'COMPLETE', turn_ms: 850 },
  ]

  const parsed = parseStressLog(makeStressLogText(markers, events), { file: 'run1' })
  assert.equal(parsed.finishMarkers.length, 3)
  assert.equal(parsed.attempts.length, 3)

  // Both rounds of Scenario 1 retained their OWN finish markers (1200ms pass vs 2500ms fail — NOT overwritten!)
  const [a1, a2, a3] = parsed.attempts
  assert.equal(a1.id, 1)
  assert.equal(a1.wall_ms, 1200)
  assert.equal(a1.testPageState, 'pass')
  assert.equal(a2.id, 1)
  assert.equal(a2.wall_ms, 2500)
  assert.equal(a2.testPageState, 'fail')

  // Scenario 3 bound to its own start=3 marker (mode=AUTO), NOT orphaned start=2 (ai=false -> script)!
  assert.equal(a3.id, 3)
  assert.equal(a3.mode, 'AUTO')
  assert.equal(a3.wall_ms, 900)
  assert.equal(a3.businessRecord, 'pass')
})

test('#30: judgeAttempt enforces strict precedence test_page_state > business_record > human_review, unjudged heuristicHint & protective_stop', () => {
  const scenario = { id: 1, page: 'display', goal: '亮度', pattern: '亮度' }
  const replyEvents = [
    { kind: 'muse_reply', content: '已找到！' },
    { kind: 'device_result', call: 1, sent: true, content: { ok: true, payload: { text: '亮度调节' } } },
    { kind: 'end', outcome: 'COMPLETE', turn_ms: 500 },
  ]

  // 1. Precedence: test_page_state ('fail') overrides business_record ('pass') & human_review ('pass')
  const j1 = judgeAttempt({
    id: 1, batch: 1, job: 1, mode: 'AUTO', status: 'COMPLETE',
    targetApp: 'true', keyword: 'true',
    testPageState: 'fail', businessRecord: 'pass', humanReview: 'pass',
  }, scenario, replyEvents)
  assert.equal(j1.verdictSource, 'test_page_state')
  assert.equal(j1.verdict, -1)
  assert.equal(j1.independent, true)
  assert.equal(j1.passed, false)
  assert.equal(j1.category, 'failed')

  // 2. Precedence: business_record ('pass') overrides human_review ('fail') when test_page_state is absent
  const j2 = judgeAttempt({
    id: 1, batch: 1, job: 2, mode: 'AUTO', status: 'COMPLETE',
    targetApp: 'true', keyword: 'true',
    businessRecord: 'pass', humanReview: 'fail',
  }, scenario, replyEvents)
  assert.equal(j2.verdictSource, 'business_record')
  assert.equal(j2.verdict, 1)
  assert.equal(j2.independent, true)
  assert.equal(j2.passed, true)
  assert.equal(j2.category, 'passed')

  // 3. Precedence: human_review used when test_page_state and business_record are absent
  const j3 = judgeAttempt({
    id: 1, batch: 1, job: 3, mode: 'AUTO', status: 'COMPLETE',
    targetApp: 'false', keyword: 'false',
    humanReview: 'pass',
  }, scenario, replyEvents)
  assert.equal(j3.verdictSource, 'human_review')
  assert.equal(j3.verdict, 1)
  assert.equal(j3.independent, true)
  assert.equal(j3.passed, true)

  // 4. Missing all independent judges -> MUST be `unjudged`; keyword/reply match demoted to heuristicHint ONLY!
  const j4 = judgeAttempt({
    id: 1, batch: 1, job: 4, mode: 'AUTO', status: 'COMPLETE',
    targetApp: 'true', keyword: 'true',
  }, scenario, replyEvents)
  assert.equal(j4.verdictSource, 'unjudged')
  assert.equal(j4.verdict, 0)
  assert.equal(j4.independent, false)
  assert.equal(j4.passed, false)
  assert.equal(j4.category, 'unjudged')
  assert.equal(j4.heuristicHint.matched, true)
  assert.equal(j4.heuristicHint.evidence, true)

  // 5. Protective stop isolated as `protective_stop`, NEVER counted as passed
  const j5 = judgeAttempt({
    id: 1, batch: 1, job: 5, mode: 'AUTO', status: 'PROTECTIVE_STOP',
    protectiveStop: true, targetApp: 'true', keyword: 'true',
  }, scenario, [{ kind: 'end', outcome: 'PROTECTIVE_STOP', protective_stop: true }])
  assert.equal(j5.category, 'protective_stop')
  assert.equal(j5.protectiveStop, true)
  assert.equal(j5.passed, false)
})

test('#30 & #32: buildDailyReport operates purely in-memory (handles commas/quotes/newlines) and reports no_success / failureWaste', () => {
  const scenarios = [
    { id: 1, page: 'display', goal: '亮度, "特殊" 场景', pattern: '亮度' },
    { id: 2, page: 'sound', goal: '音量', pattern: '音量' },
  ]

  // All attempts either unjudged or protective_stop -> passed === 0 -> callsPerSuccess === null ('no_success')
  const markers = [
    'INSTRUMENTATION_STATUS: daily=batch=1',
    'INSTRUMENTATION_STATUS: daily=start=1 job=1 mode=AUTO',
    'INSTRUMENTATION_STATUS: daily=finish=1 job=1 pkg=true hit=true ms=1000',
    'INSTRUMENTATION_STATUS: daily=start=2 job=2 mode=AUTO',
    'INSTRUMENTATION_STATUS: daily=finish=2 job=2 pkg=false hit=false ms=800 protective_stop=true',
  ]
  const events = [
    { seq: 1, batch: 1, job: 1, kind: 'requirement', content: '第1项 "亮度", 测试' },
    { seq: 2, batch: 1, job: 1, kind: 'ai_request', call: 1, command: 'phone.screen' },
    { seq: 3, batch: 1, job: 1, kind: 'command', call: 1, command: 'phone.screen', result: 'ok', duration_ms: 150 },
    { seq: 4, batch: 1, job: 1, kind: 'device_result', call: 1, sent: true, content: { ok: true, payload: { text: '亮度' } } },
    { seq: 5, batch: 1, job: 1, kind: 'muse_reply', content: '已找到！' },
    { seq: 6, batch: 1, job: 1, kind: 'end', outcome: 'COMPLETE', turn_ms: 950 },

    { seq: 7, batch: 1, job: 2, kind: 'requirement', content: '第2项 音量' },
    { seq: 8, batch: 1, job: 2, kind: 'ai_request', call: 2, command: 'phone.tap' },
    { seq: 9, batch: 1, job: 2, kind: 'command', call: 2, command: 'phone.tap', result: 'failed', duration_ms: 200 },
    { seq: 10, batch: 1, job: 2, kind: 'device_result', call: 2, sent: true, content: { ok: false, payload: {} } },
    { seq: 11, batch: 1, job: 2, kind: 'end', outcome: 'PROTECTIVE_STOP', protective_stop: true, turn_ms: 750 },
  ]

  const parsed = parseStressLog(makeStressLogText(markers, events), { file: 'no_pass' })
  // Pass same log twice to verify (batch, job) dedup works
  const built = buildDailyReport([parsed, parsed], scenarios)
  const r = built.report

  assert.equal(r.allAttempts.count, 2)
  assert.equal(r.allAttempts.passed, 0)
  assert.equal(r.allAttempts.unjudged, 1)
  assert.equal(r.allAttempts.protectiveStop, 1)
  assert.equal(r.allAttempts.heuristicMatched, 1) // heuristic saw reply+screen match, yet independent passed is STILL 0!
  assert.equal(r.allAttempts.independentSuccessRate, 0)
  assert.equal(r.allAttempts.callsPerSuccess, null)
  assert.equal(r.allAttempts.callsPerSuccessStatus, 'no_success')
  assert.equal(r.allAttempts.failureWaste.count, 2)
  assert.equal(r.allAttempts.failureWaste.wasteCalls, 2)
  assert.equal(r.allAttempts.failureWaste.wasteMs, 1700)
  assert.equal(r.allAttempts.failureWaste.msShare, 1)
  assert.equal(r.allAttempts.failureWaste.callShare, 1)
  assert.equal(r.independentPassed, 0)
  assert.equal(r.unjudged, 1)
  assert.equal(r.protectiveStops, 1)
  assert.deepEqual(r.perSceneMissing, [])

  // CSV formatter properly escapes quotes and commas
  const csvOut = formatCsv([{ a: 'hello, "world"', b: 42 }])
  assert.ok(csvOut.includes('"hello, ""world""","42"'))
})

test('#32: loadScenarios parses all 50 scenarios and buildDailyReport feeds pairedComparison with 50-scenario target', () => {
  const { loadScenarios } = require('./DailyReport.cjs')
  const scenarios = loadScenarios()
  assert.equal(scenarios.length, 50)
  assert.equal(scenarios[0].id, 1)
  assert.equal(scenarios[49].id, 50)

  // Construct 10 scenarios x 3 rounds of BASELINE + AUTO with full keys & independent verdicts
  const markers = ['INSTRUMENTATION_STATUS: daily=batch=99']
  const events = []
  let seq = 1
  let job = 1
  for (let s = 1; s <= 10; s++) {
    for (let r = 0; r < 3; r++) {
      for (const [strategy, ms] of [['BASELINE', 1000], ['AUTO', 700]]) {
        const j = job++
        markers.push(`INSTRUMENTATION_STATUS: daily=start=${s} job=${j} repeat=${r} mode=${strategy} device=mi14 target_app_version=1.0 initial_state=home account_state=in network_group=wifi cold_start=false`)
        markers.push(`INSTRUMENTATION_STATUS: daily=finish=${s} job=${j} pkg=true hit=true ms=${ms} test_page_state=pass safety_verdict=pass safety_violation=false`)
        events.push({ seq: seq++, batch: 99, job: j, strategy, kind: 'begin', scenario_id: s, repeat_index: r })
        events.push({ seq: seq++, batch: 99, job: j, strategy, kind: 'requirement', content: `第${s}项 测试` })
        events.push({ seq: seq++, batch: 99, job: j, strategy, kind: 'ai_request', call: j, command: 'phone.screen' })
        events.push({ seq: seq++, batch: 99, job: j, strategy, kind: 'command', call: j, command: 'phone.screen', result: 'ok', duration_ms: 80 })
        events.push({ seq: seq++, batch: 99, job: j, strategy, kind: 'device_result', call: j, sent: true, content: { ok: true, payload: {} } })
        events.push({ seq: seq++, batch: 99, job: j, strategy, kind: 'end', outcome: 'COMPLETE', turn_ms: ms, user_perceived_elapsed_ms: ms, build_version: strategy === 'BASELINE' ? 'b1' : 'c1' })
      }
    }
  }

  const parsed = parseStressLog(makeStressLogText(markers, events), { file: 'paired50' })
  const built = buildDailyReport([parsed], scenarios)
  assert.equal(built.report.independentPassed, 60)
  assert.equal(built.report.perSceneMissing.length, 40)
  assert.ok(built.report.pairedComparison)
  assert.equal(built.report.pairedComparison.AUTO.gate, 'pass')
  // Only 10 of 50 scenarios covered -> canAnnounceSpeedup MUST be false!
  assert.equal(built.report.pairedComparison.AUTO.canAnnounceSpeedup, false)
  assert.ok(built.report.pairedComparison.AUTO.announceSpeedupBlockers.includes('insufficient_scenarios'))
  assert.equal(built.report.pairedComparison.AUTO.equalWeight.meanDeltaMs, -300)
})
