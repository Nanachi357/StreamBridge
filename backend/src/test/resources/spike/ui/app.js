'use strict';
const $ = id => document.getElementById(id);
let key = '', connectionAttempt=0;
function readKey(){
 const fragment=location.hash.slice(1);
 try{key=fragment||sessionStorage.getItem('streambridge-key')||key;if(key)sessionStorage.setItem('streambridge-key',key);}catch{key=fragment||key;}
 if(fragment)history.replaceState(null,'',location.pathname);
}
readKey();
let state, catalogRevision=-1, choices=[], events, sending=false, online=false;
let selectedCandidateId='', selectedRevision=0, sourceInputs=[];
let playbackRenderKey='';
let previewToken='';
function previewMillis(){return Number($('preview-seconds').value)*1000;}
function validPreviewDuration(){const n=previewMillis();return Number.isFinite(n)&&Math.abs(n-Math.round(n))<0.000001&&n>=1&&Math.round(n)<=state?.review?.previewMaximumMillis;}
function previewControls(){
 const maximum=state?.review?.previewMaximumMillis||0, enabled=online&&!sending&&state?.phase==='AWAITING_CONFIRMATION'&&!state?.choosingFolder;
 $('preview-seconds').disabled=!enabled;$('preview-default').disabled=!enabled;
 $('preview').disabled=!enabled||!state?.review?.previewAvailable||!validPreviewDuration();
 $('preview').textContent=(state?.previewReady?'Оновити фрагмент':'Передперегляд')+(validPreviewDuration()?` · ${Math.round(previewMillis())/1000} с`:'');
 $('preview-validation').textContent=maximum&&!validPreviewDuration()?`Вкажи від 0.001 до ${maximum/1000} секунд (до трьох знаків після крапки).`:'';
}
function connectionMessage(message){$('connection').textContent=message;$('connection-help').textContent=message;$('connection-help').hidden=online;$('reconnect').hidden=online;}
const names={NATIVE_PLAYBACK:'Збираємо фрагменти з відтворення у Chrome',IDLE:'Готовий до роботи',STARTING:'Запускаємо ізольований браузер…',DISCOVERING:'Запусти потрібне відео в окремому браузері. Спостерігаємо за потоками…',PREFLIGHT:'Перевіряємо плейлисти та обсяг…',AWAITING_CONFIRMATION:'Очікуємо твого підтвердження',FETCHING:'Отримуємо сегменти',PROBING:'Перевіряємо доріжки',REMUXING:'Збираємо MP4',VERIFYING:'Перевіряємо декодування та тривалість',CANCELLING:'Скасовуємо операцію та закриваємо ресурси…'};
const endings={SUCCEEDED:'Готово: повне декодування й перевірка тривалості пройшли',FAILED:'Операція завершилась помилкою',CANCELLED:'Операцію скасовано',EXPIRED:'Час пошуку завершився. За потреби відкрий сторінку знову.'};
names.PREVIEWING='Готуємо короткий передперегляд…';names.SAVING='Зберігаємо перевірений MP4 у вибрану папку…';
function options(element,placeholder,values){element.replaceChildren(new Option(placeholder,''));for(const [value,label] of values)element.add(new Option(label,value));}
function variant(){return choices.find(c=>c.id===selectedCandidateId)?.variants.find(v=>v.id===$('variant').value);}
function resolution(v){return v.resolution&&v.resolution!=='unknown'?v.resolution.replace('x','×'):'Роздільність невідома';}
function audioLabel(a){return `${a.name?`${a.name} · `:''}${a.language&&a.language!=='und'?a.language:'Мова невідома'} · ${a.source==='IN_BAND_DECLARED'?'у відео':'окрема доріжка'}`;}
function durationLabel(seconds){const n=Math.round(seconds);return `${Math.floor(n/3600)?Math.floor(n/3600)+':':''}${String(Math.floor(n/60)%60).padStart(2,'0')}:${String(n%60).padStart(2,'0')}`;}
function sourceDuration(c){
 if(c.kind==='SABR')return durationLabel(c.durationSeconds)+' · за даними сервера';
 if(c.kind==='MEDIA'&&Number.isFinite(c.durationSeconds)&&c.durationSeconds>0)return durationLabel(c.durationSeconds)+' · за плейлистом';
 const known=c.variants.filter(v=>Number.isFinite(v.durationSeconds)&&v.durationSeconds>0);
 if(!c.variants.length&&Number.isFinite(c.durationSeconds)&&c.durationSeconds>0)return durationLabel(c.durationSeconds)+' · за плейлистом';
 if(!known.length)return 'Ще невідома — немає завершеного плейлиста';
 const values=known.map(v=>v.durationSeconds),min=Math.min(...values),max=Math.max(...values);
 return (Math.abs(max-min)<0.5?durationLabel(min):`${durationLabel(min)}–${durationLabel(max)}`)+` · за плейлистами якостей (${known.length}/${c.variants.length})`;
}
function node(tag,text,className){const el=document.createElement(tag);if(text!==undefined)el.textContent=text;if(className)el.className=className;return el;}
function playlistState(track){
 if(track?.playlistStatus==='UNSUPPORTED_OR_INVALID')return 'unsupported';
 return ['VOD_METADATA_VALID','NOT_REQUIRED'].includes(track?.playlistStatus)?'check':'missing';
}
function combinationState(v,a){
 const video=playlistState(v),audio=!a||a.source==='IN_BAND_DECLARED'?'check':playlistState(a);
 return [video,audio].includes('unsupported')?'unsupported':[video,audio].includes('missing')?'missing':'check';
}
function variantStates(v){return v.audio?.length?v.audio.map(a=>combinationState(v,a)):[combinationState(v)];}
function sourceAvailability(c){
 if(c.keyTagObserved)return {title:'Захищений потік',detail:'Помічено шифрування. Це джерело не підтримується; обери інше.',blocked:true};
 if(c.serverRefused)return {title:'Сервер відхилив запит',detail:'Це джерело недоступне. Можна обрати інше джерело зі списку.',blocked:true};
 if(c.metadataUsable===false)return {title:'Помилка метаданих',detail:'Останні дані джерела або його доріжки некоректні. Вибір недоступний до коректного оновлення; повтори дію в плеєрі або обери інше джерело.',blocked:true};
 if(c.kind==='SABR')return {title:'Відео SABR',detail:'Якість відповідає джерелу плеєра. Відео та звук перевіряються під час завантаження.'};
 if(c.kind==='MEDIA'){
  const supported=c.variants.length===1&&c.variants[0].playlistStatus==='VOD_METADATA_VALID';
  return supported
   ?{title:'Окремий плейлист',detail:'Доступна одна версія відео. Роздільність і звук можна перевірити у фрагменті.'}
   :{title:'Непідтримуваний плейлист',detail:'Для завантаження потрібен завершений плейлист підтримуваного формату.',blocked:true};
 }
 const states=c.variants.flatMap(variantStates),partial=states.includes('unsupported');
 if(states.length&&states.every(s=>s==='unsupported'))return {title:'Непідтримуваний плейлист',detail:'У кожному доступному поєднанні якості й аудіо є непідтримуваний або некоректний плейлист. Обери інше джерело або дочекайся коректного оновлення.'};
 if(states.includes('check'))return {title:'Можна перевірити вибір',detail:'Є якість із потрібними плейлистами підтримуваної структури. Доступ до сегментів, роздільність і звук ще не перевірені.'+(partial?' Частина якостей або аудіодоріжок несумісна.':'')};
 return {title:'Бракує даних',detail:'Ще не отримано всіх потрібних плейлистів якості чи аудіо. Можна обрати їх і натиснути «Перевірити вибір» — програма спробує отримати відсутні дані.'+(partial?' Частина вже отриманих плейлистів несумісна.':'')};
}
function selectionHelp(v,pinned){
 const el=$('selection-help');el.hidden=state?.phase!=='DISCOVERING';
 if(el.hidden){el.textContent='';return;}
 if(!online)el.textContent='Зв’язок втрачено. Перевірка вибору недоступна до перепідключення.';
 else if(sending)el.textContent='Виконуємо запит. Зачекай на відповідь.';
 else if(!selectedCandidateId)el.textContent='Обери доступне джерело в картках вище.';
 else if(!pinned)el.textContent='Спочатку повтори закріплення джерела кнопкою вище.';
 else if(!v)el.textContent='Обери якість відео.';
 else if(choices.find(c=>c.id===selectedCandidateId)?.kind==='SABR')el.textContent='Обрано версію з плеєра. Натисни «Перевірити вибір», щоб переглянути тривалість і підтвердити завантаження.';
 else if(v.audio.length&&!$('audio').value)el.textContent='Обери сумісну аудіодоріжку.';
 else {
  const audio=v.audio.find(a=>a.id===$('audio').value),status=combinationState(v,audio);
  el.textContent=status==='unsupported'?'Плейлист вибраної якості або аудіо не підтримується чи некоректний. Обери іншу якість, аудіо або джерело.':status==='missing'?'Вибір можна перевірити: програма спробує отримати відсутні плейлисти. Це ще не підтвердження доступності відео.':'Плейлисти вибраних доріжок мають підтримувану структуру. Натисни «Перевірити вибір» для наступного кроку; завантаження потребуватиме окремого підтвердження.';
 }
}
function selectSource(c){selectedCandidateId=c.id;selectedRevision=c.selectionRevision;$('selection-update').textContent='';candidateChanged();pinChoice();}
function playbackSuggestion(){
 const panel=$('playback-panel');panel.hidden=state?.phase!=='DISCOVERING';
 if(panel.hidden){playbackRenderKey='';return;}
 const p=state?.playback||{},matches=(p.matches||[]).filter(m=>choices.some(c=>c.id===m.candidateId
  &&(p.state!=='PAUSED'||p.pausedSelectionRevision===c.selectionRevision)));
 const renderKey=JSON.stringify([online,sending,selectedCandidateId,p,choices.map(c=>[c.id,c.selectionRevision,!!sourceAvailability(c).blocked])]);
 if(renderKey===playbackRenderKey)return;playbackRenderKey=renderKey;
 $('playback-choices').replaceChildren();
 const titles={WAITING:'Натисни Play у потрібному плеєрі',SEARCHING:'Шукаємо джерело для нового відео',PAUSED:'Останнє розпізнане відео · на паузі',UNMATCHED:'Відео відтворюється, але відповідне джерело ще не визначено',MATCHED:'Ймовірно, це відео, яке ти відтворюєш',AMBIGUOUS:'Є кілька можливих відповідностей відтворенню'};
 const status=p.state==='PAUSED'&&!matches.length?'SEARCHING':p.state;
 const quality=p.width>0&&p.height>0?' · '+p.width+'×'+p.height:'';
 $('playback-status').textContent=online?(titles[status]||titles.WAITING)+quality:'Зв’язок втрачено — дані про відтворення можуть бути застарілими';
 $('playback-help').textContent=(selectedCandidateId?`Твій вибір ${selectedCandidateId} збережено. Відтворення іншого відео чи реклами його не перемикає. `:'')+(p.state==='AMBIGUOUS'?'Зупини інші плеєри або обери джерело вручну. ':p.state==='UNMATCHED'?'Зачекай на запити плеєра або зміни якість. DASH, прямі MP4 та захищені відео можуть не підтримуватися. ':'')+'Підказка враховує відтворення й запити плеєра, але не відрізняє рекламу гарантовано. Вибір підтверджуєш ти; завантажуватиметься повне відео.';
 const seen=new Set();
 for(const match of matches){
  if(seen.has(match.candidateId))continue;seen.add(match.candidateId);
  const c=choices.find(c=>c.id===match.candidateId),row=node('div'),text=`Джерело ${c.id} · ${match.playerId}${match.durationSeconds>0?' · '+durationLabel(match.durationSeconds):''}${match.width>0&&match.height>0?(p.state==='PAUSED'?' · ':' · відтворюється ')+match.width+'×'+match.height:''}`;
  const button=node('button',selectedCandidateId===c.id?'Вибрано':selectedCandidateId?'Змінити вибір на '+c.id:'Обрати це відео');
  button.type='button';button.setAttribute('data-candidate',c.id);
  button.disabled=!online||sending||selectedCandidateId===c.id||!!sourceAvailability(c).blocked;
  button.addEventListener('click',()=>selectSource(c));row.append(node('p',text),button);$('playback-choices').append(row);
 }
}
function sourceCards(){
 $('source-cards').replaceChildren();sourceInputs=[];
 for(const c of choices){
  const card=node('article',undefined,'source-card'),head=node('label',undefined,'source-heading'),input=node('input');
  input.type='radio';input.name='source';input.value=c.id;input.id='source-'+c.id;input.setAttribute('aria-label','Обрати джерело '+c.id);
  input.addEventListener('change',()=>{if(input.checked)selectSource(c);});
  const availability=sourceAvailability(c),blocked=!!availability.blocked;sourceInputs.push({input,blocked});
  head.append(input,node('strong','Джерело '+c.id));card.append(head);
  const status=node('p',undefined,'source-availability');status.id='source-status-'+c.id;
  status.append(node('strong',availability.title),node('span',availability.detail));card.append(status);
  const info=node('dl');info.id='source-info-'+c.id;input.setAttribute('aria-describedby',status.id+' '+info.id);
  const players=(c.players?.length?c.players.map(p=>[p.id,p.resource].filter(Boolean).join(' · ')):c.frames||[]);
  const tracks=new Map();for(const v of c.variants)for(const a of v.audio||[])tracks.set(a.id,a);
  const audio=tracks.size?[...tracks.values()].map(audioLabel).join('; ')+(c.variants.some(v=>!v.audio?.length)?'; для частини якостей звук не описано':''):'Окремі доріжки не оголошені; звук може бути у відео';
  for(const [label,value] of [['Плеєр (фрейм)',players.join('; ')||'Не визначено'],['Тривалість',sourceDuration(c)],['Якості (заявлені)',[...new Set(c.variants.map(resolution))].join(', ')||'Не оголошені'],['Аудіо',audio]])info.append(node('dt',label),node('dd',value));
  card.append(info);
  const detail=node('details'),summary=node('summary','Про джерело');detail.append(summary,node('p',c.resource,'muted'),node('p','Назви аудіо взято з відповідної групи HLS. Домени та F-номери позначають фрейми браузера, а не гарантують назву плеєра чи відсутність реклами.','muted'));card.append(detail);
  $('source-cards').append(card);
 }
}
function candidateChanged(){
 const c=choices.find(c=>c.id===selectedCandidateId),selector=$('variant');
 if((c?.kind==='MEDIA'||c?.kind==='SABR')&&c.variants.length===1){
  const id=c.variants[0].id;
  selector.replaceChildren(new Option('Оригінал із плеєра',id));
  selector.value=id;
 }else options(selector,'Обери якість',(c?.variants||[]).map(v=>[v.id,`${resolution(v)} · ${Math.round(v.bandwidth/1000)} кбіт/с${v.durationSeconds>0?' · '+durationLabel(v.durationSeconds):''}`]));
 variantChanged();
}
function variantChanged(){const v=variant();options($('audio'),v?.audio?.length?'Обери звук':'Окрему доріжку не оголошено',(v?.audio||[]).map(a=>[a.id,audioLabel(a)]));$('audio-note').textContent=v&&!v.audio.length?'Звук може бути всередині відеосегментів; його наявність буде перевірено.':'';controls();}
function controls(){
 playbackSuggestion();
 const discovering=online&&!sending&&state?.phase==='DISCOVERING',v=variant();
 const pinned=!!selectedCandidateId&&state?.catalog?.pinnedCandidateId===selectedCandidateId;
 for(const {input,blocked} of sourceInputs){input.disabled=!discovering||blocked;input.checked=input.value===selectedCandidateId;}
 $('variant').disabled=!discovering||!selectedCandidateId;$('audio').disabled=!discovering||!v?.audio.length;
 $('prepare').disabled=!discovering||!pinned||!v||!!(v.audio.length&&!$('audio').value)||!!(v&&combinationState(v,v.audio.find(a=>a.id===$('audio').value))==='unsupported');
 selectionHelp(v,pinned);
 $('pin-retry').hidden=!selectedCandidateId||pinned||state?.phase!=='DISCOVERING';$('pin-retry').disabled=!discovering;
 $('pin-status').textContent=selectedCandidateId&&state?.phase==='DISCOVERING'?(pinned?'Джерело закріплено в кеші. Нові сторонні потоки не скинуть вибір.':sending?'Закріплюємо вибране джерело…':'Закріплення не підтверджено. Повтори спробу перед перевіркою вибору.'):'';
 $('start').disabled=!online||sending||!!state?.workerAlive||state?.status==='RUNNING'||!!state?.choosingFolder;$('page-url').disabled=!!state?.workerAlive;
 $('confirm').disabled=!online||sending||!!state?.choosingFolder||state?.previewError==='MEDIA_RESOLUTION_MISMATCH'||state?.phase!=='AWAITING_CONFIRMATION';$('cancel').disabled=!online||sending||state?.phase==='CANCELLING';
 $('choose-folder').disabled=!online||sending||!!state?.choosingFolder||(state?.status==='RUNNING'&&state?.phase!=='AWAITING_CONFIRMATION');previewControls();
 $('restart-search').disabled=$('start').disabled;
 $('selection-panel').hidden=!!state?.nativePlayback;
 $('native-start').disabled=$('start').disabled;
 $('native-quality').disabled=$('start').disabled;
 $('native-select-quality').disabled=$('start').disabled;
 $('native-accelerate').disabled=$('start').disabled;
 $('native-source').disabled=$('start').disabled;
}
function transferProgress(){
 const p=state?.progress||{},phase=state?.phase;
 const steps={NATIVE_PLAYBACK:'Залиш відео грати. Очікуємо повні доріжки відео та звуку від початку до кінця.',FETCHING:'Отримуємо відео й аудіо частинами. Відсоток стосується кількості сегментів, а не всього завдання.',PROBING:'Перевіряємо отриману доріжку. Якщо аудіо окреме, далі буде отримано його сегменти.',REMUXING:'Усі сегменти отримано. Складаємо MP4 без перекодування; файл ще не готовий.',VERIFYING:'MP4 зібрано. Перевіряємо весь файл, його тривалість і роздільність. Це може тривати довше за складання.',SAVING:'Перевірки пройдено. Записуємо файл у вибрану папку; дочекайся повідомлення «Готово».',CANCELLING:'Очікуємо завершення процесів і очищення тимчасових файлів. Новий пошук стане доступним після завершення.'};
 if(phase==='NATIVE_PLAYBACK'&&[720,1080].includes(p.height)){
  const quality=p.height+'p';
  const selection=state.qualitySelection;
  if(selection==='SELECTING'){
   steps.NATIVE_PLAYBACK=`Вибираємо ${quality} у Chrome. Залиш плеєр видимим і зачекай, поки закриється меню.`;
  }else if(selection==='MANUAL'){
   steps.NATIVE_PLAYBACK=p.targetSeen
    ?`Бачимо ${quality}. Перевір вручну, що в Chrome вибрано ${quality}, а не «Авто».${p.videoBeginning?' Початок отримано.':' Перемотай на початок, якщо збір не просувається.'}`
    :`У плеєрі Chrome вибери ${quality} вручну й залиш відео грати. Якщо такої якості немає, скасуй збір і вибери іншу.`;
  }else if(!p.targetSeen){
   steps.NATIVE_PLAYBACK=selection==='SELECTED'
    ?`У меню вибрано ${quality}. Чекаємо на фрагменти цієї якості. Якщо вони не з’являться, перевір якість у Chrome.`
    :`У плеєрі Chrome вибери ${quality}. Чекаємо на фрагменти цієї якості.`;
  }else{
   steps.NATIVE_PLAYBACK=!p.videoBeginning?`Бачимо ${quality}, але бракує початку. Якщо збір не просувається, перемотай відео на початок у Chrome.`
    :`Отримали початок у ${quality}. Залиш цю якість у плеєрі до завершення збору.`;
  }
 }
 const active=state?.status==='RUNNING'&&!!steps[phase];
 $('transfer-detail').textContent=!online&&active?'Зв’язок втрачено. Це останні отримані дані; поточний прогрес невідомий. Операція могла продовжитися.':active?steps[phase]:'';
 $('progress').hidden=!online||!active||phase==='CANCELLING';
 const measured=phase==='FETCHING'&&Number.isFinite(p.total)&&p.total>0&&Number.isFinite(p.completed)&&p.completed>=0&&p.completed<=p.total;
 if(measured)$('progress').value=100*p.completed/p.total;else $('progress').removeAttribute('value');
 $('progress').setAttribute('aria-label',phase==='FETCHING'?'Отримання сегментів':'Обробка відео: точний відсоток невідомий');
 if(phase==='NATIVE_PLAYBACK'){
  const coverage=p.total>0&&p.completed>=0?` Отримано обидві доріжки до ${durationLabel(p.completed/1000)} із ${durationLabel(p.total/1000)}. Команд перемотування: ${p.seeks||0}.`:'';
  $('numbers').textContent=p.bytes>0?`${online?'Отримано':'Останні дані'}: ${(p.bytes/1024/1024).toFixed(1)} MiB відео та звуку.${coverage}`:'';
  return;
 }
 $('numbers').textContent=p.total>0?`${online?'Отримано':'Останні дані'}: ${p.completed} / ${p.total} сегментів · ${(p.bytes/1024/1024).toFixed(1)} MiB.${measured?' '+Math.floor(100*p.completed/p.total)+'% сегментів.':''}${state?.fileReady?'':' Це не відсоток готовності файла.'}`:'';
}
function failureHelp(code){
 if(code==='PLAYBACK_QUALITY_MISMATCH')return 'Якість зібраного відео не відповідає вибраній. Файл не збережено. Повтори збір і перевір якість у плеєрі Chrome.';
 if(code==='OUTPUT_SAVE_FAILED')return 'Не вдалося зберегти файл. Перевір вільне місце й доступ до папки або скористайся кнопкою «Вибрати папку…». Потім почни новий пошук; автоматичного повторного збереження немає.';
 if(/_HTTP_STATUS_(401|403|404|410)$/.test(code))return 'Сайт відхилив запит або ресурс уже недоступний. Посилання могло застаріти. Почни новий пошук, запусти потрібне відео й повторно вибери джерело.';
 if(/_IO_TLS(?:_CERTIFICATE|_HANDSHAKE)?$/.test(code))return 'Не вдалося встановити захищене з’єднання із сервером відео. Перевір дату й час Windows та доступність сайту. Перевірка сертифікатів залишається увімкненою; якщо збій повториться, збережи технічний звіт.';
 if(/_(TIMEOUT|IO_(DNS|CONNECT|UNREACHABLE|SOCKET|CONNECTION_CLOSED))$/.test(code)||/_HTTP_STATUS_5\d\d$/.test(code))return 'Сервер відео не відповів вчасно або з’єднання перервалось. Перевір інтернет і відтворення на сайті, потім почни новий пошук.';
 if(/_(BLOCKED_ADDRESS|DNS_FAILED|INVALID_URI|REDIRECT_LIMIT|REDIRECT_LOOP|DOWNGRADE)$/.test(code))return 'Запит не пройшов мережеві перевірки. Обери інше джерело; захист не вимикається. Якщо це очікуване джерело, збережи технічний звіт.';
 if(code==='CACHE_REPLAY_DISALLOWED'||/_(ENCODED_BODY|TOO_LARGE)$/.test(code)||/^PLAYLIST_.*_(IllegalArgumentException|IllegalStateException|CharacterCodingException)$/.test(code))return 'Дані джерела змінилися, не підтримуються або перевищують допустимий розмір. Почни новий пошук і вибери інше джерело чи якість.';
 if(/^(PROBE_INPUT_|REMUX_|DECODE_|OUTPUT_PROBE_)/.test(code))return 'Не вдалося скласти або перевірити медіафайл. Почни новий пошук і перевір фрагмент іншої якості чи джерела. Якщо помилка повторюється, збережи технічний звіт.';
 return '';
}
function recovery(){
 const failed=state?.status==='FAILED';
 $('recovery').hidden=!failed;
 if(failed && state.nativePlayback){
  $('recovery-help').textContent='Перевір адресу та ідентифікатор відео. Повторна спроба відкриє новий сеанс Chrome; запусти відео з початку.';
  return;
 }
 $('recovery-help').textContent=failed?'Новий пошук не продовжує обірване завантаження: джерело потрібно вибрати й підтвердити знову. Адреса сторінки залишається у полі вище. Якщо її немає — введи її там.':'';
}
function clearPreview(){const video=$('preview-video');if(video.getAttribute('src')){video.pause();video.removeAttribute('src');video.load();}video.hidden=true;$('preview-metadata').textContent='';}
function discoveryBrowserLabel(){
 const browser=state?.discoveryBrowser==='chrome'?'Google Chrome':state?.discoveryBrowser==='edge'?'Microsoft Edge':'';
 $('discovery-browser').textContent=browser?`${online?'Браузер цієї операції':'Останній відомий браузер операції'}: ${browser}. Окремий ізольований профіль; відкриття UI в іншому браузері не перемикає поточний пошук.`:state?.discoveryId?'Браузер цієї операції ще не повідомлений.':'Браузер пошуку буде визначено під час запуску: відкрий цей інтерфейс у Google Chrome або Microsoft Edge.';
}
function discoveryActivity(){
 discoveryBrowserLabel();
 const starting=state?.phase==='STARTING',active=starting||state?.phase==='DISCOVERING',a=state?.discoveryActivity||{};
 const searchFailed=state?.phase==='FINISHED'&&state.status==='FAILED'&&state.error?.startsWith('DISCOVERY_');
 $('discovery-activity').hidden=!active&&!searchFailed;
 if(searchFailed){
  $('discovery-state').textContent='Пошук зупинено через помилку.';
  $('discovery-clock').textContent='';
  $('discovery-hint').textContent='Джерела цього сеансу більше не можна обрати. Натисни «Відкрити браузер», щоб почати пошук знову.';
  return;
 }
 if(!active)return;
 if(!online){
  $('discovery-state').textContent='Зв’язок втрачено — актуальний стан пошуку невідомий.';
  $('discovery-clock').textContent='';
  $('discovery-hint').textContent='Перевір, чи працює StreamBridge, і дочекайся перепідключення або натисни «Підключитися повторно». Попередній список джерел може бути застарілим.';
  return;
 }
 if(starting){
  $('discovery-state').textContent='Готуємо браузер пошуку…';$('discovery-clock').textContent='';
  $('discovery-hint').textContent='Дочекайся окремого вікна зі сторінкою. Після її відкриття запусти потрібний плеєр. Повторно натискати «Відкрити браузер» не потрібно; операцію можна скасувати.';
  return;
 }
 const labels={LOADING_PAGE:'Завантажуємо сторінку…',READING_PLAYLIST:`Отримуємо плейлисти: ${a.pendingPlaylists||0}. Очікування — до 15 с на запит.`,WAITING_FOR_ACTION:'Зараз немає плейлистів в обробці. Очікуємо нових дій у плеєрі.'};
 $('discovery-state').textContent=!online?'Зв’язок втрачено — актуальний стан пошуку невідомий.':labels[a.state]||'Очікуємо стан пошуку…';
 $('discovery-clock').textContent=online&&Number.isFinite(a.remainingSeconds)?`${a.remainingSeconds<0?'Без обмеження часу — обери потік і натисни «Перевірити вибір» або скасуй пошук.':`Сеанс автоматично закриється через ${a.remainingSeconds} с — чекати його завершення не потрібно.`}${a.lastChangeAgoSeconds>=0?` Останнє оновлення джерел: ${a.lastChangeAgoSeconds} с тому.`:' Джерела ще не оновлювались.'}`:'';
 const hints={
  LOADING_PAGE:'Дочекайся відкриття сторінки у вікні пошуку. Потім прокрути до потрібного відео, вибери плеєр і серію та натисни Play.',
  READING_PLAYLIST:'Дочекайся відповідей на поточні запити: картки ще можуть оновитися. Уже доступне джерело можна обирати зараз. Завислі запити мають окремий таймаут.',
  WAITING_FOR_ACTION:(choices.length?'Переглянь стани карток: можна обирати вже знайдене доступне джерело. Для інших джерел зміни плеєр, серію чи якість і запусти відео.':'Джерел ще немає. У вікні пошуку прокрути до відео, вибери плеєр і серію, натисни Play. Якщо відео вже грає — спробуй змінити якість або плеєр. Саме очікування не гарантує появи джерел.')+' Пошук бачить запити, які робить сайт, і не перебирає всі варіанти автоматично. Нові запити можуть з’явитися й пізніше; це не означає, що знайдено все.'
 };
 $('discovery-hint').textContent=hints[a.state]||'Стан пошуку ще не отримано. Дочекайся оновлення; наразі невідомо, чи є запити в обробці.';
 if(a.timedOutRequests)$('discovery-hint').textContent+=` Плейлистів із таймаутом: ${a.timedOutRequests}. Їхні запізнілі відповіді не додаються; повтори дію в плеєрі для нового запиту.`;
 if(a.failedRequests)$('discovery-hint').textContent+=` Невдалих мережевих запитів: ${a.failedRequests} (не обов’язково запитів відео).`;
 if(a.closedExtraTabs)$('discovery-hint').textContent+=` Додаткових вкладок закрито: ${a.closedExtraTabs}. У цьому вікні підтримується одна вкладка пошуку.`;
 if(a.skippedEncodedManifests)$('discovery-hint').textContent+=` Пропущено стиснених маніфестів: ${a.skippedEncodedManifests}. Безпечне читання стиснених відповідей браузера поки не підтримується; ці джерела не додано. Спробуй інший плеєр.`;
 if(a.unsupportedMediaSeen)$('discovery-hint').textContent+=' Також помічено медіазапити поза підтримуваним набором форматів; не кожен такий запит можна завантажити поточним рішенням.';
}
function display(next){
 if(state&&next.version<state.version)return;const newJob=state?.discoveryId!==next.discoveryId;state=next;
 const catalog=state.catalog||{revision:0,candidates:[]};
 if(newJob||catalog.revision!==catalogRevision){
  const hadSelection=!!selectedCandidateId,oldVariant=$('variant').value,oldAudio=$('audio').value;
  catalogRevision=catalog.revision;choices=catalog.candidates||[];
  const current=!newJob&&choices.find(c=>c.id===selectedCandidateId&&!sourceAvailability(c).blocked);
  const unchanged=current&&current.selectionRevision===selectedRevision;
  if(!current){selectedCandidateId='';selectedRevision=0;if(hadSelection)$('selection-update').textContent=catalog.pinNotice==='PIN_METADATA_TOO_LARGE'?'Метадані вибраного джерела перевищили безпечний розмір. Закріплення знято; вибери інше джерело.':'Вибране джерело більше недоступне або сторінка змінилась. Обери джерело повторно.';}
  else if(!unchanged&&current.kind==='MEDIA'){selectedCandidateId='';selectedRevision=0;$('selection-update').textContent='Вміст вибраного плейлиста змінився. Обери джерело повторно.';}
  else if(!unchanged){selectedRevision=current.selectionRevision;$('selection-update').textContent='Змінилися параметри саме вибраного джерела. Обери якість і аудіо повторно.';}
  if(hadSelection&&catalog.pinNotice==='PIN_METADATA_TOO_LARGE'&&!catalog.pinnedCandidateId)$('selection-update').textContent='Метадані вибраного джерела перевищили безпечний розмір. Закріплення знято; вибери інше джерело.';
  sourceCards();candidateChanged();
  if(unchanged&&current.variants.some(v=>v.id===oldVariant)){$('variant').value=oldVariant;variantChanged();if(variant()?.audio.some(a=>a.id===oldAudio))$('audio').value=oldAudio;}
 }
 $('catalog-note').textContent=choices.length?`Знайдено джерел: ${choices.length}. Версія списку: ${catalogRevision}.`:'Підтримуваних джерел ще немає. Запусти плеєр; DASH та прямі MP4 наразі не потрапляють до цього списку.';
 if(catalog.serverRefusalObserved && state.phase==='DISCOVERING')$('catalog-note').textContent+=' Сервер відхилив запит до одного з джерел. Обери доступне джерело зі списку або зміни якість чи плеєр на сторінці відео.';
 if(catalog.evictedManifests>0)$('catalog-note').textContent+=` Пошук продовжується. Для обмеження пам’яті з кешу витіснено плейлистів: ${catalog.evictedManifests}; зберігається до 100 записів, залежно від розміру метаданих. Закріплене джерело та його доріжки захищено від витіснення сторонніми потоками. Для іншого старого джерела повторно запусти потрібний плеєр.`;
 $('phase').textContent=state.phase==='FINISHED'?(endings[state.status]||state.status):(names[state.phase]||state.phase);
 const discoveryErrors={
   PLAYBACK_PARTIAL_FRAGMENT:'Плеєр передав лише частину фрагмента. Файл не збережено. Спробуй ще раз без прискорення й залиш вибрану якість у плеєрі.',
   PLAYBACK_DEMUXERS_MISSING:'Цьому режиму потрібен FFmpeg із підтримкою MOV і concat. У версії для розробки перевір шлях до медіаінструментів.',
   PLAYBACK_SOFTWARE_AV1_DECODER_MISSING:'Для цього режиму потрібен FFmpeg із програмним декодером AV1 (libdav1d або libaom-av1).',
   PLAYBACK_PROTECTED:'Плеєр отримав зашифрований потік. StreamBridge завершив збирання.',
   PLAYBACK_REMUX_FAILED:'Не вдалося скласти отримані фрагменти. Перевір підтримку MP4, WebM та concat у FFmpeg.',
   PLAYBACK_PACKET_MISMATCH:'Пакети зібраного MP4 відрізняються від перевірених фрагментів. Файл не збережено.',
   PLAYBACK_DECODE_FAILED:'Зібраний файл не пройшов повне декодування відео та звуку.',
   CHROME_NOT_FOUND:'Цей режим потребує встановленого Google Chrome для Windows.',
   PLAYBACK_CLOSED_BEFORE_COMPLETE:'Chrome закрито до отримання всіх фрагментів вибраного ролика. Перевір ідентифікатор і відтвори відео з початку.',
   PLAYBACK_DURATION_MISMATCH:'Тривалість зібраного файла не відповідає отриманим доріжкам.',
   PLAYBACK_STORAGE_LIMIT:'Розмір отриманого відео перевищив ліміт тимчасового сховища.',DISCOVERY_PAGE_CLOSED:'Вкладку пошуку закрито. Для нового пошуку знову відкрий сторінку.',DISCOVERY_PAGE_CRASHED:'Вкладка аварійно завершилась. Почни новий пошук.',DISCOVERY_PAGE_UNRESPONSIVE:'Сторінка не відповідає. Сеанс пошуку завершено; можна спробувати знову.',DISCOVERY_BROWSER_DISCONNECTED:'Зв’язок із браузером втрачено. Почни новий пошук.',DISCOVERY_WORKER_UNRESPONSIVE:'Процес пошуку перевищив граничний час або не відповідав 45 с і був зупинений.',DISCOVERY_BROWSER_CLEANUP_FAILED:'Не вдалося підтвердити закриття браузера. Завантаження не розпочато.',DISCOVERY_NAVIGATION_TIMEOUT:'Сторінка не завантажилась за 15 с. Перевір з’єднання й повтори пошук.',DISCOVERY_NAVIGATION_FAILED:'Не вдалося відкрити сторінку. Перевір адресу та з’єднання.'};
 discoveryErrors.DISCOVERY_BROWSER_ISOLATION_FAILED='Вибраний браузер не пройшов перевірку мережевого захисту. Пошук зупинено до відкриття сайту; захист не вимикався.';
 discoveryErrors.DISCOVERY_BROWSER_START_FAILED='Не вдалося запустити браузер пошуку з обов’язковою пісочницею. Захист не вимикався. Установи або онови браузер, у якому відкрито цей інтерфейс (Google Chrome або Microsoft Edge); якщо він уже є, перевір його політики й технічний звіт.';
 discoveryErrors.DISCOVERY_STARTUP_TIMEOUT='Підготовка браузера пошуку не завершилась за 4 хвилини. Спробуй знову; якщо помилка повторюється, збережи технічний звіт.';
 discoveryErrors.SABR_PROTECTED_MEDIA='Джерело містить захищені медіадані. Завантаження зупинено.';
 discoveryErrors.SABR_PROTECTION_STATUS_UNSUPPORTED='Сервер повідомив про захист потоку. Цей режим не підтримується.';
 discoveryErrors.SABR_SERVER_REFUSED='Сервер відхилив передачу SABR. Спробу завершено. Файл не збережено.';
 discoveryErrors.SABR_UNSUPPORTED_RESPONSE='Структура відповіді SABR змінилася або не підтримується. Файл не збережено.';
 discoveryErrors.MEDIA_RESOLUTION_MISMATCH='Фактична роздільність відео не відповідає вибраній у плейлисті. Файл не збережено. Почни новий пошук і вибери інше джерело або якість.';
 $('error').textContent=state.error?`${discoveryErrors[state.error]||failureHelp(state.error)||'Не вдалося завершити операцію. Якщо проблема повторюється, збережи технічний звіт.'} Код: ${state.error}.`:'';
 $('cleanup').hidden=!state.cleanupUncertain;$('cancel').hidden=!state.workerAlive;$('result').hidden=!state.fileReady;
 if(state.fileReady){$('output-path').textContent=state.outputPath;$('file').href='/api/file/'+encodeURIComponent(state.discoveryId);}
 transferProgress();recovery();
 $('destination-path').textContent=state.outputDirectory||'';
 $('folder-status').textContent=state.choosingFolder?'Вибери папку в окремому вікні Windows.':state.folderError?'Не вдалося вибрати папку. Перевір доступ до неї та спробуй ще раз.':'';
 $('folder-notice').hidden=!state.folderNotice;
 $('folder-notice').textContent=state.folderNotice==='SAVED_OUTPUT_UNAVAILABLE'?'Збережена папка або її налаштування недоступні. Зараз вибрано системну папку «Завантаження». Перевір шлях вище або вибери іншу папку. Попередній збережений вибір не змінено.':state.folderNotice==='OUTPUT_PREFERENCE_NOT_SAVED'?'Не вдалося запам’ятати папку між запусками. Цього разу відео зберігатиметься за шляхом вище; вибери папку ще раз, щоб повторити збереження налаштування.':'';
 const video=$('preview-video');
 if(state.previewReady){const src='/api/preview/'+encodeURIComponent(state.discoveryId)+'?v='+state.previewRevision;if(video.getAttribute('src')!==src){clearPreview();video.src=src;}video.hidden=false;}else clearPreview();
 const previewLimits={PREVIEW_REQUEST_LIMIT:'Перевищено бюджет запитів передперегляду.',PREVIEW_BYTE_LIMIT:'Перевищено бюджет даних передперегляду (128 MiB).',PREVIEW_TIME_LIMIT:'Вичерпано час передперегляду (2 хвилини).'};
 $('preview-status').textContent=state.phase==='PREVIEWING'?'Отримуємо початкові сегменти та готуємо фрагмент…':state.previewError==='MEDIA_RESOLUTION_MISMATCH'?'Фактична роздільність фрагмента не відповідає вибраній у плейлисті. Скасуй пошук і вибери інше джерело або якість.':state.previewError?(previewLimits[state.previewError]?`${previewLimits[state.previewError]} Спробуй коротший фрагмент. Повне завантаження можна підтвердити окремо.`:`Передперегляд недоступний. ${failureHelp('PREVIEW_'+state.previewError)||'Перевір доступність відео на сайті. За повторного збою збережи технічний звіт.'} Для нового пошуку спочатку скасуй поточну операцію. Повне завантаження також може не вдатися. Код: ${state.previewError}.`):state.previewReady?'Фрагмент готовий. Натисни ▶ для перегляду.':'';
 const r=state.review||{};$('review-panel').hidden=!['AWAITING_CONFIRMATION','PREVIEWING'].includes(state.phase);
 if(r.token&&r.token!==previewToken){previewToken=r.token;$('preview-seconds').value=String(Math.min(5000,r.previewMaximumMillis||5000)/1000);$('preview-settings').open=false;}
 $('preview-settings').hidden=!r.previewAvailable;
 $('preview-seconds').max=String((r.previewMaximumMillis||0)/1000);
 $('preview-limit').textContent=`Максимум: ${(r.previewMaximumMillis||0)/1000} с — за тривалістю найкоротшої потрібної доріжки у плейлистах. За замовчуванням — 5 с або весь потік, якщо він коротший.`;
 if(r.token){$('review').replaceChildren();for(const [label,value] of [['Тривалість',`${(r.seconds/60).toFixed(1)} хв`],['Сегменти',String(r.segments)],['Орієнтовний розмір',r.estimatedBytes<0?'Невідомий':`${(r.estimatedBytes/1024/1024).toFixed(1)} MiB · приблизно`],['Вже отримано',`${(r.transferredBytes/1024/1024).toFixed(1)} MiB`]]){const dt=document.createElement('dt'),dd=document.createElement('dd');dt.textContent=label;dd.textContent=value;$('review').append(dt,dd);}$('warning').hidden=!r.warning;}
 controls();
 discoveryActivity();
}
async function request(path,data){const response=await fetch(path,{signal:AbortSignal.timeout(10000),method:data===undefined?'GET':'POST',headers:{'X-StreamBridge-Key':key,...(data===undefined?{}:{'Content-Type':'application/json'})},...(data===undefined?{}:{body:JSON.stringify(data)})});if(!response.ok){const detail=await response.json().catch(()=>({}));if(detail.error==='UNSUPPORTED_BROWSER')throw new Error('Відкрий StreamBridge у Google Chrome або Microsoft Edge на Windows. Пошук використовує той самий браузер.');throw new Error(response.status===403?'Доступ відхилено (403). Відкрий актуальне посилання з вікна запуску StreamBridge.':response.status===409?'Стан змінився. Онови вибір і спробуй ще раз.':`Запит не виконано (${response.status}).`);}return response.json();}
async function command(path,data){if(sending||!online)return;const attempt=connectionAttempt;sending=true;controls();try{const next=await request(path,data);if(attempt===connectionAttempt)display(next);}catch(error){if(attempt===connectionAttempt)$('error').textContent=error.message;}finally{sending=false;controls();}}
function suggestPlaybackId(){
 try {
  const u=new URL($('page-url').value.trim());
  const values=[...u.searchParams.values()];
  const suggestion=values.length===1?values[0]:values.length===0?u.pathname.split('/').filter(Boolean).pop():'';
  $('native-source').value=/^[A-Za-z0-9_-]{1,128}$/.test(suggestion||'')?suggestion:'';
 } catch { $('native-source').value=''; }
}
$('page-url').addEventListener('input',suggestPlaybackId);
function showQualityOptions(){
 $('native-quality-options').hidden=!['720','1080'].includes($('native-quality').value);
}
$('native-quality').addEventListener('change',showQualityOptions);
showQualityOptions();
$('native-playback-form').addEventListener('submit',event=>{
 event.preventDefault();
 if($('native-start').disabled)return;
 const url=$('page-url').value.trim(),asset=$('native-source').value.trim();
 if(!$('page-url').reportValidity())return;
 if(!/^[A-Za-z0-9_-]{1,128}$/.test(asset)){
  $('error').textContent='Введи ідентифікатор відео: до 128 латинських літер, цифр, дефісів і підкреслень.';
  return;
 }
 const quality=$('native-quality').value||'auto';
 const request={url,asset,accelerate:$('native-accelerate').checked===true,quality};
 if(quality!=='auto')request.selectQuality=$('native-select-quality').checked===true;
 catalogRevision=-1;command('/api/chrome-playback',request);
});
$('start-form').addEventListener('submit',event=>{event.preventDefault();if(!state?.workerAlive){catalogRevision=-1;command('/api/start',{url:$('page-url').value.trim()});}});
 $('restart-search').addEventListener('click',()=>{if(!$('restart-search').disabled)$(state?.nativePlayback?'native-playback-form':'start-form').requestSubmit();});
