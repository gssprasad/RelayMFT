function Certificates({token}){
 const [rows,set]=React.useState([]),[tab,pick]=React.useState('trust'),[form,show]=React.useState(false),[issue,error]=React.useState(''),[busy,lock]=React.useState(false)
 const sections={trust:['Trusted certificates','Trust a server or certificate authority for a TLS connection. Import one PEM or DER certificate.'],identity:['Client certificates','Identify Relay to a server using mutual TLS. Import a password-protected PKCS#12 file with one private key and its certificate chain.'],gateway:['Client gateway','The incoming HTTPS certificate is mounted by the deployment. Replace the certificate and key together, then restart Relay.']}
 const load=()=>api('certificates').then(set).catch(()=>error('Could not load certificates.'))
 React.useEffect(()=>{load()},[])
 async function save(e){
  e.preventDefault();const data=new FormData(e.target),file=data.get('file')
  if(file.size>256*1024)return error('Choose a file up to 256 KiB.')
  lock(true)
  try{
   const bytes=new Uint8Array(await file.arrayBuffer())
   let raw='';for(const b of bytes)raw+=String.fromCharCode(b)
   await api('certificates',token,{id:data.get('id'),category:tab,base64:btoa(raw),password:data.get('password')||''})
   error('');show(false);await load()
  }catch{error('Check the certificate, dates, format, unique ID and password.')}
  finally{lock(false)}
 }
 async function remove(id){
  if(!confirm('Remove certificate '+id+'?'))return
  try{await api('certificates/'+id+'/delete',token,{});error('');await load()}catch{error('Remove all server references before deleting this certificate.')}
 }
 const visible=rows.filter(r=>r.category===tab)
 return el('section',box('subnav',...Object.keys(sections).map(k=>h('button',{key:k,'aria-pressed':tab===k,onClick:()=>{pick(k);error('')}},sections[k][0]))),
 box('panel registry',box('row',el('h3',sections[tab][0]),tab!=='gateway'&&btn('+ Import certificate',()=>{error('');show(true)},'primary')),
 el('p',sections[tab][1]),!form&&issue&&box('warn',issue),
 !visible.length&&box('empty',tab==='gateway'?'No gateway certificate mounted.':'No certificates imported in this section.'),
 ...visible.map(x=>box('locationrow',el('div',el('strong',x.id),el('p',x.subject),el('small','Issued by '+x.issuer),el('code','SHA-256 '+x.fingerprint)),
 box('serveractions',badge((x.expires<Date.now()?'Expired ':'Expires ')+new Date(x.expires).toLocaleDateString(),x.expires>Date.now()+2592000000),tab!=='gateway'&&btn('Remove',()=>remove(x.id),'link'))))),
 form&&box('overlay',h('form',{onSubmit:save},el('h2','Import certificate'),el('p',sections[tab][1]),el('label','Certificate ID',h('input',{name:'id',required:true,pattern:codePattern,placeholder:'partner-east'})),el('label','Certificate file',h('input',{type:'file',name:'file',required:true})),tab==='identity'&&el('label','PKCS#12 password',h('input',{type:'password',name:'password',required:true,autoComplete:'new-password'})),issue&&box('warn',issue),box('top',h('button',{type:'button',disabled:busy,onClick:()=>{show(false);error('')}},'Cancel'),h('button',{className:'primary',disabled:busy},'Import')))))
}

function PayloadKeys({token}){
 const [rows,set]=React.useState(null),[issue,error]=React.useState(''),[busy,lock]=React.useState(false)
 const load=()=>api('payload-keys').then(set).catch(()=>error('Could not load encryption keys.'))
 React.useEffect(()=>{load()},[])
 async function rotate(ev){
  ev.preventDefault()
  const form=ev.currentTarget,label=new FormData(form).get('label')
  if(!confirm('Activate '+label+' for all Relay payload encryption? Other systems must support the Relay key format and share this key store.'))return
  lock(true);error('')
  try{await api('payload-keys',token,{label});form.reset();await load()}
  catch{error('Could not create key. Check that the ID is unique.')}
  finally{lock(false)}
 }
 return el('section',box('panel registry',el('h3','Encryption & decryption keys'),
  el('p','Relay uses AES-256-GCM. The active key encrypts new payloads and decrypts matching messages. Older keys stay available for decryption.'),
  el('p','Key material stays on the server. Back up the database and deployment secret separately before rotating keys.'),
  h('form',{className:'row',onSubmit:rotate},el('label','New key ID',h('input',{name:'label',placeholder:'payments-2026',required:true,pattern:codePattern})),h('button',{className:'primary',disabled:busy||!rows},rows?.length?'Generate & rotate':'Generate & activate')),
  issue&&box('warn',issue)),
  rows&&box('panel registry',el('h3','Key history'),...rows.map((r,i)=>box('locationrow',el('div',el('strong',r.label),el('p',new Date(r.created).toLocaleString())),badge(i?'Decryption only':'Active',!i))),
  box('locationrow',el('div',el('strong','Deployment default'),el('p','Original Relay payload format')),badge(rows.length?'Decryption only':'Active',!rows.length))))
}

