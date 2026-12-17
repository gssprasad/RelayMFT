const REASONS={
 MQRC_NOT_AUTHORIZED:'IBM MQ refused access (2035). Check the user, channel and queue permissions',
 MQRC_Q_MGR_NOT_AVAILABLE:'The IBM MQ queue manager is not available (2059)',
 MQRC_HOST_NOT_AVAILABLE:'The IBM MQ server could not be reached (2538)',
 MQRC_UNKNOWN_OBJECT_NAME:'The IBM MQ queue does not exist (2085)',
 MQRC_Q_FULL:'The IBM MQ queue is full (2053)',
 MQRC_MSG_TOO_BIG:'The file is larger than the IBM MQ message limit. Raise MAXMSGL or split the file',
 MQRC_DATA_LENGTH_ERROR:'The file is larger than the IBM MQ channel limit (2010). Raise MAXMSGL or split the file',
 JmqiException:'The IBM MQ server could not be reached. Check that it is running and that the host and port are right',
 'Destination queue missing':'The destination queue does not exist. Relay checks again every 30 seconds',
 'Missing chunks':'Part of the file or message group never arrived',
 'Input exceeds 16 MiB':'The file is larger than this type of route can send (16 MiB)',
 'External receipt unknown':'The connection was lost while sending, so delivery could not be confirmed',
 'Cancelled by administrator':'An administrator cancelled this transfer',
 FileAlreadyExistsException:'A file with this name already exists at the destination',
 NoSuchFileException:'The file was no longer in the source folder',
 AccessDeniedException:'Access to the folder was denied',
 ConnectException:'The server refused the connection',
 UnknownHostException:'The server name could not be found',
 NoRouteToHostException:'The server could not be reached over the network',
 SSLHandshakeException:'The secure connection failed. Check the certificates',
 SocketTimeoutException:'The server did not answer in time',
 'Auth fail':'The SFTP server rejected the sign-in',
 JSchException:'The SFTP server refused the connection or sign-in',
 SftpException:'The SFTP server rejected the operation',
 AEADBadTagException:'The content could not be decrypted with this key',
 DigestException:'The received content does not match the original',
 MalformedInputException:'The text does not match the selected source encoding',
 UnmappableCharacterException:'The text has characters the target encoding cannot hold',
 PGPException:'The PGP content could not be processed'}
