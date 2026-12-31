// Structural evidence only: no raw selectors, queries, plan values or task text in output.

const { isIndependentlyJudged } = require('./PredictionReview.cjs')

const DEFAULT_MATCH_WINDOW_MS = 15000
const DEFAULT_READY_WINDOW_MS = 30000
const DEFAULT_LOOKBACK_STEPS = 4

function defaultStats(numbers) {
  const a = numbers.filter(Number.isFinite).sort((x, y) => x - y)
  const p = q => a[Math.ceil(q * a.length) - 1] ?? null
  return { samples: a.length, p50: p(0.5), p90: p(0.9), p95: p(0.95), max: a.at(-1) ?? null }
}

function isTruthyFlag(v) {
  return v === true || v === 'true' || v === 1 || v === '1'
}

function isFalsyFlag(v) {
  return v === false || v === 'false' || v === 0 || v === '0'
}

function pkgOf(callObj, detailObj, metaObj) {
  const raw = metaObj?.pkg_digest ?? detailObj?.pkg_digest ?? callObj?.pkg_digest
    ?? metaObj?.package ?? detailObj?.package ?? callObj?.package ?? callObj?.pkg ?? null
  if (raw == null) return null
  const s = String(raw).trim()
  return s.length > 0 ? s : null
}

function extractPlanActions(o) {
  const names = prefix => Array.from({ length: 16 }, (_, k) => o[prefix + k])
    .filter(Boolean)
    .map(a => String(a).toLowerCase())
  const actual = names('plan_action_')
  if (actual.length) return actual
  const requested = names('requested_action_')
  if (requested.length) return requested
  const stepKinds = Array.from({ length: 16 }, (_, k) => o['step_' + (k + 1) + '_kind'])
    .filter(Boolean)
    .map(a => String(a).toLowerCase())
  return stepKinds
}

function findFirstFillStep(o) {
  for (let k = 1; k <= 16; k++) {
    const kind = o['step_' + k + '_kind']
    if (!kind) continue
    const lower = String(kind).toLowerCase()
    if (lower === 'fill' || lower === 'type') {
      const res = o['step_' + k + '_result']
      return { index: k, kind: lower, result: res ?? null }
    }
  }
  return null
}

function hasFillCapability(callObj, detailObj) {
  if (callObj.name === 'phone.type') return true
  if (callObj.name === 'phone.run') {
    if (Number(detailObj.plan_fill_count) > 0) return true
    if (detailObj.fill_verified != null || detailObj.field_committed != null || detailObj.query_readback != null) return true
    if (isTruthyFlag(detailObj.local_skip_write) || isTruthyFlag(detailObj.fill_skip_same_value) || isTruthyFlag(detailObj.batch_skip_write)) return true
    if (detailObj.local_stage != null || detailObj.local_flow != null) return true
    if (Number(detailObj.batch_verified_fields) > 0) return true
    if (findFirstFillStep(detailObj) != null) return true
    const actions = extractPlanActions(detailObj)
    if (actions.some(a => a === 'fill' || a === 'type')) return true
  }
  return false
}

function isSearchEntryCall(j, callObj, detailObj) {
  return isTruthyFlag(detailObj.local_prepared)
    || isTruthyFlag(detailObj.local_ready)
    || isTruthyFlag(detailObj.local_entry_tapped)
    || isTruthyFlag(detailObj.plan_search_entry)
    || detailObj.hint_kind === 'search_fill'
    || j.searchHints?.has(callObj.call) === true
}

