function PasswordDialog({token,name,own,close,done}){
 const [issue,report]=React.useState(''),[busy,lock]=React.useState(false)
 async function save(event){
  event.preventDefault();const v=Object.fromEntries(new FormData(event.target))
  if(v.password!==v.again)return report('The two new passwords do not match.')
  lock(true);report('')
  const r=await fetch(own?'/api/password':'/api/users/'+name+'/password',{method:'POST',headers:{'Content-Type':'application/json','X-CSRF-TOKEN':token},body:JSON.stringify({current:v.current||null,password:v.password})}).catch(()=>null)
  lock(false)
  if(r?.ok&&!r.redirected)return done(own?'Your password is changed.':'Password reset for '+name+'.')
  report(r?.status===403?'The current password is not correct.':r?.status===423?'This account is locked for 15 minutes after too many attempts.':'Choose a different password with 12 or more characters that does not contain the username.')
 }
 const field=(label,key,autoComplete)=>el('label',label,h('input',{name:key,type:'password',required:true,minLength:key==='current'?undefined:12,maxLength:72,autoComplete}))
 return box('overlay',h('form',{onSubmit:save},el('h2',own?'Change your password':'Reset password for '+name),own&&field('Current password','current','current-password'),field('New password, 12 or more characters','password','new-password'),field('Repeat the new password','again','new-password'),el('small',own?'Your other sessions will be signed out.':'Their current sessions will be signed out and any lock is removed.'),issue&&box('warn',issue),box('top',h('button',{type:'button',onClick:close},'Cancel'),h('button',{className:'primary',disabled:busy},own?'Change password':'Reset password'))))
}
function AutomationTokens({token,routes}){
 const [rows,fill]=React.useState([]),[open,show]=React.useState(false),[all,every]=React.useState(false),[secret,reveal]=React.useState(''),[issue,report]=React.useState('')
 const load=()=>api('automation-tokens').then(fill).catch(()=>report('Could not load tokens.'))
 React.useEffect(()=>{load()},[])
 const day=t=>new Date(t).toLocaleDateString(undefined,{dateStyle:'medium'})
 async function save(event){
  event.preventDefault();const form=new FormData(event.target),sources=form.getAll('source');report('')
  if(!all&&!sources.length)return report('Choose at least one route.')
  try{const r=await api('automation-tokens',token,{name:form.get('name'),days:Number(form.get('days')),sources:all?null:sources});show(false);reveal(r.token);load()}
  catch{report('Could not create the token. Use a name that is not already taken.')}
 }
 async function remove(name){
  if(!confirm('Remove token '+name+'? Scripts that use it stop working at once.'))return
  try{await api('automation-tokens/'+name+'/delete',token,{});load()}catch{report('Could not remove the token.')}
 }
 return box('panel tools',box('row',el('h3','Tokens for scripts'),btn('+ New token',()=>{report('');every(false);reveal('');show(true)},'primary')),el('p','A scheduler or script can use a token to start a route and check its transfers.'),
  secret&&box('done',el('strong','Copy this token now. It is not shown again.'),el('code',secret)),
  rows.length?box('scroll',el('table',el('thead',el('tr',...['Name','Routes','Expires','Last used',''].map(x=>el('th',x)))),el('tbody',...rows.map(r=>el('tr',el('td',r.TOKEN_ID),el('td',r.SOURCES?r.SOURCES.split(',').join(', '):'All routes'),el('td',!r.EXPIRES_MS?'Never':r.EXPIRES_MS<Date.now()?'Expired':day(r.EXPIRES_MS)),el('td',r.USED_MS?new Date(r.USED_MS).toLocaleString():'Never'),el('td',btn('Remove',()=>remove(r.TOKEN_ID),'link'))))))):box('empty','No tokens yet.'),
  issue&&!open&&box('warn',issue),
  open&&box('overlay',h('form',{onSubmit:save},el('h2','New token'),el('label','Name',h('input',{name:'name',required:true,pattern:'[a-z0-9][a-z0-9_\\-]{1,31}',placeholder:'nightly-scheduler',autoComplete:'off'})),
   el('label','Expires after',h('select',{name:'days',defaultValue:'365'},...[['90','90 days'],['365','1 year'],['730','2 years'],['0','Never']].map(([v,t])=>h('option',{key:v,value:v},t)))),
   el('label',h('input',{type:'checkbox',checked:all,onChange:e=>every(e.target.checked)}),' All routes, including future ones'),
   !all&&box('tokenroutes',...(routes.length?routes.map(r=>h('label',{key:r.ID},h('input',{type:'checkbox',name:'source',value:r.SOURCE}),' '+r.SOURCE)):[el('small','Create a route first.')])),
   issue&&box('warn',issue),box('top',h('button',{type:'button',onClick:()=>show(false)},'Cancel'),h('button',{className:'primary'},'Create token')))))
}
function Settings({token}){
 const [values,fill]=React.useState(null),[note,say]=React.useState('')
 React.useEffect(()=>{api('settings').then(fill).catch(e=>say(e.message))},[])
 async function save(event){
  event.preventDefault();const body=Object.fromEntries([...new FormData(event.target)].map(([k,v])=>[k,Number(v)]))
  const shorter=Object.keys(body).some(k=>body[k]>0&&(values[k]===0||body[k]<values[k]))
  if(shorter&&!confirm('Older records or files will be permanently deleted within about 10 minutes. Continue?'))return
  try{await api('settings',token,body);fill(body);say('Saved.')}catch{say('Could not save. Use 0, or at least 7 days for transfer history and 30 days for the audit trail.')}
 }
 const field=(label,key,help)=>el('div',el('label',label,h('input',{name:key,type:'number',min:0,max:3650,required:true,defaultValue:values[key]})),el('small',help))
 return box('panel tools settings',el('h3','How long to keep records'),el('p','Enter a number of days, or 0 to keep everything. Open and failed transfers are never removed.'),
  values?h('form',{onSubmit:save},field('Finished transfers and their history','history_days','At least 7 days. After this, a message resent by a broker can no longer be recognised as a duplicate.'),field('Audit trail','audit_days','At least 30 days. Check your own compliance rules first.'),field('Archived source files','archive_days','Deletes files that routes moved to the archive folder.'),h('button',{className:'primary'},'Save')):el('p','Loading settings.'),h('div',{role:'status'},note))
}
