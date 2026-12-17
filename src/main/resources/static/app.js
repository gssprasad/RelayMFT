const h=React.createElement, el=(tag,...kids)=>h(tag,null,...kids), box=(className,...kids)=>h('div',{className},...kids),btn=(label,onClick,className='')=>h('button',{onClick,className},label)
const badge=(s,good)=>box(good?'good pill':'warn pill',s)
const MENU=[['Overview','layout-dashboard','Overview'],['Transfers','workflow','Routes','Jobs','Activity'],['Files & queues','layers','Files','Queues'],['Setup','plug','Connections','Gateway','Transfer agents','Automation'],['AI agents','bot','AI agents'],['Security','shield-check','Users','Certificates','Keys','Audit'],['Settings','database','Settings']]
const ADMIN_PAGES=['Certificates','Keys','Users','Gateway','Transfer agents','Automation','Settings'],EDIT_PAGES=['Files','Connections','Audit','AI agents']
function Dashboard(){
 const [d,set]=React.useState(),[page,go]=React.useState('Overview'),[modal,show]=React.useState(''),[error,err]=React.useState(''),[users,list]=React.useState([]),[query,search]=React.useState('')
 const [source,setSource]=React.useState(''),[targets,setTargets]=React.useState([]),[view,setView]=React.useState('uploads')
 React.useEffect(()=>{const open=()=>{setView('uploads');go('Activity')};const ask=()=>go('AI agents');document.addEventListener('open-activity',open);document.addEventListener('ask-agent',ask);return()=>{document.removeEventListener('open-activity',open);document.removeEventListener('ask-agent',ask)}},[])
 const [schedule,setSchedule]=React.useState(null),[secret,setSecret]=React.useState(null),[notice,tell]=React.useState('')
 const [span,range]=React.useState(24),[unfolded,unfold]=React.useState('')
 React.useEffect(()=>{const g=MENU.find(([group,,...pages])=>pages.includes(page)&&pages[0]!==group);if(g)unfold(g[0])},[page])
 const icon=name=>h('img',{src:'/icons/'+name+'.svg',alt:''})
 const size=n=>{let i=Math.min(4,Math.floor(Math.log(Math.max(1,n))/Math.log(1024)));return +(n/1024**i).toFixed(2)+' '+['B','KiB','MiB','GiB','TiB'][i]}

 async function load(){
 try{let r=await fetch('/api');if(r.redirected)return location.assign('/login')
 let data=await r.json();set(data)
 if(data.role==='ADMIN')list(await (await fetch('/api/users')).json())
 }catch{err('Connection lost. Refresh to reconnect.')}}
 React.useEffect(()=>{load();let i=setInterval(load,5000);return()=>clearInterval(i)},[])
 async function post(path,body){
 let r=await fetch('/api/'+path,{method:'POST',headers:{'Content-Type':'application/json','X-CSRF-TOKEN':d.token},body:JSON.stringify(body)})
 if(r.status===409)return err('Pause the route, then retry or cancel its open jobs under Jobs before editing or deleting it.')
 if(!r.ok||r.redirected)return err('Request failed. Check permissions, duplicate names, route loops and input values.')
 show('');err('');load()}
 if(!d)return box('empty',error||'Connecting to Relay…')
 const admin=d.role==='ADMIN',edit=d.role!=='VIEWER',routes=d.routes,active=routes.filter(r=>r.ACTIVE).length
 const sum=(rows,key)=>rows.reduce((s,r)=>s+r[key],0),ok=d.hours.filter(r=>r.STATUS==='DELIVERED'),sent=sum(ok,'TOTAL'),failed=sum(d.hours,'TOTAL')-sent
 const bars=Array.from({length:24},(_,i)=>{let hour=Math.floor(Date.now()/3600000)-23+i;return [new Date(hour*3600000).getHours(),sum(ok.filter(x=>x.HR==hour),'TOTAL')]})
 const max=Math.max(1,...bars.map(b=>b[1]))
 const table=(title,cols,rows,empty)=>box('panel',box('row',el('h3',title),page==='Overview'&&btn('View activity →',()=>go('Activity'),'link')),rows.length?box('scroll',el('table',el('thead',el('tr',...cols.map(c=>el('th',c)))),el('tbody',...rows.map(r=>el('tr',...r.map(c=>el('td',c))))))):box('empty',empty))
 const routeTable=h(RouteList,{routes,listeners:d.listeners,edit,toggle:r=>post('routes/'+r.ID),remove:r=>{if(confirm('Delete paused route #'+r.ID+'? Files and history will be retained.'))post('routes/'+r.ID+'/delete',{})},schedule:r=>{setSchedule(r);show('Schedule')},change:r=>{setSchedule(r);show('Edit')}})

 const series=bars.slice(-span), peak=Math.max(2,...series.map(x=>x[1]))
 const overview=el('section',
 d.attention>0&&box('row attention',el('strong',d.attention+' transfer job'+(d.attention===1?'':'s')+' needing attention'),btn('Open Jobs →',()=>go('Jobs'),'link')),
 admin&&d.offline>0&&box('row attention',el('strong',d.offline+' transfer agent'+(d.offline===1?' is':'s are')+' offline'),btn('Open Transfer agents →',()=>go('Transfer agents'),'link')),
 edit&&d.suggested>0&&box('row attention',el('strong',d.suggested+' suggested change'+(d.suggested===1?' is':'s are')+' waiting for approval'),btn('Open AI agents →',()=>go('AI agents'),'link')),
 box('stats',...[
 ['circle-check','Delivered',sent,'Last 24 hours'],
 ['database','Input volume',size(sum(ok,'VOLUME')),'Last 24 hours'],
 ['circle-alert','Failed',failed,'Last 24 hours'],
 ['inbox','Queued',sum(d.queues,'DEPTH'),'Waiting now']
 ].map(([pic,label,value,period])=>box('panel metric',box('tile',icon(pic)),el('div',label,el('b',value),el('small',period))))),
 box('charts',box('panel',box('row',el('h3','Files delivered'),h('select',{'aria-label':'Chart time range',value:span,onChange:e=>range(+e.target.value)},...[24,12,6].map(n=>h('option',{value:n},'Last '+n+' hours')))),
 box('plot',box('axis',...[peak,Math.floor(peak/2),0].map(n=>el('span',n))),box('columns',...series.map(([t,n],i)=>h('div',{className:'column',title:t+':00 · '+n+' delivered'},h('div',{className:'fill',style:{height:(100*n/peak)+'%'}},n>0&&el('em',n)),i%(span/6)===0&&el('small',String(t).padStart(2,'0')+':00')))))),
 box('panel health',box('row',el('h3','Route status'),btn('Routes →',()=>go('Routes'),'link')),
 h('div',{className:'ring',style:{'--angle':active/(routes.length||1)*360+'deg','--rest':routes.length?'#f4b556':'#e8eef7'}},box('core',el('b',routes.length),'Total routes')),
 box('legend',el('span','Active ',el('b',active)),el('span','Paused ',el('b',routes.length-active))))),h('div',{className:'panel'},box('row',el('h3','Latest uploads'),btn('Open Activity',()=>{setView('uploads');go('Activity')},'link')),h('transfer-flows',{brief:''})))

 const field=(label,name,options,props={})=>el('label',label,options?h('select',{name,...props},...options.map(x=>el('option',x))):h('input',{name,required:true,...props}))
 const user=modal==='User',draft=modal==='Edit'?schedule:null

 const menu=MENU.map(([group,img,...pages])=>[group,img,pages.filter(p=>admin||(edit?!ADMIN_PAGES.includes(p):!ADMIN_PAGES.includes(p)&&!EDIT_PAGES.includes(p)))]).filter(([,,pages])=>pages.length)
 const home=menu.find(([,,pages])=>pages.includes(page))||menu[0]
 const visit=p=>{go(p);search('');tell('')}
 return el('main',el('aside',box('brand',h('img',{src:'/brand.svg',alt:''}),'Relay'),
 h('nav',{className:'menu','aria-label':'Main'},...menu.map(([group,img,pages])=>{
  if(pages[0]===group)return h('button',{key:group,className:page===group?'selected':'','aria-current':page===group?'page':undefined,onClick:()=>{visit(group);unfold('')}},el('span',icon(img),group))
  const open=group===unfolded
  return h('div',{key:group,className:'menugroup'},h('button',{className:'grouphead'+(open?' open':'')+(home[0]===group?' current':''),'aria-expanded':open,onClick:()=>unfold(open?'':group)},el('span',icon(img),group)),
   open&&box('submenu',...pages.map(p=>h('button',{key:p,className:p===page?'selected':'','aria-current':p===page?'page':undefined,onClick:()=>visit(p)},p,p==='Jobs'&&d.attention>0&&h('em',{title:d.attention+' transfers need attention'},d.attention)))))
 })),
 box('account',box('version','Relay MFT 2.0'),box('profile',box('avatar',d.name[0].toUpperCase()),el('div',el('strong',d.name),el('small',d.role.toLowerCase()))),!d.company&&btn(el('span',icon('lock-keyhole'),'Change password'),()=>{tell('');setSecret({own:true,name:d.name})}),
 h('form',{method:'post',action:'/logout'},h('input',{type:'hidden',name:'_csrf',value:d.token}),el('button',icon('log-out'),'Sign out')))),
 box('content',box('toolbar',box('crumb',icon(home[1]),home[0]!==page&&home[0],home[0]!==page&&el('span','/'),el('strong',page)),box('live',error?'Check connection':'Live · 5s',h('button',{onClick:()=>{err('');load()},'aria-label':'Refresh data'},icon('refresh-cw')))),
 box('top',el('h1',page==='Overview'?'Transfer overview':page),edit&&['Routes','Users'].includes(page)&&btn(page==='Users'?'+ Add user':'+ New route',()=>show(page==='Users'?'User':'Route'),'primary')),
 error&&!modal&&box('warn',error),notice&&h('p',{className:'done',role:'status'},notice),
 page==='Settings'?h(Settings,{token:d.token}):page==='Transfer agents'?h(TransferAgents,{token:d.token}):page==='AI agents'?h(AiAgents,{token:d.token,admin,routes}):page==='Automation'?h(AutomationTokens,{token:d.token,routes}):page==='Keys'?h(KeyManagement,{token:d.token}):page==='Certificates'?h(Certificates,{token:d.token}):page==='Jobs'?h(JobConsole,{routes,token:d.token,role:d.role,size}):page==='Gateway'?h(Mounts,{token:d.token,users,table}):page==='Files'?h(Files,{token:d.token,table,size}):page==='Audit'?h(Audit,{table,admin}):page==='Connections'?h(Connections,{token:d.token,admin}):page==='Overview'?overview:page==='Routes'?el('section',box('workspaceintro',el('p','Choose where files and messages go and when transfers run.'),edit&&btn('Manage connections',()=>go('Connections'),'link')),routeTable):page==='Activity'?el('section',box('viewtabs',...[['uploads','Client uploads'],['events','Route transfers']].map(([key,label])=>h('button',{type:'button','aria-pressed':view===key,onClick:()=>setView(key)},label))),view==='uploads'?el('transfer-flows'):h(RouteActivity,{size,openJob:id=>{window.relayJob=id;go('Jobs')},ask:edit})):page==='Queues'?h(QueueMonitor,{queues:d.queues,routes,token:d.token,edit,go}):table('Accounts',['Username','Access','Status',''],users.map(u=>[u.USERNAME,u.AUTHORITY.slice(5),badge(!u.ENABLED?'Disabled':u.LOCKED?'Locked for 15 minutes':'Enabled',u.ENABLED&&!u.LOCKED),u.USERNAME!==d.name&&box('serveractions',btn('Reset password',()=>{tell('');setSecret({name:u.USERNAME})}),u.USERNAME!=='admin'&&btn(u.ENABLED?'Disable':'Enable',()=>post('users/'+u.USERNAME)))]),'Loading users…')),
 secret&&h(PasswordDialog,{token:d.token,...secret,close:()=>setSecret(null),done:text=>{setSecret(null);tell(text);load()}}),
 modal&&box('overlay',h('form',{onSubmit:e=>{e.preventDefault();let v=user?Object.fromEntries(new FormData(e.target)):readSchedule(e.target);if(!v)return err('Wait for a valid calendar preview before saving.');if(!user&&modal!=='Schedule'){v.destinations=new FormData(e.target).getAll('dest');v.dest=v.destinations[0];readOptions(v)}post(user?'users':draft?'routes/'+draft.ID+'/edit':modal==='Schedule'?'routes/'+schedule.ID+'/schedule':'routes',v)}},el('h2',user?'Add user':modal==='Schedule'?'Edit schedule':draft?'Edit paused route #'+draft.ID:'Create transfer route'),modal==='Schedule'?el('section',el('p',schedule.SOURCE+' → '+schedule.DEST),h(ScheduleFields,{route:schedule,token:d.token})):user?el('section',field('Username','name',null,{pattern:'[a-z][a-z0-9_\\-]{2,39}'}),field('Password · 12+ characters','password',null,{type:'password',minLength:12}),field('Role','role',['VIEWER','OPERATOR','ADMIN','CLIENT'])):el('section',h(Locations,{draft,setSource,setTargets}),el('h3','Delivery'),h(ProtectionFields,{draft}),h(RouteOptions,{draft,source,targets}),el('h3','Schedule'),h(ScheduleFields,{route:draft,token:d.token,source}),draft&&el('small','Saves a paused revision.')),error&&box('warn',error),box('top',h('button',{type:'button',onClick:()=>{show('');err('')}},'Cancel'),h('button',{className:'primary'},user?'Create account':modal==='Schedule'?'Save schedule':draft?'Save paused revision':'Activate route')))))
}
ReactDOM.createRoot(document.getElementById('root')).render(h(Dashboard))