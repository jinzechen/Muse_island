package io.github.jinzechen.museisland

import org.json.JSONObject

/**
 * 送达的页面侧脚本（ ，取代 CallJs.SEND_TEMPLATE）。
 *
 * 旧判定的病在底稿里逐行钉过：点到一个像发送的钮就报 ok、粘贴永远
 * 返回 true、没长出来照常发。这里的判定整个换掉，一句话说清：
 * **点发送什么都不算数，官网对话里出现带这条尾巴的新消息 id 才算送达。**
 * 页面侧只负责四件事：
 *
 *  1. [ACK_INSTALL] 回执认领。待确认表 `window.__miPending` 的主副本在
 *     原生侧（SendQueue），页面重载后原生重新注入；认领挂在字幕扫描的
 *     入口（CaptionJs 里一行钩子，基线、批量加载、增量三条路全经过它，
 *     回执不会被「批量标已读」吞掉），另外只要表里有货就自己开一个
 *     700ms 定时器兜底，表空了就停，不常驻。尾巴是看得见的那行
 *     「（长按页 13:32:07 · s12）」，不用零宽字符藏暗记；正文哈希只当
 *     日志旁证，因为 Markdown 渲染后长文根本对不齐。带图的回执分两段：
 *     文字到了先报，图元素就绪再补报，30 秒图还没来明说图没确认到。
 *  2. [DIAG_JS] 只读诊断探针，就是 no-composer 定案里那段，记标签、
 *     rect、计数和藏它的祖先链，不读消息正文、不读输入框里的字。
 *     composer 的真身、通话层有没有聊天入口，全靠它第一次跑出原文。
 *  3. [PROBE_JS] 轻量探针，搭现有轮询的车，只回答框在不在、入口在不在、
 *     框里有没有草稿，不枚举全页。
 *  4. [sendJs] 注入本体。顺序按定案：先找框，框不在就点通话界面自己的
 *     聊天入口（确切标签或 testid，绝不用宽正则扫第一个命中），入口没有
 *     才试页面自己的粘贴监听，还不行就如实回报「没框」，回队列排队。
 *     图先进页面、轮询到附件、框里已有用户自己的草稿或附件就拒绝
 *     动手，文字塞完确认稳定 300ms，**点发送之前先同步调桥把 journal
 *     落盘**（桥不回 ok 就不许点），这样进程在点击那一瞬间死了，重启后
 *     也知道这条点过、只能对账不能盲目重发。
 *
 * 红线：只用用户自己已登录页面里给人用的机制。不搬 cookie/token、
 * 不重放私有接口、不对藏着的框直注（rect 归零的框一律当不存在，
 * 页面把框藏起来就是不打算在这个状态收输入）。password 框永远不碰。
 * 脚本里没有一行把正文、屏幕文字或输入内容回报原生，日志只有标签、
 * 长度、计数、哈希和枚举。
 *
 * 形状参考（思路，代码自己写）：确认结构和可用性判定参考
 * multi-ai-chat-desktop（MIT）；白名单字段参考 agent-continue（MIT）。
 */
object SendJs {