$('variant').addEventListener('change',variantChanged);$('audio').addEventListener('change',controls);
function pinChoice(){return command('/api/pin',{id:state.discoveryId,revision:selectedRevision,candidate:selectedCandidateId});}
$('pin-retry').addEventListener('click',pinChoice);
$('prepare').addEventListener('click',()=>command('/api/prepare',{id:state.discoveryId,revision:selectedRevision,candidate:selectedCandidateId,variant:$('variant').value,audio:variant()?.audio.length?$('audio').value:'unknown'}));
$('preview').addEventListener('click',()=>{if(validPreviewDuration()){clearPreview();command('/api/preview',{id:state.discoveryId,token:state.review.token,durationMillis:Math.round(previewMillis())});}});
$('preview-seconds').addEventListener('input',controls);
$('preview-default').addEventListener('click',()=>{$('preview-seconds').value=String(Math.min(5000,state.review.previewMaximumMillis)/1000);controls();});
$('preview-video').addEventListener('loadedmetadata',()=>{const v=$('preview-video');if(v.getAttribute('src'))$('preview-metadata').textContent=`Фактичний фрагмент: ${v.videoWidth}×${v.videoHeight} · ${v.duration.toFixed(3)} с. Без перекодування.`;});
$('preview-video').addEventListener('error',()=>{if($('preview-video').getAttribute('src'))$('preview-metadata').textContent='Браузер не зміг відтворити фрагмент. Можливо, він не підтримує оригінальний кодек. Якість автоматично не змінюється; повне завантаження можна підтвердити окремо.';});
$('choose-folder').addEventListener('click',()=>command('/api/output-folder',{}));
$('confirm').addEventListener('click',()=>{clearPreview();command('/api/confirm',{id:state.discoveryId,token:state.review.token});});
$('cancel').addEventListener('click',()=>{clearPreview();command('/api/cancel',{id:state.discoveryId});});
async function report(){try{$('report').value=JSON.stringify(await request('/api/report'),null,2);}catch(error){$('error').textContent=error.message;}}
$('refresh-report').addEventListener('click',report);$('report-details').addEventListener('toggle',()=>{if($('report-details').open)report();});
async function connect(){
 const attempt=++connectionAttempt;events?.close();online=false;connectionMessage('Підключення…');controls();transferProgress();
 try{if(!key)throw new Error('Немає ключа сеансу. Відкрий UI через вікно запуску StreamBridge або його повне стартове посилання.');
 await request('/api/session',{});if(attempt!==connectionAttempt)return;
 const next=await request('/api/state');if(attempt!==connectionAttempt)return;
 display(next);
 events=new EventSource('/api/events');events.addEventListener('state',event=>{if(attempt!==connectionAttempt)return;online=true;connectionMessage('Підключено · лише цей комп’ютер');display(JSON.parse(event.data));});
 events.onerror=()=>{if(attempt!==connectionAttempt)return;online=false;connectionMessage('Зв’язок втрачено · перепідключення… Перевір, чи працює StreamBridge.');controls();discoveryActivity();transferProgress();};
 }catch(error){if(attempt!==connectionAttempt)return;online=false;connectionMessage(error.message);$('error').textContent=error.message;controls();}
}
$('reconnect').addEventListener('click',()=>{readKey();connect();});
window.addEventListener('hashchange',()=>{if(location.hash.length>1){readKey();connect();}});
connect();