function judgeFirstFillAttempt(j, callObj, detailObj) {
  // 1. Same-value skip is tracked separately and NEVER mixed into first-fill denominator.
  if (isTruthyFlag(detailObj.local_skip_write)
    || isTruthyFlag(detailObj.fill_skip_same_value)
    || isTruthyFlag(detailObj.batch_skip_write)) {
    return { status: 'skippedSameValue', evidence: 'skip_same_value' }
  }

  // 2. Explicit fill_verified takes top precedence (independent of subsequent Enter/See timeout).
  if (isTruthyFlag(detailObj.fill_verified)) {
    return { status: 'ok', evidence: 'fill_verified' }
  }
  if (isFalsyFlag(detailObj.fill_verified)) {
    return { status: 'failed', evidence: 'fill_verified' }
  }

  // 3. field_committed && query_readback
  const committed = detailObj.field_committed
  const readback = detailObj.query_readback
  if (committed != null || readback != null) {
    const commitOk = isTruthyFlag(committed)
    const readbackOk = isTruthyFlag(readback) || readback === 'matched' || readback === 'ok'
    if (commitOk && readbackOk) {
      return { status: 'ok', evidence: 'field_committed_readback' }
    }
    if (isFalsyFlag(committed) || isFalsyFlag(readback) || readback === 'mismatch' || readback === 'failed') {
      return { status: 'failed', evidence: 'field_committed_readback' }
    }
  }

  // 4. local_stage
  if (typeof detailObj.local_stage === 'string' && detailObj.local_stage.length > 0) {
    const st = detailObj.local_stage.toLowerCase()
    if (['filled', 'submitted', 'verified', 'readback', 'committed'].includes(st)) {
      return { status: 'ok', evidence: 'local_stage' }
    }
    if (['focus_failed', 'write_failed', 'readback_failed', 'failed', 'error'].includes(st)) {
      return { status: 'failed', evidence: 'local_stage' }
    }
  }

  // 5. batch_verified_fields > 0
  if (Number(detailObj.batch_verified_fields) > 0) {
    return { status: 'ok', evidence: 'batch_verified_fields' }
  }

  // 6. step_k_kind === 'Fill' && step_k_result === 'ok'
  const fillStep = findFirstFillStep(detailObj)
  if (fillStep && fillStep.result != null) {
    return {
      status: fillStep.result === 'ok' ? 'ok' : 'failed',
      evidence: 'step_fill',
    }
  }

  // 7. Truncated/incomplete log without explicit fill evidence -> unknown
  const jobIncomplete = j.incompleteSample === true || j.incomplete === true || j.fileIncomplete === true
    || (j.dropped ?? 0) > 0 || (j.omitted ?? 0) > 0 || (j.omittedCount ?? 0) > 0
    || isTruthyFlag(detailObj.log_truncated) || isTruthyFlag(detailObj.omitted)
  const outcome = j.outcomes?.get(callObj.call)
  if (jobIncomplete || outcome == null) {
    return { status: 'unknown', evidence: 'incomplete_or_missing' }
  }

  // 8. Legacy fallback when older export lacks dedicated first-fill fields
  return {
    status: outcome === 'ok' ? 'ok' : 'failed',
    evidence: 'legacy_outcome',
    legacyFallback: true,
  }
}

/**
 * #08: Search-segment state machine for first-fill accuracy and continuous search segments.
 * Decouples first-fill success from downstream Enter/See timeouts and isolates across app switches.
 */
