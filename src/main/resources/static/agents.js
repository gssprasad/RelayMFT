async function call(path,token,body){
 const r=await fetch('/api/'+path,token?{method:'POST',headers:{'Content-Type':'application/json','X-CSRF-TOKEN':token},body:JSON.stringify(body||{})}:{}).catch(()=>null)
 if(r?.redirected){location.assign('/login');throw Error('Session expired')}
 if(!r?.ok){const e=Error('Request failed');e.status=r?.status||0;throw e}
 const text=await r.text();return text?JSON.parse(text):null
}
const ago=t=>{const s=Math.max(0,Math.round((Date.now()-t)/1000));return s<60?'less than a minute ago':s<3600?Math.floor(s/60)+' min ago':s<86400?Math.floor(s/3600)+' h ago':new Date(t).toLocaleDateString(undefined,{dateStyle:'medium'})}
function saveFile(name,text){const a=document.createElement('a');a.href=URL.createObjectURL(new Blob([text],{type:'text/plain'}));a.download=name;a.click();setTimeout(()=>URL.revokeObjectURL(a.href),1000)}
const agentState=a=>a.paused?['Paused','hold']:!a.joined?['Waiting for install','hold']:!a.online?['Offline','bad']:Object.keys(a.report).some(k=>k.startsWith('folder.'))?['Needs attention','bad']:['Online','good']
function TransferAgents({token}){
 const [rows,fill]=React.useState(null),[sftp,server]=React.useState(null),[edit,open]=React.useState(null),[install,guide]=React.useState(null),[issue,report]=React.useState('')
 const load=()=>call('agents').then(x=>{fill(x);report('')}).catch(()=>report('Could not load the agents.'))
 React.useEffect(()=>{load();call('partner-sftp').then(server).catch(()=>{});const i=setInterval(load,5000);return()=>clearInterval(i)},[])
 async function act(path,done){try{const r=await call('agents/'+path,token,{});done&&done(r);load()}catch{report('That did not work. Refresh the page and try again.')}}
 if(!rows)return box('empty',issue||'Loading agents.')
 return el('section',box('workspaceintro',el('p','An agent runs on another machine. It sends files from that machine to Relay and collects files from Relay. It only makes outgoing connections.'),btn('+ New agent',()=>open({}),'primary')),
  sftp&&!sftp.enabled&&h('div',{className:'notebar'},el('strong','Agents cannot connect yet.'),' SFTP access is off on this Relay. Start it with sftp-server.yaml added to your compose files, as described in OPERATIONS.md.'),
  issue&&box('warn',issue),
  rows.length?h('div',{className:'agentlist'},...rows.map(a=>{
   const [label,tone]=agentState(a),r=a.report
   return h('article',{key:a.name,className:'agentrow'},h('header',null,el('h3',a.name),h('span',{className:'statepill '+tone},label),h('span',{className:'agentseen'},a.seen?'Last contact '+ago(a.seen):a.codeUntil?'Install code valid until '+new Date(a.codeUntil).toLocaleString(undefined,{dateStyle:'medium',timeStyle:'short'}):'The install code has expired')),
    h('ul',{className:'agentfolders'},...a.folders.map(f=>{const bad=Object.entries(r).find(([k,v])=>k.startsWith('folder.')&&v.startsWith(f.location.slice(5)+':'));return h('li',{key:f.location},h('code',null,f.direction==='SEND'?f.local:'Relay folder '+f.location.slice(5)),h('span',null,' to '),h('code',null,f.direction==='SEND'?'Relay folder '+f.location.slice(5):f.local),bad&&h('p',{className:'why'},bad[1].slice(f.location.length-3)))})),
    r.error&&h('p',{className:'why'},'Last error: '+r.error),
    h('footer',null,h('span',null,r.machine?r.machine+', '+r.system+', agent '+r.version+'. '+r.sent+' sent and '+r.received+' collected since it started'+(r.moved?', last '+ago(+r.moved):'')+'.':''),
     box('actions',btn('Change folders',()=>open(a),'link'),btn(a.paused?'Resume':'Pause',()=>act(a.name+'/pause'),'link'),btn('New install code',()=>{if(!a.joined||confirm('Create a new install code for '+a.name+'? The current installation keeps working until the code is used on a machine.'))act(a.name+'/code',c=>guide({name:a.name,folders:a.folders,code:c.code}))},'link'),btn('Remove',()=>{if(confirm('Remove agent '+a.name+'? It loses access at once. Files already in Relay stay.'))act(a.name+'/delete')},'link'))))
  })):box('panel empty',el('h3','No agents yet'),el('p','Create one for each machine that should exchange files with Relay.')),
  edit&&h(AgentForm,{token,agent:edit,close:()=>open(null),done:made=>{open(null);load();if(made)guide(made)}}),
  install&&h(InstallGuide,{...install,sftp,close:()=>guide(null)}))
}
function AgentForm({token,agent,close,done}){
 const fresh=!agent.name,[rows,set]=React.useState(agent.folders||[{direction:'SEND',local:'',location:'file:',keep:true}]),[issue,report]=React.useState(''),[busy,lock]=React.useState(false)
 const change=(i,v)=>set(rows.map((r,n)=>n===i?{...r,...v}:r))
 async function save(event){
  event.preventDefault();const name=fresh?new FormData(event.target).get('name'):agent.name,folders=rows.map(r=>({...r,local:r.local.trim()}))
  lock(true);report('')
  try{const made=await call(fresh?'agents':'agents/'+name,token,{name,folders});done(fresh?{name,folders,code:made.code}:null)}
  catch(e){report(e.status===409?'That name is already used by an agent or a user.':'Check the folders. Each needs a full path on the other machine and its own Relay folder, using letters, numbers, - and _.')}finally{lock(false)}
 }
 return box('overlay',h('form',{className:'wideform',onSubmit:save},el('h2',fresh?'New agent':'Folders for '+agent.name),
  fresh&&el('label','Agent name',h('input',{name:'name',required:true,pattern:'[a-z][a-z0-9_\\-]{2,39}',placeholder:'warehouse-1',autoComplete:'off'}),el('small','Small letters, numbers, - and _.')),
  ...rows.map((r,i)=>h('fieldset',{key:i,className:'folderset'},el('label','Direction',h('select',{value:r.direction,onChange:e=>change(i,{direction:e.target.value})},h('option',{value:'SEND'},'Send to Relay'),h('option',{value:'RECEIVE'},'Collect from Relay'))),
   el('label','Folder on that machine',h('input',{value:r.local,required:true,maxLength:250,placeholder:'/data/outgoing or D:/outgoing',onChange:e=>change(i,{local:e.target.value})})),
   el('label','Relay folder',h('input',{value:r.location.slice(5),required:true,pattern:'[A-Za-z0-9_\\-]{1,64}',placeholder:'orders',onChange:e=>change(i,{location:'file:'+e.target.value})})),
   r.direction==='SEND'&&h('label',{className:'tick'},h('input',{type:'checkbox',checked:r.keep,onChange:e=>change(i,{keep:e.target.checked})}),' Keep sent files in a “sent” folder there'),
   rows.length>1&&h('button',{type:'button',className:'link',onClick:()=>set(rows.filter((_,n)=>n!==i))},'Remove folder'))),
  rows.length<20&&h('button',{type:'button',onClick:()=>set([...rows,{direction:'RECEIVE',local:'',location:'file:',keep:true}])},'+ Add folder'),
  el('p','Use the Relay folder as the source or destination of a route to move the files on.'),
  issue&&box('warn',issue),box('top',h('button',{type:'button',onClick:close},'Cancel'),h('button',{className:'primary',disabled:busy},fresh?'Create agent':'Save folders'))))
}
function InstallGuide({name,folders,code,sftp,close}){
 const [host,at]=React.useState(location.hostname),[port,via]=React.useState('2222')
 const slash=p=>p.replace(/\\/g,'/'),text=['host='+host,'port='+port,'fingerprint='+(sftp?.fingerprint||'TURN SFTP ACCESS ON, THEN COPY THE FINGERPRINT FROM GATEWAY'),'user='+name,'code='+code,'state=state','','# The agent only touches folders inside these. The owner of this machine decides.',...[...new Set(folders.map(f=>slash(f.local)))].map((p,i)=>'allow.'+(i+1)+'='+p),''].join('\n')
 return box('overlay',h('div',{className:'sheet'},el('h2','Install '+name),el('p','The code below works once, for 24 hours. It is not shown again.'),
  h('ol',{className:'installsteps'},
   el('li',el('strong','Check the address'),el('p','Enter the address and port the other machine uses to reach Relay.'),h('div',{className:'addressline'},h('input',{'aria-label':'Relay address',value:host,onChange:e=>at(e.target.value)}),h('input',{'aria-label':'Port',value:port,size:6,onChange:e=>via(e.target.value)})),['localhost','127.0.0.1'].includes(host)&&el('p','This address only works for an agent on the same computer as Relay.')),
   el('li',el('strong','Download both files'),box('actions',h('a',{className:'button',href:'/api/agents/package',download:'relay-agent.zip'},'Agent program'),h('button',{type:'button',onClick:()=>saveFile('agent.properties',text)},'Settings for '+name))),
   el('li',el('strong','Start it on the other machine'),el('p','Install Java 21, unzip the program, put agent.properties in the relay-agent folder and run:'),el('code','sh start-agent.sh'),el('p','On Windows, open start-agent.bat.'))),
  h('details',null,el('summary','Show the settings file'),h('pre',null,text)),
  box('top',el('span'),h('button',{className:'primary',onClick:close},'Done'))))
}
const KINDS={CLAUDE:'Claude',AZURE:'Azure OpenAI',OPENAI:'OpenAI',LOCAL:'Local model'}
const STARTERS={
 'Failure helper':['failure-helper','Explain why transfers failed. Find the cause from the error, the steps and the route setup, then say exactly what to check or change. If many transfers share one cause, say so once.',true,0],
 'Operations assistant':['operations','Answer questions about routes, transfers, agents and volumes. Give the numbers first, then anything unusual.',false,0],
 'Route builder':['route-builder','Turn a plain request into a route. Use saved locations where they exist. If the source or destination is unclear, ask. Suggest the route with suggest_change so a person can review it.',true,0],
 'Watcher':['watcher','Watch for missing files, unusual volumes, repeated failures and agents that are offline. Compare with earlier days before calling something unusual.',false,60]}
