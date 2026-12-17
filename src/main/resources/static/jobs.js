function JobConsole({routes,token,role,size}){
 const [filter,filterBy]=React.useState('ALL'),[query,searchFor]=React.useState(()=>{const id=window.relayJob||'';window.relayJob=null;return id}),[offset,move]=React.useState(0)
 const [data,showData]=React.useState(null),[job,inspect]=React.useState(null),[history,showHistory]=React.useState([])
 const [problem,report]=React.useState(''),[saving,setSaving]=React.useState(false),[revision,reload]=React.useState(0)
 const names={ALL:'All jobs',ATTENTION:'Needs attention',READY:'Ready',RUNNING:'Running',RETRY:'Retry scheduled',DEAD:'Dead letter',REVIEW:'Review receipt',DONE:'Completed',CANCELLED:'Cancelled'}
 const date=n=>n?new Date(n).toLocaleString():'—'
 const status=s=>box('pill '+(s==='DONE'?'good':['DEAD','REVIEW'].includes(s)?'warn':'hold'),names[s])
 React.useEffect(()=>{
  let live=true
  async function load(){
   try{
    const result=await api('jobs?'+new URLSearchParams({state:filter,q:query,offset}))
    if(live)showData(result)
    if(job){
     const events=await api('jobs/'+job.JOB_ID)
     if(live)showHistory(events)
    }
   }catch(e){if(live)report(e.message)}
  }
  let delay=setTimeout(load,180),interval=setInterval(load,5000)
  return()=>{live=false;clearTimeout(delay);clearInterval(interval)}
 },[filter,query,offset,job,revision])
 function pick(state){move(0);filterBy(state)}
 function details(row){report('');showHistory([]);inspect(row)}
 async function decide(event){
  event.preventDefault()
  const body=Object.fromEntries(new FormData(event.target))
  if(['CONFIRM_RECEIPT','CONFIRM_ABSENT'].includes(body.action)&&!confirm('Record this decision for '+job.ITEM+'? Check the external receipt against the transaction ID before continuing.'))return
  setSaving(true)
  try{await api('jobs/'+job.JOB_ID,token,body);details(null);reload(x=>x+1)}
  catch(e){report('Could not update this job. Check its latest status and your access.')}
  finally{setSaving(false)}
 }
 async function cancelJob(){
  const reason=prompt('Cancel '+current.ITEM+'? Relay will stop trying to deliver it'+(['BROKER','RETURN','INVALID','MQ_IN','GROUP'].includes(current.KIND)?'. The message has already left the broker, so ask the sender to resend it if it is still needed.':'. The source file is kept and this route will not pick up the same version again.')+(current.STATE==='REVIEW'?' The destination may already have received it.':'')+' Enter an audit reason (4–180 characters).')
  if(!reason)return
  setSaving(true)
  try{await api('jobs/'+current.JOB_ID,token,{action:'CANCEL',reason});details(null);reload(x=>x+1)}
  catch{report('Could not cancel this job. It may be running. Refresh and check the reason length.')}
  finally{setSaving(false)}
 }
 if(!data)return box('empty',problem||'Loading jobs…')
 const totals=Object.fromEntries(data.stats.map(s=>[s.STATE,s.TOTAL]))
 const rowRoute=id=>routes.find(r=>r.ID===id)
 const current=job&&(data.rows.find(r=>r.JOB_ID===job.JOB_ID)||job)
 const canRetry=current&&['RETRY','DEAD'].includes(current.STATE)&&!['REJECTED','ASSEMBLING'].includes(current.PHASE)&&role!=='VIEWER'
 const canCancel=current&&['READY','RETRY','DEAD','REVIEW'].includes(current.STATE)&&role==='ADMIN'
 const canDecide=current&&current.STATE==='REVIEW'&&role==='ADMIN'
 const retryIds=data.rows.filter(r=>['DEAD','RETRY'].includes(r.STATE)&&['SEND','LINKING','CLEANUP','QUARANTINE'].includes(r.PHASE)).map(r=>r.JOB_ID)
 async function retryPage(){
  const reason=prompt('Retry '+retryIds.length+' eligible jobs on this page? Enter an audit reason (4–180 characters).')
  if(!reason)return
  try{await api('jobs/bulk-retry',token,{ids:retryIds,reason});report('');reload(x=>x+1)}
  catch{report('No batch changes saved. Refresh the page and check the reason and job states.')}
 }
 return box('operations',
 box('jobstats',...['RUNNING','RETRY','DEAD','REVIEW','DONE'].map(s=>btn(el('span',names[s],el('b',totals[s]||0)),()=>pick(s),filter===s?'picked':''))),
 ...data.blocked.map(b=>box('warn','Route #'+b.ID+' · '+b.SOURCE+' · '+b.LAST_FAULT+' · next probe '+date(b.BLOCKED_UNTIL))),
 box('panel',box('row',el('h3','Transfer jobs'),box('muted',data.workers+' workers · '+data.limit+' attempts per cycle')),
 box('jobsearch',h('input',{type:'search',value:query,placeholder:'Search by file, job ID or transaction ID',onChange:e=>{searchFor(e.target.value);move(0)}}),h('select',{'aria-label':'Job status',value:filter,onChange:e=>pick(e.target.value)},...Object.entries(names).map(([k,v])=>h('option',{value:k},v)))),
 role!=='VIEWER'&&retryIds.length>0&&btn('Retry eligible jobs on page ('+retryIds.length+')',retryPage,'link'),
 problem&&!job&&box('warn',problem),
 data.rows.length?box('scroll',el('table',el('thead',el('tr',...['File / job','Route','Status','Attempts','Last update',''].map(x=>el('th',x)))),
 el('tbody',...data.rows.map(r=>el('tr',
 el('td',el('strong',r.ITEM),box('muted',r.JOB_ID.slice(0,8)+' · '+size(r.INPUT_BYTES))),
 el('td','#'+r.ROUTE_ID,r.DELIVERY_TO&&box('muted',r.DELIVERY_TO),box('muted',['STREAM','MQ_IN','MQ_OUT'].includes(r.KIND)||r.KIND==='GROUP'&&r.PHASE==='ASSEMBLING'?((['MQ_IN','GROUP'].includes(r.KIND)?'Reassembly':r.KIND==='MQ_OUT'?'MQ send':'Stream')+' · '+size(r.STREAM_BYTES)+' / '+size(r.INPUT_BYTES)):r.KIND)),el('td',r.PHASE==='ASSEMBLING'&&r.STATE==='READY'?box('pill hold','Receiving parts'):status(r.PHASE==='CANCELLED'?'CANCELLED':r.STATE),r.FAULT&&box('muted',explain(r.FAULT))),el('td',r.ATTEMPTS),
 el('td',date(r.UPDATED_AT),r.STATE==='RETRY'&&box('muted','Retry '+date(r.NEXT_TRY))),el('td',btn('Inspect',()=>details(r),'link'))))))):
 box('empty',query||filter!=='ALL'?'No matching jobs.':'New transfers will appear here. Earlier transfers remain in Activity.'),
 box('row pager',h('button',{disabled:offset===0,onClick:()=>move(offset-25)},'Previous'),data.count? (offset+1)+'–'+Math.min(offset+25,data.count)+' of '+data.count:'0 jobs',h('button',{disabled:offset+25>=data.count,onClick:()=>move(offset+25)},'Next'))),
 current&&box('overlay',h('form',{className:'jobdetail',onSubmit:decide},
 box('row',el('h2',current.ITEM),h('button',{type:'button',onClick:()=>details(null)},'Close')),
 box('row',status(current.PHASE==='CANCELLED'?'CANCELLED':current.STATE),'Checkpoint · '+current.PHASE),
 el('p',rowRoute(current.ROUTE_ID)?.SOURCE+' → '+rowRoute(current.ROUTE_ID)?.DEST),
 el('small','Destination'),el('code',current.DELIVERY_TO||rowRoute(current.ROUTE_ID)?.DEST),el('small','Job ID'),el('code',current.JOB_ID),el('small','Transaction ID'),el('code',current.TRACE_ID),el('small','Input SHA-256'),el('code',current.DIGEST),
 el('h3','History'),box('jobhistory',...history.map(x=>box('jobevent',el('strong',x.ACTION_NAME),el('small',date(x.STAMP)+' · '+x.ACTOR),el('div',x.DETAIL)))),
 current.STATE==='REVIEW'&&box('warn','The destination may already have received this transfer. An administrator must verify the receipt before releasing it.'),
 current.PHASE==='REJECTED'&&box('warn','Source retained. Replace the oversized input with a supported file, or use Relay chunks on a folder-to-queue route.'),
 current.PHASE==='ASSEMBLING'&&current.STATE==='DEAD'&&box('warn','Some chunks never arrived. The transfer continues by itself if the sender resends them. Otherwise cancel it and send the file again.'),
 !rowRoute(current.ROUTE_ID)?.ACTIVE&&el('p','This route is paused. Resume it in Routes to run queued work.'),
 problem&&box('warn',problem),
 (canRetry||canDecide)&&el('section',canDecide?el('label','Verified destination outcome',h('select',{name:'action',required:true},h('option',{value:''},'Select an outcome'),h('option',{value:'CONFIRM_RECEIPT'},'Received · finish source cleanup only'),h('option',{value:'CONFIRM_ABSENT'},'Not received · allow resend'))):h('input',{type:'hidden',name:'action',value:'RETRY'}),
 el('label','Reason for recovery',h('input',{name:'reason',required:true,minLength:4,maxLength:180,placeholder:'What did you verify or correct?'})),
 h('button',{disabled:saving,className:'primary'},canDecide?'Record decision':current.PHASE==='CLEANUP'?'Retry cleanup only':'Queue retry')),
 canCancel&&h('button',{type:'button',disabled:saving,onClick:cancelJob},'Cancel transfer'))))
}