    /**
     * 公共小库，幂等安装。composer 认法补全了旧版的三个洞：
     * `[contenteditable]` 全量再过滤 isContentEditable（空值、plaintext-only
     * 都认）、没写 type 的 input、查 inert 和只读；同时排除 disabled、
     * readOnly、搜索框和登录框。先按 testid/aria-label 打分精确命中，
     * 几何（底边最靠下）只当兜底。诊断探针跑出真身之后，
     * __MI_COMPOSER_HINTS 应该换成记下的确切 testid，那是真机数据回来
     * 之后的一行改动，现在先用这套打分。
     */
    private const val LIB = """
try{if(!window.__miSendLib){window.__miSendLib=1;
window.__miVis=function(e){if(!e)return false;var r=e.getBoundingClientRect();
 if(r.width<=0||r.height<=0)return false;
 var s=getComputedStyle(e);
 return s.display!=='none'&&s.visibility!=='hidden'&&s.opacity!=='0';};
window.__miRect=function(e){var r=e.getBoundingClientRect();
 return Math.round(r.left)+','+Math.round(r.top)+','+Math.round(r.width)+'x'+Math.round(r.height);};
window.__miLabel=function(e){
 return ((e.getAttribute('aria-label')||'')||(e.title||'')||(e.innerText||'')).trim().replace(/\s+/g,' ');};
window.__miHash=function(s){var h=5381;for(var i=0;i<s.length;i++)h=((h<<5)+h+s.charCodeAt(i))|0;
 return (h>>>0).toString(16);};
window.__miComposerText=function(c){
 if(c.tagName==='TEXTAREA'||c.tagName==='INPUT')return c.value||'';
 return c.innerText||c.textContent||'';};
window.__miNorm=function(s){return String(s||'').replace(/\u00a0/g,' ').replace(/[ \t]+/g,' ')
 .replace(/\n{2,}/g,'\n').trim();};
window.__miFindComposer=function(){
 var els=document.querySelectorAll('textarea,input,[contenteditable],[role="textbox"]');
 var cands=[];
 for(var i=0;i<els.length;i++){var e=els[i];
  var type=(e.getAttribute('type')||'').toLowerCase();
  if(e.tagName==='INPUT'&&type!==''&&type!=='text')continue;      // password/search/email/file 全不碰
  if(e.tagName!=='TEXTAREA'&&e.tagName!=='INPUT'&&!e.isContentEditable)continue;
  if(e.disabled||e.readOnly)continue;
  if(e.getAttribute('aria-disabled')==='true'||e.getAttribute('aria-readonly')==='true')continue;
  if(e.getAttribute('aria-hidden')==='true')continue;
  try{if(e.closest&&e.closest('[inert]'))continue;}catch(x){}
  var ac=(e.getAttribute('autocomplete')||'').toLowerCase();
  if(/password|username|email|one-time-code/.test(ac))continue;
  var hint=((e.getAttribute('data-testid')||'')+' '+(e.getAttribute('aria-label')||'')+' '+
   (e.getAttribute('placeholder')||'')+' '+(e.getAttribute('name')||'')).toLowerCase();
  if(/search|搜索|查找/.test(hint))continue;
  var r=e.getBoundingClientRect();
  if(r.width<=40||r.height<=12)continue;                            // 藏着的框当不存在,绝不直注
  // 整页大 editable 祖先不算输入框：真机认到高 4486 的整段对话 DIV，
  // 整段对话被当草稿、发送每几秒撞墙、文件发不出去。真输入框高不过
  // 屏高 45%，且在下半屏。
  if(r.height>Math.min(320,innerHeight*0.45))continue;
  if(r.bottom<innerHeight*0.35)continue;
  if(!window.__miVis(e))continue;
  var score=0;
  if(/composer|message|prompt|chat-input|input-box/.test(hint))score+=100;
  if(/消息|输入|问|说点什么|message|ask|type/.test(hint))score+=40;
  if(e.tagName==='TEXTAREA'||e.isContentEditable)score+=20;
  if(r.bottom>innerHeight*0.5)score+=10;
  cands.push({e:e,score:score,bottom:r.bottom});
 }
 if(!cands.length)return null;
 cands.sort(function(a,b){return b.score-a.score||b.bottom-a.bottom;});
 return cands[0].e;};
// 通话层聊天入口:确切标签或 testid 白名单,整串相等才算。CALL_JS 那种宽正则
// 在拨号上已经吃过重复点击的亏,这里宁可找不到转队列,也不乱点。
// 这张表是先验的,诊断探针的按钮表回来之后应该收窄到记下的那一个。
window.__miChatLabels=['聊天','打开聊天','显示聊天','切换到聊天','消息','发消息','打字','键盘','文字聊天',
 'Chat','Open chat','Show chat','Messages','Message','Keyboard','Type a message','Text chat'];
window.__miChatTestids=['chat','open-chat','show-chat','chat-toggle','messages','keyboard',
 'composer-toggle','text-chat','call-chat'];
window.__miFindChatEntry=function(){
 var btns=document.querySelectorAll('button,[role=button]');
 var disabledHit=null;
 for(var i=0;i<btns.length;i++){var e=btns[i];
  if(!window.__miVis(e))continue;
  var lab=window.__miLabel(e);
  var tid=(e.getAttribute('data-testid')||'').toLowerCase();
  var hit=window.__miChatLabels.indexOf(lab)>=0||window.__miChatTestids.indexOf(tid)>=0;
  if(!hit)continue;
  if(e.disabled||e.getAttribute('aria-disabled')==='true'){disabledHit=disabledHit||e;continue;}
  return {e:e,label:lab.slice(0,24)||tid,disabled:false};
 }
 if(disabledHit)return {e:disabledHit,label:window.__miLabel(disabledHit).slice(0,24),disabled:true};
 return null;};
window.__miMsgIds=function(){
 var out=[],els=document.querySelectorAll('[data-message-id]');
 for(var i=0;i<els.length;i++){var id=els[i].getAttribute('data-message-id');if(id)out.push(id);}
 return out;};
// 一条消息里图的实情:几个、最大 naturalWidth、src 是哪类(只记类型不记地址)。
// 附件挂在哪一层材料里没有,el 本体先查,父层只在它独占这条消息时才查,
// 免得把别人的图算到自己头上。
window.__miMsgImg=function(el){
 var scopes=[el];
 var p=el.parentElement;
 if(p&&p.querySelectorAll('[data-message-id]').length===1)scopes.push(p);
 var seen=[],n=0,nw=0,kinds={};
 scopes.forEach(function(s){
  var imgs=s.querySelectorAll('img');
  for(var i=0;i<imgs.length;i++){var im=imgs[i];
   if(seen.indexOf(im)>=0)continue;seen.push(im);
   var r=im.getBoundingClientRect();
   if(r.width>0&&r.width<28&&r.height<28)continue;                  // 头像和图标不算附件
   n++;if((im.naturalWidth||0)>nw)nw=im.naturalWidth||0;
   var src=im.currentSrc||im.src||'';
   var k=src.indexOf('blob:')===0?'blob':src.indexOf('data:')===0?'data':
    src.indexOf('https:')===0?'https':src?'other':'none';
   kinds[k]=(kinds[k]||0)+1;
  var vids=s.querySelectorAll('video');
  for(var vi=0;vi<vids.length;vi++){var vd=vids[vi];
   var vr=vd.getBoundingClientRect();
   if(vr.width>0&&vr.width<28&&vr.height<28)continue;
   n++;if((vd.videoWidth||0)>nw)nw=vd.videoWidth||0;kinds['video']=(kinds['video']||0)+1;}
  }});
 return {n:n,nw:nw,kinds:Object.keys(kinds).join('+')};};
// ---- 附件认领(第3段)。旧闸门只数个数不看是谁的,s2 自己留下的残留把 s3
// 堵了五分钟、s8 堵了 1019 次。现在原生把附件 journal(唯一名字/字节数/
// 见过的 blob)整表喂进来,输入区里的东西先认领:自己的清掉或接着用,
// 认不出的才当用户的,上屏明说加一键清理。只数个数和名字,不读内容。
window.__miAreaOf=function(c){
 try{var f=c.closest&&c.closest('form');if(f)return f;}catch(e){}
 var e=c;for(var i=0;i<4&&e.parentElement;i++)e=e.parentElement;
 return e;};
window.__miRemoveBtns=function(c){
 var out=[],btns=window.__miAreaOf(c).querySelectorAll('button,[role=button]');
 for(var i=0;i<btns.length;i++){var e=btns[i];
  if(!window.__miVis(e))continue;
  var lab=window.__miLabel(e);
  if(/移除附件|删除附件|移除文件|删除文件|移除图片|删除图片|remove attachment|remove file|remove image|delete attachment/i.test(lab))out.push(e);}
 return out;};
window.__miBlobSrcs=function(scope){
 var out=[],imgs=(scope||document).querySelectorAll('img');
 for(var i=0;i<imgs.length;i++){var s=imgs[i].currentSrc||imgs[i].src||'';
  if(s.indexOf('blob:')!==0)continue;
  var r=imgs[i].getBoundingClientRect();
  if(r.width<=0||r.height<=0)continue;          // 藏着的副本不算一份附件
  if(out.indexOf(s)<0)out.push(s);}
 return out;};
window.__miAttachInv=function(c,own){
 var a=window.__miAreaOf(c);
 var files=[];
 var ins=document.querySelectorAll('input[type="file"]');
 for(var i=0;i<ins.length;i++){var fs=ins[i].files||[];
  for(var j=0;j<fs.length;j++)files.push({name:fs[j].name,size:fs[j].size});}
 var blobs=window.__miBlobSrcs(a);
 var btns=window.__miRemoveBtns(c).length;
 var text='';try{text=a.innerText||'';}catch(e){}
 var ownFiles=[],unknownFiles=[],ownBlobs=[],unknownBlobs=[],names=[],ownIds={};
 function mark(id){if(id)ownIds[id]=1;}
 files.forEach(function(f){
  var hit=null;
  own.forEach(function(o){if(o.name===f.name&&(!o.bytes||o.bytes===f.size))hit=o;});
  if(hit){ownFiles.push(f);mark(hit.id);}else unknownFiles.push(f);});
 blobs.forEach(function(b){
  var hit=null;
  own.forEach(function(o){if((o.blobs||[]).indexOf(b)>=0)hit=o;});
  if(hit){ownBlobs.push(b);mark(hit.id);}else unknownBlobs.push(b);});
 // 文档附件的是带文件名的片,没有 blob 图;唯一名字在输入区文字里就是证据
 own.forEach(function(o){if(o.name&&text.indexOf(o.name)>=0){names.push(o.id);mark(o.id);}});
 var ownCount=Math.max(ownBlobs.length,ownFiles.length,names.length);
 var unknownCount=Math.max(unknownBlobs.length,unknownFiles.length);
 // 移除钮比认出来的还多:有认不出的片(老残留没 journal 就是这样)
 if(btns>ownCount+unknownCount)unknownCount=btns-ownCount;
 return {files:files,blobs:blobs,btns:btns,ownFiles:ownFiles.length,
  unknownFiles:unknownFiles.length,ownBlobs:ownBlobs.length,
  unknownBlobs:unknownBlobs.length,names:names,ownIds:Object.keys(ownIds),
  ownCount:ownCount,unknownCount:unknownCount,
  total:btns>0?btns:Math.max(files.length,blobs.length,names.length)};};
window.__miClearAttach=function(c){
 // 只在「全是自己的」或用户亲手点了一键清理时调。点官网自己的移除钮,
 // 文件框再清一遍,不碰 React 内部状态。
 var btns=window.__miRemoveBtns(c),n=0;
 btns.forEach(function(b){try{b.click();n++;}catch(e){}});
 var ins=document.querySelectorAll('input[type="file"]');
 for(var i=0;i<ins.length;i++){try{ins[i].value='';
  ins[i].dispatchEvent(new Event('change',{bubbles:true}));}catch(e){}}
 return n;};
window.__miTailMsg=function(id){
 var tail=new RegExp('长按页[^）]{0,48}·\\s*'+id+'\\s*）');
 var els=document.querySelectorAll('[data-message-id]');
 for(var i=els.length-1;i>=0;i--)
  if(tail.test(window.__miNorm(els[i].textContent||'')))return els[i];
 return null;};
}}catch(e){}
"""

