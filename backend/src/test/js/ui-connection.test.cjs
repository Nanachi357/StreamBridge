// Pure JS regression tests; no browser, network, media, npm dependencies or user profile.
const {test}=require('node:test');
const assert=require('node:assert/strict');
const vm=require('node:vm');
const fs=require('node:fs');
const path=require('node:path');
const code=fs.readFileSync(path.join(__dirname,'../resources/spike/ui/app.js'),'utf8');
const tick=()=>new Promise(resolve=>setImmediate(resolve));
test('selected browser isolation failure explains that the site was not opened',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{status:'FAILED',phase:'FINISHED',error:'DISCOVERY_BROWSER_ISOLATION_FAILED'});f.emit();
 assert.match(f.element('error').textContent,/до відкриття сайту/);
 assert.match(f.element('error').textContent,/захист не вимикався/);
});
test('unsupported UI browser explains how to start discovery',async()=>{
 const f=fixture('#valid');await tick();f.emit();f.state.rejectBrowser=true;
 f.element('page-url').value='https://example.org/video';
 f.element('start-form').events.submit({preventDefault(){}});await tick();
 assert.match(f.element('error').textContent,/Google Chrome або Microsoft Edge/);
 assert.match(f.element('error').textContent,/той самий браузер/);
});
test('preview budgets and compressed manifest exclusions have explicit explanations',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'AWAITING_CONFIRMATION',previewError:'PREVIEW_REQUEST_LIMIT'});f.emit();
 assert.match(f.element('preview-status').textContent,/бюджет запитів/);
 assert.match(f.element('preview-status').textContent,/коротший фрагмент/);
 f.state.previewError='PREVIEW_BYTE_LIMIT';f.emit();assert.match(f.element('preview-status').textContent,/128 MiB/);
 f.state.previewError='PREVIEW_TIME_LIMIT';f.emit();assert.match(f.element('preview-status').textContent,/2 хвилини/);
 Object.assign(f.state,{phase:'DISCOVERING',discoveryActivity:{state:'WAITING_FOR_ACTION',skippedEncodedManifests:2}});f.emit();
 assert.match(f.element('discovery-hint').textContent,/стиснених маніфестів: 2/);
 assert.match(f.element('discovery-hint').textContent,/не додано/);
});
function fixture(hash='',stored='',storageBlocked=false){
 const elements=new Map(),listeners={},requests=[],streams=[];
 function newElement(){return {reportValidity(){return true;},value:'',hidden:false,textContent:'',disabled:false,children:[],events:{},setAttribute(name,value){this[name]=value;},getAttribute(name){return this[name]||null;},removeAttribute(name){delete this[name];},pause(){this.paused=true;},load(){},replaceChildren(...items){this.value='';this.children=items;},add(item){this.children.push(item);},append(...items){this.children.push(...items);},addEventListener(type,fn){this.events[type]=fn;}};}
 function element(id){if(!elements.has(id))elements.set(id,newElement());return elements.get(id);}
 const location={hash,pathname:'/'};
 const state={version:0,phase:'IDLE',status:'IDLE',workerAlive:false,catalog:{revision:0,candidates:[]}};
 const context={URL,document:{getElementById:element,createElement:newElement},location,
  history:{replaceState(){location.hash='';}},sessionStorage:{getItem(){if(storageBlocked)throw Error('blocked');return stored;},setItem(_,value){if(storageBlocked)throw Error('blocked');stored=value;}},
  window:{addEventListener(type,fn){listeners[type]=fn;}},Option:function(text,value){this.textContent=text;this.value=value;},AbortSignal,
  fetch:async(url,options)=>{requests.push({url,options});if(url==='/api/start'&&state.rejectBrowser)return{ok:false,status:400,json:async()=>({error:'UNSUPPORTED_BROWSER'})};if(url==='/api/pin'&&!state.rejectPin){const data=JSON.parse(options.body);state.catalog={...state.catalog,revision:state.catalog.revision+1,pinnedCandidateId:data.candidate};}return{ok:options.headers['X-StreamBridge-Key']==='valid'&&!(url==='/api/pin'&&state.rejectPin),status:403,json:async()=>JSON.parse(JSON.stringify(state))};},
  EventSource:class{constructor(){this.listeners={};streams.push(this);}close(){this.closed=true;}addEventListener(type,fn){this.listeners[type]=fn;}},
 };
 vm.runInNewContext(code,context);
 element('native-playback-form').requestSubmit=()=>element('native-playback-form').events.submit({preventDefault(){}});
 element('start-form').requestSubmit=()=>element('start-form').events.submit({preventDefault(){}});
 return {element,location,listeners,requests,streams,state,change(value){location.hash='#'+value;listeners.hashchange();},emit(stream=streams.at(-1)){stream.listeners.state({data:JSON.stringify(state)});}};
}

test('native playback takes a confirmed opaque id, reports received bytes and retries the same mode',async()=>{
 const f=fixture('#valid');await tick();f.emit();
 const page=f.element('page-url'), id=f.element('native-source');
 page.value='https://media.example/watch?item=clip-27';page.events.input();assert.equal(id.value,'clip-27');
 page.value+='&page=2';page.events.input();assert.equal(id.value,'');
 id.value='clip-27';f.element('native-playback-form').requestSubmit();await tick();
 assert.deepEqual(JSON.parse(f.requests.at(-1).options.body),{url:page.value,asset:'clip-27',accelerate:false,quality:'auto'});
 assert.equal(f.requests.at(-1).url,'/api/chrome-playback');
 Object.assign(f.state,{nativePlayback:true,workerAlive:true,status:'RUNNING',phase:'NATIVE_PLAYBACK',progress:{bytes:2097152}});f.emit();
 assert.equal(f.element('selection-panel').hidden,true);assert.equal(f.element('native-start').disabled,true);
 assert.match(f.element('numbers').textContent,/2.0 MiB/);
 assert.equal(f.element('native-accelerate').disabled,true);
 assert.equal(f.element('native-quality').disabled,true);
 f.state.progress={bytes:2097152,completed:67000,total:600000,seeks:3};f.emit();
 assert.match(f.element('numbers').textContent,/01:07 із 10:00.*перемотування: 3/);
 Object.assign(f.state,{workerAlive:false,status:'FAILED',phase:'FINISHED'});f.emit();
 id.value='bad/id';f.element('restart-search').events.click();await tick();assert.match(f.element('error').textContent,/ідентифікатор/);
 assert.equal(f.element('native-quality').disabled,false);
 f.element('native-quality').value='1080';
 f.element('native-accelerate').checked=true;
 id.value='clip-27';f.element('restart-search').events.click();await tick();
 assert.equal(f.requests.filter(r=>r.url==='/api/chrome-playback').length,2);
 assert.equal(JSON.parse(f.requests.at(-1).options.body).accelerate,true);
 assert.equal(JSON.parse(f.requests.at(-1).options.body).quality,'1080');
});

