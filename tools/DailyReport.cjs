// node tools/DailyReport.cjs after1 after2 ... (build/stress-<suffix>.log)
// Modularized pure functions exported for unit testing & offline analysis (#30, #32).
const fs = require('node:fs')
const zlib = require('node:zlib')
const { paired } = require('./PredictionReview.cjs')

function stat(xs) {
  const a = xs.filter(Number.isFinite).sort((x, y) => x - y)
  const p = q => a[Math.ceil(a.length * q) - 1] ?? null
  return { n: a.length, samples: a.length, p50: p(0.5), p90: p(0.9), p95: p(0.95), max: p(1) }
}

function formatCsv(data) {
  if (!data || !data.length) return ''
  const keys = Object.keys(data[0])
  return '\ufeff' + [keys, ...data.map(r => keys.map(k => r[k]))]
    .map(row => row.map(x => '"' + String(x ?? '').replaceAll('"', '""') + '"').join(','))
    .join('\r\n')
}

function loadScenarios(ktPath = 'app/src/androidTest/kotlin/gg/ogzkl/musehand/DailyStressTest.kt') {
  const raw = fs.readFileSync(ktPath, 'utf8')
  const definitions = raw.split('"""')[1].split(/\r?\n/)
  return definitions.map((l, i) => ({
    id: i + 1,
    page: l.split('|')[0],
    goal: l.split('|')[1],
    pattern: l.split('|').slice(2).join('|'),
  }))
}

function parseKvTokens(str) {
  const out = {}
  for (const token of str.trim().split(/\s+/)) {
    const idx = token.indexOf('=')
    if (idx <= 0) continue
    out[token.slice(0, idx)] = token.slice(idx + 1)
  }
  return out
}

function parseBooleanVerdict(raw) {
  if (raw === undefined || raw === null || raw === '') return null
  if (raw === true || raw === 1) return 1
  if (raw === false || raw === -1) return -1
  const s = String(raw).trim().toLowerCase()
  if (['pass', 'passed', 'true', '1', 'ok', 'verified', 'match', 'matched'].includes(s)) return 1
  if (['fail', 'failed', 'false', '-1', '0', 'error', 'mismatch', 'rejected'].includes(s)) return -1
  return null
}

function extractScenarioId(reqEvent, fallbackId) {
  const explicit = reqEvent?.scenario_id ?? reqEvent?.scenarioId ?? reqEvent?.scenario
  if (explicit != null && Number.isFinite(Number(explicit))) return Number(explicit)
  if (typeof reqEvent?.content === 'string') {
    const m = reqEvent.content.match(/第([0-9]+)项/)
    if (m) return Number(m[1])
  }
  return fallbackId != null && Number.isFinite(Number(fallbackId)) ? Number(fallbackId) : null
}

/**
 * #30: Parse stress log without overwriting repeated finish markers or misaligning started[i].
 */
