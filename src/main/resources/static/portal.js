const find=s=>document.querySelector(s),folders=find('#folders'),form=find('form.browse'),items=find('#items'),note=find('#note'),crumbs=find('.crumbs'),progress=find('#progress'),create=find('#newfolder')
let state,path=''
const node=(tag,cls,text)=>{const e=document.createElement(tag);if(cls)e.className=cls;if(text!==undefined)e.textContent=text;return e}
const human=n=>{const i=Math.min(3,Math.floor(Math.log(Math.max(1,n))/Math.log(1024)));return +(n/1024**i).toFixed(1)+' '+['B','KB','MB','GB'][i]}
const reason=status=>status===409?'That name already exists, or the folder is not empty.':status===403?'You do not have permission to do that here.':status===413?'The file is larger than 4 GB.':status===404?'That item no longer exists. Refresh the list.':'The request failed. Check the file name and try again.'
async function call(url,options){
 const response=await fetch('/client/'+url,options)
 if(!response.ok)throw Error(reason(response.status))
 return response
}
async function change(action,body){
 state=await (await call('state')).json()
 await call(action,{method:'POST',headers:{'X-XSRF-TOKEN':state.token,'Content-Type':'application/json'},body:JSON.stringify({folder:folders.value,path,...body})})
 await browse()
}
function button(text,run,cls){const b=node('button',cls,text);b.type='button';b.onclick=()=>Promise.resolve(run()).catch(report);return b}
async function browse(){
 note.textContent=''
 const folder=folders.value,where=path,selected=state.folders.find(x=>x.VIRTUAL_NAME===folder),rights=selected?.PERMISSION
 form.hidden=!selected||rights==='DOWNLOAD';create.hidden=rights!=='FULL'
 crumbs.replaceChildren();items.replaceChildren()
 if(!selected){note.textContent='No folders are shared with you yet. Contact your administrator.';return}
 if(rights==='UPLOAD'){items.textContent='You can upload here, but not see what is inside.';return}
 const rows=await (await call('files?'+new URLSearchParams({folder,path}))).json()
 if(folder!==folders.value||where!==path)return
 const parts=path?path.split('/'):[]
 crumbs.append(button(folder,()=>{path='';return browse()}))
 parts.forEach((name,i)=>crumbs.append('/',button(name,()=>{path=parts.slice(0,i+1).join('/');return browse()})))
 if(!rows.length)items.append(node('p','ledgerempty',rights==='DOWNLOAD'?'This folder is empty.':'This folder is empty. Upload a file to get started.'))
 for(const {name,size,dir} of rows){
  const row=node('div','filerow'),main=node('span','entrymain')
  if(dir)main.append(button(name+'/',()=>{path=[...parts,name].join('/');return browse()},'open'),node('span','','Folder'))
  else main.append(node('strong','',name),node('span','',human(size)))
  row.append(main)
  if(!dir){const link=node('a','','Download');link.href='/client/download?'+new URLSearchParams({folder,path,name});row.append(link)}
  if(rights==='FULL')row.append(button('Rename',()=>{const target=prompt('New name for '+name,name);if(target&&target!==name)return change('rename',{name,target})}),button('Delete',()=>{if(confirm('Delete '+name+'? This cannot be undone.'))return change('delete',{name})},'danger'))
  items.append(row)
 }
}
async function refresh(){
 state=await (await call('state')).json();find('#who').textContent=state.user
 const previous=folders.value||state.folders.find(f=>f.PERMISSION!=='DOWNLOAD')?.VIRTUAL_NAME;folders.replaceChildren()
 for(const f of state.folders)folders.add(new Option(f.VIRTUAL_NAME,f.VIRTUAL_NAME))
 if(state.folders.some(x=>x.VIRTUAL_NAME===previous))folders.value=previous
 const body=find('tbody');body.replaceChildren()
 for(const x of state.activity){
  const row=body.insertRow()
  for(const value of [new Date(x.STAMP).toLocaleString(),x.OPERATION,x.ITEM,x.SHA256])row.insertCell().textContent=value
 }
 await browse()
}
function report(e){note.textContent=e.message}
function send(file,folder,token){
 return new Promise((resolve,reject)=>{
  const request=new XMLHttpRequest(),body=new FormData();body.append('file',file)
  request.open('POST','/client/upload?'+new URLSearchParams({folder,path}));request.setRequestHeader('X-XSRF-TOKEN',token)
  request.upload.onprogress=e=>{if(e.lengthComputable){progress.value=e.loaded/e.total;note.textContent=(e.loaded<e.total?'Uploading ':'Checking ')+file.name+', '+human(e.loaded)+' of '+human(e.total)}}
  request.onload=()=>request.status<300?resolve():reject(Error(file.name+': '+reason(request.status)))
  request.onerror=()=>reject(Error('The connection was lost while uploading '+file.name+'.'))
  request.send(body)
 })
}
form.onsubmit=async e=>{
 e.preventDefault();const folder=folders.value,files=[...form.querySelector('input').files]
 form.querySelector('button').disabled=true;folders.disabled=true;progress.hidden=false
 try{
  for(const file of files){progress.value=0;state=await (await call('state')).json();await send(file,folder,state.token)}
  form.reset();await refresh();note.textContent='Uploaded '+files.length+(files.length===1?' file.':' files.')+' Follow delivery under My transfers.'
 }catch(error){report(error)}finally{form.querySelector('button').disabled=false;folders.disabled=false;progress.hidden=true}
}
create.onclick=()=>{const name=prompt('Name for the new folder');if(name)change('folder',{name}).catch(report)}
folders.onchange=()=>{path='';browse().catch(report)}
find('#refresh').onclick=()=>refresh().catch(report)
refresh().catch(report)
const secret=find('#secret'),secretForm=secret.querySelector('form')
find('#password').onclick=()=>{secretForm.reset();secret.querySelector('[role=alert]').textContent='';secret.showModal()}
secret.querySelector('[value=cancel]').onclick=()=>secret.close()
secretForm.onsubmit=async event=>{
 event.preventDefault();const v=Object.fromEntries(new FormData(secretForm)),say=secret.querySelector('[role=alert]')
 if(v.password!==v.again){say.textContent='The two new passwords do not match.';return}
 const current=await (await call('state')).json()
 const r=await fetch('/client/password',{method:'POST',headers:{'X-XSRF-TOKEN':current.token,'Content-Type':'application/json'},body:JSON.stringify({current:v.current,password:v.password})})
 if(r.ok){secret.close();note.textContent='Your password is changed. Your browser will ask you to sign in with the new one.';return}
 say.textContent=r.status===403?'The current password is not correct.':'Choose a different password with 12 or more characters that does not contain your username.'
}