test('fixed quality offers one menu attempt independent of acceleration and remembers manual mode',async()=>{
 const f=fixture('#valid');await tick();f.emit();
 const quality=f.element('native-quality'), select=f.element('native-select-quality');
 assert.equal(f.element('native-quality-options').hidden,true);
 f.element('page-url').value='https://example.org/watch';
 f.element('native-source').value='clip';
 quality.value='720';quality.events.change();
 assert.equal(f.element('native-quality-options').hidden,false);
 select.checked=true;
 f.element('native-playback-form').requestSubmit();await tick();
 assert.deepEqual(JSON.parse(f.requests.at(-1).options.body),{
  url:'https://example.org/watch',asset:'clip',quality:'720',selectQuality:true,accelerate:false});
 Object.assign(f.state,{nativePlayback:true,workerAlive:true,status:'RUNNING',phase:'NATIVE_PLAYBACK'});f.emit();
 assert.equal(select.disabled,true);
 Object.assign(f.state,{workerAlive:false,status:'FAILED',phase:'FINISHED'});f.emit();
 select.checked=false;f.element('restart-search').events.click();await tick();
 assert.equal(JSON.parse(f.requests.at(-1).options.body).selectQuality,false);
 quality.value='auto';quality.events.change();
 assert.equal(f.element('native-quality-options').hidden,true);
});

test('selecting, confirmed menu, actual frames and manual fallback have separate hints',async()=>{
 const f=fixture('#valid');await tick();
 const progress={bytes:100,height:1080,targetSeen:0,videoBeginning:0};
 const detail=f.element('transfer-detail');
 Object.assign(f.state,{nativePlayback:true,workerAlive:true,status:'RUNNING',phase:'NATIVE_PLAYBACK',qualitySelection:'SELECTING',progress});f.emit();
 assert.match(detail.textContent,/Вибираємо 1080p/);
 f.state.qualitySelection='SELECTED';f.emit();
 assert.match(detail.textContent,/У меню вибрано 1080p.*Чекаємо/);
 assert.doesNotMatch(detail.textContent,/Отримали початок/);
 f.state.qualitySelection='MANUAL';f.emit();
 assert.match(detail.textContent,/1080p вручну/);
 progress.targetSeen=1;f.emit();assert.match(detail.textContent,/Перемотай/);
 progress.videoBeginning=1;f.emit();assert.match(detail.textContent,/Початок отримано/);
 f.state.qualitySelection='SELECTED';f.emit();assert.match(detail.textContent,/початок у 1080p/);
});

test('fixed quality reports the actual start, not the first fragment of any quality',async()=>{
 const f=fixture('#valid');await tick();
 const detail=f.element('transfer-detail');
 const progress={bytes:1240,height:720,targetSeen:0,videoBeginning:0};
 Object.assign(f.state,{nativePlayback:true,workerAlive:true,status:'RUNNING',phase:'NATIVE_PLAYBACK',progress});f.emit();
 assert.match(detail.textContent,/вибери 720p/);
 progress.targetSeen=1;f.emit();
 assert.match(detail.textContent,/720p.*бракує початку/);
 progress.videoBeginning=1;f.emit();
 assert.match(detail.textContent,/початок у 720p/);
 progress.height=0;f.emit();
 assert.doesNotMatch(detail.textContent,/720p/);
});

test('segment percentage never claims the completed file; later stages are indeterminate',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{status:'RUNNING',workerAlive:true,phase:'FETCHING',progress:{completed:0,total:10,bytes:400}});f.emit();
 assert.equal(f.element('progress').hidden,false);assert.equal(f.element('progress').value,0);
 f.state.progress={completed:3,total:10,bytes:1048576};f.emit();
 assert.equal(f.element('progress').value,30);assert.match(f.element('numbers').textContent,/30% сегментів/);
 f.state.progress.completed=10;f.emit();assert.match(f.element('numbers').textContent,/не відсоток готовності файла/);
 for(const [phase,detail] of [['PROBING',/доріжку/],['REMUXING',/без перекодування/],['VERIFYING',/весь файл/],['SAVING',/вибрану папку/]]){
  f.state.phase=phase;f.emit();assert.equal(f.element('progress').hidden,false);assert.equal(f.element('progress').value,undefined);assert.match(f.element('transfer-detail').textContent,detail);assert.equal(f.element('result').hidden,true);
 }
 Object.assign(f.state,{status:'SUCCEEDED',phase:'FINISHED',workerAlive:false,fileReady:true,outputPath:'D:/video.mp4'});f.emit();
 assert.equal(f.element('progress').hidden,true);assert.equal(f.element('result').hidden,false);assert.equal(f.element('transfer-detail').textContent,'');
});

test('separate audio resumes segment progress and disconnection never looks like active progress',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{status:'RUNNING',phase:'PROBING',workerAlive:true,progress:{completed:10,total:20,bytes:1000}});f.emit();
 f.state.phase='FETCHING';f.emit();assert.equal(f.element('progress').value,50);
 f.streams.at(-1).onerror();assert.equal(f.element('progress').hidden,true);assert.match(f.element('numbers').textContent,/Останні дані/);assert.match(f.element('transfer-detail').textContent,/поточний прогрес невідомий/);
 f.emit();assert.equal(f.element('progress').hidden,false);assert.equal(f.element('progress').value,50);
 f.change('bad');await tick();assert.equal(f.element('progress').hidden,true);assert.match(f.element('transfer-detail').textContent,/поточний прогрес невідомий/);
 f.change('valid');await tick();f.emit();assert.equal(f.element('progress').hidden,false);
 Object.assign(f.state,{phase:'CANCELLING'});f.emit();assert.equal(f.element('progress').hidden,true);assert.match(f.element('transfer-detail').textContent,/очищення/);
 Object.assign(f.state,{phase:'FINISHED',status:'CANCELLED',workerAlive:false});f.emit();assert.equal(f.element('progress').hidden,true);assert.equal(f.element('recovery').hidden,true);
});