function evaluateFirstFill(rows, statsFn = defaultStats, options = {}) {
  const readyWindowMs = options.readyWindowMs ?? DEFAULT_READY_WINDOW_MS
  let segments = 0
  let ok = 0
  let failed = 0
  let skippedSameValue = 0
  let noAttempt = 0
  let unknown = 0
  let legacyFallback = 0
  let entryToReadback = 0
  let tapOnlyOpportunityLoss = 0
  let crossAppIsolated = 0
  const readbackMs = []
  const handoffMs = []
  const evidenceBreakdown = {
    fill_verified: 0,
    field_committed_readback: 0,
    local_stage: 0,
    batch_verified_fields: 0,
    step_fill: 0,
    legacy_outcome: 0,
  }

  for (const j of rows ?? []) {
    const seq = j.sequence ?? []
    let activeSeg = null
    let currentPkg = null

    const finalizeSegment = seg => {
      if (!seg) return
      segments++
      if (!seg.attempted) {
        if (seg.jobIncomplete) {
          unknown++
        } else {
          noAttempt++
        }
        if (seg.sawTapOnly) tapOnlyOpportunityLoss++
      }
    }

    const jobIncomplete = j.incompleteSample === true || j.incomplete === true || j.fileIncomplete === true
      || (j.dropped ?? 0) > 0 || (j.omitted ?? 0) > 0 || (j.omittedCount ?? 0) > 0

    for (const x of seq) {
      const o = j.details?.get(x.call) ?? {}
      const returned = j.returns?.get(x.call)
      const callPkg = pkgOf(x, o)

      // Strict app boundary isolation on phone.open, batch_transition==='app', or package change.
      const isAppSwitch = x.name === 'phone.open' || o.batch_transition === 'app'
        || (callPkg != null && currentPkg != null && callPkg !== currentPkg)
      if (isAppSwitch) {
        if (activeSeg) {
          crossAppIsolated++
          finalizeSegment(activeSeg)
          activeSeg = null
        }
        currentPkg = callPkg
      } else if (callPkg != null && currentPkg == null) {
        currentPkg = callPkg
      }

      // Expire open segment if outside ready window
      if (activeSeg && Number.isFinite(activeSeg.readyAt) && Number.isFinite(x.at)
        && (x.at - activeSeg.readyAt) >= readyWindowMs) {
        finalizeSegment(activeSeg)
        activeSeg = null
      }

      // Check fill attempt first if an active segment is open (or standalone fill call without prior ready)
      const isFill = hasFillCapability(x, o)
      if (isFill) {
        if (activeSeg && activeSeg.attempted) {
          // Subsequent retry in the same segment does not overwrite first-fill verdict;
          // if a brand-new segment started via entry marker, finalize previous first.
        } else {
          const seg = activeSeg ?? {
            readyAt: Number.isFinite(x.at) ? x.at : null,
            pkg: callPkg ?? currentPkg,
            hasEntry: isSearchEntryCall(j, x, o),
            attempted: false,
            sawTapOnly: false,
            jobIncomplete,
          }
          // Check cross-app safety against segment's recorded package
          if (seg.pkg && callPkg && seg.pkg !== callPkg) {
            crossAppIsolated++
            finalizeSegment(seg)
            activeSeg = null
            // Treat this fill as standalone in new app
            const standaloneSeg = {
              readyAt: Number.isFinite(x.at) ? x.at : null,
              pkg: callPkg,
              hasEntry: false,
              attempted: true,
              sawTapOnly: false,
              jobIncomplete,
            }
            const res = judgeFirstFillAttempt(j, x, o)
            recordJudgment(res, standaloneSeg, x, o, returned)
            segments++
            currentPkg = callPkg
            continue
          }

          seg.attempted = true
          seg.sawTapOnly = false
          const res = judgeFirstFillAttempt(j, x, o)
          recordJudgment(res, seg, x, o, returned)
          segments++
          activeSeg = null
          continue
        }
      }

      // Track tap-only opportunity loss when search entry/hint was prepared but only phone.tap arrived
      if (activeSeg && !activeSeg.attempted && x.name === 'phone.tap') {
        activeSeg.sawTapOnly = true
      }

      // Start new search segment when entry / prepared / search_fill hint appears (including in phone.open return!)
      if (isSearchEntryCall(j, x, o) && !activeSeg) {
        activeSeg = {
          readyAt: Number.isFinite(returned) ? returned : (Number.isFinite(x.at) ? x.at : null),
          pkg: callPkg ?? currentPkg,
          hasEntry: true,
          attempted: false,
          sawTapOnly: false,
          jobIncomplete,
        }
      }
    }

    if (activeSeg) {
      finalizeSegment(activeSeg)
    }
  }

  function recordJudgment(res, seg, x, o, returned) {
    if (res.status === 'skippedSameValue') {
      skippedSameValue++
      return
    }
    if (res.status === 'unknown') {
      unknown++
      return
    }
    if (res.legacyFallback) legacyFallback++
    if (Object.hasOwn(evidenceBreakdown, res.evidence)) {
      evidenceBreakdown[res.evidence]++
    }
    if (res.status === 'ok') {
      ok++
      const explicitReadback = Number(o.fill_readback_ms)
      if (Number.isFinite(explicitReadback) && explicitReadback >= 0) {
        readbackMs.push(explicitReadback)
      } else if (seg.hasEntry && Number.isFinite(seg.readyAt) && Number.isFinite(returned) && returned >= seg.readyAt) {
        readbackMs.push(returned - seg.readyAt)
      } else if (Number.isFinite(Number(o.local_total_ms)) && Number(o.local_total_ms) >= 0) {
        readbackMs.push(Number(o.local_total_ms))
      }
      if (seg.hasEntry && Number.isFinite(seg.readyAt) && Number.isFinite(returned) && returned >= seg.readyAt) {
        handoffMs.push(returned - seg.readyAt)
      }
      const hasReadback = res.evidence === 'fill_verified'
        || res.evidence === 'field_committed_readback'
        || res.evidence === 'local_stage'
        || res.evidence === 'batch_verified_fields'
        || Number.isFinite(explicitReadback)
      if (seg.hasEntry || hasReadback) {
        entryToReadback++
      }
    } else {
      failed++
    }
  }

  const attempts = ok + failed
  return {
    segments,
    attempts,
    ok,
    failed,
    rate: attempts > 0 ? ok / attempts : null,
    skippedSameValue,
    noAttempt,
    unknown,
    legacyFallback,
    fillReadbackMs: statsFn(readbackMs),
    handoffMs: statsFn(handoffMs),
    continuousSearchSegments: {
      total: segments,
      entryToReadback,
      tapOnlyOpportunityLoss,
      crossAppIsolated,
    },
    evidenceBreakdown,
  }
}

function emptyMatches() {
  return { direct: 0, delayed: 0, equivalent: 0, partial: 0, different: 0, unknown: 0, none: 0, truncated: 0 }
}

function emptyFunnel() {
  return {
    eligible: 0,
    generated: 0,
    enqueued: 0,
    stageMatched: 0,
    executedVerified: 0,
    goalSucceeded: 0,
  }
}

const defaultActionSequence = {
  fill_only: ['fill'],
  live_search_fill: ['fill', 'see'],
  search_fill: ['fill', 'enter', 'see'],
  form_fill: ['fill', 'fill'],
}

function normalizedSequence(value) {
  if (value == null) return null
  const actions = Array.isArray(value) ? value : String(value).split(',')
  return actions.map(x => String(x).trim().toLowerCase())
}

function classifyActionMatch(hint, targetCall, targetDetail, actions, adjacent) {
  const { toolKey, stage, suggestedActions } = hint
  const sameTool = { type: 'phone.type', run: 'phone.run', list: 'phone.read_list' }[toolKey] === targetCall.name
  const direct = adjacent ? 'direct' : 'delayed'
  if (toolKey === 'list') return sameTool ? direct : 'different'
  const expected = suggestedActions ?? (Object.hasOwn(defaultActionSequence, stage) ? defaultActionSequence[stage] : null)
  if (!expected?.length || expected.some(a => !a)) return 'unknown'

  if (targetCall.name === 'phone.type') {
    const enter = targetDetail.type_enter ?? targetDetail.enter ?? targetDetail.submit
    if (!isTruthyFlag(enter) && !isFalsyFlag(enter)) return 'unknown'
    actions = isTruthyFlag(enter) ? ['fill', 'enter'] : ['fill']
  }
  if (!actions.length) return 'unknown'
  if (sameTool && actions.join() === expected.join()) return direct
  // Explicit WAIT_UNTIL and assertions have observable conditions. Only the
  // unconditional sleep is ignorable. Never reorder taps, commits or checks.
  const actual = actions.filter(a => a !== 'wait')
  const wanted = expected.filter(a => a !== 'wait')
  if (actual.length && actual.join() === wanted.join()) return 'equivalent'
  if (actual.length && actual.length < wanted.length && actual.every((a, i) => a === wanted[i])) return 'partial'
  return 'different'
}