    /**
     * 回执认领。CaptionJs 的扫描入口调 `window.__miAckCheck(els)`，
     * 表空的时候第一行就返回，字幕那条线几乎零成本。
     *
     * 认领条件写死：消息 id 不在这条的基线里（发前拍的集合），并且
     * 正文里有这条的可见尾巴。只对不在基线里的消息抽文字，基线有
     * 几百条也只是哈希查表，不会把通话时的 CPU 再顶上去。官网先画
     * 乐观临时消息、确认后换 id 也不怕：认的是尾巴不是 id 本身，
     * 同一条重复命中按发送号去重。
     */
    val ACK_INSTALL: String = LIB + """
try{if(!window.__miAckCheck){
window.__miPending=window.__miPending||{};
var __ackTimer=null,__ackLast=0;
function __ackArm(){
 var has=Object.keys(window.__miPending).length>0;
 if(has&&!__ackTimer)__ackTimer=setInterval(function(){window.__miAckCheck(null);},700);
 if(!has&&__ackTimer){clearInterval(__ackTimer);__ackTimer=null;}
}
window.__miPendingArm=__ackArm;
function __ackReport(id,o){try{window.IslandBridge.sendAck(id,JSON.stringify(o));}catch(e){}}
function __ackAttachInMsg(el,p){
 // s168文件名在正文里恒命中,不算附件证据;只认唯一attachName/附件元素/video
 var t=el.textContent||'';
 if(p.attachName&&t.indexOf(p.attachName)>=0)return true;
 if(el.querySelector('video'))return true;
 var els=el.querySelectorAll('a[href],button,[data-testid*="attachment" i],[class*="attachment" i],[data-testid*="file" i]');
 for(var i=0;i<els.length;i++){
  var lab=(els[i].getAttribute('aria-label')||'')+' '+(els[i].textContent||'');
  if(p.attachName&&lab.indexOf(p.attachName)>=0)return true;
 }
 return false;
}
function __ackStruct(el){
 // 第一次认领时把消息的子结构记一轮(标签名和计数,不记内容),
 // 附件挂在哪一层确认了再把选择器写死
 var counts={},ds=el.querySelectorAll('*');
 for(var i=0;i<ds.length&&i<400;i++){var t=ds[i].tagName;counts[t]=(counts[t]||0)+1;}
 var parts=[];Object.keys(counts).sort().forEach(function(k){parts.push(k+':'+counts[k]);});
 var p=el.parentElement;
 return 'kids='+parts.join(',').slice(0,220)+
  ' parent='+(p?p.tagName+'/msgs'+p.querySelectorAll('[data-message-id]').length+'/imgs'+p.querySelectorAll('img').length:'-');
}
window.__miAckCheck=function(els){try{
 var ids=Object.keys(window.__miPending);
 if(!ids.length){__ackArm();return;}
 var now=Date.now();
 if(now-__ackLast<400)return;__ackLast=now;
 if(!els)els=document.querySelectorAll('[data-message-id]');
 if(!els.length)return;
 ids.forEach(function(id){
  var p=window.__miPending[id];if(!p)return;
  if(p.ackedMsg){
   // 文字已确认、还在等图:只盯着那一条,图就绪补报,30 秒没来明说
   var el=null;
   for(var i=0;i<els.length;i++)if(els[i].getAttribute('data-message-id')===p.ackedMsg){el=els[i];break;}
   if(el){var im=window.__miMsgImg(el);
    if((im.n>0&&im.nw>0)||__ackAttachInMsg(el,p)){__ackReport(id,{kind:'img',img:im,waitedMs:now-p.clickedAt});
     delete window.__miPending[id];return;}}
   if(now-p.ackedAt>30000){__ackReport(id,{kind:'img-missing',img:el?window.__miMsgImg(el):{n:0,nw:0,kinds:''}});
    delete window.__miPending[id];}
   return;
  }
  var tail=new RegExp('长按页[^）]{0,48}·\\s*'+id+'\\s*）');
  for(var i=0;i<els.length;i++){var el=els[i];
   var mid=el.getAttribute('data-message-id');
   if(!mid||p.baseline[mid])continue;                               // 只认新消息
   var text=window.__miNorm(el.textContent||'');
   if(!tail.test(text))continue;
   var img=window.__miMsgImg(el);
   var o={kind:'text',msgHash:window.__miHash(mid),len:text.length,
    attachInMsg:__ackAttachInMsg(el,p),
    hash:window.__miHash(text),img:img,waitedMs:p.clickedAt?now-p.clickedAt:-1,
    struct:p.structDone?'':__ackStruct(el)};
   __ackReport(id,o);
   if((p.hasImg||p.hasAttach)&&!(img.n>0&&img.nw>0)&&!o.attachInMsg){p.ackedMsg=mid;p.ackedAt=now;p.structDone=1;}
   else delete window.__miPending[id];
   return;
  }
 });
 __ackArm();
}catch(e){}};
}}catch(e){}
"""

    /**
     * 原生把还没确认的发送号重新注入页面（重载、重建、启动恢复后调）。
     * [pendingJson] 是 SendQueue 拼的数组：id、baseline（id 数组）、
     * hasImg、clickedAt。已在表里的不覆盖，免得把正在等图的 ackedMsg 抹了。
     */
    fun pendingInstallJs(pendingJson: String): String = ACK_INSTALL + """
try{
 var arr=$pendingJson;
 arr.forEach(function(p){
  if(window.__miPending[p.id])return;
  var base={};(p.baseline||[]).forEach(function(x){base[x]=1;});
  window.__miPending[p.id]={baseline:base,hasImg:!!p.hasImg,hasAttach:!!(p.hasAttach||p.hasImg),
   clickedAt:p.clickedAt||0,attachName:p.attachName||'',origName:p.origName||''};
 });
 if(window.__miPendingArm)window.__miPendingArm();
 if(window.__miAckCheck)window.__miAckCheck(null);
 'pending='+Object.keys(window.__miPending).length;
}catch(e){'err '+e;}
"""