test('failure advice distinguishes network, access, TLS, media and save failures',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{status:'FAILED',phase:'FINISHED'});
 for(const [code,advice] of [
  ['SEGMENTS_SELECTED_VARIANT_TIMEOUT',/Перевір інтернет/],['SEGMENTS_SELECTED_VARIANT_HTTP_STATUS_503',/Сервер відео/],
  ['PLAYLIST_SELECTED_VARIANT_HTTP_STATUS_403',/Посилання могло застаріти/],['SEGMENTS_SELECTED_VARIANT_IO_TLS_CERTIFICATE',/сертифікатів залишається увімкненою/],
  ['PLAYLIST_SELECTED_VARIANT_ENCODED_BODY',/не підтримуються/],['PLAYLIST_SELECTED_VARIANT_BLOCKED_ADDRESS',/мережеві перевірки/],
  ['MEDIA_RESOLUTION_MISMATCH',/роздільність/],['DECODE_IOException',/перевірити медіафайл/],['OUTPUT_SAVE_FAILED',/вільне місце/],['WORKER_FAILED',/технічний звіт/]]){
  f.state.error=code;f.emit();assert.match(f.element('error').textContent,advice);assert.ok(f.element('error').textContent.includes(code));assert.equal(f.element('recovery').hidden,false);
 }
});

test('failed preview recommends shorter duration only for its resource budgets',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{status:'RUNNING',phase:'AWAITING_CONFIRMATION'});
 for(const code of ['HTTP_STATUS_403','TIMEOUT','IO_TLS_CERTIFICATE','PREVIEW_UNAVAILABLE']){
  f.state.previewError=code;f.emit();const text=f.element('preview-status').textContent;
  assert.ok(text.includes(code));assert.doesNotMatch(text,/коротший/);assert.match(text,/спочатку скасуй/);assert.match(text,/також може не вдатися/);
 }
});

test('new search after failure is explicit and blocked during cleanup, offline and folder choice',async()=>{
 const f=fixture('#valid');await tick();f.element('page-url').value='https://example.org/video';
 Object.assign(f.state,{status:'FAILED',phase:'FINISHED',error:'WORKER_FAILED',workerAlive:true,cleanupUncertain:true});f.emit();
 assert.equal(f.element('restart-search').disabled,true);assert.equal(f.element('cleanup').hidden,false);
 f.state.workerAlive=false;f.state.choosingFolder=true;f.emit();assert.equal(f.element('restart-search').disabled,true);
 f.state.choosingFolder=false;f.emit();assert.equal(f.element('restart-search').disabled,false);
 f.streams.at(-1).onerror();f.element('restart-search').events.click();assert.equal(f.requests.filter(r=>r.url==='/api/start').length,0);
 f.emit();assert.equal(f.requests.filter(r=>r.url==='/api/start').length,0);
 f.element('restart-search').events.click();f.element('restart-search').events.click();await tick();
 const starts=f.requests.filter(r=>r.url==='/api/start');assert.equal(starts.length,1);assert.deepEqual(JSON.parse(starts[0].options.body),{url:'https://example.org/video'});
 assert.match(f.element('recovery-help').textContent,/не продовжує обірване/);
 Object.assign(f.state,{status:'RUNNING',phase:'STARTING',error:'',progress:{}});f.emit();assert.equal(f.element('recovery').hidden,true);assert.equal(f.element('error').textContent,'');assert.equal(f.element('numbers').textContent,'');
});
test('missing key explains disabled start beside controls',async()=>{
 const f=fixture();await tick();assert.equal(f.element('start').disabled,true);
 assert.match(f.element('connection-help').textContent,/Немає ключа/);assert.equal(f.requests.length,0);
});
test('preview is explicit, same-origin, and released when confirmation ends',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{discoveryId:'job',status:'RUNNING',phase:'AWAITING_CONFIRMATION',previewRevision:1,review:{token:'token',previewAvailable:true,previewMaximumMillis:8000}});f.emit();
 assert.equal(f.element('preview').disabled,false);assert.equal(f.element('preview-video').hidden,true);
 f.element('preview').events.click();await tick();assert.equal(f.requests.at(-1).url,'/api/preview');
 Object.assign(f.state,{previewRequested:true,previewReady:true});f.emit();
 assert.equal(f.element('preview-video').src,'/api/preview/job?v=1');assert.equal(f.element('preview').disabled,false);
 Object.assign(f.state,{phase:'FETCHING',previewReady:false});f.emit();assert.equal(f.element('preview-video').src,undefined);assert.equal(f.element('preview-video').paused,true);
});
test('duration defaults, shortest-track ceiling, validation and edits survive SSE',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{discoveryId:'job',status:'RUNNING',phase:'AWAITING_CONFIRMATION',review:{token:'one',previewAvailable:true,previewMaximumMillis:12000}});f.emit();
 assert.equal(f.element('preview-settings').open,false);assert.equal(f.element('preview-seconds').value,'5');
 f.element('preview-seconds').value='10';f.element('preview-seconds').events.input();f.emit();assert.equal(f.element('preview-seconds').value,'10');
 f.element('preview').events.click();await tick();assert.equal(JSON.parse(f.requests.at(-1).options.body).durationMillis,10000);
 for(const value of ['','-1','0','NaN','12.001','0.0001']){f.element('preview-seconds').value=value;f.element('preview-seconds').events.input();assert.equal(f.element('preview').disabled,true);}
 f.element('preview-default').events.click();assert.equal(f.element('preview-seconds').value,'5');
 f.state.review={token:'two',previewAvailable:true,previewMaximumMillis:3456};f.emit();assert.equal(f.element('preview-seconds').value,'3.456');assert.equal(f.element('preview-seconds').max,'3.456');
 assert.equal(f.element('preview').disabled,false);
});
test('folder selection blocks confirmation and saving blocks another job',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{status:'RUNNING',phase:'AWAITING_CONFIRMATION',choosingFolder:true,outputDirectory:'D:/Videos'});f.emit();
 assert.equal(f.element('confirm').disabled,true);assert.equal(f.element('choose-folder').disabled,true);assert.equal(f.element('destination-path').textContent,'D:/Videos');
 Object.assign(f.state,{phase:'SAVING',workerAlive:false,choosingFolder:false});f.emit();assert.equal(f.element('start').disabled,true);assert.equal(f.element('choose-folder').disabled,true);
});
test('folder persistence warnings distinguish unavailable preference from failed save',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{folderNotice:'SAVED_OUTPUT_UNAVAILABLE',outputDirectory:'C:/Downloads'});f.emit();
 assert.equal(f.element('folder-notice').hidden,false);assert.match(f.element('folder-notice').textContent,/Попередній збережений вибір не змінено/);
 f.state.folderNotice='OUTPUT_PREFERENCE_NOT_SAVED';f.emit();assert.match(f.element('folder-notice').textContent,/Не вдалося запам’ятати/);
 f.state.folderNotice='';f.emit();assert.equal(f.element('folder-notice').hidden,true);
});

