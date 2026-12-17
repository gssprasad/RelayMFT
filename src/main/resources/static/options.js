const CHARSETS=['UTF-8','ISO-8859-1','windows-1252','US-ASCII','UTF-16LE','UTF-16BE','IBM037','IBM1047','IBM500']
function RouteOptions({draft,source,targets}){
 const saved=React.useMemo(()=>JSON.parse(draft?.OPTIONS_DATA||'{}'),[draft])
 const [calls,fill]=React.useState(null)
 React.useEffect(()=>{api('invocation-options').then(fill).catch(()=>fill([]))},[])
 const queue=x=>/^(ibm|active|rabbit):/.test(x),folder=x=>/^(file|ftp|ftps|sftp):/.test(x)
 const given=targets.filter(Boolean),toQueues=given.length>0&&given.every(queue),toFolders=given.length>0&&given.every(folder),fromFolder=folder(source),fromQueue=queue(source)
 const [format,shape]=React.useState(draft?.RELAY_CHUNKS&&toQueues?'CHUNKS':saved.split||'NONE')
 const [text,asText]=React.useState(!!saved.text),[merge,join]=React.useState(!!saved.merge)
 const pick=(label,name,options,value,extra={})=>el('label',label,h('select',{name,...('onChange' in extra?{value}:{defaultValue:value}),...extra},...options.map(([v,t])=>h('option',{key:v,value:v},t))))
 const input=(label,name,value,props={})=>el('label',label,h('input',{name,defaultValue:value,autoComplete:'off',...props}))
 const tick=(label,name,props)=>el('label',h('input',{type:'checkbox',name,...props}),' '+label)
 const alert=(label,name,value)=>pick(label,name,[['','No notification'],...(calls||[]).map(x=>[x,x])],value||'',{key:name+(calls?'ready':'')})
 return box('routeoptions',
 toFolders&&pick('If the file already exists','opt.exists',[['ERROR','Stop and keep the existing file'],['OVERWRITE','Replace the existing file'],['VERSION','Save under a new name with a unique ID']],draft?.VERSION_FILES?'VERSION':saved.onExists||'ERROR'),
 fromFolder&&pick('After delivery','disposition',[['REMOVE','Delete the source file'],...(source.startsWith('file:')?[['ARCHIVE','Move the source file to the archive']]:[]),['LEAVE','Leave the source file and send each version once']],draft?.DISPOSITION||'REMOVE'),
 /^(file|sftp):/.test(source)&&given.length>0&&given.every(x=>/^(file|sftp):/.test(x))&&tick('Include subfolders and keep their structure','opt.tree',{defaultChecked:!!saved.subfolders}),
 fromFolder&&draft?.DISPOSITION==='LEAVE'&&el('small','Saving creates a new route revision. Files still in the source folder are sent again.'),
 toQueues&&!fromQueue&&el('section',pick('Queue messages','opt.format',[['NONE','One message per file'],['SIZE','Split into messages by size'],['DELIMITER','Split into messages at a delimiter'],['PATTERN','Split into messages at a pattern (Java regular expression)'],['CHUNKS','Relay chunks for large files, read only by Relay']],format,{onChange:e=>shape(e.target.value)}),
  format==='SIZE'&&input('Bytes per message','opt.size',saved.split==='SIZE'?saved.splitValue:'1048576',{type:'number',min:1,max:16777216,required:true}),
  format==='DELIMITER'&&input('Delimiter (for example \\n, or 0x0D25 for bytes)','opt.delimiter',saved.split==='DELIMITER'?saved.splitValue:'\\n',{required:true,maxLength:64}),
  format==='PATTERN'&&input('Pattern (for example \\r?\\n)','opt.pattern',saved.split==='PATTERN'?saved.splitValue:'\\r?\\n',{required:true,maxLength:200}),
  ['DELIMITER','PATTERN'].includes(format)&&pick('Delimiter','opt.keep',[['NONE','Remove it'],['AFTER','Keep it at the end of each message'],['BEFORE','Keep it at the start of each message']],saved.keepDelimiter||'NONE'),
  el('small',format==='CHUNKS'?'Use this above 16 MiB. The receiving side must also be a Relay route.':format==='NONE'?'Any application can read the message. Up to 16 MiB per file.':'All messages share one group ID and arrive together. Choose Plain payload protection, or a Decrypt option.')),
 fromQueue&&el('section',tick('Join grouped messages into one file','opt.merge',{checked:merge,onChange:e=>join(e.target.checked)}),merge&&input('Text between messages (optional, for example \\n)','opt.join',saved.joinWith||'',{maxLength:64}),merge&&el('small','Relay waits for the last message in the group. Missing messages appear in Jobs after 60 minutes.')),
 h('details',{className:'optional'},el('summary','More options'),
  fromFolder&&input('File name filter','mask',draft?.MASK||'*'),
  fromFolder&&input('Wait until the file is unchanged for (seconds)','opt.settle',saved.settleSeconds??2,{type:'number',min:0,max:3600}),
  fromFolder&&tick('Wait for a matching .ready file before sending','markerRequired',{defaultChecked:!!draft?.MARKER_REQUIRED}),
  tick('Convert as text','opt.text',{checked:text,onChange:e=>asText(e.target.checked)}),
  text&&el('section',pick('Source encoding','opt.from',CHARSETS.map(x=>[x,x]),saved.sourceCharset||'UTF-8'),!toQueues&&pick('Destination encoding','opt.to',CHARSETS.map(x=>[x,x]),saved.destCharset||'UTF-8'),pick('Line endings','opt.lines',[['KEEP','Keep as they are'],['LF','Unix (LF)'],['CRLF','Windows (CRLF)']],saved.lineEnding||'KEEP'),el('small','Needs Plain payload protection. Up to 16 MiB per file.')),
  toQueues&&given.every(x=>x.startsWith('ibm:'))&&el('section',tick('Send without JMS headers','opt.plain',{defaultChecked:!!saved.plainMq}),el('small','For programs that read the message body directly, such as COBOL. The file name is not sent.')),
  toQueues&&!fromQueue&&format!=='CHUNKS'&&given.every(x=>x.startsWith('ibm:'))&&el('section',tick('Add IBM MFT file properties','opt.mft',{defaultChecked:!!saved.mftProperties}),el('small','Sets WMQFTEFileName, WMQFTEFileSize and similar properties for programs written for IBM MFT. Not used when JMS headers are off.')),
  pick('Priority','priority',Array.from({length:10},(_,i)=>[String(i),i===0?'0, normal':i===9?'9, highest':String(i)]),String(draft?.PRIORITY||0)),
  fromFolder&&input('Speed limit in KiB per second (0 for none)','rateKib',draft?.RATE_KIB||0,{type:'number',min:0,max:1048576}),
  alert('Ask before each transfer','opt.before',saved.beforeCall),alert('Notify when delivered','opt.success',saved.onSuccess),alert('Notify when a transfer fails','opt.failure',saved.onFailure),
  el('small',calls&&!calls.length?'To use notifications, an administrator adds a POST request under Connections, API invocations.':'Sends a JSON message to the selected API invocation. With Ask before each transfer, the file is sent only after the call answers with a 2xx status. Otherwise Relay tries again later.')))
}
function readOptions(v){
 const get=(key,fallback='')=>{const value=v['opt.'+key]??fallback;delete v['opt.'+key];return value}
 const exists=get('exists','ERROR'),format=get('format','NONE'),size=get('size'),delimiter=get('delimiter'),pattern=get('pattern'),plain=get('plain')==='on'
 v.options={onExists:exists==='OVERWRITE'?'OVERWRITE':'ERROR',settleSeconds:Number(get('settle','2')||0),text:get('text')==='on',sourceCharset:get('from','UTF-8'),destCharset:get('to','UTF-8'),lineEnding:get('lines','KEEP'),
  split:format==='CHUNKS'?'NONE':format,splitValue:format==='SIZE'?size:format==='DELIMITER'?delimiter:format==='PATTERN'?pattern:'',merge:get('merge')==='on',joinWith:get('join'),plainMq:plain,onSuccess:get('success')||null,onFailure:get('failure')||null,subfolders:get('tree')==='on',keepDelimiter:get('keep','NONE'),beforeCall:get('before')||null,mftProperties:get('mft')==='on'&&!plain}
 v.versionFiles=exists==='VERSION';v.relayChunks=format==='CHUNKS';v.markerRequired=v.markerRequired==='on'
 v.mask=v.mask||'*';v.disposition=v.disposition||'REMOVE';v.priority=Number(v.priority||0);v.rateKib=Number(v.rateKib||0)
}