function KeyManagement({token}){
 const [tab,pick]=React.useState('public')
 return el('section',box('subnav',...Object.entries({public:'PGP public keys',private:'PGP private keys',aes:'AES keys'}).map(([id,title])=>h('button',{key:id,'aria-pressed':tab===id,onClick:()=>pick(id)},title))),
 tab==='aes'?h(PayloadKeys,{token}):h(PgpRegistry,{key:tab,kind:tab,token}))
}
function PgpRegistry({token,kind}){
 const secret=kind==='private'
 const [rows,set]=React.useState(null),[form,show]=React.useState(false),[busy,lock]=React.useState(false),[issue,error]=React.useState('')
 const load=()=>api('pgp-options').then(items=>set(items.filter(x=>x.kind===kind))).catch(()=>error('Could not load the key list.'))
 React.useEffect(()=>{load()},[])
 async function save(e){
  e.preventDefault()
  const data=new FormData(e.currentTarget),file=data.get('file')
  if(!file.size||file.size>262144)return error('Choose a nonempty key file up to 256 KiB.')
  lock(true)
  try{
   let raw=''
   for(const b of new Uint8Array(await file.arrayBuffer()))raw+=String.fromCharCode(b)
   await api('pgp-keys',token,{id:data.get('id'),kind,base64:btoa(raw),password:data.get('password')||''})
   show(false);error('');await load()
  }catch{error('Import failed. Check the unique ID, key type, encryption capability and '+(secret?'passphrase.':'expiry date.'))}
  finally{lock(false)}
 }
 async function remove(id){
  if(!confirm('Remove '+id+'? Keep an offline backup for historical messages.'))return
  try{await api('pgp-keys/'+id+'/delete',token,{});error('');await load()}catch{error('Could not remove key. Check active and paused routes for references.')}
 }
 const title='Import '+kind+' key'
 return box('panel registry',box('row',el('h3',secret?'PGP decryption':'PGP encryption'),btn('+ '+title,()=>{error('');show(true)},'primary')),
 el('p',secret?'Import your private key to decrypt incoming files. Relay encrypts the key and passphrase at rest.':'Import a recipient’s public key to encrypt outgoing files. Verify the fingerprint with the recipient before use.'),
 !form&&issue&&box('warn',issue),rows?.length===0&&box('empty','No PGP '+kind+' keys imported.'),
 ...(rows||[]).map(x=>box('locationrow',el('div',el('strong',x.id),el('p','Imported '+new Date(x.created).toLocaleString()),el('code',x.fingerprint.match(/.{1,4}/g).join(' '))),box('serveractions',badge(secret?'Decrypt':'Encrypt',true),btn('Remove',()=>remove(x.id),'link')))),
 form&&box('overlay',h('form',{onSubmit:save},el('h2',title),el('p','Choose one ASCII-armored or binary OpenPGP key ring, up to 256 KiB.'),
 el('label','Key ID',h('input',{name:'id',pattern:codePattern,placeholder:secret?'relay-private':'partner-public',required:true})),
 el('label','Key file',h('input',{name:'file',type:'file',required:true})),
 secret&&el('label','Passphrase, if protected',h('input',{name:'password',type:'password',autoComplete:'new-password'})),
 issue&&box('warn',issue),box('top',h('button',{type:'button',disabled:busy,onClick:()=>{error('');show(false)}},'Cancel'),h('button',{className:'primary',disabled:busy},busy?'Importing…':title)))))
}
function ProtectionFields({draft}){
 const [initial,id]=(draft?.MODE||'ENCRYPT').split(':')
 const [mode,pick]=React.useState(initial),[rows,set]=React.useState(null)
 React.useEffect(()=>{api('pgp-options').then(set).catch(()=>set([]))},[])
 const pgp=mode.startsWith('PGP_'),kind=mode==='PGP_ENCRYPT'?'public':'private'
 const options=(rows||[]).filter(x=>x.kind===kind)
 return el('section',el('label','Payload protection',h('select',{name:pgp?undefined:'mode',value:mode,onChange:e=>pick(e.target.value)},
 ...Object.entries({ENCRYPT:'AES · Encrypt',DECRYPT:'AES · Decrypt',PGP_ENCRYPT:'PGP · Encrypt',PGP_DECRYPT:'PGP · Decrypt',PLAIN:'Plain · No transformation'}).map(([value,title])=>h('option',{value,key:value},title)))),
 pgp&&el('label','PGP '+kind+' key',h('select',{name:'mode',key:mode+(rows?'ready':'loading'),required:true,defaultValue:mode===initial&&id?mode+':'+id:''},h('option',{value:''},'Select a '+kind+' key'),...options.map(x=>h('option',{key:x.id,value:mode+':'+x.id},x.id+' · '+x.fingerprint.slice(-16))))),
 pgp&&rows&&!options.length&&box('warn','Ask an administrator to import a '+kind+' key under Keys.'),
 el('small',pgp?'OpenPGP preserves filenames. The standard file path supports up to 16 MiB including encryption overhead. Larger file-to-MQ transfers use individually protected Relay chunks above 1 MiB.':'For large MQ files, use matching AES or plain routes on a dedicated queue.'))
}
