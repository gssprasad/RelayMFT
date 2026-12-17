function Connections({admin,token}){
 const [tab,pick]=React.useState('queue')
 const tabs=[['queue','Queue connections','layers'],['ftp','FTP connections','folder-open'],['api','API invocations','plug']]
 return el('section',
  box('subnav',...tabs.map(([key,label,icon])=>h('button',{key,'aria-pressed':tab===key,onClick:()=>pick(key)},h('img',{src:'/icons/'+icon+'.svg',alt:''}),label))),
  tab==='api'?admin?h(Invocations,{token}):box('panel empty','Only administrators can configure and send API requests.'):
  h(ServerDirectory,{key:tab,files:tab==='ftp',admin,token}))
}
function QueueMonitor({queues,routes,token,edit,go}){
 const [list,set]=React.useState([]),[checks,update]=React.useState({}),[issue,report]=React.useState(''),[filter,search]=React.useState('')
 React.useEffect(()=>{const load=()=>api('queue-directory').then(v=>{set(v);report('')}).catch(()=>report('Could not load queue locations.'));load();const i=setInterval(load,15000);return()=>clearInterval(i)},[])
 const byName=new Map(queues.map(q=>[q.QUEUE,q.DEPTH]))
 const links=routes.map(r=>[r.ID,r.SOURCE,...(r.TARGETS||r.DEST).split(',')])
 for(const [, ...endpoints] of links)for(const ref of endpoints)if(ref.startsWith('queue:')&&!byName.has(ref))byName.set(ref,0)
 const matches=(...refs)=>links.filter(([, ...arr])=>arr.some(x=>refs.includes(x))).map(([id])=>'#'+id).join(', ')||'—'
 const found=text=>text.toLowerCase().includes(filter.toLowerCase())
 async function checkQueue(q){
  const path=q.SERVER_ID+'/'+q.LOCATION_ID
  const save=value=>update(prev=>({...prev,[path]:value}))
  save({busy:true})
  try{save({...await api('queue-directory/'+path,token,{}),time:new Date().toLocaleTimeString()})}
  catch{save({ok:false,time:new Date().toLocaleTimeString()})}
 }
 function grid(headers,rows,empty){
  return rows.length?box('scroll',el('table',el('thead',el('tr',...headers.map(x=>el('th',x)))),el('tbody',...rows.map(row=>el('tr',...row.map(c=>el('td',c))))))):box('empty',empty)
 }
 const remote=list.filter(q=>found([q.ADDRESS_NAME,q.LOCATION_ID,q.SERVER_ID,protocols[q.PROTOCOL]].join(' '))).map(q=>{
  const path=q.SERVER_ID+'/'+q.LOCATION_ID,r=checks[path],ref=q.PROTOCOL+':'+path
  const state=!r?'Not checked':r.busy?'Checking…':!r.ok?'Check failed':r.ready!=null?r.ready+' ready · '+r.consumers+' consumers':r.waiting?'Messages waiting':'No messages waiting'
  return [el('div',el('strong',q.ADDRESS_NAME),box('muted',q.LOCATION_ID)),el('div',q.SERVER_ID,box('muted',protocols[q.PROTOCOL])),matches(ref,...(q.SERVER_ID==='default-'+q.PROTOCOL?[q.PROTOCOL+':'+q.ADDRESS_NAME]:[])),el('div',state,r?.time&&box('muted',r.time)),edit&&h('button',{disabled:r?.busy,onClick:()=>checkQueue(q)},'Check queue')]
 })
 return el('section',box('workspaceintro',el('p','Check waiting messages without consuming them. Manage servers and queue names in Connections.'),edit&&btn('Queue connections',()=>go('Connections'),'link')),
 h('input',{type:'search',placeholder:'Search queue, location or server',value:filter,onChange:e=>search(e.target.value),'aria-label':'Search queues'}),
 issue&&box('warn',issue),
 box('panel qpanel',el('h3','Broker queues'),grid(['Queue / location ID','Server','Used by routes','Last check',''],remote,filter?'No matching broker queues.':'No queue locations configured.')),
 box('panel qpanel',box('row',el('h3','Relay internal queues'),el('small','Refreshes every 5 seconds')),grid(['Queue name','Waiting messages','Used by routes'],[...byName].filter(([name])=>found(name)).map(([name,n])=>[name.slice(6),n,matches(name)]),filter?'No matching internal queues.':'No internal queues in use.')))
}
function Invocations({token}){
 const [rows,set]=React.useState([]),[dialog,open]=React.useState(null),[issue,error]=React.useState(''),[last,record]=React.useState({}),[busy,lock]=React.useState(false)
 const load=()=>api('invocations').then(set).catch(()=>error('Could not retrieve saved requests.'))
 React.useEffect(()=>{load()},[])
 const select=(kind,row={})=>{error('');open(kind?{kind,row}:null)}
 const row=dialog?.row||{},running=dialog?.kind==='run'
 async function send(path,body){
  lock(true);error('')
  try{
   const result=await api('invocations'+path,token,body)
   if(running){
    const summary=result.status?'HTTP '+result.status+' · '+result.ms+' ms':'Connection failed or address blocked'
    record(prev=>({...prev,[row.id]:summary+' · '+new Date().toLocaleTimeString()}))
   }else{record({});await load()}
   open(null)
  }catch{error(running?'Check the JSON body or reopen the latest saved request.':'Check the ID and HTTPS URL. Use a unique ID and omit URL credentials, query parameters and fragments.')}
  finally{lock(false)}
 }
 const field=(title,name,props={})=>el('label',title,h('input',{name,required:true,defaultValue:row[name]||'',...props}))
 return box('panel registry',box('top',el('div',el('h3','Saved requests'),el('small','Send an HTTPS request manually. Requests run only when you confirm.')),btn('+ New request',()=>select('edit'),'primary')),
 issue&&!dialog&&box('warn',issue),
 !rows.length&&box('empty','Save a GET request to check a service or a POST request to send JSON.'),
 ...rows.map(r=>box('locationrow',el('div',el('strong',r.method+' · '+r.id),el('code',r.url),el('small',last[r.id]||(r.authenticated?'Bearer authentication':'No authentication'))),box('serveractions',btn('Review & send',()=>select('run',r),'primary'),btn('Edit',()=>select('edit',r),'link'),btn('Delete',()=>{if(confirm('Delete saved request '+r.id+'?'))send('/'+r.id+'/delete',{})},'link')))),
 dialog&&box('overlay',h('form',{className:'serverform',onSubmit:e=>{
  e.preventDefault();const v=Object.fromEntries(new FormData(e.target))
  if(running)send('/'+row.id+'/run',{revision:row.revision,body:v.body})
  else send('',{...v,editing:!!row.id,clearToken:v.clearToken==='on'})
 }},el('h2',running?'Review request':row.id?'Edit request':'New API request'),
 running?el('section',el('p',row.method+' '+row.url),el('p',row.authenticated?'Sends the saved bearer token.':'No authentication.'),row.method==='POST'&&el('label','JSON body',h('textarea',{name:'body',required:true,rows:7,defaultValue:'{}',maxLength:65536})),el('small','Send once from the Relay server. The audit records status only. Response content is discarded.')):
 el('section',field('Request ID','id',{readOnly:!!row.id,pattern:codePattern,placeholder:'partner-status'}),
 el('label','Method',h('select',{name:'method',defaultValue:row.method||'GET'},el('option','GET'),el('option','POST'))),
 field('Public HTTPS URL','url',{type:'url',placeholder:'https://api.example.com/status'}),
 field('Bearer token · optional','token',{type:'password',required:false,autoComplete:'new-password'}),
 row.authenticated&&el('label',h('input',{type:'checkbox',name:'clearToken'}),' Remove saved token'),
 el('p','Use a public endpoint without query parameters. Changing the URL clears the saved token unless you enter a new one.')),
 issue&&box('warn',issue),box('top',h('button',{type:'button',disabled:busy,onClick:()=>select(null)},'Cancel'),h('button',{disabled:busy,className:'primary'},busy?'Working…':running?'Send request':'Save request')))))
}