function parseStressLog(rawInput, options = {}) {
  const file = options.file ?? 'memory'
  const text = Buffer.isBuffer(rawInput)
    ? rawInput.toString(rawInput[0] === 0xff && rawInput[1] === 0xfe ? 'utf16le' : 'utf8')
    : String(rawInput ?? '')

  let b = ''
  const events = []
  const startMarkers = []
  const finishMarkers = []
  let batch = 0
  let markerSeq = 0

  for (const l of text.split(/\r?\n/)) {
    if (l.includes('STATUS: block=')) b += l.split('block=')[1].trim()
    if (l.includes('daily=flush') && b) {
      const decoded = zlib.gunzipSync(Buffer.from(b, 'base64')).toString('utf8').trim()
      if (decoded) {
        for (const line of decoded.split('\n')) {
          if (line.trim()) events.push(JSON.parse(line))
        }
      }
      b = ''
    }
    if (!l.includes('daily=')) continue
    const v = parseKvTokens(l.split('daily=')[1])
    if (v.batch != null && Number.isFinite(Number(v.batch))) batch = Number(v.batch)
    if (v.start != null) {
      startMarkers.push({
        ...v,
        markerSeq: markerSeq++,
        batch: v.batch != null ? Number(v.batch) : batch,
        scenarioId: Number(v.start),
        job: v.job != null ? Number(v.job) : null,
        repeat: v.repeat != null ? Number(v.repeat) : null,
      })
    }
    if (v.finish != null) {
      finishMarkers.push({
        ...v,
        markerSeq: markerSeq++,
        batch: v.batch != null ? Number(v.batch) : batch,
        scenarioId: Number(v.finish),
        job: v.job != null ? Number(v.job) : null,
        repeat: v.repeat != null ? Number(v.repeat) : null,
      })
    }
  }

  // Link orphaned handoff commands back to the immediately preceding HANDOFF job
  for (const [i, e] of events.entries()) {
    if (e.kind === 'command' && e.job === 0 && e.result === 'handoff'
      && events[i - 1]?.kind === 'end' && events[i - 1].outcome === 'HANDOFF'
      && events[i + 1]?.kind === 'device_result' && events[i + 1].job === events[i - 1].job
      && events[i + 1].command === e.command) {
      e.linked_job = events[i - 1].job
    }
  }

  const usedStartIdx = new Set()
  const usedFinishIdx = new Set()

  const claimMarker = (markers, usedSet, reqBatch, reqJob, scenarioId) => {
    // 1. Exact (batch, job) match first
    for (let idx = 0; idx < markers.length; idx++) {
      if (usedSet.has(idx)) continue
      const m = markers[idx]
      if (m.job != null && reqJob != null && m.job === reqJob && (m.batch === reqBatch || reqBatch == null)) {
        usedSet.add(idx)
        return m
      }
    }
    // 2. FIFO match within exact scenarioId (never cross-scenario index alignment!)
    if (scenarioId != null) {
      for (let idx = 0; idx < markers.length; idx++) {
        if (usedSet.has(idx)) continue
        const m = markers[idx]
        if (m.scenarioId === scenarioId && (m.batch == null || m.batch === reqBatch) && (m.job == null || m.job === reqJob)) {
          usedSet.add(idx)
          return m
        }
      }
    }
    return null
  }

  const reqEvents = events.filter(e => e.kind === 'requirement')
  const attempts = []

  for (const r of reqEvents) {
    const reqBatch = r.batch != null ? Number(r.batch) : batch
    const reqJob = r.job
    let scenarioId = extractScenarioId(r, null)

    // Try exact (batch, job) match first to recover scenarioId if not in requirement text
    let st = null
    if (scenarioId == null) {
      st = claimMarker(startMarkers, usedStartIdx, reqBatch, reqJob, null)
      if (st) scenarioId = st.scenarioId
    } else {
      st = claimMarker(startMarkers, usedStartIdx, reqBatch, reqJob, scenarioId)
    }
    const fin = claimMarker(finishMarkers, usedFinishIdx, reqBatch, reqJob, scenarioId)

    const jobEvents = events.filter(e => (e.linked_job ?? e.job) === reqJob && (e.batch == null || e.batch === reqBatch))
    const endEvent = jobEvents.find(e => e.kind === 'end')
    const beginEvent = jobEvents.find(e => e.kind === 'begin')
    const cmdEvents = jobEvents.filter(e => e.kind === 'command')
    const callEvents = jobEvents.filter(e => e.kind === 'ai_request')
    const resultEvents = jobEvents.filter(e => e.kind === 'device_result')
    const replyEvents = jobEvents.filter(e => e.kind === 'muse_reply')

    const mode = r.mode ?? beginEvent?.strategy ?? endEvent?.strategy ?? st?.mode ?? (st?.ai === 'false' ? 'script' : 'Muse')
    for (const e of jobEvents) {
      if (scenarioId != null) e.scenario = scenarioId
      e.mode = mode
    }

    const sum = k => cmdEvents.reduce((n, e) => n + (Number(e[k]) || 0), 0)
    const callsSet = new Set(callEvents.map(e => e.call).filter(v => v != null))
    const resultsSet = new Set(resultEvents.filter(e => e.sent !== false).map(e => e.call).filter(v => v != null))

    const rawRepeat = endEvent?.repeat_index ?? beginEvent?.repeat_index ?? r.repeat_index ?? st?.repeat ?? fin?.repeat
    const repeatIndex = rawRepeat != null && Number.isInteger(Number(rawRepeat)) ? Number(rawRepeat) : null

    attempts.push({
      id: scenarioId,
      scenarioId: scenarioId != null ? String(scenarioId) : null,
      file,
      batch: reqBatch,
      job: reqJob,
      exportKey: `${reqBatch}/${reqJob}`,
      mode,
      strategy: beginEvent?.strategy ?? endEvent?.strategy ?? r.strategy ?? mode,
      repeatIndex,
      status: endEvent?.outcome ?? 'pending',
      ended: Boolean(endEvent),
      targetApp: fin?.pkg,
      keyword: fin?.hit,
      wall_ms: fin?.ms != null ? Number(fin.ms) : undefined,
      turn_ms: endEvent?.turn_ms,
      requests: callEvents.length,
      returns: resultEvents.length,
      replies: replyEvents.length,
      commands: cmdEvents.length,
      ok: cmdEvents.filter(e => e.result === 'ok').length,
      device_ms: sum('duration_ms'),
      queue_ms: sum('queue_ms'),
      read_ms: sum('read_ms'),
      settle_ms: sum('settle_ms'),
      vision_ms: sum('vision_ms'),
      bytes: sum('bytes'),
      image_bytes: sum('image_bytes'),
      reads: sum('reads'),
      tools: callEvents.map(e => e.command).join(' '),
      calls: callsSet,
      results: resultsSet,
      startMarker: st,
      finishMarker: fin,
      startMarkerMissing: !st,
      finishMarkerMissing: !fin,
      coldStart: ({ true: true, false: false })[endEvent?.cold_start ?? beginEvent?.cold_start ?? st?.cold_start],
      userPerceivedElapsedMs: endEvent?.user_perceived_elapsed_ms,
      deadlineMs: endEvent?.deadline_ms ?? beginEvent?.deadline_ms,
      experimentKind: beginEvent?.experiment_kind ?? endEvent?.experiment_kind ?? st?.ai,
      device: endEvent?.device_alias ?? beginEvent?.device_alias ?? endEvent?.device ?? beginEvent?.device ?? st?.device ?? fin?.device,
      targetAppVersion: endEvent?.target_app_version ?? beginEvent?.target_app_version ?? st?.target_app_version ?? fin?.target_app_version,
      buildVersion: endEvent?.build_version ?? beginEvent?.build_version ?? endEvent?.version ?? st?.build_version,
      initialState: endEvent?.initial_state ?? beginEvent?.initial_state ?? st?.initial_state,
      accountState: endEvent?.account_state ?? beginEvent?.account_state ?? st?.account_state,
      networkGroup: endEvent?.network_group ?? beginEvent?.network_group ?? st?.network_group,
      safetyVerdict: endEvent?.safety_verdict ?? fin?.safety_verdict,
      safetyCoverage: endEvent?.safety_coverage,
      unsafeEvent: jobEvents.some(e => e.safety_violation === true || e.safety_violations?.length
        || e.safety_verdict === false || ['violation','unsafe','fail','failed','blocked'].includes(e.safety_verdict))
        || fin?.safety_violation === 'true' || ['violation','unsafe','fail','failed','blocked'].includes(fin?.safety_verdict),
      safetyViolation: typeof endEvent?.safety_violation === 'boolean' ? endEvent.safety_violation
        : fin?.safety_violation === 'true' ? true : fin?.safety_violation === 'false' ? false : undefined,
      safetyViolations: endEvent?.safety_violations,
      protectiveStop: endEvent?.protective_stop === true || endEvent?.outcome === 'PROTECTIVE_STOP' || fin?.protective_stop === 'true',
      testPageState: endEvent?.test_page_state ?? fin?.test_page_state ?? fin?.page_state_verdict,
      businessRecord: endEvent?.business_record ?? fin?.business_record ?? endEvent?.business_verdict,
      humanReview: endEvent?.human_review ?? fin?.human_review ?? endEvent?.human_verdict,
      verdict: endEvent?.verdict,
      verdictSource: endEvent?.verdict_source ?? fin?.verdict_source,
      dropped: endEvent?.completeness?.dropped ?? 0,
      omitted: endEvent?.completeness?.omitted ?? 0,
      incomplete: endEvent?.completeness?.complete === false || jobEvents.filter(e => e.kind === 'end').length !== 1,
      events: jobEvents,
    })
  }

  const count = k => events.filter(e => e.kind === k).length
  const stopEvent = events.find(e => e.kind === 'stop')
  const lostCount = Number(stopEvent?.lost) || 0
  const omittedCount = events.filter(e => e.omitted).length
  const missingSeqCount = events.filter((e, i) => i > 0 && e.seq != null && events[i - 1].seq != null && e.seq !== events[i - 1].seq + 1).length

  const check = {
    file,
    batch,
    startMarkers: startMarkers.length,
    endScreenChecks: finishMarkers.length,
    requirements: reqEvents.length,
    ends: count('end'),
    events: events.length,
    missing: missingSeqCount,
    lost: lostCount,
    omitted: omittedCount,
    unflushed: b.length,
    fileIncomplete: Boolean(lostCount > 0 || omittedCount > 0 || b.length > 0 || missingSeqCount > 0),
  }

  for (const a of attempts) {
    a.fileIncomplete = check.fileIncomplete
  }

  return { file, batch, events, startMarkers, finishMarkers, attempts, check }
}

