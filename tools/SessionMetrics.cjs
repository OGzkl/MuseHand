// node tools/SessionMetrics.cjs <export.jsonl> [...] > summary.json
// No raw text, images, session IDs, package names, or command arguments in output.
const fs = require('node:fs')
const readline = require('node:readline')
function stats(numbers) {
  const a=numbers.filter(Number.isFinite).sort((x,y)=>x-y)
  const p=q=>a[Math.ceil(q*a.length)-1]??null
  return {samples:a.length,p50:p(.5),p95:p(.95)}
}
async function analyze(file) {
  const jobs=new Map(), seen=new Set()
  let duplicateEvents=0, lost=0, omitted=0, unattributed=0
  const stream=readline.createInterface({input:fs.createReadStream(file),crlfDelay:Infinity})
  for await (const line of stream) {
    if(!line.trim()) continue
    const e=JSON.parse(line.replace(/^\uFEFF/,''))
    const key=e.batch+'/'+e.seq
    if(e.seq!=null && seen.has(key)){ duplicateEvents++; continue }
    seen.add(key)
    if(e.kind==='stop') lost+=Number(e.lost)||0
    if(e.omitted) omitted++
    const job=e.linked_job??e.job
    if(!job){ if(['command','ai_request','device_result'].includes(e.kind)) unattributed++;continue }
    const id=e.batch+'/'+job
    if(!jobs.has(id)) jobs.set(id,{mode:e.strategy??'legacy',calls:new Set(),results:new Set(),commands:0,ok:0,ms:0,requested:new Map(),adopted:new Map(),diagnostics:new Map(),read:[],late:0})
    const j=jobs.get(id)
    if(e.kind==='lifecycle' && ['cancel_requested','pause_requested','handoff_owner_touch'].includes(e.state)
        && Number.isFinite(e.uptime_ms)) j.stopped ??= e.uptime_ms
    if(e.kind==='page_state') {
      const page=j.page??={events:new Map(),metadataReasons:new Map(),sample:[],age:[],lag:[],lockWait:[],changes:0,nodes:0}
      if(e.event==='event_lag') page.lag.push(e.value)
      if(e.event==='fg_lock_wait') page.lockWait.push(e.value)
      if(e.metadata_reason && /^[a-z_]{1,32}$/.test(e.metadata_reason))
        page.metadataReasons.set(e.metadata_reason,1+(page.metadataReasons.get(e.metadata_reason)||0))
      if(/^[a-z_]{1,24}$/.test(e.event)) page.events.set(e.event,1+(page.events.get(e.event)||0))
      if(e.event==='read') j.read.push(e.value)
      if(e.event==='sample') page.sample.push(e.value)
      if(e.event==='hit') page.age.push(e.value)
      if(['sample','read'].includes(e.event) && ['local','content','unchanged'].includes(e.change)){
        page.changes+=e.changed||0
        page.nodes+=e.nodes||0
      }
    }
    if(e.strategy && j.mode!==e.strategy) j.mode='mixed'
    if(e.kind==='requirement') j.start=e.at_ms
    if(e.kind==='muse_reply') j.last=e.at_ms
    if(e.kind==='ai_request') {
      j.calls.add(e.call)
      if(j.first==null && j.start!=null) j.first=e.at_ms-j.start
      for(const k of e.options??[]) if(/^[a-z_]{1,40}$/.test(k)) j.requested.set(k,1+(j.requested.get(k)||0))
    }
    if(e.kind==='device_result' && e.sent!==false) j.results.add(e.call)
    if(e.kind==='command') {
      j.commands++; j.ok+=Number(e.result==='ok'); j.ms+=e.duration_ms||0
      if(e.late) j.late++
      const o=e.optimization??{}
      if(j.stopped!=null && e.returned_ms>=j.stopped){
        const key=o.dispatch_ms==null?'stop.dispatch_unknown':Number(o.dispatch_ms)>j.stopped?
          'stop.dispatch_after':Number(o.dispatch_ms)===j.stopped?'stop.same_ms':'stop.late_return'
        j.diagnostics.set(key,(j.diagnostics.get(key)||0)+1)
      }
      for(const field of ['text_backend','result_signal','note_readback','preview_skipped','launch_stage','handoff_source','failure_code','retry_ocr','input_attempted','generation_changed','tap_backend','tap_reason','tap_accepted','tap_rematched','focus_requested','ocr_suggested','ocr_unique','ocr_next_ok']){
        const v=String(o[field]??'')
        if(!/^[a-z_]{1,40}$/.test(v)) continue
        const key=field+'.'+v
        j.diagnostics.set(key,(j.diagnostics.get(key)||0)+1)
      }
      for(const k of ['preview_age_ms','route','roi','movement','visual_audit','popup','list_read_retry','plan_steps'])
        if(o[k]!=null) j.adopted.set(k,1+(j.adopted.get(k)||0))
    }
    if(e.kind==='phase' && e.phase==='bound_complete') j.bound=true
    if(e.kind==='input_ready') j.ready=e.turn_ms
    if(e.kind==='end') {
      j.ended=true; j.total=e.turn_ms; j.tail=e.tail_ms??(e.at_ms-j.last)
      j.verdict=e.verdict; j.first=e.first_command_ms??j.first
    }
  }
  const byMode={}
  for(const mode of new Set([...jobs.values()].map(j=>j.mode))) {
    const rows=[...jobs.values()].filter(j=>j.mode===mode)
    const sum=fn=>rows.reduce((n,j)=>n+fn(j),0)
    const totals=k=>{
      const m=new Map()
      for(const j of rows) for(const [name,n] of j[k]) m.set(name,(m.get(name)||0)+n)
      return Object.fromEntries(m)
    }
    const count=k=>sum(j=>j.page?.events.get(k)??0)
    const attempts=count('hit')+count('miss')+count('expired')
    const nodes=sum(j=>j.page?.nodes??0)
    const metaReason=k=>sum(j=>j.page?.metadataReasons?.get(k)??0)
    const perception={attempts,hitRate:attempts?count('hit')/attempts:null,
      readMs:stats(rows.flatMap(j=>j.read)),
      fgLockWaitMs:stats(rows.flatMap(j=>j.page?.lockWait??[])),
      eventLagMs:stats(rows.flatMap(j=>j.page?.lag??[])),
      changedShare:nodes?sum(j=>j.page?.changes??0)/nodes:null,
      sampleMs:stats(rows.flatMap(j=>j.page?.sample??[])),ageMs:stats(rows.flatMap(j=>j.page?.age??[])),
      metadataReasons:Object.fromEntries([...new Set(rows.flatMap(j=>[...(j.page?.metadataReasons?.keys()??[])]))].map(k=>[k,metaReason(k)])),
      events:Object.fromEntries([...new Set(rows.flatMap(j=>[...(j.page?.events.keys()??[])]))].map(k=>[k,count(k)]))}
    byMode[mode]={perception,late:sum(j=>j.late),diagnostics:totals("diagnostics"),sessions:rows.length,unfinished:sum(j=>+!j.ended),graded:sum(j=>+!!j.verdict),
      passed:sum(j=>+(j.verdict===1)),commands:sum(j=>j.commands),ok:sum(j=>j.ok),
      missingOrUnsent:sum(j=>[...j.calls].filter(x=>!j.results.has(x)).length),
      explicitEnd:sum(j=>+!!j.bound),requested:totals('requested'),observed:totals('adopted'),
      ms:Object.fromEntries(['total','first','tail','ready','ms'].map(k=>[k==='ms'?'device':k,stats(rows.map(j=>j[k]))]))}
  }
  return {duplicateEvents,lost,omitted,unattributed,byMode}
}
async function run(){
  if(process.argv.length<3) throw Error('Supply one or more JSONL exports')
  const out=[]
  for(const f of process.argv.slice(2)) out.push(await analyze(f))
  console.log(JSON.stringify(out,null,2))
}
run().catch(()=>{console.error('Cannot process input. Check JSONL format and permissions.');process.exitCode=1})