function collectHintsForCall(j, callObj) {
  const cid = callObj.call
  const detail = j.details?.get(cid) ?? {}
  const meta = j.hintMeta?.get(cid) ?? {}
  const tools = new Set()

  const recFlags = j.recommendations?.get(cid)
  if (recFlags) {
    for (const k of recFlags) if (['type', 'run', 'list'].includes(k)) tools.add(k)
  }
  if (j.formHints?.has(cid)) tools.add('run')
  if (j.searchHints?.has(cid)) tools.add('type')
  if (meta.plan_hint_sent || meta.batch_hint_sent) tools.add('run')
  if (meta.type_hint_sent || meta.search_hint_sent) tools.add('type')
  if (meta.collection_hint_sent) tools.add('list')
  if (Array.isArray(meta.generated_tools)) {
    for (const k of meta.generated_tools) if (['type', 'run', 'list'].includes(k)) tools.add(k)
  }
  if (!tools.size && j.batchCandidates?.has(cid) && (isTruthyFlag(detail.plan_hint) || isTruthyFlag(detail.hint_generated))) {
    tools.add('run')
  }
  if (!tools.size && isTruthyFlag(detail.hint_truncated)) {
    const fallbackTool = detail.hint_tool ?? (detail.hint_kind === 'collection' ? 'list' : 'run')
    if (['type', 'run', 'list'].includes(fallbackTool)) tools.add(fallbackTool)
  }

  if (!tools.size) return []

  const truncated = isTruthyFlag(meta.truncated) || isTruthyFlag(meta.omitted)
    || isTruthyFlag(detail.hint_truncated) || isTruthyFlag(detail.omitted)
    || j.truncatedHints?.has(cid) === true

  let sent
  if (meta.sent !== undefined) {
    sent = meta.sent === true
  } else if (j.sent instanceof Set) {
    sent = j.sent.has(cid)
  } else {
    sent = j.returns?.has(cid) === true
  }

  const pkg = pkgOf(callObj, detail, meta)
  const hintId = meta.hint_id ?? detail.hint_id ?? null
  const paramDigest = meta.param_digest ?? detail.hint_param_digest ?? null
  const stage = meta.stage ?? detail.hint_stage ?? detail.stage ?? j.batchCandidates?.get(cid) ?? null
  const retAt = j.returns?.get(cid)

  return [...tools].map(toolKey => ({
    call: cid,
    toolKey,
    truncated,
    sent,
    enqueued: sent && !truncated,
    pkg,
    hintId,
    paramDigest: meta[toolKey + '_hint_param_digest'] ?? paramDigest,
    suggestedActions: normalizedSequence(meta[toolKey + '_hint_actions'] ?? meta.hint_actions ?? detail.hint_actions),
    stage: meta[toolKey + '_hint_stage'] ?? stage ?? (toolKey === 'list' ? 'list_read' : null),
    retAt,
    detail,
    meta,
  }))
}

function canTargetMatchTool(toolKey, hintStage, targetCall) {
  if (toolKey === 'list') return targetCall.name === 'phone.read_list'
  if (toolKey === 'type') return targetCall.name === 'phone.type' || targetCall.name === 'phone.run'
  if (toolKey === 'run') {
    if (targetCall.name === 'phone.run') return true
    if (targetCall.name === 'phone.type' && ['search_fill','live_search_fill','fill_only'].includes(hintStage)) return true
    return false
  }
  return false
}