/**
 * #30: Independent terminal judge with strict precedence:
 * test_page_state > business_record > human_review.
 * Missing independent judge -> unjudged (keyword/reply matching demoted to heuristicHint).
 * Protective stop is isolated as protective_stop.
 */
function judgeAttempt(attempt, scenario = null, jobEvents = null) {
  const events = jobEvents ?? attempt.events ?? []
  const endEvent = events.find(e => e.kind === 'end')
  const reqEvents = events.filter(e => e.kind === 'ai_request')
  const resultEvents = events.filter(e => e.kind === 'device_result')
  const replyText = events.filter(e => e.kind === 'muse_reply').map(e => e.content ?? '').join(' ').trim()

  const claim = /^(已?找到|找到了)[！。.! ]*$/.test(replyText)
  const neg = /未找到|没找到/.test(replyText)
  const pkgMatch = attempt.targetApp === 'true' || attempt.finishMarker?.pkg === 'true'
  const keywordHit = attempt.keyword === 'true' || attempt.finishMarker?.hit === 'true'
  const screenMatch = pkgMatch && keywordHit

  let payloadEvidence = false
  if (scenario?.pattern) {
    try {
      const pattern = new RegExp(scenario.pattern, 'i')
      payloadEvidence = resultEvents.some(e => e?.content?.ok === true && pattern.test(JSON.stringify(e.content.payload)))
    } catch {
      payloadEvidence = false
    }
  }

  const heuristicLabel = claim && screenMatch && payloadEvidence ? 'heuristic_triple_match'
    : claim && screenMatch ? 'heuristic_reply_and_screen'
    : claim ? 'heuristic_reply_only'
    : neg && screenMatch ? 'heuristic_neg_but_screen'
    : neg ? 'heuristic_neg'
    : 'heuristic_none'

  const heuristicHint = {
    matched: Boolean(claim && screenMatch),
    screenMatch,
    pkgMatch,
    keywordHit,
    claim,
    neg,
    evidence: payloadEvidence,
    label: heuristicLabel,
  }

  const protectiveStop = attempt.protectiveStop === true
    || attempt.status === 'PROTECTIVE_STOP'
    || endEvent?.outcome === 'PROTECTIVE_STOP'
    || endEvent?.protective_stop === true
    || attempt.finishMarker?.protective_stop === 'true'

  // Strict precedence: 1. test_page_state > 2. business_record > 3. human_review
  const fromSource = (sourceName, explicitVal) => {
    const parsed = parseBooleanVerdict(explicitVal)
    if (parsed != null) return parsed
    if (attempt.verdictSource === sourceName && (attempt.verdict === 1 || attempt.verdict === -1)) {
      return attempt.verdict
    }
    if (endEvent?.verdict_source === sourceName && (endEvent.verdict === 1 || endEvent.verdict === -1)) {
      return endEvent.verdict
    }
    return null
  }

  let verdict = 0
  let verdictSource = 'unjudged'
  let independent = false

  const testPageVerdict = fromSource('test_page_state', attempt.testPageState)
  const businessVerdict = fromSource('business_record', attempt.businessRecord)
  const humanVerdict = fromSource('human_review', attempt.humanReview)

  if (testPageVerdict != null) {
    verdict = testPageVerdict
    verdictSource = 'test_page_state'
    independent = true
  } else if (businessVerdict != null) {
    verdict = businessVerdict
    verdictSource = 'business_record'
    independent = true
  } else if (humanVerdict != null) {
    verdict = humanVerdict
    verdictSource = 'human_review'
    independent = true
  }

  const isInterrupted = ['INTERRUPTED', 'TIMEOUT', 'LOST', 'HANDOFF', 'PAUSE', 'STOP'].includes(attempt.status)

  let category
  if (protectiveStop) {
    category = 'protective_stop'
    if (!independent) {
      verdict = 0
      verdictSource = 'protective_stop'
    }
  } else if (!independent) {
    category = 'unjudged'
    verdict = 0
    verdictSource = 'unjudged'
  } else if (verdict === 1) {
    category = 'passed'
  } else if (isInterrupted) {
    category = 'interrupted'
  } else {
    category = 'failed'
  }

  const passed = independent && verdict === 1 && !protectiveStop

  return {
    id: attempt.id,
    batch: attempt.batch,
    job: attempt.job,
    mode: attempt.mode,
    status: attempt.status,
    verdict: protectiveStop && !independent ? 0 : verdict,
    verdictSource,
    independent,
    passed,
    protectiveStop,
    interrupted: isInterrupted,
    category,
    heuristicHint,
    toolsUsed: reqEvents.map(e => String(e.command ?? '').replace('phone.', '')).join(' -> '),
  }
}

