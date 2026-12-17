const protocols={rabbit:'RabbitMQ',ibm:'IBM MQ',active:'ActiveMQ',ftp:'FTP',ftps:'FTPS',sftp:'SFTP'}
const ports={rabbit:5671,ibm:1414,active:5671,ftp:21,ftps:21,sftp:22}
const fileService=t=>['ftp','ftps','sftp'].includes(t)
const codePattern='[a-z0-9][a-z0-9_\\-]{0,31}'
function Locations({draft,setSource,setTargets}){
 const [options,set]=React.useState([])
 const [values,change]=React.useState((draft?.TARGETS||draft?.DEST||'').split(','))
 React.useEffect(()=>{Promise.all([api('locations'),api('files/folders')]).then(([locations,folders])=>set([...new Set([...folders,...locations.map(l=>l.PROTOCOL+':'+l.SERVER_ID+'/'+l.LOCATION_ID)])])).catch(()=>set([]))},[])
 const [origin,setOrigin]=React.useState(draft?.SOURCE||'')
 React.useEffect(()=>{setSource(origin)},[origin])
 React.useEffect(()=>{setTargets(values)},[values])
 const input=(name,value,update)=>{
  const current=name==='source'?origin:value,apply=name==='source'?setOrigin:update
  return h('div',{className:'endpointinput'},
   h('input',{name,required:true,autoComplete:'off',value:current,onChange:e=>apply(e.target.value),placeholder:name==='source'?'file:inbox':'file:outbox'}),
   h('select',{'aria-label':'Choose saved '+name,value:'',onChange:e=>{if(e.target.value)apply(e.target.value)}},
    h('option',{value:''},'Locations…'),...options.map(x=>h('option',{key:x,value:x},x))))
 }
 return box('routeplaces',
 el('label','Source',input('source',draft?.SOURCE)),
 ...values.map((v,i)=>box('place',el('label','Destination '+(i+1),input('dest',v,x=>change(values.map((a,k)=>k===i?x:a)))),values.length>1&&h('button',{type:'button',className:'link',onClick:()=>change(values.filter((_,k)=>k!==i))},'Remove'))),
 h('button',{type:'button',className:'link',disabled:values.length>=24,onClick:()=>change([...values,''])},'+ Add destination'),
 el('p','Select a saved server/location or enter file:folder or queue:name. The source is released after all deliveries succeed.'))
}
function ServerDirectory({token,admin,files}){
 const [certs,fill]=React.useState([]),[secure,tls]=React.useState(true)
 React.useEffect(()=>{if(admin)api('certificates').then(fill).catch(()=>fill([]))},[admin])
 const [allServers,set]=React.useState([]),[selected,select]=React.useState(''),[dialog,open]=React.useState(null),[issue,error]=React.useState(''),[checks,result]=React.useState({}),[saving,busy]=React.useState(false)
 const [filter,search]=React.useState(''),[type,choose]=React.useState('rabbit')
 const load=()=>api(admin?'servers':'locations').then(set).catch(()=>error('Unable to load the server directory.'))
 React.useEffect(()=>{load()},[])
 const servers=allServers.filter(s=>fileService(s.protocol||s.PROTOCOL)===files)
 const count=(n,unit)=>n+' '+unit+(n===1?'':'s')
 const title=files?'FTP, FTPS and SFTP':'RabbitMQ, IBM MQ and ActiveMQ'
 if(!admin)return box('panel tools',el('h3',title),el('p','Administrators manage servers and credentials.'),...servers.map(l=>el('p',el('code',l.PROTOCOL+':'+l.SERVER_ID+'/'+l.LOCATION_ID))))
 const visible=servers.filter(s=>(s.id+' '+protocols[s.protocol]).toLowerCase().includes(filter.toLowerCase()))
 const server=visible.find(x=>x.id===selected)||visible[0],loc=dialog?.location,old=dialog?.server,existing=old?.settings||{}
 const show=(d)=>{error('');tls(d?.server?.settings?.TLS!=='false');choose(d?.server?.protocol||(files?'sftp':'rabbit'));open(d)}
 const action=(label,fn,cls='link')=>h('button',{type:'button',className:cls,disabled:saving,onClick:fn},label)
 async function mutate(path,body,id){
  error('');busy(true)
  try{await api('servers'+path,token,body);open(null);search('');select(id||'');result({});await load()}
  catch{error('Could not save. Check IDs, required settings and duplicate addresses. Remove route references before changing a location or server address.')}
  finally{busy(false)}
 }
 async function test(location){
  const id=server.id,path=id+(location?'/locations/'+location:'')
  const update=x=>result(prev=>({...prev,[path]:x}))
  update('Testing…')
  try{const r=await api('servers/'+path+'/test',token,{});update(r.ok?'Connected':'Failed · '+r.error)}catch{update('Failed')}
 }
 const outcome=k=>checks[k]&&box('pill '+(checks[k]==='Connected'?'good':'warn'),checks[k])
 const field=(title,name,value='',props={})=>el('label',title,h('input',{name,defaultValue:value,required:true,autoComplete:'off',...props}))
 const text=(title,name,value,required)=>el('label',title,h('textarea',{name,rows:3,required,defaultValue:value||'',spellCheck:false,autoComplete:'off'}))
 const input=(title,name,required=true)=>field(title,name,existing[name],{required})
 const remove=(path,name,id)=>{if(confirm('Delete '+name+'?'))mutate(path+'/delete',{},id)}
 const conn=dialog?.kind==='server'
 const form=dialog&&box('overlay',h('form',{className:'serverform',onSubmit:event=>{
  event.preventDefault()
  const {id,...settings}=Object.fromEntries(new FormData(event.target))
  if(conn)mutate('',{id,settings,protocol:type,editing:!!old},id)
  else mutate('/'+server.id+'/locations',{id,address:settings.address,editing:!!loc},server.id)
 }},el('h2',conn?(old?'Edit server':files?'New FTP connection':'New queue connection'):(loc?'Edit location':'New location · '+server.id)),
 field(conn?'Server ID':'Location ID','id',old?.id||loc?.LOCATION_ID,{readOnly:!!old||!!loc,pattern:codePattern,placeholder:conn?'finance-east':'orders',title:'Lowercase letters, digits, underscore or hyphen. Start with a letter or digit.'}),
 conn?el('section',el('label','Protocol',h('select',{value:type,disabled:!!old,onChange:e=>{choose(e.target.value);tls(true)}},...Object.entries(protocols).filter(([t])=>fileService(t)===files).map(([v,n])=>h('option',{value:v,key:v},n)))),
 h('div',{key:type},box('hostport',field(type==='ibm'?'Host, or host1(1414),host2(1414) for failover':'Host','HOST',existing.HOST),field('Port','PORT',existing.PORT||ports[type],{type:'number',min:1,max:65535})),
 !fileService(type)&&el('label','Transport',h('select',{name:'TLS',value:secure?'true':'false',onChange:e=>tls(e.target.value==='true')},h('option',{value:'true'},'TLS · encrypted'),h('option',{value:'false'},'Unencrypted'))),
 (type==='ftps'||!fileService(type)&&secure)&&el('section',
 ...[['trust','TRUST_ID','Trusted certificate','System trust store'],['identity','IDENTITY_ID','Client certificate','No client certificate']].map(([category,name,label,placeholder])=>el('label',label,h('select',{name,defaultValue:existing[name]||''},h('option',{value:''},placeholder),...certs.filter(x=>x.category===category).map(x=>h('option',{key:x.id,value:x.id},x.id))))),el('small','Manage TLS certificates under Certificates.')),
 type==='ftp'&&box('warn','Plain FTP exposes credentials and file contents. Use FTPS or SFTP for sensitive files.'),
 type==='rabbit'&&field('Virtual host','VHOST',existing.VHOST||'/'),
 type==='ibm'&&el('section',input('Queue manager','MANAGER'),input('Channel','CHANNEL'),input('TLS peer name · required for TLS','PEER',false),input('Cipher suite · optional','CIPHER',false)),
 ['ftp','ftps'].includes(type)&&field('Root directory','ROOT',existing.ROOT||'/'),
 input('Username','USER'),field('Password','PASSWORD','',{type:'password',autoComplete:'new-password',required:!old&&!['sftp','ibm'].includes(type)}),type==='ibm'&&el('small','The password is optional when a client certificate is selected.'),
 type==='sftp'&&el('section',text('Verified OpenSSH known_hosts entry','HOST_KEYS',existing.HOST_KEYS,true),text('SSH private key · alternative to password','PRIVATE_KEY','',false),field('Key passphrase · optional','KEY_PASSPHRASE','',{type:'password',required:false,autoComplete:'new-password'})),
 old&&el('small','Leave secrets blank to retain existing credentials. Re-enter credentials when changing connection details.'))):
 field(fileService(server.protocol)?'Directory path':'Queue name','address',loc?.ADDRESS_NAME,{placeholder:fileService(server.protocol)?'incoming/orders':'ORDERS.IN'}),
 issue&&box('warn',issue),box('top',action('Cancel',()=>show(null)),h('button',{className:'primary',disabled:saving},saving?'Saving…':conn?'Save server':'Save location'))))
 return el('section',box('panel registry',box('top',el('div',el('h3',title),el('small',count(servers.length,'server')+' · '+count(servers.reduce((n,s)=>n+s.locations.length,0),files?'folder':'queue'))),action(files?'+ New FTP connection':'+ New queue connection',()=>show({kind:'server'}),'primary')),
 !dialog&&issue&&box('warn',issue),
 box('directory',box('serverlist',h('input',{type:'search',placeholder:'Find a server',value:filter,onChange:e=>search(e.target.value)}),
 ...visible.map(s=>h('button',{key:s.id,className:server?.id===s.id?'chosen':'',onClick:()=>{select(s.id);error('')}},el('strong',s.id),el('small',protocols[s.protocol]+' · '+count(s.locations.length,files?'folder':'queue'))))),
 server?box('serverbody',box('row',el('h2',server.id),box('pill hold',protocols[server.protocol])),
 el('p',server.settings.HOST+' · Port '+server.settings.PORT+' · '+(server.protocol==='sftp'?'SSH':server.protocol==='ftp'||server.settings.TLS==='false'?'Unencrypted':'TLS')),
 box('serveractions',action('Test connection',()=>test()),action('Edit server',()=>show({kind:'server',server})),!server.id.startsWith('default-')&&action('Delete server',()=>remove('/'+server.id,server.id)),outcome(server.id)),
 box('row',el('h3',fileService(server.protocol)?'Folder locations':'Queue locations'),action(files?'+ Add folder':'+ Add queue',()=>show({kind:'location'}),'primary')),
 !server.locations.length&&box('empty',files?'Map a location ID to a directory on this server.':'Map a location ID to an existing queue on this broker.'),
 ...server.locations.map(l=>box('locationrow',el('div',el('strong',l.LOCATION_ID),el('code',l.ADDRESS_NAME)),box('serveractions',outcome(server.id+'/locations/'+l.LOCATION_ID),action('Test',()=>test(l.LOCATION_ID)),action('Edit',()=>show({kind:'location',location:l})),action('Delete',()=>remove('/'+server.id+'/locations/'+l.LOCATION_ID,l.LOCATION_ID,server.id)))))):
 box('empty',filter?'No matching servers.':files?'Connect a file server, then add its folders.':'Connect a broker, then add its queues.'))),form)
}