function checkIdentityIntegrity(hint, targetCall, targetDetail, jobIncomplete, options) {
  const reasons = []
  const targetPkg = pkgOf(targetCall, targetDetail)
  const targetParamDigest = targetDetail.plan_param_digest ?? targetDetail.param_digest ?? null
  const targetStage = targetDetail.plan_stage ?? targetDetail.stage ?? null
  const requireIdentity = options.requireIdentity !== false

  if (jobIncomplete) reasons.push('incomplete_log')
  if (!Number.isFinite(targetCall.at)) reasons.push('missing_request_time')
  if (!Number.isFinite(hint.retAt)) reasons.push('missing_return_time')

  // Package identity check: cross-app is hard mismatch (handled before here); missing pkg -> unknown.
  if (requireIdentity) {
    if (!hint.pkg || !targetPkg) {
      reasons.push('missing_package')
    }
    const hasReliableId = Boolean(hint.hintId && hint.stage)
    if (!hasReliableId) {
      reasons.push('missing_identity')
    }
    if (!hint.paramDigest || !targetParamDigest) {
      reasons.push('missing_param_digest')
    }
    if (hint.hintId && targetDetail.request_hint_id != null && String(targetDetail.request_hint_id) !== String(hint.hintId)) {
      return { status: 'mismatch', reason: 'hint_id_mismatch' }
    }
  }

  if (hint.paramDigest && targetParamDigest && String(hint.paramDigest) !== String(targetParamDigest)) {
    return { status: 'different', reason: 'param_digest_mismatch' }
  }
  if (hint.stage && targetStage && String(hint.stage) !== String(targetStage)
    && !(['filled', 'submitted', 'verified'].includes(String(targetStage)) && hint.stage === 'search_fill')) {
    return { status: 'different', reason: 'stage_mismatch' }
  }

  if (reasons.length > 0) {
    return { status: 'unknown', reasons }
  }
  return { status: 'ok', reasons: [] }
}

/**
 * #29: Unified 1-to-1 recommendation behavior attribution engine.
 * Reused by both BatchReview.cjs and SessionMetrics.cjs.
 */
