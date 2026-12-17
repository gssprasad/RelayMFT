const PLACES={file:'Folder',queue:'Internal queue',ibm:'IBM MQ',rabbit:'RabbitMQ',active:'ActiveMQ',ftp:'FTP',ftps:'FTPS',sftp:'SFTP'}
function Place({at}){
 const cut=at.indexOf(':'),kind=at.slice(0,cut),rest=at.slice(cut+1),[server,name]=rest.includes('/')?rest.split('/'):['',rest]
 return h('div',{className:'spot',title:at},el('strong',name),el('span',PLACES[kind]+(server?' on '+server:'')))
}
function RouteList({routes,listeners,edit,toggle,remove,schedule,change}){
 const [text,search]=React.useState('')
 const queue=r=>/^(ibm|active|rabbit):/.test(r.SOURCE),targets=r=>(r.TARGETS||r.DEST).split(',')
 const every=s=>s%3600===0?s/3600===1?'Every hour':'Every '+s/3600+' hours':s%60===0?s===60?'Every minute':'Every '+s/60+' minutes':'Every '+s+' seconds'
 const when=r=>r.CRON_EXPR?r.CRON_EXPR:!r.SECONDS?queue(r)?'Listens all the time':'When a file arrives':(r.WATCH_ARRIVALS?'On arrival, and every ':'Every ')+every(r.SECONDS).slice(6)
 const protection=mode=>mode==='PLAIN'?'No encryption':mode==='ENCRYPT'?'Encrypts':mode==='DECRYPT'?'Decrypts':mode.startsWith('PGP_ENCRYPT')?'PGP encrypts for '+mode.split(':')[1]:'PGP decrypts with '+mode.split(':')[1]
 function state(r){
  if(!r.ACTIVE)return ['Paused','quiet','']
  if(r.BLOCKED_UNTIL>Date.now())return ['Retrying soon','bad',explain(r.LAST_FAULT||'')]
  if(queue(r)&&!r.SECONDS&&!r.CRON_EXPR)return listeners.includes(r.ID)?['Listening','good','']:['Connecting','busy','']
  return ['Active','good','']
 }
 function facts(r){
  const o=JSON.parse(r.OPTIONS_DATA||'{}'),list=[protection(r.MODE)]
  if(r.MASK&&r.MASK!=='*')list.push('Only '+r.MASK)
  if(o.subfolders)list.push('Includes subfolders')
  if(r.DISPOSITION==='ARCHIVE')list.push('Archives the source')
  if(r.DISPOSITION==='LEAVE')list.push('Leaves the source')
  if(o.onExists==='OVERWRITE')list.push('Replaces existing files')
  if(r.VERSION_FILES)list.push('Gives each file a unique name')
  if(r.MARKER_REQUIRED)list.push('Waits for a .ready file')
  if(r.RELAY_CHUNKS&&r.SOURCE.startsWith('file:')&&targets(r).every(x=>/^(ibm|active|rabbit):/.test(x)))list.push('Sends large files in chunks')
  if(o.split&&o.split!=='NONE')list.push('Splits into messages')
  if(o.merge)list.push('Joins messages')
  if(o.text)list.push('Converts text')
  if(r.RATE_KIB)list.push('Limited to '+r.RATE_KIB+' KiB/s')
  if(r.PRIORITY)list.push('Priority '+r.PRIORITY)
  return list
 }
 const shown=routes.filter(r=>[r.SOURCE,r.TARGETS,r.DEST,'#'+r.ID,state(r)[0]].join(' ').toLowerCase().includes(text.trim().toLowerCase()))
 return el('section',routes.length>5&&h('input',{type:'search',className:'routesearch',placeholder:'Find a route by folder, queue or number',value:text,onChange:e=>search(e.target.value),'aria-label':'Find a route'}),
  box('panel routelist',...(!shown.length?[box('empty',routes.length?'No route matches.':'Create a route to start moving files.')]:shown.map(r=>{
   const [label,tone,why]=state(r)
   return h('article',{key:r.ID,className:'route'},
    box('routepath',h(Place,{at:r.SOURCE}),h('img',{src:'/icons/arrow-right.svg',alt:'to'}),box('routetargets',...targets(r).map(t=>h(Place,{key:t,at:t})))),
    box('routewhen',el('strong',when(r)),r.CRON_EXPR&&el('span',r.ZONE_ID),r.ACTIVE&&(r.SECONDS>=60||r.CRON_EXPR)&&r.DUE>0&&r.DUE<8640000000000000&&el('span','Next '+new Date(r.DUE).toLocaleString(undefined,{dateStyle:'medium',timeStyle:'short'}))),
    box('routestate',h('span',{className:'statepill '+tone},label)),
    edit&&box('routeactions',btn(r.ACTIVE?'Pause':'Resume',()=>toggle(r)),btn('Schedule',()=>schedule(r),'link'),!r.ACTIVE&&btn('Edit',()=>change(r),'link'),!r.ACTIVE&&btn('Delete',()=>remove(r),'link danger')),
    box('routefacts',el('span','Route '+r.ID),...facts(r).map(x=>el('span',x))),
    why&&h('p',{className:'routewhy'},why))
  }))))
}
