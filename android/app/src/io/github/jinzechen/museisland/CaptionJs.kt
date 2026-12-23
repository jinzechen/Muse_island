package io.github.jinzechen.museisland

/**
 * 岛字幕的页面读取（2026-12-21 11:05 用户截图证实旧版坏了之后重写）。
 *
 * 旧版病灶，日志实证：认角色选择器全落空（msgId=273 asst=0 role=0
 * testid=0 live=13），兜底的 aria-live 捞到的是整个聊天区，slice(0,4000)
 * 截的还是最前面四千字，所以岛上一直翻几小时前的旧汇报；而且每次
 * 扫描都遍历整个聊天区取文字，通话时每 200ms 一遍，CPU 大头也有它。
 *
 * 新规则，宁可不显示也不能翻旧账：
 *  - 只认 [data-message-id] 消息元素，aria-live/段落兜底整条删掉。
 *  - 第一次扫描把已有消息全部标记已读；一次冒出四条以上算批量加载
 *    历史，同样全部已读。只有之后一条条新长出来的消息才进跟踪表。
 *  - 角色三重判断：元素属性关键词、基线学到的结构分组（类名签名+
 *    气泡位置）、气泡几何（左=助手、右=用户）；还认不出就看它是否在
 *    助手出声时长大。始终认不出就不上岛。
 *  - 扫描只查消息个数和跟踪中的几条，不再遍历聊天区。
 * 诊断只记结构、位置、长度和哈希，不记对话内容。
 *
 * 2026-12-21 送达那块只在这里加了一行钩子：扫描入口调
 * `window.__nlAckCheck(els)`（SendJs），让回执认领搭字幕已经在跑的
 * 消息枚举，不另开全页扫描。字幕的角色判定和已读规则没动。
 */
