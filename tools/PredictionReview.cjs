// Use only identifiers within one job. Never emit identifiers, arguments or task text.
function review(rows) {
  const out={issued:0,hit:0,miss:0,unmatched:0,successOnHit:0,failureOnHit:0,
    sameToolAfterFailure:0,ocr:{cold:0,preloaded:0,recognizer:0,pixels:0},
    labelReuse:0,guardRejected:0,warmAttempts:0,warmMs:0,cancelledMs:0,
    advicePrepared:0,advicePreviewHits:0,advicePrepUs:0,advicePreviewUs:0,partial:{missing:0,pending:0,unmet:0}}
  for(const row of rows) {
    const pending = new Map()
    for(const e of row.predEvents??[]) {
      if(e.kind==='prediction') {
        if(e.event==='plan' && e.capability==='label_reuse') out.labelReuse++
        if(e.event==='guard_rejected') out.guardRejected++
        if(e.event==='warm_attempt'){out.warmAttempts++;out.warmMs+=Number(e.ms)||0}
        if(e.event==='cancelled') out.cancelledMs+=Number(e.ms)||0
      } else if(e.kind==='end_decision' && e.reason==='PARTIAL'){
        if(e.missing?.length) out.partial.missing++
        if(e.pending>0) out.partial.pending++
        if(e.unmet>0) out.partial.unmet++
      } else if(e.kind==='command'){
        const o=e.optimization??{}
        if(o.same_tool_after_failure==='true') out.sameToolAfterFailure++
        if(Object.hasOwn(out.ocr,o.ocr_source)) out.ocr[o.ocr_source]++
        if(o.advice_preview_us!=null){ out.advicePreviewHits++; out.advicePreviewUs+=Number(o.advice_preview_us)||0 }
        if(pending.has(o.prediction_id) && ['prediction_hit','prediction_miss'].includes(o.prediction_result)) {
          if(pending.get(o.prediction_id)===e.command){
            out.hit++
            if(e.result==='ok') out.successOnHit++
            else out.failureOnHit++
          }else out.miss++
          pending.delete(o.prediction_id)
        }
        if(o.next_prediction_id && o.next_command){
          pending.set(o.next_prediction_id,o.next_command)
          out.issued++
        }
      } else if(e.kind==='page_state' && e.event==='advice_prepared') { out.advicePrepared++; out.advicePrepUs+=Number(e.value)||0 }
    }
    out.unmatched+=pending.size
  }
  out.adviceUnusedUs=Math.max(0,out.advicePrepUs-out.advicePreviewUs)
  out.hitRate=out.hit+out.miss?out.hit/(out.hit+out.miss):null
  return out
}
function paired(rows,stats){
  const tasks=new Map()
  for(const j of rows){
    if(!j.task || j.task.includes("[private]") || j.task.includes("[hidden]") || j.task.length>=16384 || !j.ended || !Number.isFinite(j.total) || j.late || j.disabled ||
        [...j.calls].some(id=>!j.results.has(id))) continue
    if(!tasks.has(j.task)) tasks.set(j.task,new Map())
    const modes=tasks.get(j.task)
    if(!modes.has(j.mode)) modes.set(j.mode,[])
    modes.get(j.mode).push(j)
  }
  return Object.fromEntries(['SHADOW','L1','L2','AUTO'].map(mode=>{
    const delta=[],device=[],reads=[],bundled=[],gradedDelta=[]
    let improved=0,regressed=0,graded=0,baselinePass=0,candidatePass=0
    for(const modes of tasks.values()){
      const baseline=modes.get('BASELINE')??[], candidates=modes.get(mode)??[]
      for(let i=0;i<Math.min(baseline.length,candidates.length);i++){
        const a=baseline[i],b=candidates[i]
        delta.push(b.total-a.total)
        bundled.push(b.calls.size-a.calls.size)
        device.push(b.ms-a.ms)
        if(a.readCount!=null && b.readCount!=null) reads.push(b.readCount-a.readCount)
        if(a.verdict && b.verdict){
          graded++
          gradedDelta.push(b.total-a.total)
          baselinePass+=Number(a.verdict===1)
          candidatePass+=Number(b.verdict===1)
          if(a.verdict!==1 && b.verdict===1) improved++
          if(a.verdict===1 && b.verdict!==1) regressed++
        }
      }
    }
    return [mode,{totalDeltaMs:stats(delta),deviceDeltaMs:stats(device),readDelta:stats(reads),callDelta:stats(bundled),graded,baselinePass,candidatePass,improved,regressed,
      gate:regressed?"regression":graded<20?"insufficient":stats(gradedDelta).p95>0 || stats(gradedDelta).p50>0?"review_latency":"pass"}]
  }))
}
module.exports={review,paired}
