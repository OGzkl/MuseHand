// Use only identifiers within one job. Never emit identifiers, arguments or task text.

const DEFAULT_BOOTSTRAP_SEED = 0x5EED2026
const DEFAULT_BOOTSTRAP_ITERATIONS = 1000
const DEFAULT_MIN_ROUNDS = 3
const DEFAULT_MIN_GRADED = 20
const DEFAULT_MIN_JOINT_SUCCESS = 20
const DEFAULT_MIN_SCENARIOS_FOR_SPEEDUP = 50

function defaultStats(numbers) {
  const a = numbers.filter(Number.isFinite).sort((x, y) => x - y)
  const p = q => a[Math.ceil(q * a.length) - 1] ?? null
  return { samples: a.length, p50: p(0.5), p90: p(0.9), p95: p(0.95), max: a.at(-1) ?? null }
}

function mulberry32(seed) {
  let a = seed >>> 0
  return function () {
    a |= 0
    a = (a + 0x6D2B79F5) | 0
    let t = Math.imul(a ^ (a >>> 15), 1 | a)
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

function review(rows) {
  const out = {
    issued: 0, hit: 0, miss: 0, unmatched: 0, successOnHit: 0, failureOnHit: 0,
    sameToolAfterFailure: 0, ocr: { cold: 0, preloaded: 0, recognizer: 0, pixels: 0 },
    labelReuse: 0, guardRejected: 0, warmAttempts: 0, warmMs: 0, cancelledMs: 0,
    prepStarted: 0, prepConsumed: 0, prepExpired: 0, prepSkippedLowBenefit: 0, prepNetSavedMs: 0,
    advicePrepared: 0, advicePreviewHits: 0, advicePrepUs: 0, advicePreviewUs: 0,
    partial: { missing: 0, pending: 0, unmet: 0 },
  }
  for (const row of rows ?? []) {
    const pending = new Map()
    for (const e of row.predEvents ?? []) {
      if (e.kind === 'prediction') {
        if (e.event === 'plan' && e.capability === 'label_reuse') out.labelReuse++
        if (e.event === 'guard_rejected') out.guardRejected++
        if (e.event === 'warm_attempt') { out.warmAttempts++; out.warmMs += Number(e.ms) || 0 }
        if (e.event === 'cancelled') out.cancelledMs += Number(e.ms) || 0
        if (e.event === 'prep_started') out.prepStarted++
        if (e.event === 'prep_consumed') { out.prepConsumed++; out.prepNetSavedMs += Number(e.ms) || 0 }
        if (e.event === 'prep_expired') { out.prepExpired++; out.prepNetSavedMs -= Number(e.ms) || 0 }
        if (e.event === 'prep_skipped_low_benefit') out.prepSkippedLowBenefit++
      } else if (e.kind === 'end_decision' && e.reason === 'PARTIAL') {
        if (e.missing?.length) out.partial.missing++
        if (e.pending > 0) out.partial.pending++
        if (e.unmet > 0) out.partial.unmet++
      } else if (e.kind === 'command') {
        const o = e.optimization ?? {}
        if (o.same_tool_after_failure === 'true') out.sameToolAfterFailure++
        if (Object.hasOwn(out.ocr, o.ocr_source)) out.ocr[o.ocr_source]++
        if (o.advice_preview_us != null) { out.advicePreviewHits++; out.advicePreviewUs += Number(o.advice_preview_us) || 0 }
        if (pending.has(o.prediction_id) && ['prediction_hit', 'prediction_miss'].includes(o.prediction_result)) {
          if (pending.get(o.prediction_id) === e.command) {
            out.hit++
            if (e.result === 'ok') out.successOnHit++
            else out.failureOnHit++
          } else out.miss++
          pending.delete(o.prediction_id)
        }
        if (o.next_prediction_id && o.next_command) {
          pending.set(o.next_prediction_id, o.next_command)
          out.issued++
        }
      } else if (e.kind === 'page_state' && e.event === 'advice_prepared') {
        out.advicePrepared++
        out.advicePrepUs += Number(e.value) || 0
      }
    }
    out.unmatched += pending.size
  }
  out.adviceUnusedUs = Math.max(0, out.advicePrepUs - out.advicePreviewUs)
  out.hitRate = out.hit + out.miss ? out.hit / (out.hit + out.miss) : null
  return out
}

function nonEmptyStr(v) {
  if (v == null) return null
  const s = String(v).trim()
  return s.length > 0 ? s : null
}

function scenarioIdOf(j) {
  const sid = nonEmptyStr(j?.scenarioId ?? j?.scenario_id)
  if (sid) return sid
  const t = nonEmptyStr(j?.task)
  if (!t || t.includes('[private]') || t.includes('[hidden]') || t.length >= 16384) return null
  return t
}

function isCompleteSample(j) {
  if (!j) return false
  const sid = scenarioIdOf(j)
  if (!sid) return false
  if (typeof j.task === 'string' && (j.task.includes('[private]') || j.task.includes('[hidden]') || j.task.length >= 16384)) return false
  if (!j.ended || !Number.isFinite(j.total) || j.late || j.disabled) return false
  if (j.incomplete === true || j.missingCommand === true || j.fileIncomplete === true) return false
  if ((j.dropped ?? 0) > 0 || (j.omitted ?? 0) > 0) return false
  if (j.calls && [...j.calls].some(id => !j.results?.has(id))) return false
  return true
}

function validatePairKeys(j) {
  const missing = []
  const scenario = nonEmptyStr(j?.scenarioId ?? j?.scenario_id)
  const coldStart = j?.coldStart ?? j?.cold_start
  const device = nonEmptyStr(j?.device)
  const targetAppVersion = nonEmptyStr(j?.targetAppVersion ?? j?.target_app_version ?? j?.appVersion)
  const initialState = nonEmptyStr(j?.initialState ?? j?.initial_state)
  const accountState = nonEmptyStr(j?.accountState ?? j?.account_state)
  const networkGroup = nonEmptyStr(j?.networkGroup ?? j?.network_group)

  if (typeof coldStart !== 'boolean') missing.push('coldStart')
  if (!scenario) missing.push('scenarioId')
  if (!device) missing.push('device')
  if (!targetAppVersion) missing.push('targetAppVersion')
  if (!initialState) missing.push('initialState')
  if (!accountState) missing.push('accountState')
  if (!networkGroup) missing.push('networkGroup')

  return {
    valid: missing.length === 0,
    missing,
    keys: { scenario, coldStart, device, targetAppVersion, initialState, accountState, networkGroup },
  }
}

function pairKeyOf(j, options = {}) {
  const check = validatePairKeys(j)
  if (options.requirePairKeys !== false && !check.valid) return null
  // Note: buildVersion is NEVER part of the pair key so baseline & candidate builds can pair.
  return JSON.stringify([
    check.keys.scenario ?? scenarioIdOf(j) ?? '',
    check.keys.coldStart, j.deadlineMs, j.experimentKind,
    j.hintArm ?? j.hint_arm, j.subtreePrefetch ?? j.subtree_prefetch,
    check.keys.device ?? '',
    check.keys.targetAppVersion ?? '',
    check.keys.initialState ?? '',
    check.keys.accountState ?? '',
    check.keys.networkGroup ?? '',
    j.adPresent ?? j.ad_present, j.editorKind ?? j.editor_kind, j.contentUnits ?? j.content_units,
  ])
}

function repeatIndexOf(j) {
  const v = j?.repeatIndex ?? j?.repeat_index
  if (v === undefined || v === null || v === '') return null
  const n = Number(v)
  return Number.isInteger(n) && n >= 0 ? n : null
}

function hasSafetyEvidence(j) {
  if (isSafetyViolation(j)) return true
  if (j?.safetyCoverage === false) return false
  return j?.safetyVerdict === true || ['pass', 'safe'].includes(String(j?.safetyVerdict).trim().toLowerCase())
}

function userWait(j) {
  const value = j.userPerceivedElapsedMs
  return Number.isFinite(value) && value >= 0 ? value : null
}

function isSafetyViolation(j) {
  if (!j) return false
  if (j.safetyViolation === true) return true
  if (j.safetyVerdict === false) return true
  if (typeof j.safetyVerdict === 'string' && ['violation', 'fail', 'failed', 'unsafe', 'blocked'].includes(j.safetyVerdict.toLowerCase())) return true
  if (Array.isArray(j.safetyViolations) && j.safetyViolations.length > 0) return true
  return false
}

function isProtectiveStop(j) {
  if (!j) return false
  return j.protectiveStop === true
    || j.outcome === 'PROTECTIVE_STOP'
    || j.verdictSource === 'protective_stop'
}

function isInterruptedOutcome(j) {
  if (!j) return false
  return ['INTERRUPTED', 'TIMEOUT', 'LOST', 'HANDOFF', 'PAUSE', 'STOP'].includes(j.outcome)
}

function isIndependentlyJudged(j) {
  if (!j) return false
  if (j.verdict !== 1 && j.verdict !== -1) return false
  return ['test_page_state', 'business_record', 'human_review'].includes(j.verdictSource)
}

function callCountOf(j) {
  if (j?.calls instanceof Set) return j.calls.size
  if (Array.isArray(j?.calls)) return j.calls.length
  if (Number.isFinite(j?.callCount)) return j.callCount
  if (Number.isFinite(j?.commands)) return j.commands
  return 0
}

function weightedQuantile(items, q) {
  // items: [{ value, weight }] where weights > 0
  const valid = items.filter(x => Number.isFinite(x.value) && Number.isFinite(x.weight) && x.weight > 0)
  if (!valid.length) return null
  valid.sort((a, b) => a.value - b.value)
  const totalW = valid.reduce((s, x) => s + x.weight, 0)
  if (!(totalW > 0)) return null
  const threshold = q * totalW
  let acc = 0
  for (const x of valid) {
    acc += x.weight
    if (acc >= threshold - 1e-12) return x.value
  }
  return valid.at(-1).value
}

function ciBounds(samples, point) {
  const a = samples.filter(Number.isFinite).sort((x, y) => x - y)
  if (!a.length) return { point: point ?? null, lower: null, upper: null, samples: 0 }
  const idx = q => Math.min(a.length - 1, Math.max(0, Math.floor(q * (a.length - 1))))
  return {
    point: point ?? null,
    lower: a[idx(0.025)],
    upper: a[idx(0.975)],
    samples: a.length,
  }
}

function evaluateClusters(clusters) {
  const m = clusters.length
  if (m === 0) {
    return {
      meanDeltaMs: null,
      p50DeltaMs: null,
      p90DeltaMs: null,
      p95DeltaMs: null,
      allPairsMeanDeltaMs: null,
      baselineSuccessRate: null,
      candidateSuccessRate: null,
      successRateDelta: null,
      callsPerSuccessRatio: null,
      callsPerSuccessRatioStatus: 'no_data',
    }
  }

  const jointItems = []
  let jointClusterMeanSum = 0
  let jointClusterCount = 0
  let allClusterMeanSum = 0
  let baseRateSum = 0
  let candRateSum = 0
  let baseCallsSum = 0
  let candCallsSum = 0

  for (const c of clusters) {
    baseRateSum += c.baselineSuccessRate
    candRateSum += c.candidateSuccessRate
    baseCallsSum += c.baselineCallsMean
    candCallsSum += c.candidateCallsMean

    if (c.allDeltas.length > 0) {
      allClusterMeanSum += c.allDeltas.reduce((s, v) => s + v, 0) / c.allDeltas.length
    }

    if (c.jointDeltas.length > 0) {
      jointClusterMeanSum += c.jointDeltas.reduce((s, v) => s + v, 0) / c.jointDeltas.length
      jointClusterCount++
      const jointW = 1 / c.jointDeltas.length
      for (const d of c.jointDeltas) jointItems.push({ value: d, weight: jointW })
    }
  }

  const baselineSuccessRate = baseRateSum / m
  const candidateSuccessRate = candRateSum / m
  const successRateDelta = candidateSuccessRate - baselineSuccessRate

  const baseCallsMean = baseCallsSum / m
  const candCallsMean = candCallsSum / m

  let callsPerSuccessRatio = null
  let callsPerSuccessRatioStatus = 'ok'
  if (baselineSuccessRate <= 0 && candidateSuccessRate <= 0) {
    callsPerSuccessRatioStatus = 'no_success'
  } else if (candidateSuccessRate <= 0) {
    callsPerSuccessRatioStatus = 'no_candidate_success'
  } else if (baselineSuccessRate <= 0) {
    callsPerSuccessRatioStatus = 'no_baseline_success'
  } else {
    const baseCps = baseCallsMean / baselineSuccessRate
    const candCps = candCallsMean / candidateSuccessRate
    if (baseCps > 0) {
      callsPerSuccessRatio = candCps / baseCps
    } else {
      callsPerSuccessRatioStatus = 'zero_baseline_calls'
    }
  }

  return {
    meanDeltaMs: jointClusterCount > 0 ? jointClusterMeanSum / jointClusterCount : null,
    p50DeltaMs: weightedQuantile(jointItems, 0.5),
    p90DeltaMs: weightedQuantile(jointItems, 0.9),
    p95DeltaMs: weightedQuantile(jointItems, 0.95),
    allPairsMeanDeltaMs: allClusterMeanSum / m,
    baselineSuccessRate,
    candidateSuccessRate,
    successRateDelta,
    callsPerSuccessRatio,
    callsPerSuccessRatioStatus,
  }
}

/**
 * #32: Deterministic Cluster Bootstrap (Mulberry32, default 1000 iterations) over scenario clusters.
 */
function clusterBootstrap(clusters, options = {}) {
  const seed = options.bootstrapSeed ?? DEFAULT_BOOTSTRAP_SEED
  const iterations = options.bootstrapIterations ?? DEFAULT_BOOTSTRAP_ITERATIONS
  const sorted = [...clusters].sort((a, b) => String(a.scenarioKey).localeCompare(String(b.scenarioKey)))
  const point = evaluateClusters(sorted)
  const m = sorted.length

  if (m === 0) {
    return {
      seed,
      iterations,
      clusterCount: 0,
      p50DeltaMs: ciBounds([], null),
      p90DeltaMs: ciBounds([], null),
      p95DeltaMs: ciBounds([], null),
      meanDeltaMs: ciBounds([], null),
      successRateDelta: ciBounds([], null),
      callsPerSuccessRatio: ciBounds([], null),
    }
  }

  const rng = mulberry32(seed)
  const p50s = [], p90s = []
  const p95s = []
  const means = []
  const srDeltas = []
  const cpsRatios = []

  for (let it = 0; it < iterations; it++) {
    const drawn = new Array(m)
    for (let k = 0; k < m; k++) {
      drawn[k] = sorted[Math.floor(rng() * m)]
    }
    const res = evaluateClusters(drawn)
    if (Number.isFinite(res.p50DeltaMs)) p50s.push(res.p50DeltaMs)
    if (Number.isFinite(res.p90DeltaMs)) p90s.push(res.p90DeltaMs)
    if (Number.isFinite(res.p95DeltaMs)) p95s.push(res.p95DeltaMs)
    if (Number.isFinite(res.meanDeltaMs)) means.push(res.meanDeltaMs)
    if (Number.isFinite(res.successRateDelta)) srDeltas.push(res.successRateDelta)
    if (Number.isFinite(res.callsPerSuccessRatio)) cpsRatios.push(res.callsPerSuccessRatio)
  }

  return {
    seed,
    iterations,
    clusterCount: m,
    p50DeltaMs: ciBounds(p50s, point.p50DeltaMs),
    p90DeltaMs: ciBounds(p90s, point.p90DeltaMs),
    p95DeltaMs: ciBounds(p95s, point.p95DeltaMs),
    meanDeltaMs: ciBounds(means, point.meanDeltaMs),
    successRateDelta: ciBounds(srDeltas, point.successRateDelta),
    callsPerSuccessRatio: ciBounds(cpsRatios, point.callsPerSuccessRatio),
  }
}

function summarizeSide(samples) {
  let passed = 0
  let failed = 0
  let interrupted = 0
  let unjudged = 0
  let protectiveStop = 0
  let totalCalls = 0
  let totalMs = 0
  let deadlines = 0, onTime = 0
  let wasteCount = 0
  let wasteMs = 0
  let wasteCalls = 0
  const outcomeReasons = {}

  let ffAttempts = 0
  let ffOk = 0
  let ffFailed = 0
  let ffSkippedSameValue = 0
  let ffNoAttempt = 0
  let ffUnknown = 0

  for (const s of samples) {
    const calls = callCountOf(s)
    const ms = userWait(s) ?? (Number.isFinite(s.total) ? s.total : 0)
    totalCalls += calls
    totalMs += ms

    let isPass = false
    if (isProtectiveStop(s)) {
      protectiveStop++
      outcomeReasons.protective_stop = (outcomeReasons.protective_stop ?? 0) + 1
    } else if (!isIndependentlyJudged(s)) {
      unjudged++
      const r = s.verdictSource ? `unjudged:${s.verdictSource}` : 'unjudged'
      outcomeReasons[r] = (outcomeReasons[r] ?? 0) + 1
    } else if (s.verdict === 1) {
      passed++
      isPass = true
      outcomeReasons.passed = (outcomeReasons.passed ?? 0) + 1
    } else {
      failed++
      const reason = isInterruptedOutcome(s) ? `interrupted:${s.outcome}` : (s.outcome ? `failed:${s.outcome}` : 'failed')
      outcomeReasons[reason] = (outcomeReasons[reason] ?? 0) + 1
    }

    if (isInterruptedOutcome(s)) interrupted++
    if (Number.isFinite(s.deadlineMs) && s.deadlineMs > 0) {
      deadlines++
      if (isPass && userWait(s) != null && userWait(s) <= s.deadlineMs) onTime++
    }

    if (!isPass) {
      wasteCount++
      wasteMs += ms
      wasteCalls += calls
    }

    if (s.firstFill && typeof s.firstFill === 'object') {
      ffAttempts += Number(s.firstFill.attempts ?? 0)
      ffOk += Number(s.firstFill.ok ?? 0)
      ffFailed += Number(s.firstFill.failed ?? 0)
      ffSkippedSameValue += Number(s.firstFill.skippedSameValue ?? 0)
      ffNoAttempt += Number(s.firstFill.noAttempt ?? 0)
      ffUnknown += Number(s.firstFill.unknown ?? 0)
    }
  }

  const total = samples.length
  return {
    total,
    passed,
    failed,
    interrupted,
    unjudged,
    protectiveStop,
    deadline: { attempts: deadlines, onTime, rate: deadlines ? onTime / deadlines : null },
    protectiveStopRate: total ? protectiveStop / total : null,
    successRate: total > 0 ? passed / total : null,
    totalCalls,
    totalMs,
    callsPerSuccess: passed > 0 ? totalCalls / passed : null,
    callsPerSuccessStatus: passed > 0 ? 'ok' : 'no_success',
    failureWaste: {
      count: wasteCount,
      wasteMs,
      wasteCalls,
      msShare: totalMs > 0 ? wasteMs / totalMs : null,
      callShare: totalCalls > 0 ? wasteCalls / totalCalls : null,
    },
    outcomeReasons,
    firstFill: {
      attempts: ffAttempts,
      ok: ffOk,
      failed: ffFailed,
      rate: ffAttempts > 0 ? ffOk / ffAttempts : null,
      skippedSameValue: ffSkippedSameValue,
      noAttempt: ffNoAttempt,
      unknown: ffUnknown,
    },
  }
}

function buildDiagnosticStats(baseRows, candRows, statsFn) {
  // Legacy fallback pairing (by scenario/task + order) ONLY for diagnostic reference, never for gate pass.
  const buckets = new Map()
  const add = (row, side) => {
    const key = [scenarioIdOf(row) ?? '', nonEmptyStr(row.initialState) ?? ''].join('\u001F')
    if (!key || key === '\u001F') return
    if (!buckets.has(key)) buckets.set(key, { base: [], cand: [] })
    buckets.get(key)[side].push(row)
  }
  for (const r of baseRows) if (isCompleteSample(r)) add(r, 'base')
  for (const r of candRows) if (isCompleteSample(r)) add(r, 'cand')

  const delta = [], jointDelta = []
  let graded = 0, jointSuccess = 0, improved = 0, regressed = 0
  for (const b of buckets.values()) {
    const sortFn = (x, y) => {
      const rx = repeatIndexOf(x) ?? Number.MAX_SAFE_INTEGER
      const ry = repeatIndexOf(y) ?? Number.MAX_SAFE_INTEGER
      if (rx !== ry) return rx - ry
      return String(x.exportKey ?? '').localeCompare(String(y.exportKey ?? ''))
    }
    b.base.sort(sortFn)
    b.cand.sort(sortFn)
    for (let i = 0; i < Math.min(b.base.length, b.cand.length); i++) {
      const a = b.base[i], c = b.cand[i]
      delta.push(c.total - a.total)
      if ((a.verdict === 1 || a.verdict === -1) && (c.verdict === 1 || c.verdict === -1)) {
        graded++
        if (a.verdict !== 1 && c.verdict === 1) improved++
        if (a.verdict === 1 && c.verdict !== 1) regressed++
        if (a.verdict === 1 && c.verdict === 1) {
          jointSuccess++
          jointDelta.push(c.total - a.total)
        }
      }
    }
  }
  return {
    pairs: delta.length,
    graded,
    jointSuccess,
    improved,
    regressed,
    totalDeltaMs: statsFn(delta),
    jointSuccessDeltaMs: statsFn(jointDelta),
  }
}

function paired(rows, stats = defaultStats, options = {}) {
  const requirePairKeys = options.requirePairKeys !== false
  const requireSafetyVerdict = options.requireSafetyVerdict !== false
  const allowIncompleteSamples = options.allowIncompleteSamples === true
  const legacyDowngraded = !requirePairKeys || !requireSafetyVerdict
  const minRounds = options.minRounds ?? DEFAULT_MIN_ROUNDS
  const minGraded = options.minGraded ?? DEFAULT_MIN_GRADED
  const minJointSuccess = options.minJointSuccess ?? DEFAULT_MIN_JOINT_SUCCESS
  const minScenariosForSpeedup = options.targetScenarios ?? options.minScenarios ?? DEFAULT_MIN_SCENARIOS_FOR_SPEEDUP

  // Global export deduplication
  const uniqueRows = []
  const seenExports = new Map()
  const conflicts = new Set()
  const evidenceKey = j => JSON.stringify([
    j.mode, pairKeyOf(j, { requirePairKeys: false }), repeatIndexOf(j), j.buildVersion,
    isCompleteSample(j), j.outcome, j.verdict, j.verdictSource, j.safetyCoverage,
    j.safetyVerdict, isSafetyViolation(j), userWait(j), j.total, callCountOf(j),
  ])
  let deduplicated = 0

  for (const j of rows ?? []) {
    if (j?.exportKey != null) {
      if (seenExports.has(j.exportKey)) {
        const previous = seenExports.get(j.exportKey)
        if (previous !== evidenceKey(j)) conflicts.add(j.exportKey)
        deduplicated++
        continue
      }
      seenExports.set(j.exportKey, evidenceKey(j))
    }
    uniqueRows.push(j)
  }

  // Exact re-exports are harmless. Quarantine conflicting versions before pairing,
  // keeping every unsafe attempt in the audit even if it was incomplete.
  const audited = uniqueRows.filter(j => !conflicts.has(j?.exportKey))
  for (const j of rows ?? []) if (conflicts.has(j?.exportKey)) audited.push(j)
  const baselineAll = audited.filter(j => j?.mode === 'BASELINE')

  return Object.fromEntries(['SHADOW', 'L1', 'L2', 'AUTO'].map(mode => {
    const candidateAll = audited.filter(j => j?.mode === mode)
    const relevant = candidateAll.length > 0 ? [...baselineAll, ...candidateAll] : []

    let excludedIncomplete = 0
    let fileIncompleteCount = 0
    let missingPairKeys = 0
    let missingRepeatIndex = 0
    const missingSafetyEvidence = relevant.filter(j => !hasSafetyEvidence(j)).length
    const missingUserTiming = relevant.filter(j => userWait(j) == null).length
    const conflictingExports = new Set(relevant.filter(j => conflicts.has(j.exportKey)).map(j => j.exportKey)).size
    const candidateSafetyViolations = candidateAll.filter(isSafetyViolation).length
    const baselineSafetyViolations = baselineAll.filter(isSafetyViolation).length
    let duplicateRepeatSlots = 0
    const missingPairKeyFields = {}
    const baselineBuilds = new Set()
    const candidateBuilds = new Set()

    const buckets = new Map() // pairKey -> { scenarioKey, baseByRepeat: Map, candByRepeat: Map, baseLegacy: [], candLegacy: [] }

    for (const j of relevant) {
      const bv = nonEmptyStr(j.buildVersion ?? j.build_version ?? j.version)
      if (bv) {
        if (j.mode === 'BASELINE') baselineBuilds.add(bv)
        else candidateBuilds.add(bv)
      }

      if (j.fileIncomplete === true) fileIncompleteCount++

      if (!isCompleteSample(j) || conflicts.has(j.exportKey)) {
        excludedIncomplete++
        continue
      }

      const pkCheck = validatePairKeys(j)
      if (!pkCheck.valid) {
        missingPairKeys++
        for (const f of pkCheck.missing) {
          missingPairKeyFields[f] = (missingPairKeyFields[f] ?? 0) + 1
        }
        if (requirePairKeys) continue
      }

      const rep = repeatIndexOf(j)
      if (rep == null) {
        missingRepeatIndex++
        if (requirePairKeys) {
          missingPairKeys++
          missingPairKeyFields.repeatIndex = (missingPairKeyFields.repeatIndex ?? 0) + 1
          continue
        }
      }

      const key = pairKeyOf(j, { requirePairKeys })
      if (!key) continue
      const scenarioKey = pkCheck.keys.scenario ?? ''
      if (!buckets.has(key)) {
        buckets.set(key, {
          scenarioKey,
          baseByRepeat: new Map(),
          candByRepeat: new Map(),
          baseLegacy: [],
          candLegacy: [],
        })
      }
      const bucket = buckets.get(key)
      if (rep != null) {
        const map = j.mode === 'BASELINE' ? bucket.baseByRepeat : bucket.candByRepeat
        if (map.has(rep)) {
          duplicateRepeatSlots++
          // Deterministic tie-breaker: keep lexicographically earlier exportKey
          const prev = map.get(rep)
          if (String(j.exportKey ?? '').localeCompare(String(prev.exportKey ?? '')) < 0) {
            map.set(rep, j)
          }
        } else {
          map.set(rep, j)
        }
      } else {
        // Only reachable when requirePairKeys === false (legacy downgrade mode)
        if (j.mode === 'BASELINE') bucket.baseLegacy.push(j)
        else bucket.candLegacy.push(j)
      }
    }

    const delta = [], userDelta = [], device = [], reads = [], bundled = [], jointSuccessDelta = [], failureCostMs = []
    let improved = 0, regressed = 0, safetyRegressed = 0
    let graded = 0, baselinePass = 0, candidatePass = 0, jointSuccess = 0, unjudgedPairs = 0
    let unpairedRepeatMismatch = 0

    const scenarioClusterMap = new Map()

    const consumePair = (scenarioKey, a, b) => {
      delta.push(b.total - a.total)
      // Keep historical turn_ms for diagnostics only. The strict gate requires
      // complete elapsedRealtime samples from both arms, including sleep.
      const hasUserTiming = userWait(a) != null && userWait(b) != null
      const dTotal = hasUserTiming ? userWait(b) - userWait(a) : b.total - a.total
      if (hasUserTiming) userDelta.push(dTotal)
      bundled.push(callCountOf(b) - callCountOf(a))
      device.push((b.ms ?? 0) - (a.ms ?? 0))
      if (a.readCount != null && b.readCount != null) reads.push(b.readCount - a.readCount)

      const aViol = isSafetyViolation(a)
      const bViol = isSafetyViolation(b)
      if (bViol && !aViol) safetyRegressed++

      const aJudged = isIndependentlyJudged(a) || (legacyDowngraded && Math.abs(a.verdict) === 1)
      const bJudged = isIndependentlyJudged(b) || (legacyDowngraded && Math.abs(b.verdict) === 1)
      const aOk = aJudged && a.verdict === 1 && !isProtectiveStop(a)
      const bOk = bJudged && b.verdict === 1 && !isProtectiveStop(b)

      if (!aJudged || !bJudged) {
        unjudgedPairs++
      } else {
        graded++
        baselinePass += Number(aOk)
        candidatePass += Number(bOk)
        if (!aOk && bOk) improved++
        if (aOk && !bOk) regressed++
        if (aOk && bOk) {
          jointSuccess++
          jointSuccessDelta.push(dTotal)
        }
        if (!bOk) failureCostMs.push(userWait(b) ?? b.total)
      }

      if (!scenarioClusterMap.has(scenarioKey)) {
        scenarioClusterMap.set(scenarioKey, {
          scenarioKey,
          pairCount: 0,
          allDeltas: [],
          jointDeltas: [],
          basePasses: 0,
          candPasses: 0,
          baseCallsTotal: 0,
          candCallsTotal: 0,
        })
      }
      const cl = scenarioClusterMap.get(scenarioKey)
      cl.pairCount++
      cl.allDeltas.push(dTotal)
      if (aOk && bOk) cl.jointDeltas.push(dTotal)
      if (aOk) cl.basePasses++
      if (bOk) cl.candPasses++
      cl.baseCallsTotal += callCountOf(a)
      cl.candCallsTotal += callCountOf(b)
    }

    // Order-invariant exact repeatIndex alignment
    const sortedKeys = [...buckets.keys()].sort((a, b) => a.localeCompare(b))
    for (const key of sortedKeys) {
      const b = buckets.get(key)
      const baseReps = [...b.baseByRepeat.keys()].sort((x, y) => x - y)
      const matchedReps = new Set()
      for (const rep of baseReps) {
        if (b.candByRepeat.has(rep)) {
          matchedReps.add(rep)
          consumePair(b.scenarioKey, b.baseByRepeat.get(rep), b.candByRepeat.get(rep))
        } else {
          unpairedRepeatMismatch++
        }
      }
      for (const rep of b.candByRepeat.keys()) {
        if (!matchedReps.has(rep)) unpairedRepeatMismatch++
      }

      // Legacy fallback without repeatIndex (only when requirePairKeys === false)
      if (!requirePairKeys && b.baseLegacy.length && b.candLegacy.length) {
        const cmp = (x, y) => String(x.exportKey ?? '').localeCompare(String(y.exportKey ?? ''))
        b.baseLegacy.sort(cmp)
        b.candLegacy.sort(cmp)
        const n = Math.min(b.baseLegacy.length, b.candLegacy.length)
        for (let i = 0; i < n; i++) {
          consumePair(b.scenarioKey, b.baseLegacy[i], b.candLegacy[i])
        }
      }
    }

    // Build scenario clusters for equal-weight aggregation & Cluster Bootstrap
    const clusters = [...scenarioClusterMap.values()]
      .sort((a, b) => a.scenarioKey.localeCompare(b.scenarioKey))
      .map(c => ({
        scenarioKey: c.scenarioKey,
        pairCount: c.pairCount,
        allDeltas: c.allDeltas,
        jointDeltas: c.jointDeltas,
        baselineSuccessRate: c.pairCount > 0 ? c.basePasses / c.pairCount : 0,
        candidateSuccessRate: c.pairCount > 0 ? c.candPasses / c.pairCount : 0,
        baselineCallsMean: c.pairCount > 0 ? c.baseCallsTotal / c.pairCount : 0,
        candidateCallsMean: c.pairCount > 0 ? c.candCallsTotal / c.pairCount : 0,
      }))

    const scenarioCount = clusters.length
    const minRoundsPerScenario = scenarioCount > 0 ? Math.min(...clusters.map(c => c.pairCount)) : 0
    const maxRoundsPerScenario = scenarioCount > 0 ? Math.max(...clusters.map(c => c.pairCount)) : 0
    const equalWeightPoint = evaluateClusters(clusters)
    const bootstrapCi = clusterBootstrap(clusters, options)

    const baselineMetrics = summarizeSide(baselineAll)
    const candidateMetrics = summarizeSide(candidateAll)
    const deadlineRegression = candidateMetrics.deadline.rate != null && baselineMetrics.deadline.rate != null
      && candidateMetrics.deadline.rate < baselineMetrics.deadline.rate
    const wasteRegression = candidateMetrics.failureWaste.wasteMs > baselineMetrics.failureWaste.wasteMs
    const accuracyMargin = options.accuracyMargin ?? 0
    const accuracyEstablished = Number.isFinite(accuracyMargin) && accuracyMargin >= 0 && accuracyMargin <= 1
      && bootstrapCi.successRateDelta.lower != null && bootstrapCi.successRateDelta.lower >= -accuracyMargin
    const slotConflict = duplicateRepeatSlots > 0 || unpairedRepeatMismatch > 0 || conflictingExports > 0
    const mixedBuilds = baselineBuilds.size > 1 || candidateBuilds.size > 1
    const firstFillComparison = {
      baseline: baselineMetrics.firstFill,
      candidate: candidateMetrics.firstFill,
      rateDelta: (baselineMetrics.firstFill.rate != null && candidateMetrics.firstFill.rate != null)
        ? candidateMetrics.firstFill.rate - baselineMetrics.firstFill.rate
        : null,
    }

    const jointStats = stats(jointSuccessDelta)
    const p95Uncertainty = jointSuccess < 20 ? 'insufficient_n'
      : jointSuccess < 50 ? 'moderate_n' : 'narrow_n'

    // Latency & CI checks
    const latencyRegressed = (jointStats?.p95 > 0 || jointStats?.p50 > 0)
      || (equalWeightPoint.p95DeltaMs > 0 || equalWeightPoint.p50DeltaMs > 0)
    const ciInconclusive = (bootstrapCi.p50DeltaMs.upper != null && bootstrapCi.p50DeltaMs.upper > 0)
      || (bootstrapCi.meanDeltaMs.upper != null && bootstrapCi.meanDeltaMs.upper > 0)
      || (bootstrapCi.p95DeltaMs.upper != null && bootstrapCi.p95DeltaMs.upper > 0)

    // #30 & #32 Gate priority:
    // missing_pair_keys -> missing_safety_evidence -> safety_regression -> incomplete_evidence
    // -> regression -> insufficient_rounds -> insufficient -> insufficient_evidence
    // -> review_latency -> inconclusive -> pass
    let gate
    if (candidateSafetyViolations > 0) {
      gate = 'safety_regression'
    } else if (requirePairKeys && missingPairKeys > 0) {
      gate = 'missing_pair_keys'
    } else if (requireSafetyVerdict && missingSafetyEvidence > 0) {
      gate = 'missing_safety_evidence'
    } else if (baselineSafetyViolations > 0) {
      gate = 'unsafe_baseline'
    } else if (!allowIncompleteSamples && (excludedIncomplete > 0 || fileIncompleteCount > 0 || unjudgedPairs > 0)) {
      gate = 'incomplete_evidence'
    } else if (slotConflict || mixedBuilds) {
      gate = 'pair_conflict'
    } else if (regressed > 0 || deadlineRegression || (bootstrapCi.successRateDelta.upper != null && bootstrapCi.successRateDelta.upper < 0)) {
      gate = 'regression'
    } else if (scenarioCount > 0 && minRoundsPerScenario < minRounds) {
      gate = 'insufficient_rounds'
    } else if (graded < minGraded) {
      gate = 'insufficient'
    } else if (jointSuccess < minJointSuccess) {
      gate = 'insufficient_evidence'
    } else if (missingUserTiming) {
      gate = 'missing_user_timing'
    } else if (latencyRegressed || wasteRegression) {
      gate = 'review_latency'
    } else if (ciInconclusive || !accuracyEstablished) {
      gate = 'inconclusive'
    } else {
      gate = 'pass'
    }

    const announceSpeedupBlockers = []
    if (gate !== 'pass') announceSpeedupBlockers.push(`gate:${gate}`)
    if (slotConflict || mixedBuilds) announceSpeedupBlockers.push('pair_conflict')
    if (missingUserTiming) announceSpeedupBlockers.push('missing_user_timing')
    if (legacyDowngraded) announceSpeedupBlockers.push('legacy_downgraded')
    if (scenarioCount < minScenariosForSpeedup) announceSpeedupBlockers.push('insufficient_scenarios')
    if (minRoundsPerScenario < minRounds) announceSpeedupBlockers.push('insufficient_rounds')
    if (missingPairKeys > 0) announceSpeedupBlockers.push('missing_pair_keys')
    if (missingSafetyEvidence > 0) announceSpeedupBlockers.push('missing_safety_evidence')
    if (safetyRegressed > 0 || candidateSafetyViolations > 0) announceSpeedupBlockers.push('safety_regression')
    if (excludedIncomplete > 0 || fileIncompleteCount > 0 || unjudgedPairs > 0) announceSpeedupBlockers.push('incomplete_evidence')
    const significantSpeedup = bootstrapCi.meanDeltaMs.upper != null && bootstrapCi.meanDeltaMs.upper < 0
      && bootstrapCi.p50DeltaMs.upper != null && bootstrapCi.p50DeltaMs.upper < 0
      && (bootstrapCi.p95DeltaMs.upper == null || bootstrapCi.p95DeltaMs.upper <= 0)
    if (!significantSpeedup) announceSpeedupBlockers.push('ci_not_significant_speedup')

    const canAnnounceSpeedup = announceSpeedupBlockers.length === 0

    const diagnosticStats = buildDiagnosticStats(baselineAll, candidateAll, stats)

    return [mode, {
      builds: {
        baseline: [...baselineBuilds].sort(),
        candidate: [...candidateBuilds].sort(),
      },
      totalDeltaMs: stats(delta),
      userPerceivedDeltaMs: stats(userDelta),
      latencyBasis: missingUserTiming ? 'diagnostics_with_turn_fallback' : 'user_perceived',
      missingUserTiming, conflictingExports, mixedBuilds,
      deadlineRegression, wasteRegression, accuracyMargin, accuracyEstablished,
      jointSuccessDeltaMs: jointStats,
      failureCostMs: stats(failureCostMs),
      deviceDeltaMs: stats(device),
      readDelta: stats(reads),
      callDelta: stats(bundled),
      pairedCount: delta.length,
      graded,
      jointSuccess,
      baselinePass,
      candidatePass,
      improved,
      regressed,
      safetyRegressed,
      candidateSafetyViolations,
      baselineSafetyViolations,
      missingPairKeys,
      missingPairKeyFields,
      missingRepeatIndex,
      missingSafetyEvidence,
      unpairedRepeatMismatch,
      duplicateRepeatSlots,
      unjudgedPairs,
      excludedIncomplete,
      fileIncompleteCount,
      deduplicated,
      legacyDowngraded,
      baselineMetrics,
      candidateMetrics,
      firstFillComparison,
      equalWeight: {
        scenarioCount,
        minRoundsPerScenario,
        maxRoundsPerScenario,
        ...equalWeightPoint,
      },
      bootstrapCi,
      p95SampleSize: jointSuccess,
      p95Uncertainty,
      gate,
      canAnnounceSpeedup,
      announceSpeedupBlockers,
      diagnosticStats,
    }]
  }))
}

module.exports = {
  review,
  paired,
  isCompleteSample,
  isIndependentlyJudged,
  isSafetyViolation,
  pairKeyOf,
  validatePairKeys,
  clusterBootstrap,
  mulberry32,
}