    /** 轻量探针：搭轮询，只回答队列要不要动。返回值是 JSON 字符串。 */
    val PROBE_JS: String = LIB + """
(function(){try{
 var c=window.__miFindComposer();
 var entry=c?null:window.__miFindChatEntry();
 return JSON.stringify({
  composer:!!c,
  composerTag:c?c.tagName+(c.isContentEditable?'/editable':''):'',
  composerRect:c?window.__miRect(c):'',
  testid:c?(c.getAttribute('data-testid')||''):'',
  draftLen:c?window.__miNorm(window.__miComposerText(c)).length:-1,
  entry:entry?entry.label:'',
  entryDisabled:entry?!!entry.disabled:false,
  vis:document.visibilityState, focus:document.hasFocus(),
  active:(document.activeElement||{}).tagName||'',
  inCall:!!window.__miInCall,
  msgs:document.querySelectorAll('[data-message-id]').length});
}catch(e){return JSON.stringify({err:String(e)});}})()
"""

    /** s114发送租约探针:复用 FindComposer/FindChatEntry 同一判定,
     *  visible+focus+(composer 或可用 entry)才算就绪,通话无框认 entry。 */
    val LEASE_PROBE_JS: String = LIB + """
(function(){try{
 var c=window.__miFindComposer();
 var entry=c?null:window.__miFindChatEntry();
 return document.visibilityState+' focus='+document.hasFocus()+
  ' composer='+(c?'yes':'no')+' entry='+((entry&&!entry.disabled)?'yes':'no');
}catch(e){return 'err '+e;}})()
"""

    /**
     * 只读诊断探针，no-composer 定案那段，补了三样：password 框只记存在、
     * 发送钮候选单列（注入认钮的依据）、通话层锚点。返回多行文本，
     * 原生按行进日志，不撞单行截断。标签截断 24 字，placeholder 和
     * aria-label 是官网自己的界面文案，跟用户内容无关。
     */
    val DIAG_JS: String = LIB + """
(function(){
 try{
  function sty(e){var s=getComputedStyle(e);
   return 'disp='+s.display+' vis='+s.visibility+' op='+s.opacity+' pe='+s.pointerEvents;}
  function short(t){t=(t||'').trim().replace(/\s+/g,' ');
   return t.length<=24?t:('len'+t.length);}
  var out=[];
  out.push('url-path='+location.pathname+' inCall='+!!window.__miInCall+
   ' W='+innerWidth+' H='+innerHeight+
   ' msgs='+document.querySelectorAll('[data-message-id]').length+
   ' pending='+Object.keys(window.__miPending||{}).length);
  var els=document.querySelectorAll('textarea,input,[contenteditable],[role="textbox"]');
  out.push('inputs='+els.length);
  for(var i=0;i<els.length;i++){var e=els[i];
   var type=(e.getAttribute('type')||'-').toLowerCase();
   if(type==='password'){out.push('in['+i+'] password-input exists (not inspected)');continue;}
   var p=e.parentElement,chain=[];
   for(var d=0;d<5&&p;d++,p=p.parentElement){
    var s=getComputedStyle(p);
    if(s.display==='none'||s.visibility==='hidden'||s.opacity==='0'||p.hasAttribute('inert'))
     chain.push(p.tagName+':'+s.display+'/'+s.visibility+'/'+s.opacity+(p.hasAttribute('inert')?'/inert':''));
   }
   out.push('in['+i+'] '+e.tagName+
    ' type='+type+
    ' ce='+(e.getAttribute('contenteditable')===null?'-':JSON.stringify(e.getAttribute('contenteditable')))+
    ' editable='+!!e.isContentEditable+
    ' role='+(e.getAttribute('role')||'-')+
    ' testid='+(e.getAttribute('data-testid')||'-')+
    ' aria='+short(e.getAttribute('aria-label'))+
    ' ph='+short(e.getAttribute('placeholder'))+
    ' rect='+window.__miRect(e)+' '+sty(e)+
    ' dis='+!!e.disabled+' ro='+!!e.readOnly+
    ' valLen='+((e.value!==undefined&&e.value!==null)?String(e.value).length:-1)+
    ' textLen='+(e.innerText||'').trim().length+
    (chain.length?' hiddenBy='+chain.join('>'):''));
  }
  out.push('fileInputs='+document.querySelectorAll('input[type="file"]').length+
   ' forms='+document.querySelectorAll('form').length+
   ' iframes='+document.querySelectorAll('iframe').length+
   ' composer='+(window.__miFindComposer()?window.__miRect(window.__miFindComposer()):'none'));
  var btns=document.querySelectorAll('button,[role=button],a[href]');
  out.push('buttons='+btns.length);
  var n=0,shown=0;
  for(var i=0;i<btns.length;i++){var e=btns[i];
   var r=e.getBoundingClientRect();
   if(r.width<=0||r.height<=0)continue;
   n++;
   if(shown>=60)continue;
   var lab=short(e.getAttribute('aria-label')||e.title||e.innerText||'');
   out.push('btn '+e.tagName+' "'+(lab||'(icon)')+'" rect='+window.__miRect(e)+
    ' testid='+(e.getAttribute('data-testid')||'-')+
    ' type='+(e.getAttribute('type')||'-')+
    ' dis='+!!e.disabled+
    ' exp='+(e.getAttribute('aria-expanded')||'-')+
    ' pressed='+(e.getAttribute('aria-pressed')||'-'));
   shown++;
  }
  out.push('buttonsInLayout='+n+' shown='+shown);
  var m=document.querySelectorAll('[data-message-id]');
  if(m.length){var last=m[m.length-1];
   out.push('lastMsg rect='+window.__miRect(last)+' '+sty(last)+
    ' imgs='+last.querySelectorAll('img').length);}
  return out.join('\n');
 }catch(e){return 'err '+e;}
})()
"""

    /**
     * 对账扫描：未知条目重发之前、进程恢复之后，先问对话里到底有没有
     * 这条的尾巴。跟回执认领的区别是它连基线里的消息也看（但如实回报
     * 是不是基线里的），因为对账要回答的是「发过没有」，不是「是不是
     * 新的」。消息列表要是虚拟滚动、旧消息没挂在 DOM 里，这里可能看不到，
     * 这个风险在交接里写明了，代码不假装它不存在。
     */
    fun reconcileJs(id: String, baselineJson: String): String = LIB + """
(function(){try{
 var base={};($baselineJson||[]).forEach(function(x){base[x]=1;});
 var tail=new RegExp('长按页[^）]{0,48}·\\s*'+${JSONObject.quote(id)}+'\\s*）');
 var els=document.querySelectorAll('[data-message-id]');
 for(var i=0;i<els.length;i++){var el=els[i];
  var text=window.__miNorm(el.textContent||'');
  if(!tail.test(text))continue;
  var mid=el.getAttribute('data-message-id')||'';
  return JSON.stringify({found:true,inBaseline:!!base[mid],
   msgHash:window.__miHash(mid),len:text.length,img:window.__miMsgImg(el),msgs:els.length});
 }
 return JSON.stringify({found:false,msgs:els.length});
}catch(e){return JSON.stringify({found:false,err:String(e)});}})()
"""