test('handled network failure shows detail without a false cleanup warning',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{status:'FAILED',phase:'FINISHED',error:'PLAYLIST_SELECTED_VARIANT_IO_TLS_CERTIFICATE',cleanupUncertain:false});
 f.emit();assert.match(f.element('error').textContent,/IO_TLS_CERTIFICATE/);
 assert.equal(f.element('cleanup').hidden,true);
});

test('uncertain cleanup warning stays independent from transfer failure detail',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{status:'FAILED',phase:'FINISHED',error:'PLAYLIST_SELECTED_VARIANT_HTTP_STATUS_403',cleanupUncertain:true});
 f.emit();assert.match(f.element('error').textContent,/HTTP_STATUS_403/);
 assert.equal(f.element('cleanup').hidden,false);
});
test('hash-only navigation recovers from stale key without reload or losing URL input',async()=>{
 const f=fixture('', 'expired');await tick();assert.match(f.element('connection-help').textContent,/403/);
 f.element('page-url').value='https://example.org/video';f.change('valid');await tick();f.emit();
 assert.equal(f.element('start').disabled,false);assert.equal(f.location.hash,'');
 assert.equal(f.element('page-url').value,'https://example.org/video');assert.equal(f.element('connection-help').hidden,true);
});
test('reconnect closes old SSE and ignores its late callbacks',async()=>{
 const f=fixture('#valid');await tick();f.emit();const old=f.streams[0];
 f.change('bad');await tick();assert.equal(old.closed,true);f.emit(old);
 assert.equal(f.element('start').disabled,true);assert.match(f.element('connection-help').textContent,/403/);
 f.change('valid');await tick();f.emit();assert.equal(f.element('start').disabled,false);
});
test('storage denial does not crash startup when fragment supplies key',async()=>{
 const f=fixture('#valid','',true);await tick();f.emit();assert.equal(f.element('start').disabled,false);
});
test('SSE failure disables actions and reconnect button establishes a new stream',async()=>{
 const f=fixture('#valid');await tick();f.emit();f.streams[0].onerror();
 assert.equal(f.element('start').disabled,true);assert.equal(f.element('reconnect').hidden,false);
 f.element('reconnect').events.click();await tick();f.emit();assert.equal(f.element('start').disabled,false);
 assert.equal(f.streams.length,2);
});

function catalogFixture(){return {revision:1,candidates:[
 {id:'C1',selectionRevision:11,kind:'MASTER',resource:'redacted',metadataUsable:true,players:[{id:'F1',resource:'https://player.example/resource-123'}],variants:[
  {id:'V1',resolution:'1920x1080',bandwidth:2000000,durationSeconds:1444.02,audio:[{id:'A1',name:'<img src=x onerror=alert(1)>',language:'uk',source:'SEPARATE_PLAYLIST'}]},
  {id:'V2',resolution:'1280x720',bandwidth:1000000,durationSeconds:null,audio:[]}]},
 {id:'C2',selectionRevision:22,kind:'MASTER',resource:'other',frames:[],variants:[{id:'V1',resolution:'unknown',bandwidth:1000,audio:[]}]}
]};}
function treeText(el){return [el.textContent,...(el.children||[]).map(treeText)].join(' ');}
function radio(f,index=0){return f.element('source-cards').children[index].children[0].children[0];}

test('playback recommendation requires explicit choice and ad playback never replaces it',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'DISCOVERING',catalog:catalogFixture(),discoveryId:'job',playback:{state:'MATCHED',matches:[{candidateId:'C1',playerId:'F1',videoId:'v1',durationSeconds:1444,width:1280,height:720}]}});f.emit();
 assert.match(f.element('playback-status').textContent,/Ймовірно/);
 assert.equal(f.requests.filter(r=>r.url==='/api/pin').length,0);
 f.element('playback-choices').children[0].children[1].events.click();await tick();
 assert.equal(f.state.catalog.pinnedCandidateId,'C1');assert.equal(radio(f).checked,true);
 f.element('variant').value='V1';f.element('variant').events.change();f.element('audio').value='A1';
 f.state.playback={state:'MATCHED',matches:[{candidateId:'C2',playerId:'F1',videoId:'v1',durationSeconds:15}]};f.emit();
 assert.equal(f.state.catalog.pinnedCandidateId,'C1');assert.equal(radio(f).checked,true);
 assert.equal(f.element('variant').value,'V1');assert.equal(f.element('audio').value,'A1');
 assert.equal(f.requests.filter(r=>r.url==='/api/pin').length,1);assert.match(f.element('playback-help').textContent,/Твій вибір C1 збережено/);
 assert.match(f.element('playback-choices').children[0].children[1].textContent,/Змінити вибір/);
 f.element('playback-choices').children[0].children[1].events.click();await tick();
 assert.equal(f.state.catalog.pinnedCandidateId,'C2');assert.equal(f.element('variant').value,'');
});

