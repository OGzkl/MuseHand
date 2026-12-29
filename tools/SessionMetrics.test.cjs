const {test}=require('node:test')
test('structural adoption distinguishes retries, partial plans and delay',()=>{
  const review=require('./BatchReview.cjs')
  const marker=sample(['Fill','Enter','See'])
  Object.assign(marker.details.get(3),{requested_action_3:'see',plan_mode:'STATIC',static_fast:'1'})
  const metrics=review([marker],v=>v.length)
  assert.equal(metrics.structuralMatches.direct,1)
  assert.equal(metrics.modes.STATIC.fastSteps,1)
  function sample(actions,delay=0) {
    return {sequence:[{call:1,at:10},...(delay?[{call:2,at:15,name:'phone.screen'}]:[]),{call:3,name:'phone.run',at:20+delay}],
      batchCandidates:new Map([[1,'search_fill']]),recommendations:new Map([[1,new Set(['run'])]]),
      returns:new Map([[1,12]]),details:new Map([[3,Object.fromEntries(actions.map((a,i)=>['plan_action_'+i,a]))]])}
  }
  const full=['Fill','Enter','See']
  const x=review([sample(full),sample(full,100),sample(['Fill']),sample(['Tap']),sample(full,20000)],a=>a.length)
  assert.deepEqual(x.structuralMatches,{direct:1,delayed:1,partial:1,different:1,unknown:0,none:1})
})
const assert=require('node:assert/strict')
const {execFileSync}=require('node:child_process')
const fs=require('node:fs'), path=require('node:path'), os=require('node:os')
test('time union, missing reports, requested swipes and plan visibility',t=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'muse-metrics-'))
  const file=path.join(dir,'synthetic.jsonl')
  t.after(()=>{fs.unlinkSync(file);fs.rmdirSync(dir)})
  const events=[
    {kind:'begin',flow_id:2,relation:'retry',commands_v2_bytes:15500,guide_bytes:2800},
    {kind:'wait_gap',duration_ms:5200,phase:'first_command'},
    {kind:'lifecycle',state:'connected',reconnect_ms:123,job:0},
    {kind:'requirement',at_ms:0,since_reconnect_ms:4000},
    {kind:'phase',phase:'ack',turn_ms:40},
    {kind:'interaction',widget:true},
    {kind:'option_draft'},
    {kind:'collection_progress',unique:23,target:50,uncertain:true},
    {kind:'ai_request',call:1,command:'phone.screen',at_ms:100},
    {kind:'command',call:1,command:'phone.screen',at_ms:100,duration_ms:200,optimization:{plan_hint:'true',hint_kind:'search_fill'}},
    {kind:'device_result',call:1,sent:true,plan_hint_sent:true,search_hint_sent:true,collection_hint_sent:true,at_ms:301},
    {kind:'ai_request',call:2,command:'phone.run',at_ms:500},
    {kind:'command',call:2,command:'phone.run',at_ms:500,duration_ms:100,result:'ok',step_ms:[95],optimization:{local_flow:'plan',local_stage:'submitted',local_total_ms:'100',local_window_changed:'true',step_1_kind:'Tap',step_1_result:'ok'}},
    {kind:'command',call:3,command:'phone.swipe',optimization:{explicit_swipe:'true'},at_ms:550,duration_ms:100},
    {kind:'command',call:4,command:'phone.swipe',at_ms:700,duration_ms:400},
    {kind:'end',turn_ms:1000,at_ms:1000,verdict:0,outcome:'PARTIAL'},
    {kind:'lifecycle',state:'retrying',job:0,retry_category:'transport'}
  ]
  fs.writeFileSync(file,events.map((e,i)=>JSON.stringify({seq:i,batch:1,job:2,strategy:'AUTO',...e})).join('\n'))
  const [report,again]=JSON.parse(execFileSync(process.execPath,[path.join(__dirname,'SessionMetrics.cjs'),file,file]))
  const x=report.byMode.AUTO
  assert.equal(report.longWaitMs.first_command.p50,5200)
  assert.equal(report.flows,1)
  assert.equal(report.relations.retry,1)
  assert.equal(report.reconnectMs.p50,123)
  assert.equal(x.navigation.firstSelectionRate,null)
  assert.equal(x.ms.busy.p50,650)
  assert.equal(x.ms.inter.p50,250)
  assert.equal(x.ms.afterAction.p50,0)
  assert.equal(x.recovery.planSteps.Tap.ms.p50,95)
  assert.equal(x.recovery.planSteps.Tap.ok,1)
  assert.equal(x.continuousSearch.hintsSent,1)
  assert.equal(x.continuousSearch.nextLocal,1)
  assert.equal(x.continuousSearch.acrossWindows,1)
  assert.equal(x.continuousSearch.submitted,1)
  assert.equal(x.continuousSearch.ms.p50,100)
  assert.equal(x.startup.ackMs.p50,40)
  assert.equal(x.startup.ackToFirstMs.p50,60)
  assert.equal(x.startup.firstWithin30sOfReconnectMs.p50,100)
  assert.equal(x.runAfterHint,1)
  assert.equal(x.registrationBytes.schema.p50,15500)
  assert.equal(x.tools.run.calls,1)
  assert.equal(x.batchExecution.stages.search_fill.nextRunOk,1)
  assert.equal(x.batchExecution.runRequests,1)
  assert.equal(x.batchExecution.review.structuralMatches.unknown,1)
  assert.equal(x.batchExecution.review.plans.length,1)
  assert.equal(x.batchExecution.localOutsideRun,0)
  assert.equal(x.batchExecution.successfulRuns,1)
  assert.equal(x.tools.run.within3,1)
  assert.equal(x.tools.list.adoptionRate,0)
  assert.equal(x.tools.list.sent,1)
  assert.equal(x.tools.run.executedOk,1)
  assert.equal(x.swipeKinds.requested,1)
  assert.equal(x.swipeKinds.unknown,1)
  assert.equal(x.swipes,2)
  assert.equal(x.interaction.widgets,1)
  assert.equal(x.interaction.optionDrafts,1)
  assert.equal(x.collection.uniqueCards.p50,23)
  assert.equal(x.collection.belowTarget,1)
  assert.equal(x.collection.uncertain,1)
  assert.equal(x.missingOrUnsent,1)
  assert.equal(report.retries.transport,1)
  assert.equal(again.byMode.AUTO.changeFromFirst.medianMs.busy,0)
  assert.equal(again.byMode.AUTO.changeFromFirst.gradedPassRate,null)
})
