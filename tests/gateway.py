import urllib.request as u,http.cookiejar,re,json,urllib.parse,time,pathlib
op=u.build_opener(u.HTTPCookieProcessor(http.cookiejar.CookieJar()))
base='http://127.0.0.1:18089'
def get(path):return op.open(base+path).read()
csrf=re.search(b'name="_csrf".*?value="(.*?)"',get('/login'))[1].decode()
import os;pw=os.environ["QA_PASS"]
op.open(base+'/login',urllib.parse.urlencode(dict(username='admin',password=pw,_csrf=csrf)).encode())
state=json.loads(get('/api'));print(state['role'],len(json.loads(get('/api/users'))))
def post(path,v):
 return op.open(u.Request(base+'/api/'+path,json.dumps(v).encode(),{'Content-Type':'application/json','X-CSRF-TOKEN':state['token']})).status
import ssl,secrets,base64,urllib.error
gateway='https://127.0.0.1:19443'
ctx=ssl.create_default_context(cafile='certs/gateway.crt')
def client(name,pw):
 jar=http.cookiejar.CookieJar()
 o=u.build_opener(u.HTTPCookieProcessor(jar),u.HTTPSHandler(context=ctx))
 o.addheaders=[('Authorization','Basic '+base64.b64encode((name+':'+pw).encode()).decode())]
 return o
def denied(op,url):
 try:op.open(url);raise Exception('unexpected access '+url)
 except urllib.error.HTTPError as e:assert e.code in (401,403),e.code
a='test'+secrets.token_hex(4);b='test'+secrets.token_hex(4);password=secrets.token_hex(16)
for n in (a,b):post('users',dict(name=n,password=password,role='CLIENT'))
one=client(a,password);two=client(b,password)
denied(one,gateway+'/api');denied(client('admin',pw),gateway+'/client/state')
denied(op,base+'/client/state')
assert b'Client gateway' in one.open(gateway+'/').read()
post('mounts',dict(account=a,alias='Public',location='file:'+a,permission='BOTH'))
def status(o):return json.load(o.open(gateway+'/client/state'))
info=status(one);assert info['folders']==[dict(VIRTUAL_NAME='Public',PERMISSION='BOTH')],info['folders']
assert not status(two)['folders']
denied(two,gateway+'/client/files?folder=Public')
body=b'--relay\r\nContent-Disposition: form-data; name="file"; filename="relay.bin"\r\nContent-Type: application/octet-stream\r\n\r\ntestdata\r\n--relay--\r\n'
one.open(u.Request(gateway+'/client/upload?folder=Public',body,{'Content-Type':'multipart/form-data; boundary=relay','X-XSRF-TOKEN':info['token']}))
url=gateway+'/client/download?folder=Public&name=relay.bin'
assert one.open(url).read()==b'testdata'
denied(two,url)
assert len(status(one)['activity'])==2 and not status(two)['activity']
mount=next(x for x in json.loads(get('/api/mounts')) if x['ACCOUNT_NAME']==a)
post('mounts/'+str(mount['ID'])+'/revoke',{})
denied(one,url)
print('Gateway isolation, HTTPS, aliases, upload, download, client activity and revocation passed')