test('ambiguous playback stays manual; stale, blocked and disconnected suggestions cannot choose',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'DISCOVERING',catalog:catalogFixture(),playback:{state:'AMBIGUOUS',matches:[{candidateId:'C1',playerId:'F1'},{candidateId:'C2',playerId:'F1'},{candidateId:'C99',playerId:'F9'}]}});f.emit();
 assert.equal(f.element('playback-choices').children.length,2);assert.match(f.element('playback-status').textContent,/кілька/);
 assert.equal(f.requests.filter(r=>r.url==='/api/pin').length,0);
 f.state.catalog.candidates[0].keyTagObserved=true;f.state.catalog.revision++;f.emit();
 assert.equal(f.element('playback-choices').children[0].children[1].disabled,true);
 f.streams.at(-1).onerror();assert.equal(f.element('playback-choices').children[1].children[1].disabled,true);
 assert.match(f.element('playback-status').textContent,/застарілими/);
 f.state.catalog={revision:5,candidates:[]};f.state.playback={state:'WAITING',matches:[]};f.emit();
 assert.equal(f.element('playback-choices').children.length,0);assert.match(f.element('playback-status').textContent,/Play/);
});

test('unsupported playing video is explained without claiming a downloadable source',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'DISCOVERING',playback:{state:'UNMATCHED',matches:[]}});f.emit();
 assert.match(f.element('playback-status').textContent,/відтворюється/);assert.match(f.element('playback-help').textContent,/DASH/);
 assert.equal(f.element('playback-choices').children.length,0);assert.equal(f.element('prepare').disabled,true);
});

test('shows the current player dimensions while it has no downloadable match',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'DISCOVERING',playback:{state:'UNMATCHED',matches:[],width:854,height:480}});f.emit();
 assert.match(f.element('playback-status').textContent,/854×480/);
 assert.equal(f.element('playback-choices').children.length,0);
 f.state.playback={state:'WAITING',matches:[]};f.emit();
 assert.doesNotMatch(f.element('playback-status').textContent,/854×480/);
 Object.assign(f.state,{phase:'FAILED',error:'SABR_SERVER_REFUSED'});f.emit();
 assert.match(f.element('error').textContent,/Сервер відхилив передачу/);
});

test('paused suggestion remains selectable and episode search removes only the suggestion',async()=>{
 const f=fixture('#valid');await tick();
 const catalog=catalogFixture(),revision=catalog.candidates[0].selectionRevision;
 Object.assign(f.state,{phase:'DISCOVERING',catalog,playback:{state:'PAUSED',pausedSelectionRevision:revision,matches:[{candidateId:'C1',playerId:'F1',width:1280,height:720}]}});f.emit();
 const rows=f.element('playback-choices');
 assert.match(f.element('playback-status').textContent,/на паузі/);
 assert.doesNotMatch(treeText(rows),/відтворюється/);
 const button=rows.children[0].children[1];assert.equal(button.textContent,'Обрати це відео');assert.equal(button.disabled,false);
 button.events.click();await tick();assert.equal(f.state.catalog.pinnedCandidateId,'C1');
 f.state.playback.pausedSelectionRevision=revision-1;f.emit();
 assert.equal(rows.children.length,0);
 f.state.playback={state:'SEARCHING',matches:[]};f.emit();
 assert.match(f.element('playback-status').textContent,/Шукаємо джерело для нового відео/);
 assert.equal(rows.children.length,0);assert.equal(f.state.catalog.pinnedCandidateId,'C1');
});

test('source readiness requires supported video and compatible audio, never duration alone',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture();
 Object.assign(f.state,{phase:'DISCOVERING',catalog});f.emit();
 const card=()=>treeText(f.element('source-cards').children[0]);
 assert.match(card(),/Бракує даних/);assert.doesNotMatch(card(),/Можна перевірити вибір|готове до завантаження/i);
 const v=catalog.candidates[0].variants[0];v.playlistStatus='VOD_METADATA_VALID';catalog.revision++;f.emit();
 assert.match(card(),/Бракує даних/); // A known video playlist does not imply a known separate audio playlist.
 v.audio[0].playlistStatus='VOD_METADATA_VALID';catalog.revision++;f.emit();
 assert.match(card(),/Можна перевірити вибір/);assert.match(card(),/ще не перевірені/);
 v.audio[0].playlistStatus='UNSUPPORTED_OR_INVALID';catalog.revision++;f.emit();
 assert.match(card(),/Бракує даних/); // V2 remains unobserved and may work.
 f.state.catalog.candidates[0].variants[1].playlistStatus='UNSUPPORTED_OR_INVALID';f.state.catalog.revision++;f.emit();
 assert.match(card(),/Непідтримуваний плейлист/);
});

test('mixed source preserves usable audio and explains the selected incompatible combination',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture(),v=catalog.candidates[0].variants[0];
 v.playlistStatus='VOD_METADATA_VALID';v.audio[0].playlistStatus='UNSUPPORTED_OR_INVALID';
 v.audio.push({id:'A2',source:'IN_BAND_DECLARED',playlistStatus:'NOT_REQUIRED',language:'en'});
 Object.assign(f.state,{phase:'DISCOVERING',catalog,discoveryId:'job'});f.emit();
 assert.match(treeText(f.element('source-cards').children[0]),/Можна перевірити вибір/);
 assert.match(treeText(f.element('source-cards').children[0]),/Частина якостей або аудіодоріжок несумісна/);
 radio(f).checked=true;radio(f).events.change();await tick();
 f.element('variant').value='V1';f.element('variant').events.change();
 assert.equal(f.element('prepare').disabled,true);assert.match(f.element('selection-help').textContent,/Обери сумісну аудіодоріжку/);
 f.element('audio').value='A1';f.element('audio').events.change();
 assert.equal(f.element('prepare').disabled,true);assert.match(f.element('selection-help').textContent,/не підтримується чи некоректний/);
 f.element('audio').value='A2';f.element('audio').events.change();
 assert.equal(f.element('prepare').disabled,false);assert.match(f.element('selection-help').textContent,/окремого підтвердження/);
});

