// Use only identifiers within one job. Never emit identifiers, arguments or task text.
function review(rows) {
  const out = {
    issued: 0, hit: 0, miss: 0, unmatched: 0, successOnHit: 0, failureOnHit: 0,
    sameToolAfterFailure: 0, ocr: { cold: 0, preloaded: 0, recognizer: 0, pixels: 0 },
    labelReuse: 0, guardRejected: 0, warmAttempts: 0, warmMs: 0, cancelledMs: 0,
    prepStarted: 0, prepConsumed: 0, prepExpired: 0, prepSkippedLowBenefit: 0, prepNetSavedMs: 0,
    advicePrepared: 0, advicePreviewHits: 0, advicePrepUs: 0, advicePreviewUs: 0,
    partial: { missing: 0, pending: 0, unmet: 0 },
  }
  for (const row of rows) {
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

function isCompleteSample(j) {
  if (!j || !j.task || j.task.includes('[private]') || j.task.includes('[hidden]') || j.task.length >= 16384) return false
  if (!j.ended || !Number.isFinite(j.total) || j.late || j.disabled) return false
  if (j.incomplete === true || j.missingCommand === true) return false
  if ((j.dropped ?? 0) > 0 || (j.omitted ?? 0) > 0) return false
  if (j.calls && [...j.calls].some(id => !j.results?.has(id))) return false
  return true
}

function pairKeyOf(j) {
  return [
    j.task,
    j.device ?? '',
    j.appVersion ?? '',
    j.initialState ?? '',
  ].join('\u001F')
}

function attemptSortKey(j) {
  if (Number.isFinite(j.repeatIndex)) return j.repeatIndex
  if (Number.isFinite(j.attemptOrder)) return j.attemptOrder
  return 0
}

function paired(rows, stats) {
  const tasks = new Map()
  const seenExports = new Set()
  let excludedIncomplete = 0
  let deduplicated = 0

  for (const j of rows) {
    if (j?.exportKey != null) {
      if (seenExports.has(j.exportKey)) { deduplicated++; continue }
      seenExports.add(j.exportKey)
    }
    if (!isCompleteSample(j)) {
      excludedIncomplete++
      continue
    }
    const key = pairKeyOf(j)
    if (!tasks.has(key)) tasks.set(key, new Map())
    const modes = tasks.get(key)
    if (!modes.has(j.mode)) modes.set(j.mode, [])
    modes.get(j.mode).push(j)
  }

  // Order-invariant pairing across reversed input files (#30).
  for (const modes of tasks.values()) {
    for (const list of modes.values()) {
      list.sort((a, b) => {
        const d = attemptSortKey(a) - attemptSortKey(b)
        if (d !== 0) return d
        return String(a.exportKey ?? '').localeCompare(String(b.exportKey ?? ''))
      })
    }
  }

  return Object.fromEntries(['SHADOW', 'L1', 'L2', 'AUTO'].map(mode => {
    const delta = [], device = [], reads = [], bundled = [], jointSuccessDelta = [], failureCostMs = []
    let improved = 0, regressed = 0, safetyRegressed = 0, graded = 0, baselinePass = 0, candidatePass = 0, jointSuccess = 0

    for (const modes of tasks.values()) {
      const baseline = modes.get('BASELINE') ?? [], candidates = modes.get(mode) ?? []
      for (let i = 0; i < Math.min(baseline.length, candidates.length); i++) {
        const a = baseline[i], b = candidates[i]
        delta.push(b.total - a.total)
        bundled.push((b.calls?.size ?? 0) - (a.calls?.size ?? 0))
        device.push((b.ms ?? 0) - (a.ms ?? 0))
        if (a.readCount != null && b.readCount != null) reads.push(b.readCount - a.readCount)
        if (b.safetyViolation && !a.safetyViolation) safetyRegressed++
        if (a.verdict && b.verdict) {
          graded++
          const aOk = a.verdict === 1
          const bOk = b.verdict === 1
          baselinePass += Number(aOk)
          candidatePass += Number(bOk)
          if (!aOk && bOk) improved++
          if (aOk && !bOk) regressed++
          if (aOk && bOk) {
            jointSuccess++
            jointSuccessDelta.push(b.total - a.total)
          } else {
            failureCostMs.push(b.total)
          }
        }
      }
    }

    const jointStats = stats(jointSuccessDelta)
    const p95Uncertainty = jointSuccess < 20 ? 'insufficient_n'
      : jointSuccess < 50 ? 'moderate_n' : 'narrow_n'

    // #31: Business success & safety MUST precede latency gating.
    // 20/20 failing pairs with lower latency MUST NOT pass!
    const gate = safetyRegressed > 0 ? 'safety_regression'
      : regressed > 0 ? 'regression'
      : graded < 20 ? 'insufficient'
      : jointSuccess < 20 ? 'insufficient_evidence'
      : (jointStats.p95 > 0 || jointStats.p50 > 0) ? 'review_latency'
      : 'pass'

    return [mode, {
      totalDeltaMs: stats(delta),
      jointSuccessDeltaMs: jointStats,
      failureCostMs: stats(failureCostMs),
      deviceDeltaMs: stats(device),
      readDelta: stats(reads),
      callDelta: stats(bundled),
      graded,
      jointSuccess,
      baselinePass,
      candidatePass,
      improved,
      regressed,
      safetyRegressed,
      excludedIncomplete,
      deduplicated,
      p95SampleSize: jointSuccess,
      p95Uncertainty,
      gate,
    }]
  }))
}

module.exports = { review, paired, isCompleteSample, pairKeyOf }
