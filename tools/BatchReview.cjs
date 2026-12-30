// Structural evidence only: no raw selectors, queries, plan values or task text in output.
function review(rows, stats) {
  const matches = { direct: 0, delayed: 0, partial: 0, different: 0, unknown: 0, none: 0 }
  const attempts = [], screen = [], handoff = [], audit = [], transitions = {}, checks = {}
  let rebound = 0, retries = 0, emittedHints = 0, adjacentCalls = 0, executedOk = 0, goalPassed = 0

  for (const j of rows) {
    // 1-to-1 attribution: a hint call may claim at most one phone.run, and a phone.run may be claimed at most once (#29).
    const usedHints = new Set()
    const claimedRuns = new Set()
    const seq = j.sequence ?? []
    let ready, first

    for (const [i, x] of seq.entries()) {
      const o = j.details?.get(x.call) ?? {}
      if (o.batch_transition === 'app' || x.name === 'phone.open') ready = undefined
      if (o.batch_transition) transitions[o.batch_transition] = (transitions[o.batch_transition] ?? 0) + 1
      if (o.editor_check) checks[o.editor_check] = (checks[o.editor_check] ?? 0) + 1
      if (o.editor_rebound === 'true') rebound++
      if (o.batch_retry === 'true') retries++
      const returned = j.returns?.get(x.call)
      if (x.name === 'phone.screen' && returned >= x.at) screen.push(returned - x.at)
      if (o.local_prepared && ready == null) ready = returned
      if (ready != null && x.at >= ready && x.at - ready < 30000 &&
        (x.name === 'phone.type' || (x.name === 'phone.run' && Number(o.plan_fill_count) > 0))) {
        const ok = j.outcomes?.get(x.call) === 'ok'
        if (first == null) first = ok
        if (ok && returned >= x.at) { handoff.push(returned - ready); ready = undefined }
      }
      if (x.name === 'phone.run') {
        const names = prefix => Array.from({ length: 16 }, (_, k) => o[prefix + k]).filter(Boolean).map(a => a.toLowerCase())
        const actual = names('plan_action_')
        const actions = actual.length ? actual : names('requested_action_')
        audit.push({
          job: j.id, call: x.call, mode: o.plan_mode, applied: o.plan_applied, fallback: o.static_fallback,
          reads: o.static_reads, fastSteps: o.static_fast_steps ?? o.static_fast, elapsedMs: o.static_elapsed_ms,
          stop: o.static_stop,
          steps: Object.fromEntries(Object.entries(o).filter(([k]) => /^static_(step|ms)_\d+$/.test(k))),
          ms: j.returns?.get(x.call) - x.at, actions, result: j.outcomes?.get(x.call),
          step: o.invalid_step, reason: o.invalid_reason ?? o.plan_parse_error, field: o.invalid_field,
          normalized: o.plan_normalized === 'true',
        })
        if (claimedRuns.has(x.call)) continue
        const runPkg = o.package ?? x.pkg ?? null
        // Search backward up to 4 steps within same app context (no intervening app switch / phone.open).
        let prev = null
        for (let k = i - 1; k >= Math.max(0, i - 4); k--) {
          const cand = seq[k]
          const co = j.details?.get(cand.call) ?? {}
          if (cand.name === 'phone.open' || co.batch_transition === 'app') break
          const isCandidateHint = j.formHints?.has(cand.call) ||
            (j.batchCandidates?.has(cand.call) && j.recommendations?.get(cand.call)?.has('run'))
          if (!isCandidateHint || usedHints.has(cand.call)) continue
          const hintPkg = co.package ?? cand.pkg ?? null
          if (runPkg && hintPkg && runPkg !== hintPkg) continue
          if (co.hint_param_digest && o.plan_param_digest && co.hint_param_digest !== o.plan_param_digest) continue
          const retAt = j.returns?.get(cand.call)
          if (!(x.at >= retAt) || x.at - retAt > 15000) continue
          prev = cand
          break
        }
        if (!prev) continue
        usedHints.add(prev.call)
        claimedRuns.add(x.call)
        const adjacent = seq[i - 1] === prev
        if (adjacent) adjacentCalls++
        const ok = j.outcomes?.get(x.call) === 'ok'
        if (ok) {
          executedOk++
          if (j.verdict === 1) goalPassed++
        }
        const expected = j.batchCandidates?.get(prev.call) === 'search_fill' ? ['fill', 'enter', 'see'] : ['fill', 'fill']
        const exact = actions.join() === expected.join()
        matches[!actions.length ? 'unknown' : exact ? (adjacent ? 'direct' : 'delayed') : actions[0] === 'fill' ? 'partial' : 'different']++
      }
    }
    if (first != null) attempts.push(first)
    for (const x of seq) {
      const isHint = j.formHints?.has(x.call) ||
        (j.batchCandidates?.has(x.call) && j.recommendations?.get(x.call)?.has('run'))
      if (isHint) {
        emittedHints++
        if (!usedHints.has(x.call)) matches.none++
      }
    }
  }

  const groups = new Map()
  for (const j of rows) if (j.task && j.ended) {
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
    modes, repeatedTasks, structuralMatches: matches,
    attribution: { emitted: emittedHints, adjacentCall: adjacentCalls, executedOk, goalPassed },
    plans: audit, transitions, checks, rebound, retries,
    firstPreparedAttempt: { samples: attempts.length, ok: attempts.filter(Boolean).length },
    ms: {
      readyToSuccess: stats(handoff), screen: stats(screen), first: stats(rows.map(j => j.first)),
      commandGaps: stats(rows.map(j => j.commandGaps)), finish: stats(rows.map(j => j.finish)),
    },
  }
}
module.exports = review