test('playlist status refreshes preserve selected quality and recover without reselection',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture();
 Object.assign(f.state,{phase:'DISCOVERING',catalog,discoveryId:'job'});f.emit();
 assert.match(f.element('selection-help').textContent,/Обери доступне джерело/);
 radio(f).checked=true;radio(f).events.change();await tick();
 assert.match(f.element('selection-help').textContent,/Обери якість/);
 f.element('variant').value='V2';f.element('variant').events.change();
 assert.equal(f.element('prepare').disabled,false);assert.match(f.element('selection-help').textContent,/відсутні плейлисти/);
 f.state.catalog.candidates[0].variants[1].playlistStatus='UNSUPPORTED_OR_INVALID';f.state.catalog.revision++;f.emit();
 assert.equal(f.element('variant').value,'V2');assert.equal(radio(f).checked,true);assert.equal(f.element('prepare').disabled,true);
 f.state.catalog.candidates[0].variants[1].playlistStatus='VOD_METADATA_VALID';f.state.catalog.revision++;f.emit();
 assert.equal(f.element('variant').value,'V2');assert.equal(f.element('prepare').disabled,false);
 f.streams.at(-1).onerror();assert.match(f.element('selection-help').textContent,/Зв’язок втрачено/);
 f.state.phase='PREFLIGHT';f.emit();assert.equal(f.element('selection-help').hidden,true);
});

test('blocked cards explain encryption, invalid refresh and unassociated media with accessible text',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture(),c=catalog.candidates[0];
 c.keyTagObserved=true;Object.assign(f.state,{phase:'DISCOVERING',catalog});f.emit();
 const card=()=>treeText(f.element('source-cards').children[0]);
 assert.match(card(),/Захищений потік/);assert.match(card(),/Помічено шифрування/);assert.equal(radio(f).disabled,true);
 assert.match(radio(f)['aria-describedby'],/source-status-C1/);
 c.keyTagObserved=false;c.metadataUsable=false;catalog.revision++;f.emit();
 assert.match(card(),/Помилка метаданих/);assert.equal(radio(f).disabled,true);
 c.metadataUsable=true;c.kind='MEDIA';c.variants=[];catalog.revision++;f.emit();
 assert.match(card(),/Непідтримуваний плейлист/);assert.match(card(),/завершений плейлист/);
 assert.equal(radio(f).disabled,true);
});
test('cards show attributed metadata and explicit unknowns; audio stays scoped to selected variant',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'DISCOVERING',catalog:catalogFixture(),discoveryId:'job'});f.emit();
 const cards=f.element('source-cards').children;assert.equal(cards.length,2);
 assert.match(treeText(cards[0]),/F1 · https:\/\/player.example/);assert.match(treeText(cards[0]),/24:04.*1\/2/);
 assert.match(treeText(cards[0]),/1920×1080, 1280×720/);assert.match(treeText(cards[0]),/<img src=x onerror=alert\(1\)>/);
 assert.match(treeText(cards[1]),/Ще невідома/);assert.match(treeText(cards[1]),/звук може бути/);assert.match(treeText(cards[1]),/Роздільність невідома/);
 const input=radio(f);input.checked=true;input.events.change();await tick();assert.equal(f.element('prepare').disabled,true);
 f.element('variant').value='V1';f.element('variant').events.change();assert.equal(f.element('audio').children.length,2);
 f.element('audio').value='A1';f.element('audio').events.change();assert.equal(f.element('prepare').disabled,false);
 f.element('prepare').events.click();await tick();assert.equal(JSON.parse(f.requests.at(-1).options.body).candidate,'C1');
 f.element('variant').value='V2';f.element('variant').events.change();assert.equal(f.element('audio').children.length,1);assert.equal(f.element('audio').disabled,true);
 // An unrelated catalog update preserves choice; only this source's version invalidates parameters.
 f.emit();assert.equal(radio(f).checked,true);f.state.catalog.revision++;f.emit();assert.equal(radio(f).checked,true);assert.equal(f.element('prepare').disabled,false);
 f.state.catalog.candidates[0].selectionRevision++;f.state.catalog.revision++;f.emit();assert.equal(radio(f).checked,true);assert.equal(f.element('prepare').disabled,true);
 assert.match(f.element('selection-update').textContent,/повторно/);
});

test('unrelated ads and duration updates preserve pinned source, quality and audio; prepare uses source revision',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'DISCOVERING',catalog:catalogFixture(),discoveryId:'job'});f.emit();
 radio(f).checked=true;radio(f).events.change();await tick();
 assert.deepEqual(JSON.parse(f.requests.at(-1).options.body),{id:'job',revision:11,candidate:'C1'});
 f.element('variant').value='V1';f.element('variant').events.change();f.element('audio').value='A1';
 for(let i=0;i<150;i++){f.state.catalog.revision++;f.state.catalog.candidates[0].variants[0].durationSeconds=1500+i;f.emit();}
 assert.equal(radio(f).checked,true);assert.equal(f.element('variant').value,'V1');assert.equal(f.element('audio').value,'A1');assert.equal(f.element('prepare').disabled,false);
 assert.match(f.element('pin-status').textContent,/закріплено/);
 f.element('prepare').events.click();await tick();assert.equal(JSON.parse(f.requests.at(-1).options.body).revision,11);
 radio(f,1).checked=true;radio(f,1).events.change();await tick();assert.equal(f.state.catalog.pinnedCandidateId,'C2');assert.equal(f.element('variant').value,'');
 f.state.catalog={revision:f.state.catalog.revision+1,candidates:[],pinnedCandidateId:''};f.emit();assert.equal(f.element('prepare').disabled,true);assert.match(f.element('selection-update').textContent,/більше недоступне/);
});

test('failed pin is visible, blocks prepare, and can be retried without losing parameters',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'DISCOVERING',catalog:catalogFixture(),discoveryId:'job',rejectPin:true});f.emit();
 radio(f).checked=true;radio(f).events.change();await tick();f.element('variant').value='V2';f.element('variant').events.change();
 assert.equal(f.element('prepare').disabled,true);assert.equal(f.element('pin-retry').hidden,false);assert.match(f.element('pin-status').textContent,/не підтверджено/);
 f.state.rejectPin=false;f.element('pin-retry').events.click();await tick();assert.equal(f.element('prepare').disabled,false);assert.equal(f.element('variant').value,'V2');
 f.state.discoveryId='another-job';f.emit();assert.equal(radio(f).checked,false);assert.equal(f.element('variant').value,'');
});
for(const kind of ['MEDIA','SABR'])test('Play can pin and prepare a '+kind+' rendition without another quality click',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture(),c=catalog.candidates[1];
 c.kind=kind;c.variants[0].playlistStatus=kind==='SABR'?'NOT_REQUIRED':'VOD_METADATA_VALID';
 Object.assign(f.state,{phase:'DISCOVERING',catalog,discoveryId:'job',playback:{state:'MATCHED',matches:[{candidateId:'C2',playerId:'F2'}]}});f.emit();
 f.element('playback-choices').children[0].children[1].events.click();await tick();
 assert.equal(f.state.catalog.pinnedCandidateId,'C2');
 assert.equal(f.element('variant').value,'V1');
 assert.equal(f.element('prepare').disabled,false);
 f.element('prepare').events.click();await tick();
 assert.deepEqual(JSON.parse(f.requests.at(-1).options.body),{id:'job',revision:22,candidate:'C2',variant:'V1',audio:'unknown'});
});