    /**
     * 送达之后把网页对话滚到底并校验这条的尾巴在视口里（第 3 段）。
     * 送达不等于同步：s1 的字真进了 DOM，用户在网页里就是看不到，
     * 因为对话还停在旧位置。先把能滚的祖先容器全滚到底（虚拟列表要
     * 滚到底才挂最后几条），再 scrollIntoView 对准这条，回来的是
     * 校验数字，不是「我滚过了」一句空话。
     */
    fun scrollJs(id: String): String = LIB + """
(function(){try{
 var ID=${JSONObject.quote(id)};
 var els=document.querySelectorAll('[data-message-id]');
 var scrolled=0;
 // 没挂出来的消息 scrollIntoView 不到:先拿最后一条的祖先链滚到底
 var anchor=window.__miTailMsg(ID)||els[els.length-1];
 if(anchor){var e=anchor;
  for(var d=0;d<12&&e;d++,e=e.parentElement){
   if(e.scrollHeight>e.clientHeight+40){e.scrollTop=e.scrollHeight;scrolled++;}}}
 try{window.scrollTo(0,document.body.scrollHeight);}catch(e){}
 var el=window.__miTailMsg(ID);
 if(!el)return JSON.stringify({found:false,msgs:els.length,scrolled:scrolled,
  vis:document.visibilityState});
 try{el.scrollIntoView({block:'end',behavior:'auto'});}catch(e){el.scrollIntoView(false);}
 var r=el.getBoundingClientRect();
 return JSON.stringify({found:true,msgs:els.length,scrolled:scrolled,
  vis:document.visibilityState,top:Math.round(r.top),bottom:Math.round(r.bottom),
  h:innerHeight,inView:r.height>0&&r.bottom>0&&r.bottom<=innerHeight+80&&r.top<innerHeight});
}catch(e){return JSON.stringify({found:false,err:String(e)});}})()
"""

    /** 滚到对话真底部:能滚的容器全滚到底,虚拟列表要滚到底才挂最后
     *  几条,所以调用方会连滚几次。回来的是离底还差多少,不是空话。 */
    val SCROLL_BOTTOM_JS: String = """
(function(){try{
 var els=document.querySelectorAll('[data-message-id]');
 var scrolled=0,remain=-1;
 var anchor=els[els.length-1];
 if(anchor){var e=anchor;
  for(var d=0;d<12&&e;d++,e=e.parentElement){
   if(e.scrollHeight>e.clientHeight+40){e.scrollTop=e.scrollHeight;scrolled++;
    remain=Math.round(e.scrollHeight-e.scrollTop-e.clientHeight);}}}
 try{window.scrollTo(0,document.body.scrollHeight);}catch(e2){}
 return JSON.stringify({msgs:els.length,scrolled:scrolled,remain:remain,vis:document.visibilityState});
}catch(e){return JSON.stringify({err:String(e)});}})()
"""

    /**
     * 用户亲手点的一键清理：输入区里认不出的附件，点官网自己的移除钮
     * 清掉。自动流程永远不调它——认不出的当用户的，动不动它用户说了算。
     */
    val CLEAR_ATTACH_JS: String = LIB + """
(function(){try{
 var c=window.__miFindComposer();
 if(!c)return JSON.stringify({ok:false,why:'no-composer'});
 var before=window.__miAttachInv(c,[]);
 var clicked=window.__miClearAttach(c);
 return JSON.stringify({ok:true,clicked:clicked,btns:before.btns,
  blobs:before.blobs.length,files:before.files.length});
}catch(e){return JSON.stringify({ok:false,err:String(e)});}})()
"""

    /**
     * 注入一条。结果经 `IslandBridge.sendAttempt(id, json)` 回报，phase
     * 只有三档，页面侧永远不说「已送达」：
     *  - `clicked` 点过发送了（journal 已落盘），等回执，超时就是未知；
     *  - `wait` 现在发不了但不是这条的错（没框、草稿占着、入口禁用），
     *    回队列等条件，不计失败次数；
     *  - `failed` 这条自己卡住了（图附不上、字塞不进、没有发送钮），
     *    计一次失败，攒够了转卡住给用户跳过。
     *
     * [tryPaste] 是通话中没入口时的第二档，只在原生说这轮通话还没试过
     * 时才真派粘贴事件，免得轮询每 900ms 往页面里粘一次。
     */
    /**
     * [attachJson] 是这条的附件 journal（id/唯一名字/字节数/MIME/是不是图），
     * 没附件传 "null"；[ownJson] 是全部附件 journal 表，闸门认领残留靠它。
     * 两个都由 SendQueue 在塞文件之前落完盘再拼，页面里认不出的东西
     * 永远不会被当成自己的清掉。
     */
    fun sendJs(id: String, wireText: String, attachJson: String, ownJson: String,
               tryPaste: Boolean): String =
        LIB + SEND_TEMPLATE
            .replace("__MI_ID__", JSONObject.quote(id))
            .replace("__MI_TEXT__", JSONObject.quote(wireText))
            .replace("__MI_ATTACH__", attachJson)
            .replace("__MI_OWN__", ownJson)
            .replace("__MI_PASTE__", if (tryPaste) "true" else "false")