function attributeRecommendations(rows, options = {}) {
  const statsFn = options.stats ?? defaultStats
  const windowMs = options.windowMs ?? DEFAULT_MATCH_WINDOW_MS
  const lookbackSteps = options.lookbackSteps ?? DEFAULT_LOOKBACK_STEPS

  const byTool = {
    type: { matches: emptyMatches(), funnel: emptyFunnel(), calls: 0, unsent: 0, adjacentCall: 0, executedOk: 0, goalPassed: 0, unknownReasons: {} },
    run: { matches: emptyMatches(), funnel: emptyFunnel(), calls: 0, unsent: 0, adjacentCall: 0, executedOk: 0, goalPassed: 0, unknownReasons: {} },
    list: { matches: emptyMatches(), funnel: emptyFunnel(), calls: 0, unsent: 0, adjacentCall: 0, executedOk: 0, goalPassed: 0, unknownReasons: {} },
  }
  const totalMatches = emptyMatches()
  const totalFunnel = emptyFunnel()
  const totalUnknownReasons = {}
  const stages = {
    fill_only: { sent: 0, nextRun: 0, nextRunOk: 0, matched: 0, executedOk: 0, goalPassed: 0 },
    live_search_fill: { sent: 0, nextRun: 0, nextRunOk: 0, matched: 0, executedOk: 0, goalPassed: 0 },
    form_fill: { sent: 0, nextRun: 0, nextRunOk: 0, matched: 0, executedOk: 0, goalPassed: 0 },
    search_fill: { sent: 0, nextRun: 0, nextRunOk: 0, matched: 0, executedOk: 0, goalPassed: 0 },
  }
  const arms = new Map()

  let totalAdjacent = 0
  let totalExecutedOk = 0
  let totalGoalPassed = 0

  const addReason = (toolBucket, reason) => {
    toolBucket.unknownReasons[reason] = (toolBucket.unknownReasons[reason] ?? 0) + 1
    totalUnknownReasons[reason] = (totalUnknownReasons[reason] ?? 0) + 1
  }

  const getArm = armName => {
    const key = armName === 'treatment' || armName === 'control' ? armName : 'unassigned'
    if (!arms.has(key)) {
      arms.set(key, {
        sessions: 0,
        emitted: 0,
        truncated: 0,
        matched: 0,
        executedOk: 0,
        goalPassed: 0,
        graded: 0,
        passed: 0,
        totals: [], waits: [],
        calls: [],
      })
    }
    return arms.get(key)
  }

  for (const j of rows ?? []) {
    const seq = j.sequence ?? []
    const jobIncomplete = j.incompleteSample === true || j.incomplete === true || j.fileIncomplete === true
      || (j.dropped ?? 0) > 0 || (j.omitted ?? 0) > 0 || (j.omittedCount ?? 0) > 0

    // Eligibility counts from job opportunities
    const opp = j.opportunities ?? {}
    byTool.type.funnel.eligible += Number(opp.type ?? opp.search ?? 0)
    byTool.run.funnel.eligible += Number(opp.run ?? 0)
    byTool.list.funnel.eligible += Number(opp.list ?? 0)
    totalFunnel.eligible += Number(opp.type ?? opp.search ?? 0) + Number(opp.run ?? 0) + Number(opp.list ?? 0)

    const arm = getArm(j.hintArm)
    arm.sessions++
    if (isIndependentlyJudged(j)) {
      arm.graded++
      if (j.verdict === 1) arm.passed++
    }
    if (Number.isFinite(j.total)) arm.totals.push(j.total)
    if (Number.isFinite(j.userPerceivedElapsedMs) && j.userPerceivedElapsedMs >= 0) arm.waits.push(j.userPerceivedElapsedMs)
    arm.calls.push(j.calls?.size ?? seq.length)

    // Pre-index hints per sequence index
    const hintsByIndex = new Map()
    const allEnqueuedHints = []

    for (const [idx, x] of seq.entries()) {
      if (x.name === 'phone.type') byTool.type.calls++
      if (x.name === 'phone.run') byTool.run.calls++
      if (x.name === 'phone.read_list') byTool.list.calls++

      const hints = collectHintsForCall(j, x)
      if (!hints.length) continue
      const enqueuedHere = []
      for (const h of hints) {
        const tb = byTool[h.toolKey]
        tb.funnel.generated++
        totalFunnel.generated++
        if (h.truncated) {
          tb.matches.truncated++
          totalMatches.truncated++
          arm.truncated++
          continue
        }
        if (!h.sent) {
          tb.unsent++
          continue
        }
        tb.funnel.enqueued++
        totalFunnel.enqueued++
        arm.emitted++
        if (h.toolKey === 'run' && Object.hasOwn(stages, h.stage)) {
          stages[h.stage].sent++
        }
        const entry = { ...h, seqIndex: idx, hintKey: `${h.call}:${h.toolKey}` }
        enqueuedHere.push(entry)
        allEnqueuedHints.push(entry)
      }
      if (enqueuedHere.length) hintsByIndex.set(idx, enqueuedHere)
    }

    const usedHints = new Set()
    const claimedCalls = new Set()

    // Attribute target calls (nearest-hint-first, strict 1-to-1, phone.open fix included)
    for (let i = 0; i < seq.length; i++) {
      const target = seq[i]
      if (!['phone.run', 'phone.type', 'phone.read_list'].includes(target.name)) continue
      if (claimedCalls.has(target.call)) continue

      const to = j.details?.get(target.call) ?? {}
      const targetPkg = pkgOf(target, to)
      let matchedHint = null

      for (let k = i - 1; k >= Math.max(0, i - lookbackSteps); k--) {
        const cand = seq[k]
        if (cand.isolated || target.isolated || cand.late || target.late ||
            ['task','turn','generation'].some(key => cand[key] != null && target[key] != null && cand[key] !== target[key])) break
        const co = j.details?.get(cand.call) ?? {}
        const candHints = hintsByIndex.get(k) ?? []

        // #08 FIX: Check whether `cand` itself emitted a hint BEFORE breaking on phone.open / app switch!
        // Because phone.open returns the NEW app's first screen, its own hint belongs to the new app,
        // while any hint BEFORE phone.open belongs to the previous app and MUST be blocked.
        let foundInCand = null
        // Prefer exact tool match first (e.g. run->run, type->type, list->list), then equivalent tool
        const sortedHints = [...candHints].sort((a, b) => {
          const exactA = (a.toolKey === 'run' && target.name === 'phone.run')
            || (a.toolKey === 'type' && target.name === 'phone.type')
            || (a.toolKey === 'list' && target.name === 'phone.read_list') ? 0 : 1
          const exactB = (b.toolKey === 'run' && target.name === 'phone.run')
            || (b.toolKey === 'type' && target.name === 'phone.type')
            || (b.toolKey === 'list' && target.name === 'phone.read_list') ? 0 : 1
          return exactA - exactB
        })

        for (const h of sortedHints) {
          if (usedHints.has(h.hintKey)) continue
          if (!canTargetMatchTool(h.toolKey, h.stage, target)) continue
          if (h.pkg && targetPkg && h.pkg !== targetPkg) continue
          if (Number.isFinite(h.retAt) && Number.isFinite(target.at)) {
            if (target.at < h.retAt || (target.at - h.retAt) > windowMs) continue
          }
          foundInCand = h
          break
        }

        if (foundInCand) {
          matchedHint = foundInCand
          break
        }

        // Now block crossing app boundary to older calls
        if (cand.name === 'phone.open' || co.batch_transition === 'app') break
        const candPkg = pkgOf(cand, co)
        if (candPkg && targetPkg && candPkg !== targetPkg) break
      }

      if (!matchedHint) continue

      const tb = byTool[matchedHint.toolKey]
      const adjacent = matchedHint.seqIndex === i - 1
      const actions = target.name === 'phone.run' ? extractPlanActions(to) : []
      const idCheck = checkIdentityIntegrity(matchedHint, target, to, jobIncomplete, options)

      if (idCheck.status === 'mismatch') continue

      usedHints.add(matchedHint.hintKey)
      claimedCalls.add(target.call)

      let category
      if (idCheck.status === 'unknown') {
        category = 'unknown'
        for (const r of idCheck.reasons) addReason(tb, r)
      } else if (idCheck.status === 'different') {
        category = 'different'
      } else {
        category = classifyActionMatch(matchedHint, target, to, actions, adjacent)
        if (category === 'unknown') addReason(tb, 'missing_actions')
      }

      tb.matches[category]++
      totalMatches[category]++

      const isMatchedAction = ['direct', 'delayed', 'equivalent'].includes(category)
      const isAllowedForOutcome = isMatchedAction

      if (adjacent && isAllowedForOutcome) {
        tb.adjacentCall++
        totalAdjacent++
      }

      if (isMatchedAction) {
        tb.funnel.stageMatched++
        totalFunnel.stageMatched++
        arm.matched++
      }

      const stageBucket = matchedHint.toolKey === 'run' && Object.hasOwn(stages, matchedHint.stage)
        ? stages[matchedHint.stage] : null
      if (stageBucket && isMatchedAction) stageBucket.matched++
      if (stageBucket && adjacent && target.name === 'phone.run' && isAllowedForOutcome) stageBucket.nextRun++

      // #08 & #29 RULE: Match action & goal BEFORE counting executedOk and goalPassed.
      // `different` and `unknown` NEVER count toward executedOk or goalPassed!
      if (isAllowedForOutcome) {
        const ok = j.outcomes?.get(target.call) === 'ok'
        if (ok) {
          tb.executedOk++
          totalExecutedOk++
          tb.funnel.executedVerified++
          totalFunnel.executedVerified++
          arm.executedOk++
          if (stageBucket) {
            stageBucket.executedOk++
            if (adjacent && target.name === 'phone.run') stageBucket.nextRunOk++
          }
          if (isIndependentlyJudged(j) && j.verdict === 1 && !j.protectiveStop) {
            tb.goalPassed++
            totalGoalPassed++
            tb.funnel.goalSucceeded++
            totalFunnel.goalSucceeded++
            arm.goalPassed++
            if (stageBucket) stageBucket.goalPassed++
          }
        }
      }
    }

    // Remaining enqueued hints that were never matched
    for (const h of allEnqueuedHints) {
      if (usedHints.has(h.hintKey)) continue
      const tb = byTool[h.toolKey]
      if (jobIncomplete || !Number.isFinite(h.retAt)) {
        tb.matches.unknown++
        totalMatches.unknown++
        if (jobIncomplete) addReason(tb, 'incomplete_log')
        if (!Number.isFinite(h.retAt)) addReason(tb, 'missing_return_time')
      } else {
        tb.matches.none++
        totalMatches.none++
      }
    }
  }

  const rateOf = (matched, enqueued) => (enqueued > 0 ? matched / enqueued : null)
  const matchedSum = m => m.direct + m.delayed + m.equivalent

  const toolsSummary = Object.fromEntries(['type', 'run', 'list'].map(k => {
    const b = byTool[k]
    const enqueued = b.funnel.enqueued
    const matched = matchedSum(b.matches)
    return [k, {
      calls: b.calls,
      eligibleResponses: b.funnel.eligible,
      generated: b.funnel.generated,
      sent: enqueued,
      enqueued,
      truncated: b.matches.truncated,
      unsent: b.unsent,
      direct: b.matches.direct,
      delayed: b.matches.delayed,
      equivalent: b.matches.equivalent,
      partial: b.matches.partial,
      different: b.matches.different,
      unknown: b.matches.unknown,
      none: b.matches.none,
      matches: b.matches,
      funnel: b.funnel,
      adjacentCall: b.adjacentCall,
      executedOk: b.executedOk,
      goalPassed: b.goalPassed,
      unknownReasons: b.unknownReasons,
      behaviorMatchRate: rateOf(matched, enqueued),
      disclaimer: 'behavior_match_not_server_adoption',
    }]
  }))

  const formatArm = a => {
    if (!a) return {
      sessions: 0, emitted: 0, truncated: 0, matched: 0, executedOk: 0, goalPassed: 0,
      graded: 0, passed: 0, behaviorMatchRate: null, passRate: null,
      medianTotalMs: null, medianUserWaitMs: null, timedSessions: 0, meanCalls: null,
    }
    const msStats = statsFn(a.totals)
    return {
      sessions: a.sessions,
      emitted: a.emitted,
      truncated: a.truncated,
      matched: a.matched,
      executedOk: a.executedOk,
      goalPassed: a.goalPassed,
      graded: a.graded,
      passed: a.passed,
      behaviorMatchRate: rateOf(a.matched, a.emitted),
      passRate: a.graded > 0 ? a.passed / a.graded : null,
      medianTotalMs: msStats?.p50 ?? null,
      medianUserWaitMs: statsFn(a.waits)?.p50 ?? null, timedSessions: a.waits.length,
      meanCalls: a.calls.length ? a.calls.reduce((s, v) => s + v, 0) / a.calls.length : null,
    }
  }

  const treatment = formatArm(arms.get('treatment'))
  const control = formatArm(arms.get('control'))
  const unassigned = formatArm(arms.get('unassigned'))
  const diff = (a, b) => (Number.isFinite(a) && Number.isFinite(b) ? a - b : null)
  const recommendationExperiment = {
    comparable: treatment.sessions > 0 && control.sessions > 0 && treatment.graded === treatment.sessions && control.graded === control.sessions,
    interpretation: 'descriptive_only_requires_randomized_assignment_for_causal_effect',
    treatment,
    control,
    unassigned,
    delta: {
      behaviorMatchRate: diff(treatment.behaviorMatchRate, control.behaviorMatchRate),
      passRate: diff(treatment.passRate, control.passRate),
      medianTotalMs: diff(treatment.medianTotalMs, control.medianTotalMs),
      medianUserWaitMs: diff(treatment.medianUserWaitMs, control.medianUserWaitMs),
      meanCalls: diff(treatment.meanCalls, control.meanCalls),
    },
    disclaimer: 'behavior_match_not_server_adoption',
  }

  return {
    matches: totalMatches,
    funnel: {
      total: totalFunnel,
      byTool: {
        type: byTool.type.funnel,
        run: byTool.run.funnel,
        list: byTool.list.funnel,
      },
    },
    tools: toolsSummary,
    stages,
    attribution: {
      emitted: totalFunnel.enqueued,
      truncated: totalMatches.truncated,
      adjacentCall: totalAdjacent,
      executedOk: totalExecutedOk,
      goalPassed: totalGoalPassed,
      behaviorMatchRate: rateOf(matchedSum(totalMatches), totalFunnel.enqueued),
      disclaimer: 'behavior_match_not_server_adoption',
    },
    unknownReasons: totalUnknownReasons,
    recommendationExperiment,
  }
}

