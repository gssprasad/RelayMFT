async function api(url,token,data){
 const options=token?{method:'POST',headers:{'X-CSRF-TOKEN':token},body:data}:{}
 if(token&&!(data instanceof FormData)){options.headers['Content-Type']='application/json';options.body=JSON.stringify(data||{})}
 const r=await fetch('/api/'+url,options)
 if(r.redirected){location.assign('/login');throw Error('Session expired')}
 if(!r.ok)throw Error('Operation failed. Check the folder, access, filename, size and destination conflicts.')
 const body=await r.text();return body?JSON.parse(body):null
}
function Files({token,table,size}){
 const [folder,open]=React.useState('file:inbox'),[entries,set]=React.useState([]),[folders,choices]=React.useState([]),[note,say]=React.useState(''),[copy,choose]=React.useState(null),[busy,lock]=React.useState(false)
 async function run(fn){
  lock(true);say('')
  try{await fn()}catch(e){say(e.message)}finally{lock(false)}
 }
 async function browse(path){
  let files=await api('files?folder='+encodeURIComponent(path));open(path);set(files);choices(await api('files/folders'))
 }
 React.useEffect(()=>{run(()=>browse(folder))},[])
 const pathInput=(name,initial)=>h('input',{list:'folders',name,defaultValue:initial,required:true,placeholder:'file:inbox or a saved folder'})
 return el('section',box('panel tools',el('h3','File browser'),el('p','Select a saved FTP, FTPS or SFTP location or enter a local file: folder. New local folders are created when opened.'),
 h('datalist',{id:'folders'},...folders.map(value=>h('option',{value}))),
 h('form',{className:'browse',onSubmit:e=>{e.preventDefault();const v=new FormData(e.target).get('path');run(()=>browse(v))}},pathInput('path',folder),h('button',{disabled:busy},'Open folder')),
 h('form',{className:'browse',onSubmit:e=>{e.preventDefault();let form=e.target,files=[...form.elements.items.files];run(async()=>{let count=0;try{for(let f of files){let body=new FormData();body.append('file',f);await api('files?folder='+encodeURIComponent(folder),token,body);count++}form.reset();say('Uploaded '+count+' to '+folder)}finally{await browse(folder)}})}},h('input',{type:'file',multiple:true,required:true,name:'items'}),h('button',{disabled:busy,className:'primary'},'Upload to '+folder)),
 el('small','Up to 4 GB per file for local and SFTP folders, 16 MiB for FTP and FTPS. Active routes may pick up uploads immediately.'),
 h('div',{role:'status'},busy?'Working…':note)),
 table(folder,['Name','Size','Actions'],entries.map(f=>[f.name,size(f.size),box('actions',h('a',{href:'/api/files/download?'+new URLSearchParams({folder,name:f.name}),download:f.name},'Download'),btn('Copy to…',()=>{say('');choose(f.name)}),btn('Delete',()=>{if(confirm('Delete '+f.name+' from '+folder+'? This cannot be undone.'))run(async()=>{await api('files/delete',token,{folder,name:f.name});await browse(folder);say('Deleted '+f.name)})}))]),'This folder is empty.'),
 copy&&box('overlay',h('form',{onSubmit:e=>{e.preventDefault();let v=Object.fromEntries(new FormData(e.target));run(async()=>{await api('files/copy',token,{...v,source:folder,name:copy});choose(null);say('Verified copy saved in '+v.dest);await browse(folder)})}},el('h2','Copy file'),el('p',folder+' / '+copy),el('label','Destination folder',pathInput('dest','file:outbox')),el('label','Save as',h('input',{name:'target',required:true,defaultValue:copy})),el('p',note),box('top',h('button',{type:'button',onClick:()=>choose(null)},'Cancel'),h('button',{className:'primary',disabled:busy},'Copy and verify')))))
}
function Audit({table,admin}){
 const [rows,set]=React.useState([]),[error,fail]=React.useState(''),[ask,search]=React.useState({}),[more,allow]=React.useState(false)
 const text=extra=>new URLSearchParams(Object.entries({...ask,...extra}).filter(([,v])=>v)).toString()
 React.useEffect(()=>{
  let live=true
  const refresh=()=>api('files/audit?'+text({})).then(v=>{if(live){set(old=>old.length>200?old:v);allow(old=>old||v.length===200);fail('')}}).catch(e=>fail(e.message))
  set([]);allow(false);refresh();const i=setInterval(refresh,5000);return()=>{live=false;clearInterval(i)}
 },[ask])
 async function older(){const v=await api('files/audit?'+text({before:rows.at(-1).ID})).catch(()=>[]);set([...rows,...v]);allow(v.length===200)}
 function find(event){
  event.preventDefault();const v=Object.fromEntries(new FormData(event.target)),day=(d,next)=>{if(!d)return '';const t=new Date(d+'T00:00');if(next)t.setDate(t.getDate()+1);return t.getTime()}
  search({q:v.q.trim(),from:day(v.from),to:day(v.to,true)})
 }
 const field=(label,props)=>el('label',label,h('input',props))
 return el('section',h('form',{className:'auditbar',onSubmit:find},field('Find a person, action, location, file or SHA-256',{name:'q',type:'search',maxLength:200}),field('From',{name:'from',type:'date'}),field('To',{name:'to',type:'date'}),h('button',{className:'primary'},'Search'),admin&&h('a',{className:'button',href:'/api/files/audit/export?'+text({})},'Download CSV')),
  table('Audit trail',['Time','Actor','Operation','Location','File','SHA-256 of input'],rows.map(x=>[new Date(x.STAMP).toLocaleString(),x.ACTOR,x.OPERATION,x.ENDPOINT,x.ITEM,el('code',x.SHA256)]),error||'Nothing matches.'),
  more&&btn('Show older',older))
}
function PartnerSftp({token,clients}){
 const [state,set]=React.useState(null),[note,say]=React.useState('')
 const load=()=>api('partner-sftp').then(set).catch(()=>say('Could not load SFTP settings.'))
 React.useEffect(()=>{load()},[])
 async function add(event){
  event.preventDefault();const form=event.target
  try{await api('partner-sftp/keys',token,Object.fromEntries(new FormData(form)));form.reset();say('Key added.');load()}
  catch{say('Could not add the key. Paste one public key line, such as the content of id_ed25519.pub. RSA keys need 2048 bits or more.')}
 }
 async function remove(key){
  if(!confirm('Remove '+key.LABEL_NAME+' for '+key.ACCOUNT_NAME+'? They can no longer sign in with it.'))return
  try{await api('partner-sftp/keys/'+key.KEY_NO+'/delete',token,{});load()}catch{say('Could not remove the key.')}
 }
 if(!state)return box('panel tools',el('h3','SFTP access'),el('p',note||'Loading.'))
 return box('panel tools',el('h3','SFTP access'),el('p',state.enabled?'Clients can also connect with any SFTP program. They use the same account and see the same virtual folders. Only local folders are available over SFTP.':'SFTP access is off. Set RELAY_SFTP=true and restart to let clients connect with an SFTP program.'),
  state.enabled&&h('dl',{className:'facts'},el('div',el('dt','Port inside Relay'),el('dd',state.port)),el('div',el('dt','Connected now'),el('dd',state.sessions)),el('div',el('dt','Server fingerprint to give clients'),el('dd',el('code',state.fingerprint)))),
  el('h3','Client SSH keys'),
  state.keys.length?box('scroll',el('table',el('thead',el('tr',...['Client','Label','Type','Fingerprint','Added',''].map(x=>el('th',x)))),el('tbody',...state.keys.map(k=>el('tr',el('td',k.ACCOUNT_NAME),el('td',k.LABEL_NAME),el('td',k.KEY_TYPE),el('td',el('code',k.FINGERPRINT)),el('td',new Date(k.CREATED_MS).toLocaleDateString()),el('td',btn('Remove',()=>remove(k),'link'))))))):el('p','No keys yet. Clients without a key sign in with their password.'),
  clients.length>0&&h('form',{className:'keyform',onSubmit:add},el('label','Client',h('select',{name:'account'},...clients.map(u=>el('option',u.USERNAME)))),el('label','Label',h('input',{name:'label',required:true,maxLength:63,placeholder:'Acme production server'})),el('label','Public key',h('textarea',{name:'key',required:true,rows:3,maxLength:8000,placeholder:'ssh-ed25519 AAAA...',spellCheck:false})),h('button',{className:'primary'},'Add key')),h('div',{role:'status'},note))
}
function Mounts({token,users,table}){
 const [rows,set]=React.useState([]),[note,msg]=React.useState('')
 const clients=users.filter(u=>u.AUTHORITY==='ROLE_CLIENT'&&u.ENABLED)
 const [locations,setLocations]=React.useState([])
 React.useEffect(()=>{api('files/folders').then(setLocations).catch(()=>{})},[])
 const refresh=()=>api('mounts').then(set).catch(e=>msg(e.message))
 React.useEffect(()=>{refresh()},[])
 async function save(path,v){try{await api(path,token,v);msg('Folder access updated.');await refresh()}catch{msg('Cannot save. Check the client, folder and duplicate aliases.')}}
 return el('section',box('panel tools',el('h3','Virtual folders'),el('p','Map a client-facing alias to a local folder or a saved FTP, FTPS or SFTP location. Clients see the alias and their own activity. Sharing a location grants access to its existing files.'),
 clients.length?h('form',{className:'mount',onSubmit:e=>{e.preventDefault();save('mounts',Object.fromEntries(new FormData(e.target)))}},
 el('label','Client',h('select',{name:'account'},...clients.map(u=>el('option',u.USERNAME)))),
 el('label','Alias',h('input',{name:'alias',required:true,placeholder:'Reports'})),
 el('label','Location',h('input',{name:'location',list:'mountfolders',required:true,placeholder:'file:reports'}),h('datalist',{id:'mountfolders'},...locations.map(value=>h('option',{value})))),
 el('label','Access',h('select',{name:'permission'},...[['DOWNLOAD','Download only'],['UPLOAD','Upload only'],['BOTH','Download and upload'],['FULL','Full control (local folders)']].map(([value,label])=>h('option',{value},label)))),
 h('button',{className:'primary'},'Grant access')):el('strong','Create a CLIENT account under Users to assign a folder.'),el('p',note)),
 table('Client permissions',['Client','Virtual folder','Location','Access',''],rows.map(r=>[r.ACCOUNT_NAME,r.VIRTUAL_NAME,r.LOCATION,r.PERMISSION,btn('Revoke',()=>{if(confirm('Revoke access to '+r.VIRTUAL_NAME+' for '+r.ACCOUNT_NAME+'?'))save('mounts/'+r.ID+'/revoke')})]),'No client folders assigned.'),h(PartnerSftp,{token,clients}))
}
function ScheduleFields({route,token,source}){
 const broker=/^(ibm|rabbit|active):/.test(source??route?.SOURCE??'')
 const presets=[5,15,30,60]
 const [mode,change]=React.useState(route?.CRON_EXPR?'cron':route?.WATCH_ARRIVALS?'both':route?.SECONDS?'interval':'arrival')
 React.useEffect(()=>{if(broker&&mode==='both')change('arrival')},[broker,mode])
 const [interval,setIntervalValue]=React.useState(String(route?.SECONDS&&!presets.includes(route.SECONDS)?'custom':route?.SECONDS||5))
 const [expr,expression]=React.useState(route?.CRON_EXPR||'0 0 9 * * MON-FRI')
 const [zone,setZone]=React.useState(route?.ZONE_ID||Intl.DateTimeFormat().resolvedOptions().timeZone)
 const [start,setStart]=React.useState(route?.START_ON||''),[end,setEnd]=React.useState(route?.END_ON||'')
 const [dates,setDates]=React.useState([])
 React.useEffect(()=>{
  if(mode!=='cron')return
  let live=true
  setDates(null)
  let timer=setTimeout(async()=>{
   try{
    const times=await api('schedule/preview',token,{cron:expr,zone,startDate:start||null,endDate:end||null})
    const output=times.map(t=>new Date(t).toLocaleString(undefined,{timeZone:zone,weekday:'short',year:'numeric',month:'short',day:'numeric',hour:'2-digit',minute:'2-digit',second:'2-digit',timeZoneName:'short'}))
    if(live)setDates(output)
   }catch{if(live)setDates([])}
  },350)
  return()=>{live=false;clearTimeout(timer)}
 },[mode,expr,zone,start,end])
 const option=(value,label)=>h('option',{value},label)
 const field=(title,name,value,update,type='text')=>el('label',title,h('input',{name,type,value,required:type!=='date',onChange:e=>update(e.target.value)}))
 const shortcut=(label,value)=>h('button',{type:'button',onClick:()=>expression(value)},label)
 return box('timing',
 el('label','When to transfer',h('select',{name:'trigger',value:mode,onChange:e=>change(e.target.value)},
 option('arrival',broker?'Listen continuously':'On arrival'),!broker&&(!route||route.SOURCE.startsWith('file:'))&&option('both','On arrival + scheduled checks (local source)'),option('interval','Scheduled checks only'),option('cron','Cron calendar'))),
 mode==='cron'?el('section',
 box('presets',shortcut('Weekdays at 9 AM','0 0 9 * * MON-FRI'),shortcut('Every 15 min','0 */15 * * * *'),shortcut('Monthly','0 0 9 1 * *')),
 field('Cron expression','cron',expr,expression),
 el('small','Minute, hour, day of month, month, weekday. Add seconds at the beginning for a six-field schedule.'),
 field('Time zone','zone',zone,setZone),
 box('dates',field('Start date (optional)','startDate',start,setStart,'date'),field('End date (inclusive)','endDate',end,setEnd,'date')),
 box('upcoming',el('strong','Next scheduled checks'),dates===null?'Calculating…':dates.length?dates.map(t=>box('next',t)):box('alert','No upcoming runs. Check the dates, cron expression and time zone.'))):
 mode!=='arrival'&&el('section',el('label','Check every',h('select',{name:'intervalChoice',value:interval,onChange:e=>setIntervalValue(e.target.value)},...presets.map(n=>option(n,n+' seconds')),option('custom','Custom interval'))),
 interval==='custom'&&el('label','Seconds',h('input',{type:'number',name:'seconds',min:1,max:2147483647,required:true,defaultValue:route?.SECONDS||10}))),
 el('small',broker?(mode==='arrival'?'Relay stays connected. The broker delivers messages as they arrive. No notification setup is required.':'Relay checks the queue only at the scheduled times.'):mode==='both'?'Arrival notifications trigger an early check. Scheduled checks continue independently.':'Files are sent once they stop changing. Set the wait time under More options.'))
}
function readSchedule(form){
 const v=Object.fromEntries(new FormData(form))
 const mode=v.trigger
 if(mode==='cron'&&!form.querySelector('.upcoming .next'))return null
 v.watchArrivals=mode==='both'
 v.seconds=['arrival','cron'].includes(mode)?0:Number(v.intervalChoice==='custom'?v.seconds:v.intervalChoice)
 if(mode==='cron'){v.startDate=v.startDate||null;v.endDate=v.endDate||null}
 delete v.trigger;delete v.intervalChoice
 return v
}
