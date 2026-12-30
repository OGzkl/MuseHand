// node tools/SessionMetrics.cjs <export.jsonl> [...] > summary.json
// No raw text, images, session IDs, package names, or command arguments in output.
const fs = require('node:fs')
const readline = require('node:readline')
function stats(numbers) {
  const a=numbers.filter(Number.isFinite).sort((x,y)=>x-y)
  const p=q=>a[Math.ceil(q*a.length)-1]??null
  return {samples:a.length,p50:p(.5),p90:p(.9),p95:p(.95),max:a.at(-1)??null}
}
const {review,paired}=require('./PredictionReview.cjs')
async function analyze(file,all) {
  const jobs=new Map(), seen=new Set(), retries=new Map()
  let duplicateEvents=0, lost=0, omitted=0, unattributed=0
  const link={failure_rx_idle:[],failure_tx_idle:[],lost:0,asleepRetries:0}
  const reconnected=new Map()
  const reconnect=[], flows=new Set(), waits={first_command:[],next_command:[],after_action:[]}, relations={retry:0,possible_continuation:0,user_reply:0}
  const stream=readline.createInterface({input:fs.createReadStream(file),crlfDelay:Infinity})
  for await (const line of stream) {
    if(!line.trim()) continue
    const e=JSON.parse(line.replace(/^\uFEFF/,''))
    const key=e.batch+'/'+e.seq
    if(e.seq!=null && seen.has(key)){ duplicateEvents++; continue }
    seen.add(key)
    if(e.kind==='network_queue' && ['failure_rx_idle','failure_tx_idle'].includes(e.event)) link[e.event].push(e.lag_ms)
    if(e.kind==='lifecycle' && e.state==='network_lost') link.lost++
    if(e.kind==='lifecycle' && e.state==='retrying' && e.interactive===false) link.asleepRetries++
    if(e.kind==='stop') lost+=Number(e.lost)||0
    if(e.omitted) omitted++
    if(e.kind==='lifecycle' && e.state==='retrying'){
      const category=/^(heartbeat_timeout|peer_reset|broken_pipe|timeout|dns|transport|closed|auth|registration|handshake|stream_reset|control_ended)$/.test(e.retry_category)?e.retry_category:'other'
      retries.set(category,1+(retries.get(category)||0))
    }
    if(e.kind==='lifecycle' && Number.isFinite(e.reconnect_ms)) reconnect.push(e.reconnect_ms)
    if(e.kind==='lifecycle' && e.state==='connected' && e.reconnect_ms>0 && Number.isFinite(e.offset_ms)) reconnected.set(e.batch,e.offset_ms)
    if(e.kind==='begin' && e.flow_id!=null) {
      flows.add(e.batch+'/'+e.flow_id)
      if(Object.hasOwn(relations,e.relation)) relations[e.relation]++
    }
    if(e.kind==='wait_gap' && Object.hasOwn(waits,e.phase) && Number.isFinite(e.duration_ms)) waits[e.phase].push(e.duration_ms)
    const job=e.linked_job??e.job
    if(!job){ if(['command','ai_request','device_result'].includes(e.kind)) unattributed++;continue }
    const id=e.batch+'/'+job
    if(!jobs.has(id)) jobs.set(id,{mode:e.strategy??'legacy',calls:new Set(),results:new Set(),commands:0,ok:0,ms:0,requested:new Map(),adopted:new Map(),diagnostics:new Map(),read:[],late:0})
    const j=jobs.get(id)
    if(e.kind==='phase'){
      if(e.phase==='subscription_extended') j.extended=(j.extended??0)+1
      if(e.phase==='subscription_resumed') j.resumed=(j.resumed??0)+1
      if(e.phase==='subscription_closed') j.closed=e.turn_ms
    }
    if(e.kind==='command' && e.stale_before_input===true) j.rejected=(j.rejected??0)+1
    if(e.kind==='turn_result' && e.work_active) j.openWork=true
    if(e.kind==='end_decision') j.missing=e.missing?.length>0
    if(e.kind==='command' && e.optimization?.search_probe_ms!=null)
      (j.probes??=[]).push(Number(e.optimization.search_probe_ms))
    if(e.disabled?.length || e.pending_at_end>0 || e.omitted || e.strategy && e.strategy!==j.mode) j.disabled=true
    if(['prediction','command','end_decision'].includes(e.kind) || e.kind==='page_state' && e.event==='advice_prepared') (j.predEvents??=[]).push({kind:e.kind,event:e.event,capability:e.capability,ms:e.ms,value:e.value,
      command:e.command,result:e.result,optimization:e.optimization,reason:e.reason,missing:e.missing,pending:e.pending,unmet:e.unmet})
    if(e.kind==='requirement' && typeof e.content==='string' && e.content.trim() && !e.content.includes('[hidden]'))
      j.task=e.content.trim()
    j.spans??=[]; j.gaps??=[]; j.timing??=new Map(); j.hints??=new Set(); j.runs??=0
    j.sequence??=[]; j.recommendations??=new Map(); j.opportunities??={run:0,list:0}
    if(e.kind==='ai_request') j.sequence.push({call:e.call,name:e.command,at:e.at_ms})
    if(e.kind==='device_result') {
      if(Number.isFinite(e.send_queue_ms)) (j.sendQueue??=[]).push(e.send_queue_ms)
      if(e.terminal_state==='not_executed') (j.exemptCalls??=new Set()).add(e.call)
      if(e.content?.payload?.replayed===true) (j.exemptCalls??=new Set()).add(e.call)
      if(e.command==='device.guide') (j.exemptCalls??=new Set()).add(e.call)
      if(e.sent===true && e.call!=null) {
        const flags=new Set(j.recommendations.get(e.call))
        if(e.batch_hint_sent===true) (j.formHints??=new Set()).add(e.call)
        if(e.search_hint_sent===true) (j.searchHints??=new Set()).add(e.call)
        if(e.plan_hint_sent===true) flags.add('run')
        if(e.collection_hint_sent===true) flags.add('list')
        if(flags.size) j.recommendations.set(e.call,flags)
      }
      if(e.sent && Number.isFinite(e.at_ms)) (j.returns??=new Map()).set(e.call,e.at_ms)
    }
    if(e.kind==='ai_request' && e.command==='phone.run') j.runs++
    if(e.kind==='device_result' && e.sent===true) (j.sent??=new Set()).add(e.call)
    if(e.kind==='lifecycle' && ['cancel_requested','pause_requested','handoff_owner_touch'].includes(e.state)
        && Number.isFinite(e.uptime_ms)) j.stopped ??= e.uptime_ms
    if(e.kind==='network_queue') {
      const net=j.net??={lags:[],bytes:[],overflows:0,frames:[]}
      if(e.event==='overflow') net.overflows++
      if(e.event==='slow') net.lags.push(e.lag_ms)
      net.bytes.push(e.queued_bytes)
      net.frames.push(e.frames)
    }
    if(e.kind==='begin') j.battery=e.battery_pct
    if(e.kind==='end' && j.battery>=0 && e.battery_pct>=0) j.drop=j.battery-e.battery_pct
    if(Number.isFinite(e.thermal)) j.thermal=Math.max(j.thermal??0,e.thermal)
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
    if(e.kind==='interaction'){
      j.prompts=(j.prompts??0)+1
      if(e.widget===true) j.widgets=(j.widgets??0)+1
    }
    if(e.kind==='option_draft') j.drafts=(j.drafts??0)+1
    if(e.kind==='collection_progress'){
      j.unique=e.unique; j.target=e.target; j.uncertain=e.uncertain
    }
    if(e.kind==='begin') { j.schemaBytes=e.commands_v2_bytes; j.guideBytes=e.guide_bytes }
    if(e.kind==='requirement') {
      j.start=e.at_ms
      j.sinceReconnect=e.since_reconnect_ms??(e.at_ms-reconnected.get(e.batch))
    }
    if(e.kind==='phase' && e.phase==='ack' && j.ack==null) j.ack=e.turn_ms
    if(e.kind==='lifecycle' && e.state==='active_turn_grace') j.grace=true
    if(e.kind==='muse_reply') j.last=e.at_ms
    if(e.kind==='ai_request') {
      j.calls.add(e.call)
      if(j.first==null && j.start!=null) j.first=e.at_ms-j.start
      for(const k of e.options??[]) if(/^[a-z_]{1,40}$/.test(k)) j.requested.set(k,1+(j.requested.get(k)||0))
    }
    if(e.kind==='device_result' && e.sent!==false) j.results.add(e.call)
    if(e.kind==='command') {
      if(Number.isFinite(e.reads)) j.readCount=(j.readCount??0)+e.reads
      j.commands++; j.ok+=Number(e.result==='ok'); j.ms+=e.duration_ms||0
      if(e.late) j.late++
      const o=e.optimization??{}
      if(o.tree_incomplete==='true') j.incomplete=(j.incomplete??0)+1
      if(o.image_route==='both') j.dual=(j.dual??0)+1
      if(o.upload_ok==='false') j.uploadFailures=(j.uploadFailures??0)+1
      if(o.visual_guard==='changed') j.visualRejects=(j.visualRejects??0)+1
      j.outcomes??=new Map()
      j.outcomes.set(e.call,e.result)
      j.id=job
      ;(j.details??=new Map()).set(e.call,o)
      if(o.batch_opportunity) j.batchOpportunities=(j.batchOpportunities??0)+1
      if(['form_fill','search_fill'].includes(o.hint_kind)) (j.batchCandidates??=new Map()).set(e.call,o.hint_kind)
      if(e.command==='phone.run') {
        const successful=(e.step_ms??[]).filter((_,i)=>o['step_'+(Number(o.plan_start_index??0)+i+1)+'_result']==='ok').length
        j.merged=(j.merged??0)+Math.max(0,successful-1)
        j.verifiedFields=(j.verifiedFields??0)+(Number(o.batch_verified_fields)||0)
        if(e.result==='ok') j.planSuccess=(j.planSuccess??0)+1
      }
      if(['type','reference','plan','prepared'].includes(o.local_flow)){
        j.local??=[]
        j.local.push({call:e.call,mode:o.local_flow,stage:o.local_stage,ms:Number(o.local_total_ms),
          changed:o.local_window_changed==='true',skipped:o.local_skip_write==='true',ok:e.result==='ok'})
      }
      if(e.result==='stale' || o.stale_reason!=null) {
        j.staleCalls??=new Set()
        j.staleCalls.add(e.call)
        j.staleMs=(j.staleMs??0)+(e.duration_ms??0)
      }
      if(e.command==='phone.run') {
        if(e.result!=='ok') j.planFailureMs=(j.planFailureMs??0)+(e.duration_ms??0)
        for(const [i,ms] of (e.step_ms??[]).entries()){
          const n=Number(o.plan_start_index??0)+i+1
          const type=o['step_'+n+'_kind']
          if(!['Tap','OptTap','Ensure','Fill','Type','Enter','Scroll','ScrollUntil','Open','OpenPage','OpenUri','Home','Back','Wait','See','ExpectGone','WaitUntil'].includes(type)) continue
          j.steps??=[]
          j.steps.push({type,ms,ok:o['step_'+n+'_result']==='ok'})
        }
      }
      if(e.command==='phone.swipe'){
        const bucket=String(o.explicit_swipe)==='true'?'requested':String(o.explicit_swipe)==='false'?'exploration':'unknown'
        j.swipeKinds??={requested:0,exploration:0,unknown:0}
        j.swipeKinds[bucket]++
      }
      if(o.run_eligible==='true') j.opportunities.run++
      if(o.collection_eligible==='true') j.opportunities.list++
      if(o.observed_unique!=null) j.observed=Math.max(j.observed??0,Number(o.observed_unique))
      if(o.possible_gaps!=null || o.list_gaps!=null) j.possibleGaps=Math.max(j.possibleGaps??0,Number(o.possible_gaps??o.list_gaps))
      if(o.note_count_match==='true') j.numbered=true
      if(o.note_content_reobserved==='true') j.reobserved=true
      if(o.plan_followup_read==='true') j.followup=true
      if(e.command==='phone.tap' && e.result==='stale') j.blocked=(j.blocked??0)+1
      if(o.tab_result && !j.firstTab) j.firstTab=o.tab_result
      if(o.plan_hint==='true') j.hints.add(e.call)
      if(Number.isFinite(e.at_ms)&&Number.isFinite(e.duration_ms))
        j.spans.push({start:e.at_ms,end:e.at_ms+e.duration_ms,call:e.call,command:e.command})
      for (const k of ['jpeg_ms','upload_wait_ms','upload_bytes','upload_ms','image_ms','vision_ms','image_bytes','ocr_digest_ms','ocr_recognize_ms','tree_bytes','node_limit_drops','byte_limit_drops','source_nodes','collapsed_nodes','local_total_ms','local_focus_ms','periodic_events_total','capture_us','scale_us','jpeg_us','snapshot_age_ms','snapshot_effective_ttl_ms','snapshot_base_ttl_ms','snapshot_validation_ms','audit_ms','tree_visited','tree_pruned','tree_remote_ms','tree_decode_ms','tree_json_chars','note_visible_ranks','note_matched_titles','probe_backoff_ms','popup_ms','settle_probe_count','result_read_ms','tab_cells','tab_named','tab_selected','raw_nodes','output_nodes','dispatch_duration_ms','guard_wait_ms','gesture_ms','launch_ms','settle_probe_ms','observation_age_ms','list_retries','unattributed_lower_bound_ms']){
        const v=Number(o[k]??e[k])
        if(Number.isFinite(v)){if(!j.timing.has(k)) j.timing.set(k,[]);j.timing.get(k).push(v)}
      }
      if(j.stopped!=null && e.returned_ms>=j.stopped){
        const key=o.dispatch_ms==null?'stop.dispatch_unknown':Number(o.dispatch_ms)>j.stopped?
          'stop.dispatch_after':Number(o.dispatch_ms)===j.stopped?'stop.same_ms':'stop.late_return'
        j.diagnostics.set(key,(j.diagnostics.get(key)||0)+1)
      }
      for(const field of ['batch_role','batch_focus_reused','batch_stop','batch_skip_write','batch_opportunity','batch_skip','argument_source','hint_kind','focused_reused','prepared_ref','local_flow','local_stop','local_stage','local_ready','local_prepared','local_entry_tapped','local_skip_write','local_window_changed','plan_encoding','plan_parse_error','error_class','plan_missing','plan_search_entry','search_state','search_rematch','search_region_valid','rating_dialog','field_focus','field_committed','query_readback','scale_backend','snapshot_write','snapshot_invalid_reason','visual_audit','audit_level','explicit_swipe','note_intent','note_titles_present','identity_source','audit_trigger','scroll_region_settled','recommendation_skip','filter_reused','snapshot_source','plan_parent','launch_refresh','recovery_screen','action_preview','hint_deduplicated','settle_probe_reused','tab_result','tab_repeat','tab_ocr','stale_reason','list_instability','list_stop','list_resumed','partial','plan_verified','region_revalidated','text_backend','result_signal','note_readback','preview_skipped','launch_stage','handoff_source','failure_code','retry_ocr','input_attempted','generation_changed','tap_backend','tap_reason','tap_accepted','tap_rematched','focus_requested','ocr_suggested','ocr_unique','ocr_next_ok']){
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
      j.ended=true; j.stop=e.at_ms; j.outcome=e.outcome; j.total=e.turn_ms; j.tail=e.tail_ms??(e.at_ms-j.last)
      j.commandGaps=e.command_gap_ms; j.finish=e.last_action_to_end_ms
      j.verdict=e.verdict; j.first=e.first_command_ms??j.first
      j.userPerceived=e.user_perceived_ms; j.sleepDelta=e.sleep_delta_ms
      if(e.completeness){
        j.dropped=e.completeness.dropped??0
        j.omittedCount=e.completeness.omitted??0
        if(e.completeness.complete===false) j.incompleteSample=true
      }
    }
  }
  for(const j of jobs.values()){
    j.spans.sort((a,b)=>a.start-b.start)
    let cursor, busy=0
    j.afterHint=0
    for(const [i,s] of j.spans.entries()){
      if(i && s.command==='phone.run' && j.hints.has(j.spans[i-1].call) && j.sent?.has(j.spans[i-1].call)) j.afterHint++
      if(s.command==='phone.swipe') j.swipes=(j.swipes??0)+1
      if(s.start>j.stop) continue
      const begin=Math.max(j.start??s.start,s.start), end=Math.min(j.stop??s.end,s.end)
      if(end<begin) continue
      if(cursor!=null) j.gaps.push(Math.max(0,begin-cursor))
      busy+=Math.max(0,end-Math.max(begin,cursor??begin))
      cursor=Math.max(end,cursor??end)
    }
    if(cursor!=null){
      j.busy=busy;j.inter=j.gaps.reduce((a,b)=>a+b,0)
      if(j.stop!=null) j.afterAction=Math.max(0,j.stop-cursor)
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
    const timing=Object.fromEntries([...new Set(rows.flatMap(j=>[...j.timing.keys()]))].map(k=>[k,stats(rows.flatMap(j=>j.timing.get(k)??[]))]))
    const tabAttempts=rows.filter(j=>j.firstTab)
    const known=tabAttempts.filter(j=>['selected','different'].includes(j.firstTab))
    const tools={}
    for(const [key,name] of [['run','phone.run'],['list','phone.read_list']]){
      let sent=0,next=0,within3=0,executedOk=0,gradedPass=0,unmatched=0,executionUnknown=0
      for(const j of rows) {
        // #29: Enforce strict 1-to-1 attribution per target call and block cross-app attribution.
        const claimed=new Set()
        for(const [call,k] of j.recommendations??[]){
          if(!k.has(key)) continue
          const at=j.returns?.get(call)
          const i=j.sequence.findIndex(x=>x.call===call)
          if(i<0 || at==null) {unmatched++;continue}
          const hintDetail=j.details?.get(call)??{}
          const following=[]
          for(const cand of j.sequence.slice(i+1)){
            if(cand.at<at) continue
            const co=j.details?.get(cand.call)??{}
            if(cand.name==='phone.open' || co.batch_transition==='app') break
            following.push(cand)
            if(following.length>=3) break
          }
          sent++
          const matched=following.find(x=>{
            if(x.name!==name || claimed.has(x.call)) return false
            const mo=j.details?.get(x.call)??{}
            if(hintDetail.hint_param_digest && mo.plan_param_digest && hintDetail.hint_param_digest!==mo.plan_param_digest) return false
            return true
          })
          if(matched) {
            claimed.add(matched.call)
            if(following[0]===matched) next++
            within3++
            const result=j.outcomes?.get(matched.call)
            if(result==null) executionUnknown++
            if(result==='ok') { executedOk++; if(j.verdict===1) gradedPass++ }
          }
        }
      }
      tools[key]={calls:sum(j=>j.sequence.filter(x=>x.name===name).length),
        eligibleResponses:sum(j=>j.opportunities[key]),sent,next,within3,executedOk,gradedPass,executionUnknown,unmatched,adoptionRate:sent?within3/sent:null}
    }
    const afterStale=rows.flatMap(j=>j.sequence.slice(1).flatMap((x,i)=>{
      const prev=j.sequence[i].call
      const dt=x.at-j.returns?.get(prev)
      return j.staleCalls?.has(prev) && dt>=0?[{ms:dt,screen:x.name==='phone.screen'}]:[]
    }))
    const steps=rows.flatMap(j=>j.steps??[])
    const planSteps=Object.fromEntries([...new Set(steps.map(s=>s.type))].map(type=>{
      const group=steps.filter(s=>s.type===type)
      return [type,{attempts:group.length,ok:group.filter(s=>s.ok).length,ms:stats(group.map(s=>s.ms))}]
    }))
    const recovery={planSteps,
      stale:sum(j=>j.staleCalls?.size??0),deviceStaleMs:sum(j=>j.staleMs??0),
      nextScreen:afterStale.filter(x=>x.screen).length,followingGapMs:stats(afterStale.map(x=>x.ms)),
      followingGapTotalMs:afterStale.reduce((t,x)=>t+x.ms,0),
      planFailureMs:sum(j=>j.planFailureMs??0),graceTurns:sum(j=>Number(!!j.grace))
    }
    const startup={ackMs:stats(rows.map(j=>j.ack)),ackToFirstMs:stats(rows.map(j=>j.first-j.ack).filter(x=>x>=0)),
      firstWithin30sOfReconnectMs:stats(rows.filter(j=>j.sinceReconnect>=0 && j.sinceReconnect<=30000).map(j=>j.first))}
    const local=rows.flatMap(j=>j.local??[])
    const continuousSearch={
      hintsSent:sum(j=>j.searchHints?.size??0),
      nextLocal:sum(j=>j.sequence.filter((x,i)=>i>0 && j.searchHints?.has(j.sequence[i-1].call) &&
        j.local?.some(c=>c.call===x.call) && x.at>=j.returns?.get(j.sequence[i-1].call)).length),
      commands:local.length,ok:local.filter(c=>c.ok).length,
      submitted:local.filter(c=>c.stage==='submitted').length,
      filledOnly:local.filter(c=>c.stage==='filled').length,
      acrossWindows:local.filter(c=>c.changed).length,
      skippedWrites:local.filter(c=>c.skipped).length,ms:stats(local.map(c=>c.ms))}
    const stages=Object.fromEntries(['form_fill','search_fill'].map(kind=>{
      let sent=0,nextRun=0,nextRunOk=0
      for(const j of rows) for(const [call,category] of j.batchCandidates??[]){
        if(kind!==category || !j.recommendations?.get(call)?.has('run')) continue
        sent++
        const i=j.sequence.findIndex(x=>x.call===call)
        const x=j.sequence[i+1]
        if(i>=0 && x?.name==='phone.run' && x.at>=j.returns?.get(call)){
          nextRun++
          if(j.outcomes?.get(x.call)==='ok') nextRunOk++
        }
      }
      return [kind,{sent,nextRun,nextRunOk}]
    }))
    const batchExecution={review:require('./BatchReview.cjs')(rows,stats),stages,opportunities:sum(j=>j.batchOpportunities??0),formHints:sum(j=>j.formHints?.size??0),
      runRequests:tools.run.calls,successfulRuns:sum(j=>j.planSuccess??0),
      verifiedFields:sum(j=>j.verifiedFields??0),mergedStepUpperBound:sum(j=>j.merged??0),
      localOutsideRun:local.filter(c=>c.mode!=='plan').length}
    const continuity={
      staleBeforeInput:sum(j=>j.rejected??0),extensions:sum(j=>j.extended??0),resumptions:sum(j=>j.resumed??0),
      workActiveAtReplyEnd:sum(j=>Number(!!j.openWork)),missingGoals:sum(j=>Number(!!j.missing)),
      interruptions:sum(j=>Number(['INTERRUPTED','TIMEOUT','LOST','HANDOFF','PAUSE','STOP'].includes(j.outcome))),
      probeMs:stats(rows.flatMap(j=>j.probes??[])),
      closeToEndMs:stats(rows.filter(j=>j.total>=j.closed).map(j=>j.total-j.closed)),
      betweenResultsAndCallsMs:stats(rows.flatMap(j=>j.sequence.slice(1).map((x,i)=>x.at-j.returns?.get(j.sequence[i].call)).filter(ms=>ms>=0)))
    }
    byMode[mode]={continuity,prediction:review(rows),
      resources:{batteryDropPct:stats(rows.map(j=>j.drop)),thermalPeak:stats(rows.map(j=>j.thermal)),
        queueBytes:stats(rows.flatMap(j=>j.net?.bytes??[])),queueFrames:stats(rows.flatMap(j=>j.net?.frames??[])),
        slowQueueMs:stats(rows.flatMap(j=>j.net?.lags??[])),overflows:sum(j=>j.net?.overflows??0),
        sampleTotalMs:sum(j=>(j.page?.sample??[]).reduce((n,v)=>n+v,0)),
        incomplete:sum(j=>j.incomplete??0),dual:sum(j=>j.dual??0),uploadFailures:sum(j=>j.uploadFailures??0),
        visualRejects:sum(j=>j.visualRejects??0)},tools,startup,recovery,continuousSearch,batchExecution,swipeKinds:Object.fromEntries(['requested','exploration','unknown'].map(k=>[k,sum(j=>j.swipeKinds?.[k]??0)])),registrationBytes:{schema:stats(rows.map(j=>j.schemaBytes)),guide:stats(rows.map(j=>j.guideBytes))},
      sendQueueMs:stats(rows.flatMap(j=>j.sendQueue??[])),
      unobservableExternalWaitMs:stats(rows.flatMap(j=>j.sequence.slice(1).map((x,i)=>
        x.at-j.returns?.get(j.sequence[i].call)).filter(v=>Number.isFinite(v)&&v>=0))),
      remoteAndNetworkMs:stats(rows.flatMap(j=>j.sequence.slice(1).map((x,i)=>
        x.at-j.returns?.get(j.sequence[i].call)).filter(v=>Number.isFinite(v)&&v>=0))),
      evidence:{observed:stats(rows.map(j=>j.observed)),possibleGaps:stats(rows.map(j=>j.possibleGaps)),
        numbered:sum(j=>+!!j.numbered),reobserved:sum(j=>+!!j.reobserved),planFollowup:sum(j=>+!!j.followup)},
      interaction:{waiting:sum(j=>+(j.outcome==='WAITING_INPUT')),prompts:sum(j=>j.prompts??0),
      widgets:sum(j=>j.widgets??0),optionDrafts:sum(j=>j.drafts??0)},
      collection:{uniqueCards:stats(rows.map(j=>j.unique)),uncertain:sum(j=>+(j.uncertain===true)),
        belowTarget:sum(j=>+(Number.isFinite(j.target)&&j.unique<j.target))},navigation:{blockedTaps:sum(j=>j.blocked??0),firstAttempts:tabAttempts.length,unknown:tabAttempts.length-known.length,
      firstSelectionRate:known.length?known.filter(j=>j.firstTab==='selected').length/known.length:null,
      longGaps:rows.flatMap(j=>j.gaps).filter(v=>v>=5000).length},perception,timing,gapMs:stats(rows.flatMap(j=>j.gaps)),swipes:sum(j=>j.swipes??0),
      hintsSent:sum(j=>[...j.hints].filter(k=>j.sent?.has(k)).length),runAfterHint:sum(j=>j.afterHint),runRequests:sum(j=>j.runs),
      partial:sum(j=>+(j.outcome==='PARTIAL')),handoff:sum(j=>+(j.outcome==='HANDOFF')),disconnected:sum(j=>+(j.outcome==='LOST')),late:sum(j=>j.late),diagnostics:totals("diagnostics"),sessions:rows.length,unfinished:sum(j=>+!j.ended),graded:sum(j=>+!!j.verdict),
      passed:sum(j=>+(j.verdict===1)),commands:sum(j=>j.commands),ok:sum(j=>j.ok),
      missingOrUnsent:sum(j=>[...j.calls].filter(x=>!j.results.has(x)).length),
      explicitEnd:sum(j=>+!!j.bound),requested:totals('requested'),observed:totals('adopted'),
      ms:Object.fromEntries(['total','first','tail','afterAction','inter','busy','ready','ms'].map(k=>[k==='ms'?'device':k,stats(rows.map(j=>j[k]))]))}
  }
  if(!lost && !omitted && !unattributed) for(const [exportKey, j] of jobs.entries()) {
    const missingCommand = [...j.calls].some(cid => !j.outcomes?.has(cid) && !j.exemptCalls?.has(cid))
    all.push({
      exportKey, task:j.task, mode:j.mode, ended:j.ended,
      total:j.total, ms:j.ms, readCount:j.readCount, late:j.late, disabled:j.disabled,
      incomplete:j.incompleteSample===true, missingCommand, dropped:j.dropped??0, omitted:j.omittedCount??0,
      calls:j.calls, results:j.results, verdict:j.verdict,
    })
  }
  return {link:{lost:link.lost,asleepRetries:link.asleepRetries,rxIdleMs:stats(link.failure_rx_idle),txIdleMs:stats(link.failure_tx_idle)},longWaitMs:Object.fromEntries(Object.entries(waits).map(([k,v])=>[k,stats(v)])),flows:flows.size,relations,reconnectMs:stats(reconnect),duplicateEvents,lost,omitted,unattributed,retries:Object.fromEntries(retries),byMode}
}
async function run(){
  if(process.argv.length<3) throw Error('Supply one or more JSONL exports')
  const out=[],all=[]
  for(const f of process.argv.slice(2)) out.push(await analyze(f,all))
  out[0].pairedAcrossInputs=paired(all,stats)
  if(out.length===2){
    // Compare matching strategies only. Task identity and starting screens must be controlled by the operator.
    const diff=(a,b)=>Number.isFinite(a)&&Number.isFinite(b)?b-a:null
    for(const [mode,after] of Object.entries(out[1].byMode)){
      const before=out[0].byMode[mode]
      if(!before) continue
      const rate=x=>x.graded?x.passed/x.graded:null
      after.changeFromFirst={
        sessionCount:[before.sessions,after.sessions],
        firstSelectionRate:diff(before.navigation.firstSelectionRate,after.navigation.firstSelectionRate),
        blockedTaps:diff(before.navigation.blockedTaps,after.navigation.blockedTaps),
        swipes:diff(before.swipes,after.swipes),
        medianMs:Object.fromEntries(Object.keys(after.ms).map(k=>[k,diff(before.ms[k].p50,after.ms[k].p50)])),
        p95TotalMs:diff(before.ms.total.p95,after.ms.total.p95),
        p90TotalMs:diff(before.ms.total.p90,after.ms.total.p90),
        hitRate:diff(before.perception.hitRate,after.perception.hitRate),
        gradedPassRate:diff(rate(before),rate(after)),
        missingOrUnsent:diff(before.missingOrUnsent,after.missingOrUnsent)
      }
    }
  }
  console.log(JSON.stringify(out,null,2))
}
run().catch(()=>{console.error('Cannot process input. Check JSONL format and permissions.');process.exitCode=1})
