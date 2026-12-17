const PROTECTION={PLAIN:'None',ENCRYPT:'AES encryption',DECRYPT:'AES decryption',PGP_ENCRYPT:'PGP encryption',PGP_DECRYPT:'PGP decryption'}
const ACTIONS={STAGED:'Picked up',CLAIMED:'Started',PUBLISHING:'Sending',RECEIPT:'Accepted by the target',DONE:'Finished',RETRY:'Will retry',DEAD:'Failed',REVIEW:'Needs review',RECOVERED:'Recovered after a restart',CHUNKING:'Sending in parts',CHECKPOINT:'Checkpoint saved',RESUME:'Resumed',RESTART:'Restarted',ASSEMBLED:'All parts received',CHUNK_TIMEOUT:'Parts missing',SPLIT:'Split into messages',OPENPGP:'PGP applied',QUARANTINED:'Set aside',REJECTED:'Rejected',CANCELLED:'Cancelled',DUPLICATE:'Duplicate ignored',SOURCE_CHANGED:'Newer source file kept',CONFIRM_RECEIPT:'Delivery confirmed by an administrator',CONFIRM_ABSENT:'Resend approved'}
const transferState=r=>r.PHASE==='CANCELLED'?['Cancelled','quiet']:r.STATE==='DONE'?['Delivered','good']:r.STATE==='DEAD'?['Failed','bad']:r.STATE==='REVIEW'?['Needs review','bad']:r.STATE==='RETRY'?['Will retry','busy']:r.STATE==='RUNNING'?['Sending','busy']:r.PHASE==='ASSEMBLING'?['Receiving parts','busy']:!r.ACTIVE?['Paused','busy']:['Waiting','busy']
const took=ms=>ms<1000?ms+' ms':ms<60000?(ms/1000).toFixed(1)+' s':ms<3600000?Math.floor(ms/60000)+' min '+Math.round(ms%60000/1000)+' s':Math.floor(ms/3600000)+' h '+Math.round(ms%3600000/60000)+' min'
const place=x=>{const [type,rest='']=(x||'').split(':');return ({file:'Folder',queue:'Internal queue',ibm:'IBM MQ',rabbit:'RabbitMQ',active:'ActiveMQ',ftp:'FTP',ftps:'FTPS',sftp:'SFTP'}[type]||type)+' '+rest}
function RouteActivity({size,openJob,ask}){
 const [data,fill]=React.useState(null),[query,search]=React.useState(''),[filter,show]=React.useState('all'),[chosen,choose]=React.useState(null),[history,log]=React.useState([]),[issue,report]=React.useState('')
 React.useEffect(()=>{
  let live=true
  const load=()=>api('jobs/activity?'+new URLSearchParams({q:query})).then(x=>{if(live){fill(x);report('')}}).catch(()=>{if(live)report('Live updates have stopped. Showing the last known state.')})
  const delay=setTimeout(load,200),timer=setInterval(load,5000)
  return()=>{live=false;clearTimeout(delay);clearInterval(timer)}
 },[query])
 const rows=React.useMemo(()=>data?[...data.jobs.map(r=>({id:r.JOB_ID,at:r.UPDATED_AT,r,state:transferState(r)})),...data.problems.map(r=>{
  const alert=r.ITEM.startsWith('Notification'),open=!alert&&!r.RETIRED&&r.ACTIVE&&r.FAULT_COUNT>0
  return {id:'p'+r.ROUTE_ID+r.ITEM,at:r.LAST_SEEN,r,problem:true,alert,state:alert?['Not sent','bad']:open?['Cannot connect','bad']:['Recovered','quiet']}})].sort((a,b)=>b.at-a.at):[],[data])
 const groups=[['all','All',()=>true],['busy','In progress',x=>x.state[1]==='busy'],['good','Delivered',x=>x.state[1]==='good'],['bad','Needs attention',x=>x.state[1]==='bad']]
 const visible=rows.filter(groups.find(g=>g[0]===filter)[2]),entry=visible.find(x=>x.id===chosen)||visible[0]
 const jobId=entry&&!entry.problem?entry.id:null
 React.useEffect(()=>{
  let live=true;log([])
  if(jobId)api('jobs/'+jobId).then(x=>{if(live)log(x)}).catch(()=>{})
  return()=>{live=false}
 },[jobId,entry?.at])
 const clock=t=>new Date(t).toLocaleTimeString(undefined,{hour:'2-digit',minute:'2-digit',second:'2-digit'}),full=t=>new Date(t).toLocaleString(undefined,{dateStyle:'medium',timeStyle:'medium'})
 const title=x=>x.alert?'Notification':x.problem?'Connection check':x.r.ITEM
 const dayOf=t=>{const d=new Date(t).toDateString();return d===new Date().toDateString()?'Today':d===new Date(Date.now()-86400000).toDateString()?'Yesterday':new Date(t).toLocaleDateString(undefined,{weekday:'long',month:'long',day:'numeric'})}
 const list=[];let day=''
 for(const x of visible){
  const name=dayOf(x.at);if(name!==day){day=name;list.push(h('h4',{key:name},name))}
  const [label,tone]=x.state
  list.push(h('button',{key:x.id,type:'button',className:'entryline '+tone,'aria-pressed':x===entry,onClick:()=>choose(x.id)},
   h('span',{className:'entrymain'},el('strong',title(x)),el('span',x.problem?place(x.r.SOURCE):place(x.r.SOURCE)+' to '+place(x.r.DELIVERY_TO)),tone==='bad'&&h('span',{className:'why'},explain(x.problem?x.r.ITEM:x.r.FAULT))),
   h('span',{className:'entryside'},h('span',{className:'state'},label),el('time',clock(x.at)))))
 }
 const fact=(label,value,wide)=>value!==undefined&&value!==null&&value!==''&&h('div',{className:wide?'wide':''},el('dt',label),el('dd',value))
 const location=(label,endpoint,path)=>h('div',{className:'wide'},el('dt',label),el('dd',place(endpoint)),h('dd',{className:'pathline'},path))
 let detail=h('p',{className:'ledgerempty'},'Choose a transfer to see its details.')
 if(entry){
  const r=entry.r,[label,tone]=entry.state,raw=entry.problem?r.ITEM.split(' · ').slice(1).join(' · '):r.FAULT,words=explain(entry.problem?r.ITEM:r.FAULT)
  const siblings=entry.problem?[]:data.jobs.filter(x=>x.GROUP_ID&&x.GROUP_ID===r.GROUP_ID&&x.JOB_ID!==r.JOB_ID)
  detail=h('div',null,h('div',{className:'detailhead'},el('h3',title(entry)),h('span',{className:'state '+tone},label)),
  raw&&h('div',{className:'reason '+(tone==='bad'?'bad':tone==='quiet'?'quiet':'')},el('p',words+'.'),words!==raw&&h('p',{className:'technical'},'Technical detail: '+raw)),
  entry.problem?h('dl',null,location(entry.alert?'Route source':'Could not check',r.SOURCE,r.SOURCE_PATH),fact('Route','#'+r.ROUTE_ID+(r.RETIRED?' (replaced or deleted)':'')),fact('First seen',full(r.FIRST_SEEN)),fact('Last seen',full(r.LAST_SEEN)),fact('Times',r.TIMES)):
  h('dl',null,location('Source',r.SOURCE,r.SOURCE_PATH),location('Target',r.DELIVERY_TO,r.TARGET_PATH),
   r.SAVED_AS!==r.ITEM&&fact('Saved as',r.SAVED_AS,true),
   fact('Size',size(r.INPUT_BYTES)),fact('Picked up',full(r.CREATED_AT)),fact(r.STATE==='DONE'&&r.PHASE!=='CANCELLED'?'Delivered':'Last update',full(r.UPDATED_AT)),
   r.STATE==='DONE'&&r.PHASE!=='CANCELLED'&&fact('Took',took(r.UPDATED_AT-r.CREATED_AT)),
   r.STATE!=='DONE'&&['STREAM','MQ_OUT','MQ_IN'].includes(r.KIND)&&fact('Progress',size(r.STREAM_BYTES)+' of '+size(r.INPUT_BYTES)),
   fact('Attempts',r.ATTEMPTS),r.STATE==='RETRY'&&fact('Next try',full(r.NEXT_TRY)),
   fact('Route','#'+r.ROUTE_ID+(r.RETIRED?' (replaced or deleted)':'')),fact('Protection',PROTECTION[r.MODE.split(':')[0]]||r.MODE),
   fact('Transaction ID',r.TRACE_ID,true),fact('SHA-256',r.DIGEST,true)),
  siblings.length>0&&h('div',{className:'siblings'},el('h4','Other targets for this file'),...siblings.map(x=>{const [l,t]=transferState(x);return h('button',{key:x.JOB_ID,type:'button',onClick:()=>{show('all');choose(x.JOB_ID)}},el('span',place(x.DELIVERY_TO)),h('span',{className:'state '+t},l))})),
  history.length>0&&h('div',{className:'steps'},el('h4','What happened'),h('div',{className:'eventlog'},...history.map((x,i)=>h('div',{key:i,className:['DEAD','REVIEW','REJECTED','CHUNK_TIMEOUT'].includes(x.ACTION_NAME)?'bad':''},el('time',clock(x.STAMP)),el('strong',ACTIONS[x.ACTION_NAME]||x.ACTION_NAME),el('span',x.DETAIL+(['system','worker'].includes(x.ACTOR)?'':' (by '+x.ACTOR+')')))))),
  !entry.problem&&h('button',{type:'button',className:'openjob',onClick:()=>openJob(r.JOB_ID)},tone==='bad'?'Retry or cancel in Jobs':'Open in Jobs'),
  ask&&tone==='bad'&&h('button',{type:'button',className:'openjob askjob',onClick:()=>{window.relayAsk=entry.problem?'Why can Relay not connect to '+r.SOURCE+' (route #'+r.ROUTE_ID+'), and what should I check?':'Why did '+r.ITEM+' fail, and what should I do? The transfer ID is '+r.JOB_ID+'.';document.dispatchEvent(new Event('ask-agent'))}},'Ask an AI agent why'))
 }
 return h('div',{className:'ledger'},h('div',{className:'ledgerbar'},h('input',{type:'search','aria-label':'Find a transfer',placeholder:'Find by file, folder, queue, error or ID',value:query,onChange:e=>search(e.target.value)}),
  h('div',{className:'segments',role:'group','aria-label':'Show transfers'},...groups.map(([key,label,test])=>h('button',{key,type:'button','aria-pressed':filter===key,onClick:()=>show(key)},label,el('span',rows.filter(test).length))))),
  issue&&h('p',{className:'ledgernote',role:'status'},issue),
  h('div',{className:'ledgerbody'},h('div',{className:'ledgerlist'},...(list.length?list:[h('p',{key:'none',className:'ledgerempty'},!data?'Loading transfers.':query||filter!=='all'?'Nothing matches. Clear the search or choose All.':'Transfers appear here as soon as a route picks up a file or message.')])),h('section',{className:'ledgerdetail'},detail)))
}