    private const val SEND_TEMPLATE = """
(function(){
var ID=__MI_ID__,TEXT=__MI_TEXT__,ATTACH=__MI_ATTACH__,OWN=__MI_OWN__,TRYPASTE=__MI_PASTE__;
var HASFILE=!!ATTACH,HASIMG=!!(ATTACH&&ATTACH.isImage);
var steps=[],t0=Date.now();
function log(m){steps.push(m);}
function done(phase,why,extra){
 var o={phase:phase,why:why,steps:steps.join(' '),ms:Date.now()-t0,
  inCall:!!window.__miInCall};
 if(extra)for(var k in extra)o[k]=extra[k];
 try{window.IslandBridge.sendAttempt(ID,JSON.stringify(o));}catch(e){}
}
function sleep(ms){return new Promise(function(r){setTimeout(r,ms);});}
async function waitFor(fn,timeout,step){
 var end=Date.now()+timeout;
 while(Date.now()<end){var v=fn();if(v)return v;await sleep(step||150);}
 return fn();
}
function fileFromBridge(){
 var total=(ATTACH&&ATTACH.bytes)||0, parts=[], off=0, CH=3145728;
 if(total>0&&window.IslandBridge.sendFileChunk){
  while(off<total){
   var b64=''; try{b64=window.IslandBridge.sendFileChunk(ID,off,CH)||'';}catch(e){}
   if(!b64)break;
   var bin=atob(b64),a=new Uint8Array(bin.length);
   for(var i=0;i<bin.length;i++)a[i]=bin.charCodeAt(i);
   parts.push(a); off+=a.length;
  }
  if(off!==total)log('bridge-chunks='+off+'/'+total);
  return new File(parts,ATTACH.name,{type:ATTACH.mime});
 }
 var b64='';
 try{b64=window.IslandBridge.sendFile(ID)||'';}catch(e){}
 if(!b64)return null;
 var bin=atob(b64),arr=new Uint8Array(bin.length);
 for(var i=0;i<bin.length;i++)arr[i]=bin.charCodeAt(i);
 // 唯一名字+真 MIME:旧版每条都叫 museisland-window.jpg,残留认不出是哪条的,
 // 文档也根本塞不进去。字节数对不上 journal 就别塞,那是桥上丢了东西
 if(ATTACH.bytes&&arr.length!==ATTACH.bytes)log('bridge-bytes='+arr.length+'/'+ATTACH.bytes);
 return new File([arr],ATTACH.name,{type:ATTACH.mime});
}
function seenBlobs(blobs){
 // 的 blob 当场记进 journal(原生落盘),这条要是发一半死了,
 // 下一条的闸门认得出输入区里那张是自己的,不再永久等下去
 if(!blobs.length)return;
 OWN.forEach(function(o){if(o.id===ID)o.blobs=(o.blobs||[]).concat(blobs);});
 try{window.IslandBridge.sendAttachSeen(ID,JSON.stringify(blobs));}catch(e){}
}
function fileInput(){
 var ins=document.querySelectorAll('input[type="file"]');
 var mime=(ATTACH&&ATTACH.mime)||'';
 for(var i=0;i<ins.length;i++){
  var acc=(ins[i].getAttribute('accept')||'').toLowerCase();
  if(acc&&acc.indexOf('*/*')<0&&acc.indexOf(mime)<0&&
     acc.indexOf(mime.split('/')[0]+'/*')<0)continue;   // accept 不收这个类型就别硬塞
  return ins[i];
 }
 return null;
}
function giveFileInput(inp,file){
 try{
  var dt=new DataTransfer();dt.items.add(file);
  inp.files=dt.files;
  var set=inp.files&&inp.files.length>0;   // 先记下:官网常在 change 里同步把框清空只留
  inp.dispatchEvent(new Event('input',{bubbles:true}));
  inp.dispatchEvent(new Event('change',{bubbles:true}));
  return set;
 }catch(e){return false;}
}
function areaOf(c){return window.__miAreaOf(c);}
// 附件的痕迹:新冒出来的 blob 图(全页比基线)、输入区里的附件/元素。
// 只数个数不看内容。
function blobImgs(scope){return window.__miBlobSrcs(scope||document);}
function attachMarks(c){
 var a=areaOf(c),n=0;
 try{n+=a.querySelectorAll('[data-testid*="attachment" i],[class*="attachment" i],[data-testid*="preview" i]').length;}catch(e){}
 return n;
}
function clickAttach(){
 var btns=document.querySelectorAll('button,[role=button]');
 var labels=['附件','添加附件','上传','上传图片','添加图片','添加文件','图片','Attach','Add attachment',
  'Upload','Upload image','Add file','Add photo','Add image'];
 for(var i=0;i<btns.length;i++){var e=btns[i];
  if(!window.__miVis(e)||e.disabled)continue;
  var lab=window.__miLabel(e);
  var tid=(e.getAttribute('data-testid')||'').toLowerCase();
  if(labels.indexOf(lab)>=0||/attach|upload/.test(tid)){e.click();return lab.slice(0,24)||tid;}
 }
 return '';
}
function dispatchPaste(target,file,text){
 try{
  var dt=new DataTransfer();
  if(file)dt.items.add(file);
  if(text)dt.setData('text/plain',text);
  var ev=new ClipboardEvent('paste',{bubbles:true,cancelable:true,clipboardData:dt});
  target.dispatchEvent(ev);
  return true;
 }catch(e){return false;}
}
async function insertText(c,text){
 // s114原生点框+剪贴板粘贴优先,编辑器真认才算
 try{var r0=c.getBoundingClientRect();
  if(window.IslandBridge&&window.IslandBridge.nativeTap&&r0.width>0){
   var tr=window.IslandBridge.nativeTap((r0.left+r0.width/2)/innerWidth,(r0.top+r0.height/2)/innerHeight);
   log('composer native-tap '+tr);
   if(String(tr).indexOf('ok=1')!==0){log('native-tap ok=0,合成click/focus兜底');try{c.click();}catch(e2){}}
   c.focus();
   var pr=window.IslandBridge.nativePaste(text);
   log('native-paste '+pr);
   if(String(pr).indexOf('ok=1')!==0)log('native-paste ok=0,走合成插入兜底');
   for(var pw=0;pw<6;pw++){
    var got0=window.__miNorm(window.__miComposerText(c));
    if(got0.indexOf(ID)>=0){
     if(got0.length<=window.__miNorm(text).length*1.3){log('native-paste落地 len='+got0.length);return true;}
     log('native-paste已重复 len='+got0.length+',清框合成一份');break;
    }
    await sleep(100);
   }
   log('native-paste未落地,走合成兜底(日志标明)');
  }}catch(e){log('native-paste err '+e);}
 c.focus();
 // v50 s97:程序化填字网页可能不认,发送钮假启用/点了不提交。填前
 // beforeinput、填后 InputEvent(input) 一套派齐并保持聚焦,让网页
 // 自己的状态机真收到这次输入(用户靠键盘换行才发出去就是缺这步)。
 try{c.dispatchEvent(new InputEvent('beforeinput',{bubbles:true,cancelable:true,
  inputType:'insertText',data:text}));}catch(e){}
 if(c.tagName==='TEXTAREA'||c.tagName==='INPUT'){
  var proto=c.tagName==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;
  var desc=Object.getOwnPropertyDescriptor(proto,'value');
  if(desc&&desc.set)desc.set.call(c,text);else c.value=text;
  try{c.setSelectionRange(text.length,text.length);}catch(e){}
  c.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText'}));
  c.dispatchEvent(new Event('change',{bubbles:true}));
 }else{
  try{
   var sel=window.getSelection();
   sel.selectAllChildren(c);
   document.execCommand('delete',false,null);
   document.execCommand('insertText',false,text);
  }catch(e){}
  // s114删textContent假填:塞不进就insert-failed明说
  c.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText'}));
 }
 // 塞没塞进去看尾巴和长度量级,不看"长度大于零"(框里有旧草稿也会大于零)
 var got=window.__miNorm(window.__miComposerText(c));
 return got.indexOf(ID)>=0&&got.length>=window.__miNorm(text).length*0.8;
}
function findSendButton(c){
 var labels=['发送','发送消息','Send','Send message','Send Message'];
 function scan(scope){
  var btns=scope.querySelectorAll('button,[role=button],input[type="submit"]');
  var submit=null;
  for(var i=0;i<btns.length;i++){var e=btns[i];
   if(!window.__miVis(e))continue;
   var lab=window.__miLabel(e)||(e.value||'');
   var tid=(e.getAttribute('data-testid')||'').toLowerCase();
   if(labels.indexOf(lab.trim())>=0||/(^|[-_])send($|[-_])|send-button|sendmessage/.test(tid))
    return {e:e,how:'send-button',label:lab.slice(0,24)||tid};
   if(!submit&&(e.getAttribute('type')||'')==='submit')submit=e;
  }
  return submit?{e:submit,how:'form-submit',label:window.__miLabel(submit).slice(0,24)}:null;
 }
 // 先在输入区里找,通话层和弹窗里的同名钮轮不到;区里没有才放宽到全页,
 // 但全页只认确切标签,不认 submit
 var inArea=scan(areaOf(c));
 if(inArea)return inArea;
 var btns=document.querySelectorAll('button,[role=button]');
 for(var i=0;i<btns.length;i++){var e=btns[i];
  if(!window.__miVis(e))continue;
  var lab=window.__miLabel(e);
  if(labels.indexOf(lab.trim())>=0)return {e:e,how:'send-button-page',label:lab.slice(0,24)};
 }
 return null;
}
(async function(){
 try{
  var composer=window.__miFindComposer();
  var via=composer?'direct':'';
  if(!composer){
   // 第一档:通话界面自己的聊天入口
   var entry=window.__miFindChatEntry();
   if(entry&&entry.disabled){done('wait','chat-entry-disabled',{entry:entry.label});return;}
   if(entry){
    log('chat-entry="'+entry.label+'"');
    try{var er=entry.e.getBoundingClientRect();
     var etr=window.IslandBridge.nativeTap((er.left+er.width/2)/innerWidth,(er.top+er.height/2)/innerHeight);
     log('entry native-tap '+etr);
     if(String(etr).indexOf('ok=1')!==0){log('entry native-tap ok=0,合成click兜底');entry.e.click();}
    }catch(e){log('entry合成click兜底');entry.e.click();}
    composer=await waitFor(function(){return window.__miFindComposer();},3000,150);
    if(composer){via='chat-entry';log('entry-opened in '+(Date.now()-t0)+'ms');}
    else{done('wait','chat-entry-no-composer',{entry:entry.label});return;}
   }
  }
  if(!composer&&TRYPASTE){
   // 第二档:页面自己的粘贴监听。带图带字往 body 派一次,看页面接不接。
   // 接了(框弹出或附件出现)才继续,没反应这条路这轮通话就作废。
   var pf=HASFILE?fileFromBridge():null;
   var blobsBeforeList=blobImgs();
   var blobsBefore=blobsBeforeList.length;
   dispatchPaste(document.body,pf,TEXT);
   log('paste-probe img='+(!!pf));
   composer=await waitFor(function(){return window.__miFindComposer();},1500,150);
   if(composer){via='paste-listener';
    seenBlobs(blobImgs().filter(function(b){return blobsBeforeList.indexOf(b)<0;}));}
   else if(blobImgs().length>blobsBefore){
    // 图被页面收了但框没出来:没有发送钮可点,如实说,不假装送达
    done('wait','paste-took-image-no-composer',{});return;
   }
  }
  if(!composer){done('wait','no-composer',{});return;}
  log('composer='+composer.tagName+(composer.isContentEditable?'/editable':'')+
   ' rect='+window.__miRect(composer)+' testid='+(composer.getAttribute('data-testid')||'-')+' via='+via);
  // 框里已有东西:是自己上次没点成留下的(尾巴对得上)就接着用,
  // 是用户自己的草稿就绝不覆盖,回队列等他发完或清掉
  var draft=window.__miNorm(window.__miComposerText(composer));
  var reuse=draft.length>0&&new RegExp('长按页[^）]{0,48}·\\s*'+ID+'\\s*）').test(draft);
  if(draft.length>0&&!reuse&&/（长按页[^）]{0,48}·\s*s\d+\s*）\s*$/.test(draft)){
   // v50:框里是自家旧条目残留(尾巴认得出、不是这条),清掉自愈,
   // 不再无限 wait 把后面全堵死。用户自己的草稿没有这条尾巴,不碰。
   log('own-draft-residual-cleared len='+draft.length);
   try{composer.focus();var sel0=window.getSelection();sel0.selectAllChildren(composer);
    document.execCommand('delete',false,null);}catch(e){}
   if(composer.tagName==='TEXTAREA'||composer.tagName==='INPUT')composer.value='';
   composer.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'deleteContentBackward'}));
   draft=window.__miNorm(window.__miComposerText(composer));
  }
  if(draft.length>0&&!reuse){done('wait','composer-has-draft',{draftLen:draft.length});return;}
  var imgHow=HASFILE?'':'none',imgReady='';
  if(via!=='paste-listener'){
   // 附件闸门,纯文字也过:输入区躺着残留时发纯文字,残留会跟着这条
   // 一起出去。先认领自己的(清掉,或草稿就是这条时接着用),认不出
   // 的才当用户的——回队列并上屏明说,气泡上有一键清理出口。
   // blob 只看输入区:对话里以前的图也可能是 blob,全页数会永久卡住。
   var inv=window.__miAttachInv(composer,OWN);
   if(inv.total>0)log('attach-inv btns='+inv.btns+' own='+inv.ownCount+
    '('+inv.ownIds.join(',')+') unknown='+inv.unknownCount+
    ' files='+inv.files.length+' blobs='+inv.blobs.length);
   if(inv.unknownCount>0){
    done('wait','composer-has-attachment',{btns:inv.btns,own:inv.ownCount,
     unknown:inv.unknownCount,blobs:inv.blobs.length,files:inv.files.length});return;
   }
   if(inv.ownCount>0){
    var onlyMine=inv.ownIds.length===1&&inv.ownIds[0]===ID;
    if(reuse&&HASFILE&&onlyMine){
     imgHow='own-reused';imgReady='preview';log('own-attachment-reused');
    }else{
     var clicked=window.__miClearAttach(composer);
     log('own-residual-cleared clicks='+clicked+' was='+inv.ownIds.join(','));
     await sleep(500);
     composer=window.__miFindComposer()||composer;
     inv=window.__miAttachInv(composer,OWN);
     if(inv.unknownCount>0){done('wait','composer-has-attachment',
      {btns:inv.btns,unknown:inv.unknownCount});return;}
     if(inv.ownCount>0){
      // 移除钮点不动:只剩这条自己的就接着用,别人的残留还在就上屏
      // 明说卡在哪,不再每 4.5 秒撞同一堵墙还装没事
      if(HASFILE&&inv.ownIds.length===1&&inv.ownIds[0]===ID){
       imgHow='own-reused';imgReady='preview';log('own-residual-kept');
      }else{done('wait','own-attachment-stuck',{btns:inv.btns,own:inv.ownCount,
       ids:inv.ownIds.join(',')});return;}
     }
    }
   }
  }
  if(HASFILE&&via==='paste-listener'){imgHow='paste-listener';
   imgReady=blobImgs().length>0||attachMarks(composer)>0?'preview':'unknown';}
  if(HASFILE&&!imgHow){
   var file=fileFromBridge();
   if(!file){done('failed','img-bridge-empty',{});return;}
   var blobs0=blobImgs(),marks0=attachMarks(composer);
   var btns0=window.__miRemoveBtns(composer).length;
   function previewUp(){
    var b=blobImgs();
    var fresh=b.filter(function(x){return blobs0.indexOf(x)<0;});
    if(fresh.length){seenBlobs(fresh);return 'blob-preview';}
    if(window.__miRemoveBtns(composer).length>btns0)return 'remove-btn';
    var names=[ATTACH.name,ATTACH.orig||''];
    var bodyText='';try{bodyText=document.body.innerText||'';}catch(e){}
    for(var ni=0;ni<names.length;ni++)
     if(names[ni]&&bodyText.indexOf(names[ni])>=0)return 'name-chip';
    var labelled=document.querySelectorAll('[aria-label]');
    for(var li=0;li<labelled.length;li++){
     var lab=labelled[li].getAttribute('aria-label')||'';
     for(var nj=0;nj<names.length;nj++)
      if(names[nj]&&lab.indexOf(names[nj])>=0)return 'name-chip-aria';
    }
    if(attachMarks(composer)>marks0)return 'attachment-el';
    return '';
   }
   function clearInputs(){
    var ins=document.querySelectorAll('input[type="file"]');
    for(var i=0;i<ins.length;i++){try{ins[i].value='';}catch(e){}}
   }
   // 真上传闸门:附件片没在对话框里长出来就不许点发送。旧版
   // file-input-only 继续发,文字到了文件没到,是假上传。依次试
   // 文件框、附件钮后文件框、粘贴、拖放;全没预览如实失败回队列。
   var inp2=fileInput();
   if(inp2&&giveFileInput(inp2,file)){
    imgReady=await waitFor(function(){return previewUp()||null;},6000,200)||'';
    if(imgReady)imgHow='file-input';else{log('preview=none-after-file-input');clearInputs();}
   }
   if(!imgHow){
    var att=clickAttach();
    if(att){log('attach-clicked="'+att+'"');
     var inp3=await waitFor(function(){return fileInput();},1500,150);
     if(inp3&&giveFileInput(inp3,file)){
      imgReady=await waitFor(function(){return previewUp()||null;},6000,200)||'';
      if(imgReady)imgHow='file-input-after-attach';
      else{log('preview=none-after-attach-btn');clearInputs();}
     }}
   }
   if(!imgHow){
    composer.focus();
    dispatchPaste(composer,file,'');
    imgReady=await waitFor(function(){return previewUp()||null;},4000,200)||'';
    if(imgReady)imgHow='paste';else log('preview=none-after-paste');
   }
   if(!imgHow){
    try{
     var dt2=new DataTransfer();dt2.items.add(file);
     ['dragenter','dragover','drop'].forEach(function(t){
      composer.dispatchEvent(new DragEvent(t,{bubbles:true,cancelable:true,dataTransfer:dt2}));
     });
    }catch(e){}
    imgReady=await waitFor(function(){return previewUp()||null;},4000,200)||'';
    if(imgReady)imgHow='drop';else log('preview=none-after-drop');
   }
   if(!imgHow){
    done('failed',HASIMG?'img-not-attached':'file-not-attached',
     {bytes:file.size,mime:ATTACH.mime});return;
   }
   log('img='+imgHow+' ready='+imgReady+' bytes='+file.size);
   composer=window.__miFindComposer()||composer;
   var d2=window.__miNorm(window.__miComposerText(composer));
   if(d2.length>0&&d2.indexOf(ID)<0){done('wait','composer-has-draft',{draftLen:d2.length});return;}
   reuse=d2.length>0;
  }
  if(!reuse){
   if(!(await insertText(composer,TEXT))){done('failed','insert-failed',
    {gotLen:window.__miNorm(window.__miComposerText(composer)).length});return;}
   log('inserted len='+TEXT.length);
  }else{log('reusing-own-draft');composer.focus();
   composer.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText'}));}
  // 文字稳定 300ms 再找发送钮,React 还在消化输入时钮常常是禁用的
  var snap=window.__miNorm(window.__miComposerText(composer));
  await sleep(300);
  if(window.__miNorm(window.__miComposerText(composer))!==snap){
   await sleep(300);
   if(window.__miNorm(window.__miComposerText(composer)).indexOf(ID)<0){
    done('failed','insert-unstable',{});return;}
   log('text-settled-late');
  }
  var send=await waitFor(function(){
   var s=findSendButton(composer);
   return (s&&!s.e.disabled&&s.e.getAttribute('aria-disabled')!=='true')?s:null;
  },HASFILE?20000:2500,150);
  if(!send){
   var anyBtn=findSendButton(composer);
   done('failed',anyBtn?'send-button-disabled':'send-button-not-found',
    anyBtn?{label:anyBtn.label}:{});return;
  }
  // 一条消息一份附件(s3/s5/s7 同一张图挂两遍):点发送前数一遍,
  // 多出来的点官网自己的移除钮摘掉,摘不掉也记日志不假装只有一份
  if(HASFILE){
   for(var dd=0;dd<3;dd++){
    var inv2=window.__miAttachInv(composer,OWN);
    if(inv2.total<=1)break;
    var rbtns=window.__miRemoveBtns(composer);
    if(!rbtns.length){log('dup-attach total='+inv2.total+' no-remove-btn');break;}
    try{rbtns[rbtns.length-1].click();}catch(e){}
    log('dup-attach-removed total='+inv2.total);
    await sleep(350);
    composer=window.__miFindComposer()||composer;
   }
  }
  // 点发送之前先落盘 journal:桥是同步的,它回 ok 之前这一行不会往下走。
  // 基线是此刻对话里全部消息 id,回执只认这之后新长出来的。
  var baseline=window.__miMsgIds();
  var j='';
  try{j=window.IslandBridge.sendJournal(ID,JSON.stringify(baseline))||'';}catch(e){j='err '+e;}
  if(j!=='ok'){done('failed','journal-failed',{detail:String(j).slice(0,80)});return;}
  log('journal baseline='+baseline.length);
  window.__miPending=window.__miPending||{};
  var base={};baseline.forEach(function(x){base[x]=1;});
  window.__miPending[ID]={baseline:base,hasImg:HASIMG,hasAttach:HASFILE,clickedAt:Date.now(),
   attachName:ATTACH?ATTACH.name:'',origName:ATTACH?(ATTACH.orig||''):''};
  if(window.__miPendingArm)window.__miPendingArm();
  composer.focus();
  try{var sr=send.e.getBoundingClientRect();
   var str=window.IslandBridge.nativeTap((sr.left+sr.width/2)/innerWidth,(sr.top+sr.height/2)/innerHeight);
   log('send native-tap '+str);
   if(String(str).indexOf('ok=1')!==0){log('send native-tap ok=0,合成click兜底');send.e.click();}
  }catch(e){log('send合成click兜底');send.e.click();}
  log('clicked '+send.how+' "'+send.label+'"');
  // v50 s97 发送确认硬校验:点了不算发。composer 清空且附件离开
  // 才算提交成功;未清自动补 Enter 一次(与用户手动换行同路径);
  // 仍未清明确失败转卡住明说,绝不无限 wait、绝不重复填入双份。
  function submitCleared(){
   var c2=window.__miFindComposer()||composer;
   if(window.__miNorm(window.__miComposerText(c2)).length>0)return false;
   if(HASFILE){try{if(window.__miAttachInv(c2,OWN).total>0)return false;}catch(e){}}
   return true;
  }
  var cleared=await waitFor(function(){return submitCleared()?true:null;},1600,150);
  var enterUsed=false;
  if(!cleared){
   enterUsed=true;log('submit-not-cleared-after-click,补Enter一次');
   var c3=window.__miFindComposer()||composer;c3.focus();
   var ner='';try{ner=window.IslandBridge.nativeEnter();log('native-enter '+ner);}catch(e){}
   if(String(ner).indexOf('ok=1')!==0){
    log('native-enter ok=0,合成Enter兜底');
    ['keydown','keypress','keyup'].forEach(function(t){
     try{c3.dispatchEvent(new KeyboardEvent(t,{bubbles:true,cancelable:true,
      key:'Enter',code:'Enter',keyCode:13,which:13}));}catch(e){}
    });
   }
   cleared=await waitFor(function(){return submitCleared()?true:null;},2000,150);
  }
  var left=window.__miNorm(window.__miComposerText(
   window.__miFindComposer()||composer)).length;
  log('composer-left='+left+' submitCleared='+!!cleared+' enterUsed='+enterUsed);
  if(!cleared){done('failed','submit-not-cleared',
   {via:via,imgHow:imgHow,composerLeft:left,enterUsed:enterUsed});return;}
  done('clicked',send.how,{via:via,imgHow:imgHow,imgReady:imgReady,
   baseline:baseline.length,composerLeft:left,submitCleared:true,
   enterUsed:enterUsed});
 }catch(e){done('failed','err',{detail:String(e&&e.message||e).slice(0,120)});}
})();
return 'started';
})()
"""
}