object CaptionJs {
    const val INSTALL = """
try{if(!window.__nlCapScan){
var __capSeen={},__capTrack={},__capGroups={},__capBase=false,__capLoudAt=0,__capLastScan=0,__capFileSent={};
var __capSkip='script,style,noscript,template,svg,button,input,textarea,select,[role=button],[aria-hidden=true],[data-testid=thinking-status],[data-testid=citation-pill],[data-streamdown=code-block-header]';
function __capDiag(s){try{window.IslandBridge.captionDiag(String(s).slice(0,900));}catch(e){}}
function __capRms(){try{if(window.__nlAn){var b=new Float32Array(window.__nlAn.fftSize);window.__nlAn.getFloatTimeDomainData(b);var s=0;for(var i=0;i<b.length;i++)s+=b[i]*b[i];window.__nlRms=Math.sqrt(s/b.length);}}catch(e){}
 if((window.__nlRms||0)>0.002)__capLoudAt=Date.now();return Date.now()-__capLoudAt<3000;}
function __capText(el){var out=[],w=document.createTreeWalker(el,NodeFilter.SHOW_TEXT,null,false),n;
 while((n=w.nextNode())){var p=n.parentElement,skip=false;
  while(p&&p!==el){if(p.matches&&p.matches(__capSkip)){skip=true;break;}p=p.parentElement;}
  if(skip)continue;var t=n.nodeValue;if(!t||!t.trim())continue;
  var blk=n.parentElement&&/^(P|LI|H1|H2|H3|H4|BLOCKQUOTE|PRE|TR)$/.test(n.parentElement.tagName);
  out.push((blk&&out.length?'\n':'')+t);}
 return out.join('').replace(/[ \t]+/g,' ').replace(/\n{2,}/g,'\n').trim();}
function __capHash(s){var h=5381;for(var i=0;i<s.length;i++)h=((h<<5)+h+s.charCodeAt(i))|0;return (h>>>0).toString(16);}
function __capCls(e){try{return String(e.className&&e.className.baseVal!==undefined?e.className.baseVal:e.className||'');}catch(x){return '';}}
function __capSig(el){var p=el.parentElement;
 return el.tagName+'|'+__capCls(el).split(/\s+/).sort().join('.')+'|'+(p?p.tagName+'.'+__capCls(p).split(/\s+/).sort().join('.'):'');}
function __capBubble(el){
 var er=el.getBoundingClientRect(),need=(el.textContent||'').trim().length*0.75,best=er,bw=er.width||1e9;
 try{var ds=el.querySelectorAll('div,p,section,article');
  for(var i=0;i<ds.length;i++){var d=ds[i];
   if((d.textContent||'').trim().length<need)continue;
   var r=d.getBoundingClientRect();
   if(r.width>30&&r.width<bw){bw=r.width;best=r;}}}catch(e){}
 return best;}
function __capGeom(el){var W=window.innerWidth||412,b=__capBubble(el);
 if(!b||b.width<=0)return {role:'',b:b,W:W};
 if(b.left>W*0.26&&b.right>W*0.82)return {role:'user',b:b,W:W};
 if(b.left<W*0.16)return {role:'assistant',b:b,W:W};
 return {role:'',b:b,W:W};}
function __capExplicit(el){var vals=[],e=el;
 for(var d=0;d<3&&e;d++,e=e.parentElement){
  if(e.attributes)for(var i=0;i<e.attributes.length;i++){
   var a=e.attributes[i];if(a.name==='data-message-id')continue;
   vals.push(a.name+'='+a.value);}}
 var s=' '+vals.join(' ').toLowerCase()+' ';
 if(/[-_ =](assistant|bot|agent|muse)([-_ ]|$)/.test(s))return 'assistant';
 if(/[-_ =](user|human|self|me|you)([-_ ]|$)/.test(s))return 'user';
 return '';}
function __capLearn(els){
 var start=Math.max(0,els.length-80),groups={};
 for(var i=start;i<els.length;i++){var el=els[i],sig=__capSig(el),g=__capGeom(el);
  var o=groups[sig]||(groups[sig]={n:0,left:0,width:0,len:0,role:''});
  o.n++;o.left+=g.b?g.b.left:0;o.votes=o.votes||{};if(g.role)o.votes[g.role]=(o.votes[g.role]||0)+1;o.width+=g.b?g.b.width:0;
  o.len+=(el.textContent||'').trim().length;
  var ex=__capExplicit(el);if(ex)o.role=ex;else if(g.role&&!o.role)o.role=g.role;}
 __capGroups=groups;
 var parts=[];
 Object.keys(groups).forEach(function(k){var o=groups[k];
  parts.push('g n='+o.n+' role='+(o.role||'?')+' left='+Math.round(o.left/o.n)+
   ' votes='+JSON.stringify(o.votes||{})+' w='+Math.round(o.width/o.n)+' len='+Math.round(o.len/o.n)+' sig='+k.slice(0,180));});
 __capDiag('baseline msgs='+els.length+' W='+(window.innerWidth||0)+' groups='+parts.length);
 parts.slice(0,8).forEach(__capDiag);}
function __capClassify(el){
 var ex=__capExplicit(el);if(ex)return {role:ex,why:'attr'};
 // 2026-12-21真机:全部消息同一个类名签名(groups=1),结构分组分不出人,
 // 几何必须排前面;分组只在几乎全票一致时才兜底。
 var geo=__capGeom(el);
 if(geo.role)return {role:geo.role,why:'geom'};
 var g=__capGroups[__capSig(el)];
 if(g&&g.votes){var a=g.votes.assistant||0,u=g.votes.user||0;
  if(a+u>=8&&a/(a+u)>0.92)return {role:'assistant',why:'group-unanimous'};
  if(a+u>=8&&u/(a+u)>0.92)return {role:'user',why:'group-unanimous'};}
 return {role:'',why:'unknown'};}

// s232:渲染型文档卡正文已在消息DOM里(H1/H2/P/LI),Turndown式转Markdown上报,
// 地址不存在时正文就是文件本体;缓存按消息id+容器字长,扫描不重算。
var __capDocCache={};
function __capDocText(el,kind){
 if(!/^(md|txt|json|csv|log|xml|html|kt|java|py|js|ts|sh|yml|yaml|toml|ini|)$/.test(kind||''))return '';
 var best=null,bestLen=1e18;
 var nodes=el.querySelectorAll('div,section,article');
 for(var i=0;i<nodes.length;i++){var n=nodes[i];
  var hasH1=n.querySelector('h1'),hasH2=n.querySelector('h2'),hasP=n.querySelector('p,li,pre');
  if(!(hasH1||(hasH2&&hasP)))continue;
  var len=(n.textContent||'').trim().length;
  if(len<40||len>300000)continue;
  if(len<bestLen){bestLen=len;best=n;}}
 if(!best)return '';
 var mid=el.getAttribute('data-message-id')||'';
 var ck=mid+'|'+bestLen+'|'+__capHash((best.textContent||'').slice(0,200));
 if(__capDocCache[ck])return __capDocCache[ck];
 function inline(n){var s='';
  for(var i=0;i<n.childNodes.length;i++){var c=n.childNodes[i];
   if(c.nodeType===3){s+=c.nodeValue;continue;}
   if(c.nodeType!==1)continue;var t=c.tagName;
   if(/^(SCRIPT|STYLE|BUTTON|SVG|NOSCRIPT)$/.test(t))continue;
   if(t==='BR'){s+='\n';continue;}
   if(t==='STRONG'||t==='B'){s+='**'+inline(c)+'**';continue;}
   if(t==='EM'||t==='I'){s+='*'+inline(c)+'*';continue;}
   if(t==='CODE'){s+='`'+(c.textContent||'')+'`';continue;}
   if(t==='A'){var tx=inline(c).trim();var hf=c.href||'';
    s+=hf&&tx&&hf.indexOf('javascript:')!==0?'['+tx+']('+hf+')':tx;continue;}
   if(t==='IMG'){s+=(c.getAttribute('alt')||'');continue;}
   s+=inline(c);}
  return s;}
 var out=[];
 function walk(n){for(var i=0;i<n.children.length;i++){var c=n.children[i],t=c.tagName;
  if(/^(SCRIPT|STYLE|BUTTON|SVG|NOSCRIPT|INPUT|TEXTAREA|SELECT)$/.test(t))continue;
  if(/^H[1-6]$/.test(t)){out.push('#'.repeat(+t[1])+' '+inline(c).trim());continue;}
  if(t==='P'){var p=inline(c).trim();if(p)out.push(p);continue;}
  if(t==='PRE'){out.push('```\n'+(c.textContent||'').replace(/\n+$/,'')+'\n```');continue;}
  if(t==='BLOCKQUOTE'){out.push('> '+inline(c).trim().replace(/\n/g,'\n> '));continue;}
  if(t==='HR'){out.push('---');continue;}
  if(t==='LI'){var cl=c.cloneNode(true);
   var subs=cl.querySelectorAll('ul,ol');for(var j=0;j<subs.length;j++)subs[j].remove();
   var lt=inline(cl).trim();if(lt)out.push('- '+lt);
   var real=c.querySelectorAll(':scope > ul,:scope > ol');
   for(var k=0;k<real.length;k++)walk(real[k]);continue;}
  if(t==='TR'){var cells=[];for(var m=0;m<c.children.length;m++)
    cells.push(inline(c.children[m]).trim().replace(/\|/g,'/'));
   if(cells.join('').trim())out.push('| '+cells.join(' | ')+' |');continue;}
  walk(c);}}
 walk(best);
 var txt=out.join('\n\n').replace(/\n{3,}/g,'\n\n').trim().slice(0,262144);
 if(txt.length<40)txt='';
 __capDocCache[ck]=txt;
 var keys=Object.keys(__capDocCache);
 if(keys.length>8)keys.slice(0,keys.length-8).forEach(function(k){delete __capDocCache[k];});
 return txt;}

function __capFiles(el){var out=[],seen={};try{
 // s225:渲染预览型附件卡是button/div卡面(图标+真名+类型字),不在旧候选里,
 // 日志实证上报0个。候选扩到卡面元素,非锚点必须有卡面信号才算文件。
 var as=el.querySelectorAll('a[href],[download],img[src],video[src],audio[src],source[src],button,[role=button],[data-file-id],[data-attachment-id]');
 for(var i=0;i<as.length;i++){var a=as[i];
  var href=a.href||a.currentSrc||a.src||'';
  if(!href&&a.getAttribute){var attrs=['data-url','data-href','data-download-url','data-src','data-file-url','data-download'];
   for(var ai2=0;ai2<attrs.length&&!href;ai2++){var av=a.getAttribute(attrs[ai2]);
    if(av&&/^(https?:|blob:|data:|\/)/.test(av))href=av;}}
  if(!href&&a.querySelector){var sub=a.querySelector('a[href]');if(sub)href=sub.href||'';}
  if(!href&&a.closest){var anc=a.closest('a[href]');if(anc)href=anc.href||'';}
  if(!href&&a.attributes){for(var aj=0;aj<a.attributes.length&&!href;aj++){
   var vv=a.attributes[aj].value||'';
   if(/^(https?:\/\/|\/)[^\s"']*(download|attachment|files?\/|\.(md|markdown|pdf|docx?|xlsx?|pptx?|txt|csv|json|zip|mp4|mov|mp3|wav|apk)(\?|$))/i.test(vv))href=vv;}}
  var cardSignal=false;
  if(!/^(A|IMG|VIDEO|AUDIO|SOURCE)$/.test(a.tagName)){
   var ct0=(a.innerText||a.textContent||'').trim();
   var icon0=a.querySelector?a.querySelector('img[src]'):null;
   var iconSig=icon0&&/(markdown|md|pdf|docx?|xlsx?|pptx?|zip|mp4|mp3|txt|csv|json|apk)[._-]/i.test(icon0.getAttribute('src')||'');
   cardSignal=ct0.length>0&&ct0.length<=300&&
    (iconSig||/\b(MD|MARKDOWN|PDF|DOCX?|XLSX?|PPTX?|TXT|CSV|JSON|ZIP|MP4|MOV|MP3|WAV|APK)\b/i.test(ct0));
   if(!cardSignal)continue;
   if(!href)href='card://'+__capHash((el.getAttribute('data-message-id')||'')+'|'+ct0.slice(0,80));}
  if(!href||seen[href])continue;
  var dl=a.getAttribute?a.getAttribute('download'):null,path='';
  try{path=new URL(href,location.href).pathname;}catch(e){path=href;}
  var ext=(path.match(/\.([a-z0-9]{1,8})$/i)||[])[1]||'';
  // s182 全部类型:有扩展名/download/blob/data/附件路径/媒体标签都算文件
  var media=/^(IMG|VIDEO|AUDIO|SOURCE)$/.test(a.tagName);
  if(!(cardSignal||dl!==null||media||ext||/\/(download|downloads|attachment|attachments|files?)\//i.test(path)||href.indexOf('blob:')===0||href.indexOf('data:')===0))continue;
  if(/^(javascript:|#)/.test(href))continue;
  // s211:类型图标img(markdown.0-hash.png等小图)不是文件本体,不上报
  var base0='';try{base0=decodeURIComponent(path.split('/').pop()||'');}catch(e){base0=path.split('/').pop()||'';}
  if(a.tagName==='IMG'){var r0=a.getBoundingClientRect();
   var iconName=/^(markdown|md|pdf|docx?|xlsx?|pptx?|zip|mp4|mp3|txt|csv|json|apk)[._-]/i.test(base0);
   if(iconName||((r0.width>0&&r0.width<=72&&r0.height<=72)&&a.closest&&a.closest('a,button,[role=button]')))continue;}
  seen[href]=1;var name=(dl||'').trim();
  // s199真名深搜:属性名>祖先文本里的文件名(含中文)>URL尾段;哈希假名不用
  function __fn(t){t=(t||'').trim().replace(/\s+/g,' ');
   var m=t.match(/[^\s/\\:*?"<>|]{1,100}\.(md|markdown|pdf|docx?|xlsx?|pptx?|txt|csv|json|zip|mp4|mov|mp3|wav|png|jpe?g|gif|webp|apk)\b/i);
   return m?m[0]:'';}
  // s220:哈希判定认带横杠/下划线的UUID形态,不然哈希名被当真名全程放行
  function __hashy(n){var s=(n||'').replace(/\.[a-z0-9]+$/i,'').replace(/[-_]/g,'');
   return /^[a-f0-9]{16,}$/i.test(s);}
  function __txt(node){try{return node.innerText||node.textContent||'';}catch(e){return node.textContent||'';}}
  // 卡面文本:逐层祖先innerText(保留分行),上限600防串到整条消息
  function __cardText(){var node=a,best='';
   for(var d=0;d<8&&node;d++,node=node.parentElement){
    var t=__txt(node);if(t.length>600)continue;
    // 最小的含类型字/文件名的祖先就是卡本身,别串到整条消息正文
    if(t.length<=300&&(__fn(t)||/\b(MD|MARKDOWN|PDF|DOCX?|XLSX?|PPTX?|TXT|CSV|JSON|ZIP|MP4|MOV|MP3|WAV|APK)\b/i.test(t)))return t;
    if(t.length<=300&&t.trim().length>best.trim().length)best=t;}
   return best;}
  var cardText=__cardText();
  // 类型字:卡面文字>卡内图标img名(markdown.0-hash.png)>URL扩展名
  function __kind(){var m=cardText.match(/\b(MD|MARKDOWN)\b/i)||
    cardText.match(/\b(PDF|DOCX?|XLSX?|PPTX?|TXT|CSV|JSON|ZIP|MP4|MOV|MP3|WAV|APK)\b/i);
   if(m)return m[1].toLowerCase()==='markdown'?'md':m[1].toLowerCase();
   var node=a;
   for(var d=0;d<8&&node;d++,node=node.parentElement){
    if((node.textContent||'').length>600)continue;
    var ims=node.querySelectorAll?node.querySelectorAll('img[src]'):[];
    for(var ii=0;ii<ims.length;ii++){var s2=(ims[ii].getAttribute('src')||'')+' '+(ims[ii].getAttribute('alt')||'');
     var im2=s2.match(/(markdown|md|pdf|docx?|xlsx?|pptx?|zip|mp4|mp3|txt|csv|json|apk)[._-]/i);
     if(im2)return im2[1].toLowerCase()==='markdown'?'md':im2[1].toLowerCase();}}
   return ext?ext.toLowerCase():'';}
  var kind=__kind();
  if(!name||__hashy(name)){var cand=[a.getAttribute&&a.getAttribute('aria-label'),
    a.getAttribute&&a.getAttribute('title'),a.getAttribute&&a.getAttribute('data-filename'),
    a.getAttribute&&a.getAttribute('alt')];
   try{var q=new URL(href,location.href).searchParams;
    cand.push(q.get('filename'),q.get('name'),q.get('download'));}catch(e){}
   for(var ci=0;ci<cand.length&&!__fn(name);ci++){var f0=__fn(cand[ci]);if(f0&&!__hashy(f0))name=f0;}}
  if(!__fn(name)||__hashy(name)){var node=a;
   for(var d2=0;d2<8&&node;d2++,node=node.parentElement){
    var at=[node.getAttribute&&node.getAttribute('aria-label'),
     node.getAttribute&&node.getAttribute('title'),
     node.getAttribute&&node.getAttribute('data-filename')];
    var got='';
    for(var ai=0;ai<at.length&&!got;ai++){var fa=__fn(at[ai]);if(fa&&!__hashy(fa))got=fa;}
    if(!got&&(node.textContent||'').length<=600){
     var f1=__fn(__txt(node));if(f1&&!__hashy(f1))got=f1;}
    if(got){name=got;break;}}}
  if(!name||__hashy(name)){try{name=decodeURIComponent(path.split('/').pop()||'');}catch(e){name=path.split('/').pop()||'';}}
  if(!name)name='download';
  // s220:哈希名/无扩展名都合成真名——卡面名行(滤掉哈希/类型字/大小/动作词)+kind
  var __generic=/^(download|file|文件|untitled|document)$/i.test(name.replace(/\.[a-z0-9]+$/i,''));
  if(__generic||__hashy(name)||name==='文件'||!/\.[a-z0-9]{1,8}$/i.test(name)||
     /^(markdown|md|pdf|docx?|xlsx?|pptx?|zip)[._-]/i.test(name)){
   var lines=cardText.split(/\n/).map(function(x){return x.trim();})
     .filter(function(x){return x.length>=2&&x.length<=80&&!__hashy(x)&&
      !/^(MD|MARKDOWN|PDF|DOCX?|XLSX?|PPTX?|TXT|CSV|JSON|ZIP|MP4|MOV|MP3|WAV|APK|PNG|JPG|下载|预览|打开|点按预览)$/i.test(x)&&
      !/^\d+(\.\d+)?\s*(B|KB|MB|GB)$/i.test(x);});
   if(lines.length&&(__generic||__hashy(name)||name==='文件'||
      /^(markdown|md|pdf|docx?|xlsx?|pptx?|zip)[._-]/i.test(name)))
    name=lines[0].replace(/\.(md|markdown|pdf|docx?|xlsx?|pptx?|txt|csv|json|zip|mp4|mov|mp3|wav|apk)$/i,'');
   // s232:名行与类型字粘连(真名MD)时剥掉尾巴类型字
   if(kind&&name.length>kind.length&&new RegExp(kind+'$','i').test(name))
    name=name.slice(0,name.length-kind.length).trim();
   if(kind&&!/\.[a-z0-9]{1,8}$/i.test(name))name=name+'.'+kind;
   if(__hashy(name))name=kind?('文件.'+kind):'文件';}
  var size='';var sm=cardText.match(/(\d+(?:\.\d+)?\s*(?:B|KB|MB|GB))/i);
  if(sm)size=sm[1].replace(/\s+/g,'');
  var thumb='';try{var im=a.tagName==='IMG'?a:(a.querySelector?a.querySelector('img[src]'):null);
   if(im){var ir=im.getBoundingClientRect();
    if(ir.width>72||ir.height>72)thumb=im.currentSrc||im.src||'';}
   if(!thumb&&a.tagName==='VIDEO')thumb=a.poster||'';}catch(e){}
  var stem=name.toLowerCase().replace(/\.[a-z0-9]+$/,'').replace(/^(markdown|md|pdf|docx?|xlsx?|pptx?|zip)[._-]/,'');
  var dup=false;for(var oi=0;oi<out.length;oi++){
   var os=out[oi].name.toLowerCase().replace(/\.[a-z0-9]+$/,'').replace(/^(markdown|md|pdf|docx?|xlsx?|pptx?|zip)[._-]/,'');
   if(os===stem||out[oi].url===href){dup=true;break;}}
  if(dup)continue;
  var dk=href+'|'+name+'|'+kind;
  if(!window.__capFileDiag)window.__capFileDiag={};
  if(!window.__capFileDiag[dk]){window.__capFileDiag[dk]=1;
   __capDiag('file kind='+(kind||'-')+' nameClass='+(__hashy(name)?'hash':'real')+
    ' nameLen='+name.length+' size='+(size?'yes':'no'));}
  var docText='';try{docText=__capDocText(el,kind);}catch(e){}
  out.push({name:name.slice(0,120),url:href,size:size,thumb:thumb,kind:kind,text:docText,msg:el.getAttribute('data-message-id')||'',role:(function(){try{return __capClassify(el).role||'';}catch(e){return '';}})()});if(out.length>=12)break;}}catch(e){}return out;}
window.__nlCapScan=function(){try{
 if(!window.IslandBridge||!document.body)return;
 var now=Date.now();if(now-__capLastScan<350)return;__capLastScan=now;
 var speaking=__capRms();
 var els=document.querySelectorAll('[data-message-id]');
 // 送达回执的钩子(2026-12-21):挂在扫描入口,基线/批量加载/增量三条路
 // 全经过它,回执不会被"批量标已读"或角色过滤吞掉。待确认表空的时候
 // 它第一行就返回,字幕判定一个字没动。认领逻辑在 SendJs.ACK_INSTALL。
 try{if(window.__nlAckCheck)window.__nlAckCheck(els);}catch(e){}
 if(!els.length)return;
 // s225:基线只管字幕翻旧账,文件清单基线/批量也要报,不然重载后永久没卡
 function __reportRecent(){for(var ri=Math.max(0,els.length-3);ri<els.length;ri++){
  var rel=els[ri],rid=rel.getAttribute('data-message-id');if(!rid)continue;
  var rff=__capFiles(rel),rfj=JSON.stringify(rff);
  if(rff.length&&__capFileSent[rid]!==rfj){__capFileSent[rid]=rfj;
   try{window.IslandBridge.captionFiles('m:'+rid,rfj);}catch(e){}}}}
 if(!__capBase){for(var i=0;i<els.length;i++)__capSeen[els[i].getAttribute('data-message-id')]=1;
  __capBase=true;__capLearn(els);__reportRecent();return;}
 var fresh=[];
 for(var i=0;i<els.length;i++){var id=els[i].getAttribute('data-message-id');
  if(id&&!__capSeen[id])fresh.push(els[i]);}
 if(fresh.length>4){for(var i=0;i<fresh.length;i++)__capSeen[fresh[i].getAttribute('data-message-id')]=1;
  __capDiag('bulk-load n='+fresh.length+' marked-read');__capLearn(els);__reportRecent();return;}
 for(var i=0;i<fresh.length;i++){var el=fresh[i],id=el.getAttribute('data-message-id');
  __capSeen[id]=1;__capTrack[id]={role:'',why:'',lastLen:0,sent:'',born:now};
  var c=__capClassify(el),geo=__capGeom(el);
  __capTrack[id].role=c.role;__capTrack[id].why=c.why;
  __capDiag('new id='+__capHash(id)+' role='+(c.role||'?')+' why='+c.why+
   ' bubble='+(geo.b?Math.round(geo.b.left)+','+Math.round(geo.b.width):'0')+'/'+geo.W+
   ' len='+(el.textContent||'').trim().length+' sig='+__capSig(el).slice(0,180));}
 var keys=Object.keys(__capTrack);
 if(keys.length>10)keys.slice(0,keys.length-10).forEach(function(k){delete __capTrack[k];});
 for(var i=Math.max(0,els.length-8);i<els.length;i++){var el=els[i],id=el.getAttribute('data-message-id');
  // s182 文件实时同步:最近3条不论角色/是否跟踪,文件清单变了就报
  if(i>=els.length-3){var ff=__capFiles(el),fj0=JSON.stringify(ff);
   if(ff.length&&__capFileSent[id]!==fj0){__capFileSent[id]=fj0;
    try{window.IslandBridge.captionFiles('m:'+id,fj0);}catch(e){}}}
  var tr=__capTrack[id];if(!tr)continue;
  var text=__capText(el),files=__capFiles(el);if(!text&&!files.length)continue;
  if(!tr.role){var c=__capClassify(el);tr.role=c.role;tr.why=c.why;
   if(!tr.role&&tr.lastLen>0&&text.length>tr.lastLen+8&&speaking){tr.role='assistant';tr.why='grew-while-speaking';
    __capDiag('classify-late id='+__capHash(id)+' assistant grew-while-speaking');}}
  tr.lastLen=text.length;
  var fj=JSON.stringify(files);
  if(fj!==tr.sentFiles){tr.sentFiles=fj;__capFileSent[id]=fj;
   try{window.IslandBridge.captionFiles('m:'+id,fj);}catch(e){}}
  if(tr.role!=='assistant')continue;
  if(!text||text===tr.sent)continue;tr.sent=text;
  try{window.IslandBridge.caption('m:'+id,text.slice(0,4000),'message-'+tr.why,!!speaking);}catch(e){}}
}catch(e){}};
// s225:定时补扫,附件晚渲染/MutationObserver漏报时文件卡也能补上
try{if(!window.__nlCapTimer)window.__nlCapTimer=setInterval(function(){
 try{if(window.__nlCapScan)window.__nlCapScan();}catch(e){}},2500);}catch(e){}
}}catch(e){}
"""
}
