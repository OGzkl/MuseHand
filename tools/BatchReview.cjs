// Structural evidence only: no raw selectors, queries, plan values or task text in output.
function review(rows,stats) {
  const matches={direct:0,delayed:0,partial:0,different:0,unknown:0,none:0}
  const attempts=[],screen=[],handoff=[],audit=[],transitions={},checks={}
  let rebound=0,retries=0
  for(const j of rows) {
    const used=new Set(), seq=j.sequence??[]
    let ready,first
    for(const [i,x] of seq.entries()) {
      const o=j.details?.get(x.call)??{}
      if(o.batch_transition==='app'||x.name==='phone.open') ready=undefined
      if(o.batch_transition) transitions[o.batch_transition]=(transitions[o.batch_transition]??0)+1
      if(o.editor_check) checks[o.editor_check]=(checks[o.editor_check]??0)+1
      if(o.editor_rebound==='true') rebound++
      if(o.batch_retry==='true') retries++
      const returned=j.returns?.get(x.call)
      if(x.name==='phone.screen' && returned>=x.at) screen.push(returned-x.at)
      if(o.local_prepared && ready==null) ready=returned
      if(ready!=null && x.at>=ready && x.at-ready<30000 &&
          (x.name==='phone.type'||(x.name==='phone.run' && Number(o.plan_fill_count)>0))) {
        const ok=j.outcomes?.get(x.call)==='ok'
        if(first==null) first=ok
        if(ok && returned>=x.at) { handoff.push(returned-ready); ready=undefined }
      }
      if(x.name==='phone.run') {
        const names=prefix=>Array.from({length:16},(_,k)=>o[prefix+k]).filter(Boolean).map(a=>a.toLowerCase())
        const actual=names('plan_action_')
        const actions=actual.length?actual:names('requested_action_')
        audit.push({job:j.id,call:x.call,mode:o.plan_mode,applied:o.plan_applied,fallback:o.static_fallback,reads:o.static_reads,fastSteps:o.static_fast,elapsedMs:o.static_elapsed_ms,stop:o.static_stop,steps:Object.fromEntries(Object.entries(o).filter(([k])=>/^static_(step|ms)_\d+$/.test(k))),ms:j.returns?.get(x.call)-x.at,actions,result:j.outcomes?.get(x.call),step:o.invalid_step,reason:o.invalid_reason??o.plan_parse_error,field:o.invalid_field,normalized:o.plan_normalized==='true'})
        const prev=seq.slice(Math.max(0,i-4),i).reverse().find(y=>j.batchCandidates?.has(y.call)||j.formHints?.has(y.call))
        if(!prev||used.has(prev.call)||!(x.at>=j.returns?.get(prev.call))||x.at-j.returns.get(prev.call)>15000) continue
        if(!j.formHints?.has(prev.call)&&!j.recommendations?.get(prev.call)?.has('run')) continue
        used.add(prev.call)
        const expected=j.batchCandidates?.get(prev.call)==='search_fill'?['fill','enter','see']:['fill','fill']
        const exact=actions.join()===expected.join()
        matches[!actions.length?'unknown':exact?(seq[i-1]===prev?'direct':'delayed'):actions[0]==='fill'?'partial':'different']++
      }
    }
    if(first!=null) attempts.push(first)
    for(const x of seq) if(!used.has(x.call) && (j.formHints?.has(x.call)||
      (j.batchCandidates?.has(x.call)&&j.recommendations?.get(x.call)?.has('run')))) matches.none++
  }
  const groups=new Map()
  for(const j of rows) if(j.task && j.ended) {
    if(!groups.has(j.task)) groups.set(j.task,[])
    groups.get(j.task).push(j)
  }
  const repeatedTasks=[...groups.values()].filter(g=>g.length>1).map(g=>({
    jobs:g.map(j=>j.id),totalMs:stats(g.map(j=>j.total)),gapMs:stats(g.map(j=>j.commandGaps)),
    commands:stats(g.map(j=>j.commands)),runs:stats(g.map(j=>j.runs))
  }))
  const modes=Object.fromEntries(['DYNAMIC','STATIC','unknown'].map(mode=>{
    const runs=audit.filter(a=>(a.mode??'unknown')===mode)
    return [mode,{requests:runs.length,ok:runs.filter(a=>a.result==='ok').length,
      fastSteps:runs.reduce((n,a)=>n+Number(a.fastSteps??0),0),
      probes:runs.reduce((n,a)=>n+Number(a.reads??0),0),fallbacks:runs.filter(a=>a.fallback).length,
      ms:stats(runs.map(a=>a.ms).filter(v=>Number.isFinite(v)&&v>=0))}]
  }))
  return {modes,repeatedTasks,structuralMatches:matches,plans:audit,transitions,checks,rebound,retries,
    firstPreparedAttempt:{samples:attempts.length,ok:attempts.filter(Boolean).length},
    ms:{readyToSuccess:stats(handoff),screen:stats(screen),first:stats(rows.map(j=>j.first)),
      commandGaps:stats(rows.map(j=>j.commandGaps)),finish:stats(rows.map(j=>j.finish))}}
}
module.exports=review