const explain=text=>{
 if(!text)return text
 for(const [name,words] of Object.entries(REASONS))if(text.includes(name))return words
 return text
}
const SERVICES={rabbit:'RabbitMQ',ibm:'IBM MQ',active:'ActiveMQ',queue:'internal queue',ftp:'FTP',ftps:'FTPS',sftp:'SFTP',file:'a folder'}
class TransferFlows extends HTMLElement {
 connectedCallback(){
  this.client=this.hasAttribute('client');this.brief=this.hasAttribute('brief')
  this.base=this.client?'/client/flows':'/api/flows'
  this.data=[];this.logs=[];this.filter='all';this.query='';this.chosen=window.relayOpen||null;window.relayOpen=null
  this.innerHTML='<div class="ledger"><div class="ledgerbar"><input type="search" aria-label="Find a transfer" placeholder="Find by file, client or transaction ID"><div class="segments" role="group" aria-label="Show transfers"></div></div><p class="ledgernote" role="status"></p><div class="ledgerbody"><div class="ledgerlist"></div><section class="ledgerdetail" aria-live="off"></section></div></div>'
  this.classList.toggle('brief',this.brief)
  this.querySelector('input').oninput=e=>{this.query=e.target.value.toLowerCase();this.draw()}
  this.refresh();this.timer=setInterval(()=>this.refresh(),3000)
 }
 disconnectedCallback(){clearInterval(this.timer)}
 async refresh(){
  if(this.pending)return
  this.pending=true
  try{
   const read=async path=>{const r=await fetch(path);if(!r.ok||r.redirected)throw Error();return r.json()}
   const rows=await read(this.base)
   if(!this.brief&&!rows.some(r=>r.TRACE_ID===this.chosen))this.chosen=rows[0]?.TRACE_ID||null
   const id=this.brief?null:this.chosen,logs=id?await read(this.base+'/'+id):[]
   if(!this.isConnected||id!==(this.brief?null:this.chosen))return
   const key=JSON.stringify([rows,id,logs])
   this.querySelector('.ledgernote').textContent=''
   if(key!==this.key){this.key=key;this.data=rows;this.logs=logs;this.draw()}
  }catch{this.querySelector('.ledgernote').textContent='Live updates have stopped. Showing the last known state.'}
  finally{this.pending=false}
 }
 describe(row){
  const {PROBLEM,DOWNLOADED,ACK_SENT,CONFIRMED,VERIFIED,SERVICE,ACTIVE,DISPATCHED}=row,returning=!!row.RETURN_ID
  const broken=row.DOWNLOAD_FAILED>(DOWNLOADED||0)
  const state=PROBLEM?.startsWith('CANCELLED ·')?'Cancelled':PROBLEM?.includes('RETRY ·')?'Retry scheduled':PROBLEM?.includes('REVIEW ·')?'Review required':PROBLEM?.includes('DEAD ·')?'Failed':PROBLEM?'Failed':broken?'Download failed':DOWNLOADED?'Downloaded':ACK_SENT?'Delivered':returning&&CONFIRMED?(!row.RETURN_ACTIVE?'Paused':row.SAVED?'Finishing':row.CONSUMED?'Processing':'Queued'):CONFIRMED?'Delivered':!VERIFIED?'Receiving':!SERVICE?'Stored':!ACTIVE?'Paused':DISPATCHED?'Sending':'Waiting'
  const tone=state==='Cancelled'?'quiet':['Failed','Review required','Download failed'].includes(state)?'bad':['Delivered','Downloaded','Stored'].includes(state)?'good':'busy'
  return {state,tone,broken,returning}
 }
 steps(row,info){
  const service=SERVICES[row.SERVICE]||'the destination',list=[['Upload received',row.RECEIVED],['Content verified',row.VERIFIED]]
  if(row.SERVICE)list.push([row.PAYLOAD_MODE==='ENCRYPT'?'Encrypted and sent':'Sent on route #'+row.ROUTE_ID,row.DISPATCHED],[(row.CONFIRMED?'Accepted by ':'Delivery to ')+service,row.CONFIRMED,null,true])
  if(info.returning)list.push(['Collected from the queue',row.CONSUMED,'CONSUME'],['Decrypted',row.DECRYPTED,'DECRYPT'],['Saved to '+(row.OUTPUT_FOLDER||'the folder'),row.SAVED,'SAVE'],['Receipt confirmed',row.ACK_SENT,'ACK'],['Downloaded by '+row.ACTOR,row.DOWNLOADED,'DOWNLOAD'])
  const cancelled=info.state==='Cancelled'
  return list.map(([label,stamp,stage,last],i)=>({label,stamp,failed:cancelled?false:stage==='DOWNLOAD'?info.broken:!!row.PROBLEM&&(stage?row.PROBLEM.startsWith(stage+' ·'):!stamp&&(last||(i===1&&!row.VERIFIED)))}))
 }
 draw(){
  const make=(tag,cls,text)=>{const e=document.createElement(tag);if(cls)e.className=cls;if(text!==undefined)e.textContent=text;return e}
  const clock=t=>new Date(t).toLocaleTimeString(undefined,{hour:'2-digit',minute:'2-digit',second:'2-digit'})
  const span=ms=>ms<1000?ms+' ms':ms<60000?(ms/1000).toFixed(ms<10000?2:1)+' s':ms<3600000?Math.floor(ms/60000)+' min '+Math.round(ms%60000/1000)+' s':Math.floor(ms/3600000)+' h '+Math.round(ms%3600000/60000)+' min'
  const rows=this.data.map(row=>({row,info:this.describe(row)}))
  const groups=[['all','All',()=>true],['busy','In progress',x=>x.info.tone==='busy'],['good','Completed',x=>x.info.tone==='good'],['bad','Needs attention',x=>x.info.tone==='bad']]
  const bar=this.querySelector('.segments'),focused=document.activeElement?.dataset?.key
  bar.replaceChildren(...groups.map(([key,label,test])=>{
   const b=make('button','',label);b.type='button';b.dataset.key='f-'+key;b.setAttribute('aria-pressed',this.filter===key)
   b.append(make('span','',String(rows.filter(test).length)));b.onclick=()=>{this.filter=key;this.draw()};return b
  }))
  let shown=rows.filter(groups.find(g=>g[0]===this.filter)[2]).filter(({row,info})=>[row.ITEM,row.ACTOR,row.LABEL_NAME,row.TRACE_ID,info.state,SERVICES[row.SERVICE]].join(' ').toLowerCase().includes(this.query))
  if(this.brief)shown=shown.slice(0,6)
  const list=this.querySelector('.ledgerlist'),top=list.scrollTop
  list.replaceChildren()
  let day=''
  const today=new Date().toDateString(),yesterday=new Date(Date.now()-86400000).toDateString()
  for(const {row,info} of shown){
   const date=new Date(row.RECEIVED),name=date.toDateString()===today?'Today':date.toDateString()===yesterday?'Yesterday':date.toLocaleDateString(undefined,{weekday:'long',month:'long',day:'numeric'})
   if(name!==day){day=name;list.append(make('h4','',name))}
   const line=make('button','entryline '+info.tone);line.type='button';line.dataset.key='r-'+row.TRACE_ID
   if(!this.brief)line.setAttribute('aria-pressed',row.TRACE_ID===this.chosen)
   const main=make('span','entrymain');main.append(make('strong','',row.ITEM),make('span','',row.ACTOR+(row.SERVICE?' to '+SERVICES[row.SERVICE]:' in '+row.LABEL_NAME)))
   const side=make('span','entryside');side.append(make('span','state',info.state),make('time','',clock(row.RECEIVED)))
   line.append(main,side)
   line.onclick=()=>{
    if(this.brief){window.relayOpen=row.TRACE_ID;this.dispatchEvent(new CustomEvent('open-activity',{bubbles:true}));return}
    this.chosen=row.TRACE_ID;this.logs=[];this.key=null;this.draw();this.refresh()
    if(matchMedia('(max-width:900px)').matches)this.querySelector('.ledgerdetail').scrollIntoView({block:'start'})
   }
   list.append(line)
  }
  if(!shown.length)list.append(make('p','ledgerempty',this.data.length?'Nothing matches. Clear the search or choose All.':'Client uploads appear here as soon as they arrive.'))
  list.scrollTop=top
  if(!this.brief)this.detail(rows.find(x=>x.row.TRACE_ID===this.chosen),make,clock,span)
  if(focused)this.querySelector('[data-key="'+CSS.escape(focused)+'"]')?.focus({preventScroll:true})
 }
 detail(entry,make,clock,span){
  const pane=this.querySelector('.ledgerdetail'),open=pane.querySelector('details')?.open
  pane.replaceChildren()
  if(!entry){pane.append(make('p','ledgerempty','Choose a transfer to see its steps.'));return}
  const {row,info}=entry,head=make('div','detailhead')
  head.append(make('h3','',row.ITEM),make('span','state '+info.tone,info.state));pane.append(head)
  if(row.PROBLEM||info.state==='Paused'){
   const reason=info.state==='Cancelled'?'An administrator cancelled this transfer.':info.state==='Paused'?'The route is paused. Delivery continues when an operator resumes it.':explain(row.PROBLEM)+(this.client||info.state==='Retry scheduled'?'.':'. Open Jobs to retry or cancel it.')
   pane.append(make('p','reason '+info.tone,info.state==='Retry scheduled'?reason+' Relay will try again.':reason))
  }
  const steps=this.steps(row,info),done=steps.filter(s=>s.stamp).map(s=>s.stamp)
  const facts=make('dl'),fact=(label,value,cls)=>{const box=make('div',cls);box.append(make('dt','',label),make('dd','',value));facts.append(box)}
  fact('Client',row.ACTOR);fact('Folder',row.LABEL_NAME)
  fact('Received',new Date(row.RECEIVED).toLocaleString(undefined,{dateStyle:'medium',timeStyle:'medium'}))
  const finish=row.ACK_SENT||(!info.returning&&row.CONFIRMED)
  if(finish)fact('Delivered in',span(finish-row.RECEIVED))
  if(row.DOWNLOADED)fact('Downloads',row.DOWNLOAD_COUNT+(row.DOWNLOAD_COUNT===1?' time':' times'))
  fact('Transaction ID',row.TRACE_ID,'wide');pane.append(facts)
  const path=make('ol','path');let prior=null
  for(const step of steps){
   const item=make('li',step.failed?'bad':step.stamp?'done':'')
   item.append(make('span','label',step.label),make('span','gap',step.failed?'Stopped here':step.stamp&&prior&&step.stamp>=prior?'+'+span(step.stamp-prior):''),make('time','',step.stamp?clock(step.stamp):step.failed?'':'Waiting'))
   if(step.stamp)prior=step.stamp
   path.append(item)
  }
  pane.append(path)
  if(this.client&&row.SAVED&&row.OUTPUT_FOLDER){
   const link=make('a','primary','Download file');link.href='/client/download?'+new URLSearchParams({folder:row.OUTPUT_FOLDER,name:row.OUTPUT_ITEM||row.ITEM,traceId:row.TRACE_ID});pane.append(link)
  }
  const log=make('details');log.open=!!open;log.append(make('summary','','Event log ('+this.logs.length+')'))
  const table=make('div','eventlog')
  for(const event of this.logs){
   const line=make('div',event.STAGE.includes('FAILED')?'bad':'')
   const words=event.STAGE.replaceAll('_',' ').toLowerCase()
   line.append(make('time','',clock(event.STAMP)),make('strong','',words[0].toUpperCase()+words.slice(1)),make('span','',event.DETAIL));table.append(line)
  }
  log.append(table);pane.append(log)
 }
}
customElements.define('transfer-flows',TransferFlows)