const ACTION_WORDS={RETRY_TRANSFER:'Retry a transfer',PAUSE_ROUTE:'Pause a route',RESUME_ROUTE:'Resume a route',CREATE_ROUTE:'Add a route'}
function AiAgents({token,admin,routes}){
 const [d,fill]=React.useState(null),[tab,show]=React.useState('ask'),[issue,report]=React.useState('')
 const load=()=>call('ai').then(x=>{fill(x);report('')}).catch(()=>report('Could not load the AI agents.'))
 React.useEffect(()=>{load();const i=setInterval(load,5000);return()=>clearInterval(i)},[])
 if(!d)return box('empty',issue||'Loading AI agents.')
 const waiting=d.suggestions.filter(s=>s.STATE==='PENDING').length
 return el('section',box('viewtabs',...[['ask','Ask'],['approve','Approvals'+(waiting?' ('+waiting+')':'')],admin&&['setup','Setup']].filter(Boolean).map(([k,t])=>h('button',{key:k,type:'button','aria-pressed':tab===k,onClick:()=>show(k)},t))),issue&&box('warn',issue),
  h('div',{hidden:tab!=='ask'},h(AiAsk,{token,d,load,admin,setup:()=>show('setup'),approvals:()=>show('approve')})),tab==='approve'&&h(AiApprovals,{token,d,load}),tab==='setup'&&admin&&h(AiSetup,{token,d,load,routes}))
}
function AiAsk({token,d,load,admin,setup,approvals}){
 const ready=id=>d.services.some(s=>s.id===id),agents=d.agents.filter(a=>a.active&&a.services.some(ready))
 const [pick,choose]=React.useState(''),[service,use]=React.useState(''),[chat,open]=React.useState(null),[talk,hear]=React.useState(null),[issue,report]=React.useState(''),[text,type]=React.useState(()=>{const q=window.relayAsk||'';window.relayAsk=null;return q}),end=React.useRef(null)
 const agent=agents.find(a=>a.id===pick)||agents[0],allowed=agent?d.services.filter(s=>agent.services.includes(s.id)):[],current=allowed.find(s=>s.id===service)||allowed[0]
 React.useEffect(()=>{
  if(!chat)return hear(null)
  let live=true,timer
  const step=()=>call('ai/chats/'+chat).then(x=>{if(!live)return;hear(x);if(x.working)timer=setTimeout(step,1000)}).catch(()=>{if(live)report('This conversation could not be loaded.')})
  step();return()=>{live=false;clearTimeout(timer)}
 },[chat,talk?.again])
 React.useEffect(()=>{end.current?.scrollIntoView({block:'nearest'})},[talk?.messages?.length])
 async function ask(event){
  event?.preventDefault();const words=text.trim();if(!words||talk?.working)return
  report('')
  try{const r=await call('ai/chats',token,{agent:agent.id,service:current.id,chat:watched?null:chat,text:words,zone:Intl.DateTimeFormat().resolvedOptions().timeZone});type('');hear(x=>({messages:[...(watched?[]:x?.messages||[]),{ID:'new',KIND:'user',BODY:words}],working:true,again:Date.now()}));open(r.chat);load()}
  catch(e){report(e.status===409?'Wait for the current answer first.':e.status===429?'Several agents are busy. Try again in a minute.':'The question was not sent. Choose an agent and an AI service, then try again.')}
 }
 const watched=d.agents.some(a=>a.latest?.chat===chat)||talk?.messages?.[0]?.BODY.startsWith('This is your scheduled check')
 if(!agents.length)return box('panel empty',el('h3',d.services.length?'No AI agent is ready':'Connect an AI service first'),el('p',admin?'Add an AI service, then create an agent and choose which services it may use.':'Ask an administrator to set up an AI agent.'),admin&&btn('Open Setup',setup,'primary'))
 const switchTo=id=>{choose(id);use('');open(null)}
 const steps=talk?.messages||[],checks=d.agents.filter(a=>a.latest)
 return h('div',{className:'askpage'},h('div',{className:'askside'},el('label','Agent',h('select',{value:agent.id,onChange:e=>switchTo(e.target.value)},...agents.map(a=>h('option',{key:a.id,value:a.id},a.id)))),
   el('label','AI service',h('select',{value:current?.id,onChange:e=>use(e.target.value)},...allowed.map(s=>h('option',{key:s.id,value:s.id},s.id+' ('+s.model+')')))),
   h('p',{className:'askpurpose'},agent.purpose),h('button',{type:'button',onClick:()=>{open(null);type('')}},'New question'),
   checks.length>0&&h('div',null,el('h4','Scheduled checks'),...checks.map(a=>h('button',{key:a.id,type:'button',className:'asklink','aria-pressed':chat===a.latest.chat,onClick:()=>{choose(a.id);open(a.latest.chat)}},h('span',null,a.id),h('small',{className:a.latest.attention?'bad':''},(a.latest.attention?'Needs attention, ':'OK, ')+ago(a.latest.stamp))))),
   d.chats.length>0&&h('div',null,el('h4','Your questions'),...d.chats.map(c=>h('button',{key:c.chat,type:'button',className:'asklink','aria-pressed':chat===c.chat,onClick:()=>{if(agents.some(a=>a.id===c.agent))choose(c.agent);open(c.chat)}},h('span',null,c.title),h('small',null,c.agent+', '+ago(c.stamp)))))),
  h('div',{className:'askmain'},h('div',{className:'asktalk','aria-live':'polite'},
    !steps.length&&h('div',{className:'askempty'},el('h3','Ask '+agent.id),el('p','Choose a question or write your own.'),...['What failed today, and why?','Is anything stuck or waiting right now?','How do today’s volumes compare with last week?'].map(q=>h('button',{key:q,type:'button',onClick:()=>type(q)},q))),
    ...steps.map((m,i)=>m.KIND==='step'?m.BODY&&h('p',{key:m.ID,className:'askstep'},m.BODY):h('div',{key:m.ID+'-'+i,className:'askword '+m.KIND},m.BODY)),
    talk?.working&&h('p',{className:'askstep'},'Working.'),
    steps.some(m=>m.BODY==='Prepared a change for approval')&&!talk?.working&&btn('Review the suggested change',approvals),h('span',{ref:end})),
   issue&&box('warn',issue),
   h('form',{className:'askform',onSubmit:ask},h('textarea',{'aria-label':'Your question',rows:3,maxLength:4000,value:text,placeholder:'Ask about routes, transfers or failures',onChange:e=>type(e.target.value),onKeyDown:e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.nativeEvent.isComposing)ask(e)}}),h('button',{className:'primary',disabled:!text.trim()||!!talk?.working},'Ask')),
   h('small',null,'The AI service sees route names, file names, states and error messages. It never sees file contents, passwords or keys. Check important answers.')))
}
function AiApprovals({token,d,load}){
 const [note,say]=React.useState(''),[busy,lock]=React.useState(0)
 const what=s=>{let x={};try{x=JSON.parse(s.DETAIL_DATA)}catch{}return s.ACTION_NAME==='RETRY_TRANSFER'?[x.file,x.source+' to '+x.destination]:s.ACTION_NAME==='CREATE_ROUTE'?[x.source+' to '+(x.destinations||[]).join(', '),'Files: '+x.mask+'. '+(x.seconds?'Checks every '+x.seconds+' seconds':'On arrival')+'. '+(x.keep?'Keeps the source file':'Removes the source file after delivery')+'. Added paused.']:['#'+s.TARGET+' '+x.source,'to '+x.destination]}
 async function decide(s,approve){lock(s.ID);say('');try{const r=await call('ai/suggestions/'+s.ID,token,{approve});say(approve?r.outcome:'Rejected.')}catch{say('Someone already decided this, or it is too old.')}lock(0);load()}
 const open=d.suggestions.filter(s=>s.STATE==='PENDING'),past=d.suggestions.filter(s=>s.STATE!=='PENDING')
 return el('section',note&&h('p',{className:'done',role:'status'},note),open.length?h('div',{className:'agentlist'},...open.map(s=>{const [title,more]=what(s);return h('article',{key:s.ID,className:'agentrow'},h('header',null,el('h3',ACTION_WORDS[s.ACTION_NAME]),h('span',{className:'agentseen'},'Suggested by '+s.AGENT_ID+', '+ago(s.STAMP))),h('p',null,h('code',null,title)),h('p',null,more),h('p',{className:'quote'},s.REASON),h('footer',null,el('span'),box('actions',h('button',{disabled:busy===s.ID,onClick:()=>decide(s,false)},'Reject'),h('button',{className:'primary',disabled:busy===s.ID,onClick:()=>decide(s,true)},'Approve'))))})):box('panel empty',el('h3','Nothing to approve'),el('p','Changes that an AI agent suggests wait here. Nothing happens until someone approves.')),
  past.length>0&&box('panel',el('h3','Decided'),box('scroll',el('table',el('thead',el('tr',...['Change','For','Suggested by','Decision','Result'].map(x=>el('th',x)))),el('tbody',...past.map(s=>el('tr',el('td',ACTION_WORDS[s.ACTION_NAME]),el('td',what(s)[0]),el('td',s.AGENT_ID),el('td',({DONE:'Approved',FAILED:'Approved',APPROVED:'Approved',REJECTED:'Rejected',EXPIRED:'Withdrawn'})[s.STATE]+(s.DECIDED_BY?' by '+s.DECIDED_BY:'')),el('td',s.OUTCOME||'')))))))) 
}
function AiSetup({token,d,load,routes}){
 const [s,fill]=React.useState(null),[service,editService]=React.useState(null),[agent,editAgent]=React.useState(null),[note,say]=React.useState('')
 const refresh=()=>{load();return call('ai-setup').then(fill).catch(()=>say('Could not load the setup.'))}
 React.useEffect(()=>{refresh()},[])
 if(!s)return box('empty',note||'Loading setup.')
 async function test(x){say('Testing '+x.id+'.');try{const r=await call('ai-setup/services/'+x.id+'/test',token);say(x.id+': '+r.text)}catch{say('The test could not run.')}refresh()}
 async function remove(path,question){if(!confirm(question))return;try{await call('ai-setup/'+path+'/delete',token);say('Removed.')}catch(e){say(e.status===409?'An agent still uses this service. Change that agent first.':'Could not remove it.')}refresh()}
 const head=(...x)=>el('thead',el('tr',...x.map(t=>el('th',t))))
 return el('section',note&&h('p',{className:'done',role:'status'},note),
  box('panel',box('row',el('h3','AI services'),btn('+ Add service',()=>editService({}),'primary')),s.services.length?box('scroll',el('table',head('Name','Type','Model','Used in 24 hours','Status',''),el('tbody',...s.services.map(x=>el('tr',el('td',el('strong',x.id)),el('td',KINDS[x.kind]),el('td',x.model),el('td',x.used.toLocaleString()+' of '+x.dailyTokens.toLocaleString()+' tokens'),el('td',x.enabled?'On':'Off'),el('td',box('actions',btn('Test',()=>test(x),'link'),btn('Edit',()=>editService(x),'link'),btn('Remove',()=>remove('services/'+x.id,'Remove '+x.id+'? Its key is deleted from Relay.'),'link')))))))):el('p','Add Claude, Azure OpenAI, OpenAI or a local model. Keys are stored encrypted and are never shown again.')),
  box('panel',box('row',el('h3','AI agents'),s.services.length>0&&btn('+ New AI agent',()=>editAgent({}),'primary')),d.agents.length?box('scroll',el('table',head('Name','May use','Can see','Changes','Scheduled check','Status',''),el('tbody',...d.agents.map(a=>el('tr',el('td',el('strong',a.id)),el('td',a.services.join(', ')),el('td',a.sources?a.sources.join(', '):'All routes'),el('td',a.suggests?'Suggests, a person approves':'Read only'),el('td',a.minutes?'Every '+(a.minutes<60?a.minutes+' min':a.minutes===60?'hour':a.minutes===1440?'day':a.minutes/60+' hours'):'None'),el('td',a.active?'On':'Off'),el('td',box('actions',btn('Edit',()=>editAgent(a),'link'),btn('Remove',()=>remove('agents/'+a.id,'Remove AI agent '+a.id+'? Earlier conversations stay.'),'link')))))))):el('p',s.services.length?'Create an agent and choose which AI services people can pick for it.':'Add an AI service first.')),
  service&&h(ServiceForm,{token,old:service,close:()=>editService(null),done:()=>{editService(null);say('Saved. Use Test to check the connection.');refresh()}}),
  agent&&h(AiAgentForm,{token,old:agent,services:s.services,calls:s.calls,routes,close:()=>editAgent(null),done:()=>{editAgent(null);say('Agent saved.');refresh()}}))
}
function ServiceForm({token,old,close,done}){
 const fresh=!old.id,[kind,set]=React.useState(old.kind||'CLAUDE'),[models,list]=React.useState([]),[issue,report]=React.useState(''),[busy,lock]=React.useState(false),form=React.useRef(null)
 const read=()=>{const v=Object.fromEntries(new FormData(form.current));return {id:old.id||v.id,kind,url:v.url||null,model:v.model||'',key:v.key||'',dailyTokens:Number(v.dailyTokens),enabled:v.enabled==='on'}}
 async function find(){
  lock(true);report('')
  try{const r=await call('ai-setup/models',token,read());if(r.problem)report(r.problem);else if(r.models.length){list(r.models);if(!r.models.includes(form.current.elements.model.value))form.current.elements.model.value=''}else report('No models were listed. Type the model name.')}catch{report('Fill in the name, address and key first.')}finally{lock(false)}
 }
 async function save(event){event.preventDefault();lock(true);report('');try{await call('ai-setup/services',token,read());done()}catch{report('Check the fields. If the address changed, enter the key again.')}finally{lock(false)}}
 return box('overlay',h('form',{ref:form,onSubmit:save},el('h2',fresh?'Add AI service':'Edit '+old.id),
  el('label','Type',h('select',{value:kind,onChange:e=>{set(e.target.value);list([])}},...Object.entries(KINDS).map(([k,v])=>h('option',{key:k,value:k},v)))),
  fresh&&el('label','Name people will see',h('input',{name:'id',required:true,pattern:'[a-z0-9][a-z0-9_\\-]{0,31}',placeholder:'claude',autoComplete:'off'})),
  ['AZURE','LOCAL'].includes(kind)&&h('label',{key:kind+'url'},'Address',h('input',{name:'url',required:true,defaultValue:old.kind===kind?old.url:kind==='LOCAL'?'http://host.docker.internal:11434/v1':'',placeholder:kind==='AZURE'?'https://your-resource.openai.azure.com':''}),el('small',kind==='LOCAL'?'This is where Ollama answers when it runs on the same computer as Relay’s container.':'The endpoint of your Azure OpenAI resource.')),
  h('label',{key:kind+'key'},kind==='LOCAL'?'API key, if it needs one':'API key',h('input',{name:'key',type:'password',autoComplete:'new-password',required:kind!=='LOCAL'&&!(old.hasKey&&old.kind===kind),placeholder:old.hasKey&&old.kind===kind?'Saved. Leave empty to keep it':''})),
  h('label',{key:kind+'model'},kind==='AZURE'?'Deployment name':'Model',h('input',{name:'model',required:true,defaultValue:old.kind===kind?old.model:kind==='CLAUDE'?'claude-opus-5-5':'',list:models.length?'aimodels':undefined,autoComplete:'off'}),h('datalist',{id:'aimodels'},...models.map(m=>h('option',{key:m,value:m})))),
  kind!=='AZURE'&&h('button',{type:'button',disabled:busy,onClick:find},models.length?models.length+' models found. Choose one above':'Find available models'),
  el('label','Daily limit in tokens',h('input',{name:'dailyTokens',type:'number',min:1000,max:100000000,required:true,defaultValue:old.dailyTokens||500000}),el('small','Agents stop using this service once it has used this much in 24 hours.')),
  h('label',{className:'tick'},h('input',{name:'enabled',type:'checkbox',defaultChecked:old.enabled!==false}),' Available to agents'),
  issue&&box('warn',issue),box('top',h('button',{type:'button',onClick:close},'Cancel'),h('button',{className:'primary',disabled:busy},'Save service'))))
}
function AiAgentForm({token,old,services,calls,routes,close,done}){
 const fresh=!old.id,[starter,start]=React.useState(fresh?'Failure helper':''),base=STARTERS[starter],[all,every]=React.useState(!old.sources),[minutes,check]=React.useState(String(old.minutes??base?.[3]??0)),[issue,report]=React.useState('')
 const known=[...new Set([...(old.sources||[]),...routes.map(r=>r.SOURCE)])]
 async function save(event){
  event.preventDefault();const v=new FormData(event.target);report('')
  const body={id:old.id||v.get('id'),purpose:v.get('purpose'),services:v.getAll('service'),sources:all?null:v.getAll('source'),suggests:v.get('suggests')==='on',minutes:Number(minutes),alert:v.get('alert')||null,active:v.get('active')==='on'}
  if(!body.services.length)return report('Choose at least one AI service.')
  if(!all&&!body.sources.length)return report('Choose at least one route.')
  try{await call('ai-setup/agents',token,body);done()}catch{report('Check the name and the job description.')}
 }
 return box('overlay',h('form',{onSubmit:save},el('h2',fresh?'New AI agent':'Edit '+old.id),
  fresh&&el('label','Start from',h('select',{value:starter,onChange:e=>{start(e.target.value);check(String(STARTERS[e.target.value]?.[3]??0))}},...Object.keys(STARTERS).map(k=>h('option',{key:k},k)),h('option',{value:''},'Blank'))),
  fresh&&h('label',{key:'n'+starter},'Name',h('input',{name:'id',required:true,pattern:'[a-z0-9][a-z0-9_\\-]{1,39}',defaultValue:base?.[0]||'',autoComplete:'off'})),
  h('label',{key:'p'+starter},'Its job, in plain English',h('textarea',{name:'purpose',required:true,minLength:10,maxLength:2000,rows:5,defaultValue:old.purpose||base?.[1]||''})),
  h('fieldset',{className:'choices'},el('legend','AI services people can choose from'),...services.map(s=>h('label',{key:s.id,className:'tick'},h('input',{type:'checkbox',name:'service',value:s.id,defaultChecked:fresh?s.enabled:old.services.includes(s.id)}),' '+s.id+' ('+KINDS[s.kind]+', '+s.model+')'))),
  h('fieldset',{className:'choices'},el('legend','Routes it can see'),h('label',{className:'tick'},h('input',{type:'checkbox',checked:all,onChange:e=>every(e.target.checked)}),' All routes, including future ones'),!all&&box('tokenroutes',...known.map(x=>h('label',{key:x,className:'tick'},h('input',{type:'checkbox',name:'source',value:x,defaultChecked:old.sources?.includes(x)}),' '+x)))),
  h('label',{key:'s'+starter,className:'tick'},h('input',{type:'checkbox',name:'suggests',defaultChecked:old.suggests??base?.[2]??false}),' May suggest changes. A person must approve each one'),
  el('label','Check on its own',h('select',{value:minutes,onChange:e=>check(e.target.value)},...[['0','Never, only answer questions'],['15','Every 15 minutes'],['60','Every hour'],['360','Every 6 hours'],['1440','Every day']].map(([v,t])=>h('option',{key:v,value:v},t)))),
  minutes!=='0'&&el('small','Scheduled checks use the first service ticked above and count toward its daily limit.'),
  minutes!=='0'&&el('label','Send an alert to',h('select',{name:'alert',defaultValue:old.alert||''},h('option',{value:''},'Nobody, show it here only'),...calls.map(c=>h('option',{key:c},c))),el('small','These are the API calls saved under Connections.')),
  h('label',{className:'tick'},h('input',{type:'checkbox',name:'active',defaultChecked:old.active!==false}),' On'),
  issue&&box('warn',issue),box('top',h('button',{type:'button',onClick:close},'Cancel'),h('button',{className:'primary'},'Save agent'))))
}