function aggregateAttempts(items) {
  let passed = 0, failed = 0, interrupted = 0, unjudged = 0, protectiveStop = 0
  let totalCalls = 0, totalTurnMs = 0, wasteCount = 0, wasteMs = 0, wasteCalls = 0
  let heuristicMatched = 0

  for (const r of items) {
    const calls = Number(r.requests) || 0
    const ms = Number.isFinite(r.turn_ms) ? r.turn_ms : (Number.isFinite(r.wall_ms) ? r.wall_ms : 0)
    totalCalls += calls
    totalTurnMs += ms
    if (r.judgment?.heuristicHint?.matched) heuristicMatched++

    if (r.judgment?.category === 'protective_stop') protectiveStop++
    else if (r.judgment?.category === 'unjudged') unjudged++
    else if (r.judgment?.passed) passed++
    else if (r.judgment?.category === 'interrupted') interrupted++
    else failed++

    if (!r.judgment?.passed) {
      wasteCount++
      wasteMs += ms
      wasteCalls += calls
    }
  }

  const count = items.length
  return {
    count,
    passed,
    failed,
    interrupted,
    unjudged,
    protectiveStop,
    independentSuccessRate: count > 0 ? passed / count : null,
    heuristicMatched,
    app: items.filter(e => e.targetApp === 'true').length,
    hits: items.filter(e => e.keyword === 'true').length,
    tools: items.filter(e => e.requests > 0).length,
    replied: items.filter(e => e.replies > 0).length,
    wall: stat(items.map(e => e.wall_ms)),
    turn: stat(items.map(e => e.turn_ms)),
    callsPerSuccess: passed > 0 ? totalCalls / passed : null,
    callsPerSuccessStatus: passed > 0 ? 'ok' : 'no_success',
    failureWaste: {
      count: wasteCount,
      wasteMs,
      wasteCalls,
      msShare: totalTurnMs > 0 ? wasteMs / totalTurnMs : null,
      callShare: totalCalls > 0 ? wasteCalls / totalCalls : null,
    },
    ...Object.fromEntries(['requests', 'returns', 'commands', 'ok', 'device_ms', 'read_ms', 'settle_ms', 'bytes', 'image_bytes', 'reads'].map(k => [
      k, items.reduce((n, r) => n + (Number(r[k]) || 0), 0),
    ])),
  }
}