function review(rows, stats = defaultStats, options = {}) {
  const screen = [], audit = [], transitions = {}, checks = {}
  let rebound = 0, retries = 0

  for (const j of rows ?? []) {
    const seq = j.sequence ?? []
    for (const x of seq) {
      const o = j.details?.get(x.call) ?? {}
      if (o.batch_transition) transitions[o.batch_transition] = (transitions[o.batch_transition] ?? 0) + 1
      if (o.editor_check) checks[o.editor_check] = (checks[o.editor_check] ?? 0) + 1
      if (o.editor_rebound === 'true') rebound++
      if (o.batch_retry === 'true') retries++
      const returned = j.returns?.get(x.call)
      if (x.name === 'phone.screen' && returned >= x.at) screen.push(returned - x.at)
      if (x.name === 'phone.run') {
        const actions = extractPlanActions(o)
        audit.push({
          job: j.id, call: x.call, mode: o.plan_mode, applied: o.plan_applied, fallback: o.static_fallback,
          reads: o.static_reads, fastSteps: o.static_fast_steps ?? o.static_fast, elapsedMs: o.static_elapsed_ms,
          stop: o.static_stop,
          steps: Object.fromEntries(Object.entries(o).filter(([k]) => /^static_(step|ms)_\d+$/.test(k))),
          ms: j.returns?.get(x.call) - x.at, actions, result: j.outcomes?.get(x.call),
          step: o.invalid_step, reason: o.invalid_reason ?? o.plan_parse_error, field: o.invalid_field,
          normalized: o.plan_normalized === 'true',
        })
      }
    }
  }

  const firstFill = evaluateFirstFill(rows, stats, options)
  const rec = attributeRecommendations(rows, { ...options, stats })

  const groups = new Map()
  for (const j of rows ?? []) if (j.task && j.ended) {
    if (!groups.has(j.task)) groups.set(j.task, [])
    groups.get(j.task).push(j)
  }
  const repeatedTasks = [...groups.values()].filter(g => g.length > 1).map(g => ({
    jobs: g.map(j => j.id), totalMs: stats(g.map(j => j.total)), gapMs: stats(g.map(j => j.commandGaps)),
    commands: stats(g.map(j => j.commands)), runs: stats(g.map(j => j.runs)),
  }))
  const modes = Object.fromEntries(['DYNAMIC', 'STATIC', 'unknown'].map(mode => {
    const runs = audit.filter(a => (a.mode ?? 'unknown') === mode)
    return [mode, {
      requests: runs.length,
      ok: runs.filter(a => a.result === 'ok').length,
      fastSteps: runs.reduce((n, a) => n + Number(a.fastSteps ?? 0), 0),
      probes: runs.reduce((n, a) => n + Number(a.reads ?? 0), 0),
      fallbacks: runs.filter(a => a.fallback).length,
      ms: stats(runs.map(a => a.ms).filter(v => Number.isFinite(v) && v >= 0)),
    }]
  }))

  return {
    modes,
    repeatedTasks,
    structuralMatches: rec.matches,
    attribution: rec.attribution,
    funnel: rec.funnel,
    tools: rec.tools,
    stages: rec.stages,
    unknownReasons: rec.unknownReasons,
    recommendationExperiment: rec.recommendationExperiment,
    plans: audit,
    transitions,
    checks,
    rebound,
    retries,
    firstFill,
    firstPreparedAttempt: {
      samples: firstFill.attempts,
      ok: firstFill.ok,
      failed: firstFill.failed,
      rate: firstFill.rate,
      skippedSameValue: firstFill.skippedSameValue,
      noAttempt: firstFill.noAttempt,
      unknown: firstFill.unknown,
      legacyFallback: firstFill.legacyFallback,
    },
    ms: {
      readyToSuccess: firstFill.fillReadbackMs,
      fillReadback: firstFill.fillReadbackMs,
      screen: stats(screen),
      first: stats((rows ?? []).map(j => j.first)),
      commandGaps: stats((rows ?? []).map(j => j.commandGaps)),
      finish: stats((rows ?? []).map(j => j.finish)),
    },
  }
}

review.review = review
review.evaluateFirstFill = evaluateFirstFill
review.attributeRecommendations = attributeRecommendations
module.exports = review