test('discovery keeps manual choices available when the selected server refuses',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture();
 Object.assign(f.state,{phase:'DISCOVERING',catalog,discoveryId:'job'});f.emit();
 radio(f).checked=true;radio(f).events.change();await tick();
 const current=f.state.catalog;
 current.candidates[0].metadataUsable=false;current.candidates[0].serverRefused=true;
 current.serverRefusalObserved=true;current.pinnedCandidateId='';current.revision++;f.emit();
 assert.match(f.element('catalog-note').textContent,/Сервер відхилив/);
 assert.match(treeText(f.element('source-cards').children[0]),/Сервер відхилив запит/);
 assert.equal(radio(f).disabled,true);assert.equal(radio(f,1).checked,false);
 assert.equal(f.element('prepare').disabled,true);
 radio(f,1).checked=true;radio(f,1).events.change();await tick();
 assert.equal(f.state.catalog.pinnedCandidateId,'C2');
});

test('protected, invalid and unsupported sources cannot be selected; lost connection disables cards',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture();catalog.candidates[0].keyTagObserved=true;catalog.candidates[1].kind='MEDIA';
 Object.assign(f.state,{phase:'DISCOVERING',catalog});f.emit();assert.equal(radio(f).disabled,true);assert.equal(radio(f,1).disabled,true);
 catalog.candidates[0].keyTagObserved=false;catalog.candidates[0].metadataUsable=false;catalog.revision++;f.emit();assert.equal(radio(f).disabled,true);
 catalog.candidates[0].metadataUsable=true;catalog.revision++;f.emit();assert.equal(radio(f).disabled,false);
 f.streams.at(-1).onerror();assert.equal(radio(f).disabled,true);
});
test('resolution mismatch explains failure without suggesting shorter previews',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'AWAITING_CONFIRMATION',previewError:'MEDIA_RESOLUTION_MISMATCH',previewReady:false});f.emit();
 assert.match(f.element('preview-status').textContent,/не відповідає вибраній/);
 assert.doesNotMatch(f.element('preview-status').textContent,/коротший/);
 assert.equal(f.element('preview-video').hidden,true);
 assert.equal(f.element('confirm').disabled,true);
 Object.assign(f.state,{phase:'FINISHED',status:'FAILED',error:'MEDIA_RESOLUTION_MISMATCH',workerAlive:false});f.emit();
 assert.match(f.element('error').textContent,/Файл не збережено/);
});

test('browser launch failure explains the required sandbox without claiming it caused the failure',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'FINISHED',status:'FAILED',error:'DISCOVERY_BROWSER_START_FAILED',workerAlive:false});f.emit();
 assert.match(f.element('error').textContent,/обов’язковою пісочницею/);
 assert.match(f.element('error').textContent,/Захист не вимикався/);
 assert.equal(f.element('prepare').disabled,true);
});

test('startup timeout is distinguished from a stalled running discovery',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'FINISHED',status:'FAILED',error:'DISCOVERY_STARTUP_TIMEOUT',workerAlive:false});f.emit();
 assert.match(f.element('error').textContent,/Підготовка браузера/);
 assert.match(f.element('error').textContent,/4 хвилини/);
 assert.doesNotMatch(f.element('error').textContent,/45 с/);
 f.state.error='DISCOVERY_WORKER_UNRESPONSIVE';f.emit();
 assert.match(f.element('error').textContent,/45 с/);
});

test('failed discovery explains disabled sources and allows a fresh search',async()=>{
 const f=fixture('#valid');await tick();
 Object.assign(f.state,{phase:'FINISHED',status:'FAILED',error:'DISCOVERY_FAILED',workerAlive:false,catalog:catalogFixture()});f.emit();
 assert.equal(f.element('discovery-activity').hidden,false);
 assert.match(f.element('discovery-state').textContent,/Пошук зупинено/);
 assert.match(f.element('discovery-hint').textContent,/Відкрити браузер/);
 assert.equal(radio(f).disabled,true);
 assert.equal(f.element('start').disabled,false);
});

test('different observed variant durations are shown as a range, not a fabricated single duration',async()=>{
 const f=fixture('#valid');await tick();const catalog=catalogFixture();catalog.candidates[0].variants[1].durationSeconds=1450;
 Object.assign(f.state,{phase:'DISCOVERING',catalog});f.emit();assert.match(treeText(f.element('source-cards').children[0]),/24:04–24:10.*2\/2/);
});
test('search activity distinguishes pending, waiting, retention, disconnect and completion without resetting choice',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'DISCOVERING',catalog:catalogFixture(),discoveryActivity:{state:'LOADING_PAGE',remainingSeconds:180,lastChangeAgoSeconds:-1}});f.emit();
 assert.equal(f.element('discovery-activity').hidden,false);assert.match(f.element('discovery-state').textContent,/Завантажуємо сторінку/);
 const input=radio(f);input.checked=true;input.events.change();
 f.state.discoveryActivity={state:'READING_PLAYLIST',remainingSeconds:170,lastChangeAgoSeconds:5,pendingPlaylists:2};f.emit();
 assert.match(f.element('discovery-state').textContent,/плейлисти: 2/);assert.equal(radio(f).checked,true);
 f.state.discoveryActivity={state:'WAITING_FOR_ACTION',remainingSeconds:150,lastChangeAgoSeconds:12,unsupportedMediaSeen:true,timedOutRequests:1,closedExtraTabs:2};f.emit();
 assert.match(f.element('discovery-state').textContent,/Очікуємо нових дій/);assert.match(f.element('discovery-clock').textContent,/чекати його завершення не потрібно/);
 assert.match(f.element('discovery-hint').textContent,/таймаутом: 1/);assert.match(f.element('discovery-hint').textContent,/вкладок закрито: 2/);
 assert.match(f.element('discovery-hint').textContent,/не означає, що знайдено все/);assert.match(f.element('discovery-hint').textContent,/поза підтримуваним/);
 assert.match(f.element('discovery-clock').textContent,/150 с/);
 f.state.discoveryActivity.remainingSeconds=-1;f.emit();
 assert.match(f.element('discovery-clock').textContent,/Без обмеження часу/);
 assert.doesNotMatch(f.element('discovery-clock').textContent,/автоматично закриється|-1 с/);
 assert.equal(radio(f).checked,true);
 f.state.catalog.evictedManifests=30;f.emit();assert.match(f.element('catalog-note').textContent,/витіснено плейлистів: 30/);
 assert.match(f.element('catalog-note').textContent,/Пошук продовжується/);
 f.streams.at(-1).onerror();assert.match(f.element('discovery-state').textContent,/стан пошуку невідомий/);assert.equal(f.element('discovery-clock').textContent,'');
 f.state.phase='FINISHED';f.emit();assert.equal(f.element('discovery-activity').hidden,true);
});

