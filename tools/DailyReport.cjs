// node tools/DailyReport.cjs after1 after2 ... (build/stress-<suffix>.log)
const definitions=require('fs').readFileSync('app/src/androidTest/kotlin/gg/ogzkl/musehand/DailyStressTest.kt','utf8').split('"""')[1].split(/\r?\n/)
if(definitions.length!==50||!process.argv[2]||process.argv.slice(2).some(x=>!/^[-a-zA-Z0-9_]+$/.test(x)))throw Error('Expected 50 definitions and log suffixes')
{
const fs=require('fs'),z=require('zlib'),root=process.env.DAILY_REPLAY==='1'?'build/replay50/':'build/after50/'
fs.mkdirSync(root,{recursive:true})
const scenarios=definitions.map((l,i)=>({id:i+1,page:l.split('|')[0],goal:l.split('|')[1],pattern:l.split('|').slice(2).join('|')}))
function csv(name,data) {
 if(!data.length)return
 const keys=Object.keys(data[0])
 fs.writeFileSync(root+name+'.csv','\ufeff'+[keys,...data.map(r=>keys.map(k=>r[k]))].map(row=>row.map(x=>'"'+String(x??'').replaceAll('"','""')+'"').join(',')).join('\r\n'))
}
csv('scenarios',scenarios)
let all=[],rows=[],checks=[]
for(let file of process.argv.slice(2)){
 const raw=fs.readFileSync('build/stress-'+file+'.log'),s=raw.toString(raw[0]==255?'utf16le':'utf8')
 let b='',events=[],finish={},batch=0,started=[]
 for(let l of s.split(/\r?\n/)) {
   if(l.includes('STATUS: block='))b+=l.split('block=')[1].trim()
   if(l.includes('daily=flush') && b){events.push(...z.gunzipSync(Buffer.from(b,'base64')).toString().trim().split('\n').map(x=>JSON.parse(x)));b=''}
   if(!l.includes('daily='))continue
   let v=Object.fromEntries(l.split('daily=')[1].split(' ').map(x=>x.split('=')))
   if(v.batch)batch=+v.batch
   if(v.start)started.push(v)
   if(v.finish)finish[v.finish]=v
 }
 for(const [i,e] of events.entries()) {
   if(e.kind==='command'&&e.job===0&&e.result==='handoff'&&events[i-1]?.kind==='end'&&events[i-1].outcome==='HANDOFF'&&events[i+1]?.kind==='device_result'&&events[i+1].job===events[i-1].job&&events[i+1].command===e.command)e.linked_job=events[i-1].job
 }
 const req=events.filter(e=>e.kind==='requirement')
 for(let [i,r] of req.entries()){
   let st=started[i]||{ai:"true"},id=+(r.content.match(/第([0-9]+)项/)?.[1]||st.start),f=finish[id],a=events.filter(e=>(e.linked_job??e.job)==r.job),cmd=a.filter(e=>e.kind==='command'),calls=a.filter(e=>e.kind==='ai_request'),answers=a.filter(e=>e.kind==='muse_reply')
   for(let e of a){e.scenario=id;e.mode=st.ai=='true'?'Muse':'script'}
   const sum=k=>cmd.reduce((n,e)=>n+(e[k]||0),0)
   rows.push({id,goal:scenarios[id-1].goal,batch,job:r.job,mode:r.mode,status:a.find(e=>e.kind==='end')?.outcome??'pending',targetApp:f?.pkg,keyword:f?.hit,wall_ms:f?+f.ms:undefined,turn_ms:a.find(e=>e.kind==='end')?.turn_ms,requests:calls.length,returns:a.filter(e=>e.kind==='device_result').length,replies:answers.length,commands:cmd.length,ok:cmd.filter(e=>e.result=='ok').length,device_ms:sum('duration_ms'),queue_ms:sum('queue_ms'),read_ms:sum('read_ms'),settle_ms:sum('settle_ms'),vision_ms:sum('vision_ms'),bytes:sum('bytes'),image_bytes:sum('image_bytes'),reads:sum('reads'),tools:calls.map(e=>e.command).join(' ')})
 }
 let count=k=>events.filter(e=>e.kind===k).length
 checks.push({file,batch,startMarkers:started.length,endScreenChecks:Object.keys(finish).length,requirements:req.length,ends:count('end'),events:events.length,missing:events.filter((e,i)=>i&&e.seq!=events[i-1].seq+1).length,lost:events.find(e=>e.kind==='stop')?.lost,omitted:events.filter(e=>e.omitted).length,unflushed:b.length})
 all.push(...events)
}
fs.writeFileSync(root+'events.jsonl',all.map(x=>JSON.stringify(x)).join('\n')+'\n')
// #30: Preserve all attempts across all modes & repeat rounds; deduplicate only exact (batch, job) re-exports.
const deduped=[]
const seenBatchJob=new Set()
const repeatCounters=new Map()
for(const r of rows){
  const bj=r.batch+'/'+r.job
  if(seenBatchJob.has(bj)) continue
  seenBatchJob.add(bj)
  const slotKey=[r.id, r.mode??'unknown'].join('/')
  const rep=(repeatCounters.get(slotKey)??0)+1
  repeatCounters.set(slotKey, rep)
  deduped.push({...r, repeat: rep, attempt_key: slotKey+'#'+rep})
}
csv('attempts',deduped)
const attempts=deduped
// Keep every (scenario id, mode) latest-or-all distinct mode bucket so baseline & candidate modes never overwrite each other.
rows=[...new Map(deduped.map(r=>[(r.id+'/'+(r.mode??'unknown')+'/'+r.repeat),r])).values()]
csv('results',rows)
const stat=x=>{let a=x.filter(Number.isFinite).sort((a,b)=>a-b),p=n=>a[Math.ceil(a.length*n)-1];return {n:a.length,p50:p(.5),p90:p(.9),p95:p(.95),max:p(1)}}
const agg=a=>({count:a.length,app:a.filter(e=>e.targetApp=='true').length,hits:a.filter(e=>e.keyword=='true').length,tools:a.filter(e=>e.requests>0).length,replied:a.filter(e=>e.replies>0).length,wall:stat(a.map(e=>e.wall_ms)),turn:stat(a.map(e=>e.turn_ms)),...Object.fromEntries(['requests','returns','commands','ok','device_ms','read_ms','settle_ms','bytes','image_bytes','reads'].map(k=>[k,a.reduce((n,r)=>n+r[k],0)]))})
let report={checks,allAttempts:agg(attempts),byMode:Object.fromEntries([...new Set(rows.map(r=>r.mode))].map(m=>[m,agg(rows.filter(r=>r.mode==m))]))}
fs.writeFileSync(root+'summary.json',JSON.stringify(report,null,2))
console.log(JSON.stringify(report))
console.log(rows.slice(-3).map(r=>[r.id,r.status,r.tools,r.keyword,r.wall_ms]))

}
{
const fs=require('fs'),root=process.env.DAILY_REPLAY==='1'?'build/replay50/':'build/after50/'
const a=fs.readFileSync(root+'events.jsonl','utf8').trim().split('\n').map(x=>JSON.parse(x))
const goals=definitions
const report=JSON.parse(fs.readFileSync(root+'summary.json'))
const csv=(name,rows)=>fs.writeFileSync(root+name+'.csv','\ufeff'+[Object.keys(rows[0]),...rows.map(Object.values)].map(row=>row.map(x=>'"'+String(x??'').replaceAll('"','""')+'"').join(',')).join('\r\n'))
const groups=Object.groupBy?Object.groupBy(a,e=>e.batch+'/'+(e.linked_job??e.job)):a.reduce((o,e)=>{(o[e.batch+'/'+(e.linked_job??e.job)]??=[]).push(e);return o},{})
const data=fs.readFileSync(root+'results.csv','utf8').trim().split('\r\n').slice(1).map(l=>l.slice(1,-1).split('","'))
const calls=[],rows=data.map(([id,goal,batch,job,mode,status,pkg,hit,wall,turn,requests,returns,replies,commands,ok,device])=>{
 const events=groups[batch+'/'+job],req=events.filter(e=>e.kind==='ai_request'),cmd=events.filter(e=>e.kind==='command')
 const reply=events.filter(e=>e.kind==='muse_reply').map(e=>e.content).join(' ').trim()
 const claim=/^(已?找到|找到了)[！。.! ]*$/.test(reply),neg=/未找到|没找到/.test(reply)
 const result=req.map((r,i)=>{
   const out=events.find(x=>x.kind==='device_result'&&x.call===r.call)
   const c=cmd.find(x=>x.call===r.call && x.command===r.command)??(cmd.length===req.length&&cmd[i].call==null&&cmd[i].command===r.command?cmd[i]:{})
   calls.push({id,batch,job,call:r.call,command:r.command,req_seq:r.seq,result_seq:out?.seq,sent:out?.sent,ok:out?.content?.ok,delivery:out?.content?.payload?.delivery,result:c.result,ms:c.duration_ms,queue_ms:c.queue_ms,read_ms:c.read_ms,settle_ms:c.settle_ms,vision_ms:c.vision_ms,reads:c.reads,bytes:c.bytes,heap:c.heap_bytes})
   return out
 })
 const p=goals[id-1].split('|'),pattern=new RegExp(p.slice(2).join('|'),'i')
 const evidence=result.some(e=>e?.content?.ok===true && pattern.test(JSON.stringify(e.content.payload)))
 const match=pkg==='true'&&hit==='true'
 const verifiedBattery=+id===23&&claim&&result.some(e=>e?.content?.payload?.texts?.some(t=>t.text==='电池保护'&&t.resource_id==='com.miui.securitycenter:id/tv_battery_health'))
 const verifiedSearch=+id===44&&claim&&result.some(e=>e?.content?.payload?.texts?.some(t=>t.text==='搜索'&&t.resource_id==='com.miui.securitycenter:id/am_search_view'))
 const ids={40:'op_mul',48:'digit_7',49:'op_pct',50:'op_div'}
 const verifiedCalc=ids[id]&&claim&&pkg==='true'&&result.some(e=>e?.content?.payload?.texts?.some(t=>t.resource_id==='com.miui.calculator:id/'+ids[id]))
 const verdict=verifiedSearch?"小米应用搜索复核命中":verifiedCalc&&!match?'计算器控件复核命中':status==='HANDOFF'?'人工接管':verifiedBattery?'小米电池页复核命中':claim&&match&&evidence?'三方命中':claim&&match?'回复与终屏命中':claim?'仅回复称找到':neg&&match?'回复未找到但终屏命中':neg?'未找到':'待核对'
 return {id:+id,goal,group:p[0],batch,job,mode,status,claim,neg,match,evidence,verdict,ms:+turn,wall:+wall,commands:+commands,ok:+ok,device:+device,tools:req.map(e=>e.command.replace('phone.','')).join(' → ')}
})
csv('checks',rows);if(calls.length)csv('calls',calls)
function hist(arr,k){return arr.reduce((o,r)=>{const v=r[k];o[v]=(o[v]||0)+1;return o},{})}
const tools=[...new Set(calls.map(c=>c.command))].map(command=>{const x=calls.filter(c=>c.command===command),t=x.map(c=>c.ms).filter(Number.isFinite).sort((a,b)=>a-b);return {command,total:x.length,ok:x.filter(c=>c.ok===true).length,error:x.filter(c=>c.ok!==true).length,unsent:x.filter(c=>!c.sent).length,p50:t[Math.ceil(t.length*.5)-1],p95:t[Math.ceil(t.length*.95)-1]}})
report.reviewed=rows.filter(x=>x.verdict.endsWith('复核命中')||x.verdict==='三方命中').length;report.verdicts=hist(rows,'verdict');report.status=hist(rows,'status');report.tools=tools
report.start=a.filter(x=>x.kind==='start');report.stop=a.filter(x=>x.kind==='stop')
report.totalMs=rows.reduce((n,e)=>n+(e.ms||0),0);report.matched=rows.filter(x=>x.claim&&x.match).length
report.perSceneMissing=goals.map((_,i)=>i+1).filter(id=>!rows.some(r=>r.id===id))
fs.writeFileSync(root+'summary.json',JSON.stringify(report,null,2))
console.log(report.verdicts,report.status,tools,report.totalMs)

}