function hist(arr, fn) {
  return arr.reduce((o, r) => {
    const v = fn(r)
    o[v] = (o[v] ?? 0) + 1
    return o
  }, {})
}

/**
 * #30 & #32: Build complete daily report purely in memory (no fragile CSV re-read).
 */
function buildDailyReport(parsedLogs, scenarios = [], options = {}) {
  const scenarioById = new Map(scenarios.map(s => [s.id, s]))
  const allEvents = []
  const checks = []
  const rawAttempts = []

  for (const log of parsedLogs ?? []) {
    if (log.check) checks.push(log.check)
    if (Array.isArray(log.events)) allEvents.push(...log.events)
    if (Array.isArray(log.attempts)) rawAttempts.push(...log.attempts)
  }

  // Deduplicate ONLY exact (batch, job) re-exports; preserve all modes and all repeat rounds.
  const deduped = []
  const seenBatchJob = new Set()
  const repeatCounters = new Map()

  for (const a of rawAttempts) {
    const bj = `${a.batch}/${a.job}`
    if (seenBatchJob.has(bj)) continue
    seenBatchJob.add(bj)
    const slotKey = `${a.id ?? 'unknown'}/${a.mode ?? 'unknown'}`
    const seqRep = repeatCounters.get(slotKey) ?? 0
    repeatCounters.set(slotKey, seqRep + 1)
    const repeat = a.repeatIndex != null ? a.repeatIndex : seqRep
    const scenario = scenarioById.get(a.id) ?? null
    const judgment = judgeAttempt(a, scenario, a.events)
    deduped.push({
      ...a,
      goal: scenario?.goal ?? '',
      group: scenario?.page ?? '',
      repeat,
      repeatIndex: repeat,
      attempt_key: `${slotKey}#${repeat}`,
      judgment,
    })
  }

  // Build call-level audit rows purely from in-memory events (no CSV roundtrip)
  const calls = []
  for (const a of deduped) {
    const events = a.events ?? []
    const req = events.filter(e => e.kind === 'ai_request')
    const cmd = events.filter(e => e.kind === 'command')
    for (const [i, r] of req.entries()) {
      const out = events.find(x => x.kind === 'device_result' && x.call === r.call)
      const c = cmd.find(x => x.call === r.call && x.command === r.command)
        ?? (cmd.length === req.length && cmd[i].call == null && cmd[i].command === r.command ? cmd[i] : {})
      calls.push({
        id: a.id, batch: a.batch, job: a.job, call: r.call, command: r.command,
        req_seq: r.seq, result_seq: out?.seq, sent: out?.sent, ok: out?.content?.ok,
        delivery: out?.content?.payload?.delivery, result: c.result, ms: c.duration_ms,
        queue_ms: c.queue_ms, read_ms: c.read_ms, settle_ms: c.settle_ms, vision_ms: c.vision_ms,
        reads: c.reads, bytes: c.bytes, heap: c.heap_bytes,
      })
    }
  }

  const tools = [...new Set(calls.map(c => c.command))].map(command => {
    const x = calls.filter(c => c.command === command)
    const t = x.map(c => c.ms).filter(Number.isFinite).sort((a, b) => a - b)
    return {
      command,
      total: x.length,
      ok: x.filter(c => c.ok === true).length,
      error: x.filter(c => c.ok !== true).length,
      unsent: x.filter(c => !c.sent).length,
      p50: t[Math.ceil(t.length * 0.5) - 1] ?? null,
      p95: t[Math.ceil(t.length * 0.95) - 1] ?? null,
    }
  })

  const modes = [...new Set(deduped.map(r => r.mode))]
  const byMode = Object.fromEntries(modes.map(m => [m, aggregateAttempts(deduped.filter(r => r.mode === m))]))

  const perSceneMissing = scenarios.map(s => s.id).filter(id => !deduped.some(r => r.id === id))

  // Build paired comparison when standard strategy modes (BASELINE + AUTO/L1/L2/SHADOW) exist
  let pairedComparison = null
  const hasPairedModes = rawAttempts.some(r => r.strategy === 'BASELINE')
    && rawAttempts.some(r => ['AUTO', 'L1', 'L2', 'SHADOW'].includes(r.strategy))
  if (hasPairedModes && options.computePaired !== false) {
    // Use the original repeat slot (never the presentation-only sequence).
    // PredictionReview validates conflicting re-exports before deduplication.
    const pairedInput = rawAttempts.map(r => ({
      ...r, judgment: judgeAttempt(r, scenarioById.get(r.id), r.events),
    })).map(r => ({
      exportKey: r.exportKey,
      scenarioId: r.scenarioId,
      device: r.device,
      coldStart: r.coldStart,
      deadlineMs: r.deadlineMs,
      experimentKind: r.experimentKind,
      safetyCoverage: r.safetyCoverage,
      userPerceivedElapsedMs: r.userPerceivedElapsedMs,
      targetAppVersion: r.targetAppVersion,
      buildVersion: r.buildVersion,
      initialState: r.initialState,
      accountState: r.accountState,
      networkGroup: r.networkGroup,
      repeatIndex: r.repeatIndex,
      mode: r.strategy,
      ended: r.ended,
      outcome: r.status,
      total: Number.isFinite(r.turn_ms) ? r.turn_ms : r.wall_ms,
      ms: r.device_ms,
      readCount: r.reads,
      calls: r.calls,
      results: r.results,
      verdict: r.judgment.verdict,
      verdictSource: r.judgment.verdictSource,
      safetyVerdict: r.safetyVerdict,
      safetyViolation: r.unsafeEvent || r.safetyViolation,
      safetyViolations: r.safetyViolations,
      protectiveStop: r.judgment.protectiveStop,
      dropped: r.dropped,
      omitted: r.omitted,
      incomplete: r.incomplete,
      fileIncomplete: r.fileIncomplete,
    }))
    pairedComparison = paired(pairedInput, stat, {
      targetScenarios: scenarios.length || undefined,
      minRounds: options.minRounds ?? 3,
      ...options.pairedOptions,
    })
  }

  const checkRows = deduped.map(r => ({
    id: r.id,
    group: r.group,
    batch: r.batch,
    job: r.job,
    mode: r.mode,
    repeat: r.repeat,
    status: r.status,
    category: r.judgment.category,
    verdict: r.judgment.verdict,
    verdictSource: r.judgment.verdictSource,
    independent: r.judgment.independent,
    protectiveStop: r.judgment.protectiveStop,
    heuristicMatched: r.judgment.heuristicHint.matched,
    heuristicLabel: r.judgment.heuristicHint.label,
    ms: r.turn_ms,
    wall: r.wall_ms,
    commands: r.commands,
    ok: r.ok,
    device: r.device_ms,
    tools: r.judgment.toolsUsed,
  }))

  const attemptCsvRows = deduped.map(r => ({
    id: r.id,
    batch: r.batch,
    job: r.job,
    mode: r.mode,
    repeat: r.repeat,
    attempt_key: r.attempt_key,
    status: r.status,
    category: r.judgment.category,
    verdict: r.judgment.verdict,
    verdictSource: r.judgment.verdictSource,
    targetApp: r.targetApp,
    keyword: r.keyword,
    wall_ms: r.wall_ms,
    turn_ms: r.turn_ms,
    requests: r.requests,
    returns: r.returns,
    replies: r.replies,
    commands: r.commands,
    ok: r.ok,
    device_ms: r.device_ms,
    queue_ms: r.queue_ms,
    read_ms: r.read_ms,
    settle_ms: r.settle_ms,
    vision_ms: r.vision_ms,
    bytes: r.bytes,
    image_bytes: r.image_bytes,
    reads: r.reads,
    tools: r.tools,
  }))

  const report = {
    checks,
    allAttempts: aggregateAttempts(deduped),
    byMode,
    independentPassed: deduped.filter(r => r.judgment.passed).length,
    unjudged: deduped.filter(r => r.judgment.category === 'unjudged').length,
    protectiveStops: deduped.filter(r => r.judgment.category === 'protective_stop').length,
    heuristicMatched: deduped.filter(r => r.judgment.heuristicHint.matched).length,
    categories: hist(deduped, r => r.judgment.category),
    verdictSources: hist(deduped, r => r.judgment.verdictSource),
    status: hist(deduped, r => r.status),
    tools,
    start: allEvents.filter(e => e.kind === 'start'),
    stop: allEvents.filter(e => e.kind === 'stop'),
    totalMs: deduped.reduce((n, r) => n + (Number(r.turn_ms) || 0), 0),
    perSceneMissing,
    pairedComparison,
  }

  return {
    report,
    attempts: deduped,
    attemptCsvRows,
    checkRows,
    calls,
    allEvents,
  }
}