test('search hints distinguish startup, navigation, pending, empty waiting and existing sources',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'STARTING',discoveryId:'job',discoveryBrowser:'chrome'});f.emit();
 assert.equal(f.element('discovery-activity').hidden,false);assert.match(f.element('discovery-state').textContent,/Готуємо браузер/);
 assert.match(f.element('discovery-hint').textContent,/Дочекайся окремого вікна/);
 Object.assign(f.state,{phase:'DISCOVERING',discoveryActivity:{state:'LOADING_PAGE',remainingSeconds:-1}});f.emit();
 assert.match(f.element('discovery-hint').textContent,/Дочекайся відкриття сторінки/);
 assert.match(f.element('discovery-hint').textContent,/прокрути.*плеєр.*серію.*Play/);
 f.state.discoveryActivity={state:'READING_PLAYLIST',pendingPlaylists:2,remainingSeconds:-1};f.emit();
 assert.match(f.element('discovery-state').textContent,/плейлисти: 2/);
 assert.match(f.element('discovery-hint').textContent,/Дочекайся відповідей/);
 f.state.discoveryActivity.state='WAITING_FOR_ACTION';f.emit();
 assert.match(f.element('discovery-hint').textContent,/Джерел ще немає/);
 assert.match(f.element('discovery-hint').textContent,/змінити якість або плеєр/);
 assert.match(f.element('discovery-hint').textContent,/Саме очікування не гарантує/);
 f.state.catalog=catalogFixture();f.emit();
 assert.match(f.element('discovery-hint').textContent,/Переглянь стани карток/);
 assert.doesNotMatch(f.element('discovery-hint').textContent,/Джерел ще немає/);
 assert.match(f.element('discovery-hint').textContent,/не перебирає всі варіанти автоматично/);
 for(const phase of ['PREFLIGHT','AWAITING_CONFIRMATION','FETCHING','FINISHED']){
  f.state.phase=phase;f.emit();assert.equal(f.element('discovery-activity').hidden,true);
 }
});

test('disconnect hides stale search advice and reconnect restores current state without resetting selection',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'DISCOVERING',discoveryId:'job',discoveryBrowser:'edge',catalog:catalogFixture(),discoveryActivity:{state:'WAITING_FOR_ACTION',remainingSeconds:-1,timedOutRequests:2}});f.emit();
 radio(f).checked=true;radio(f).events.change();await tick();f.element('variant').value='V2';f.element('variant').events.change();
 f.streams.at(-1).onerror();
 assert.match(f.element('discovery-hint').textContent,/Попередній список джерел може бути застарілим/);
 assert.doesNotMatch(f.element('discovery-hint').textContent,/можна обирати|таймаутом: 2/);
 assert.equal(f.element('discovery-clock').textContent,'');
 assert.match(f.element('discovery-browser').textContent,/Останній відомий.*Microsoft Edge/);
 f.emit();assert.match(f.element('discovery-hint').textContent,/Переглянь стани карток/);
 assert.equal(f.element('variant').value,'V2');assert.equal(radio(f).checked,true);
 assert.match(f.element('discovery-browser').textContent,/Браузер цієї операції: Microsoft Edge/);
});

test('browser label uses operation identity rather than guessing and handles new or failed operations',async()=>{
 const f=fixture('#valid');await tick();f.emit();assert.match(f.element('discovery-browser').textContent,/буде визначено під час запуску/);
 Object.assign(f.state,{phase:'STARTING',discoveryId:'one',discoveryBrowser:'chrome'});f.emit();
 assert.match(f.element('discovery-browser').textContent,/Google Chrome/);
 assert.match(f.element('discovery-browser').textContent,/не перемикає поточний пошук/);
 Object.assign(f.state,{phase:'FINISHED',status:'FAILED'});f.emit();
 assert.match(f.element('discovery-browser').textContent,/Google Chrome/);assert.equal(f.element('discovery-activity').hidden,true);
 Object.assign(f.state,{phase:'STARTING',discoveryId:'two',discoveryBrowser:'edge'});f.emit();
 assert.match(f.element('discovery-browser').textContent,/Microsoft Edge/);assert.doesNotMatch(f.element('discovery-browser').textContent,/Google Chrome/);
 for(const unknown of ['',null,'__proto__','<img src=x>']){
  f.state.discoveryBrowser=unknown;f.emit();assert.match(f.element('discovery-browser').textContent,/ще не повідомлений/);
  assert.doesNotMatch(f.element('discovery-browser').textContent,/Google Chrome|Microsoft Edge|<img|object Object/);
 }
});

test('missing search activity is unknown rather than assumed idle',async()=>{
 const f=fixture('#valid');await tick();Object.assign(f.state,{phase:'DISCOVERING',discoveryId:'job',discoveryActivity:{}});f.emit();
 assert.match(f.element('discovery-state').textContent,/Очікуємо стан/);
 assert.match(f.element('discovery-hint').textContent,/невідомо, чи є запити/);
 assert.doesNotMatch(f.element('discovery-hint').textContent,/Джерел ще немає/);
});