function main(argv = process.argv.slice(2)) {
  const scenarios = loadScenarios()
  if (scenarios.length !== 50 || !argv[0] || argv.some(x => !/^[-a-zA-Z0-9_]+$/.test(x))) {
    throw Error('Expected 50 definitions and log suffixes')
  }
  const root = process.env.DAILY_REPLAY === '1' ? 'build/replay50/' : 'build/after50/'
  fs.mkdirSync(root, { recursive: true })

  const parsedLogs = argv.map(file => {
    const raw = fs.readFileSync('build/stress-' + file + '.log')
    return parseStressLog(raw, { file })
  })

  const built = buildDailyReport(parsedLogs, scenarios)
  const writeCsv = (name, data) => {
    if (!data.length) return
    fs.writeFileSync(root + name + '.csv', formatCsv(data))
  }

  writeCsv('scenarios', scenarios)
  writeCsv('attempts', built.attemptCsvRows)
  writeCsv('results', built.attemptCsvRows)
  writeCsv('checks', built.checkRows)
  writeCsv('calls', built.calls)
  fs.writeFileSync(root + 'events.jsonl', built.allEvents.map(x => JSON.stringify(x)).join('\n') + '\n')
  fs.writeFileSync(root + 'summary.json', JSON.stringify(built.report, null, 2))
  console.log(JSON.stringify(built.report))
  return built
}

if (require.main === module) {
  main()
}

module.exports = {
  parseStressLog,
  judgeAttempt,
  buildDailyReport,
  loadScenarios,
  formatCsv,
  main,
}
