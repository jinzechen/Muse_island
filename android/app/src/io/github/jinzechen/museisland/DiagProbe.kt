package io.github.jinzechen.museisland

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONTokener

/**
 * 页面诊断探针（ ，见 卡顿与通话连接/底稿-实机诊断 和
 * 送达与日志/4-工程实施报告 第一段）。
 *
 * 上次事发，页面有 15 秒读不到任何健康指标，日志滚掉之后谁也说不清那 15 秒
 * 页面长什么样：拨号后切到了没胶囊的界面、重载空白期、选择器没匹配上、
 * 还是页面真卡住了。探针就是给这一刻拍照的——只拍形态，不拍内容：
 * 胶囊在不在、DOM 关键节点、可见性、按钮表、输入框被谁藏着、WebRTC 信号。
 * 病因属于藏、没渲染还是漏认，看探针原文定，不拿猜测当结论。
 *
 * 隐私边界写死在脚本里：
 *  - 不读消息正文、不读输入框里的字、不读字幕，只记长度和计数；
 *  - 按钮只记 aria-label/testid（界面自己的词），按钮文字只在像界面控件词
 *    或很短时才记且截断 24 字，长文字（比如对话标题）只记长度；
 *  - 密码框只记存在，网址只记 host+path 不记查询串；
 *  - 落盘前 RunLog 还会再脱敏一道。
 *
 * 触发点（WebCapsule 管）：页面空着跨过 3/8/15 秒各一次、拨号超时或失败、
 * 发送失败、inCall 变化、日志页手动按钮。探针本身限频，同一原因 5 秒内
 * 不重复跑——它要扫一遍 DOM，通话稳态不许拿它添卡。
 *
 * JS 抽出来过 node --check，改脚本记得重验。
 */
object DiagProbe {
    private val main = Handler(Looper.getMainLooper())
    private val lastAt = HashMap<String, Long>()

    /** 跑一次探针，结果逐行进运行日志（类别「网页」，行首带探针原因）。 */
    fun run(wv: WebView?, why: String, force: Boolean = false) {
        if (wv == null) {
            RunLog.w("网页", "探针没跑成（" + why + "）：WebView 还没起来")
            return
        }
        val now = System.currentTimeMillis()
        synchronized(lastAt) {
            val prev = lastAt[why] ?: 0L
            if (!force && now - prev < 5000) return
            lastAt[why] = now
            if (lastAt.size > 40) lastAt.keys.filter { now - (lastAt[it] ?: 0L) > 60000 }
                .forEach { lastAt.remove(it) }
        }
        val t0 = now
        val answered = java.util.concurrent.atomic.AtomicBoolean(false)
        main.post {
            try {
                wv.evaluateJavascript(DIAG_JS) { value ->
                    answered.set(true)
                    val cost = System.currentTimeMillis() - t0
                    try {
                        if (value == null || value == "null") {
                            RunLog.w("网页", "探针（" + why + "）页面没回话，evaluateJavascript 回了空 | 耗时=" + cost + "ms")
                            return@evaluateJavascript
                        }
                        val json = JSONTokener(value).nextValue().toString()
                        val arr = JSONArray(json)
                        RunLog.i("网页", "探针（" + why + "）拍到了 " + arr.length() +
                            " 行页面形态 | 耗时=" + cost + "ms")
                        for (i in 0 until arr.length())
                            RunLog.i("网页", "探针·" + arr.optString(i, ""))
                    } catch (e: Exception) {
                        RunLog.w("网页", "探针（" + why + "）结果解析失败：" +
                            (e.message ?: e.javaClass.simpleName))
                    }
                }
            } catch (e: Exception) {
                RunLog.w("网页", "探针（" + why + "）注入失败：" + (e.message ?: e.javaClass.simpleName))
            }
        }
        // 页面主线程真卡死时 evaluateJavascript 永远不回调——「8 秒没回话」
        // 本身就是证据（跟「页面空但活着」是两种病），必须记下来。
        main.postDelayed({
            if (!answered.get())
                RunLog.w("网页", "探针（" + why + "）8 秒没等到页面回话，页面主线程可能卡死了")
        }, 8000)
    }

    const val DIAG_JS = """
(function(){
var L=[];
function p(s){L.push(String(s).slice(0,560));}
try{
var W=innerWidth,H=innerHeight;
function rect(e){try{var r=e.getBoundingClientRect();
 return Math.round(r.left)+','+Math.round(r.top)+' '+Math.round(r.width)+'x'+Math.round(r.height);}catch(x){return '?';}}
function vis(e){try{var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}catch(x){return false;}}
function cs(e){try{var c=getComputedStyle(e);
 return c.display+'/'+c.visibility+'/op'+c.opacity+(c.pointerEvents==='none'?'/noptr':'');}catch(x){return '?';}}
var CHROME=/通话|电话|挂断|发送|附件|聊天|消息|输入|静音|麦克|暂停|继续|取消|关闭|返回|登录|刷新|重试|添加|上传|图片|文件|语音|文字|键盘|表情|更多|设置|新对话|call|voice|send|chat|message|mic|mute|hang|end|attach|upload|photo|image|file|keyboard|close|cancel|back|login|sign|retry|reload|plus|add|more|settings|hold|resume|type/i;
function lab(e){
 var a=((e.getAttribute('aria-label')||'')+' '+(e.title||'')).trim().replace(/\s+/g,' ');
 var t=((e.innerText||'').trim().replace(/\s+/g,' '));
 var out=a?('aria="'+a.slice(0,24)+'"'):'aria=-';
 if(!t)out+=' text=-';
 else if(CHROME.test(t.slice(0,40))||t.length<=8)out+=' text="'+t.slice(0,24)+'"';
 else out+=' textLen='+t.length;
 var tid=e.getAttribute('data-testid')||e.getAttribute('data-test-id')||'';
 if(tid)out+=' testid='+tid.slice(0,40);
 if(e.id)out+=' id='+String(e.id).slice(0,40);
 return out;
}
function chain(e){
 var parts=[],cur=e,n=0;
 while(cur&&cur.nodeType===1&&n<7){
  var cls='';
  try{if(cur.classList&&cur.classList.length)
   cls='.'+Array.prototype.slice.call(cur.classList,0,3).join('.').slice(0,60);}catch(x){}
  var extra='';
  try{if(cur.inert)extra+='/inert';if(cur.hidden)extra+='/hiddenAttr';
   if(cur.getAttribute&&cur.getAttribute('aria-hidden')==='true')extra+='/ariaHidden';}catch(x){}
  parts.push(cur.tagName+cls+'['+rect(cur)+' '+cs(cur)+extra+']');
  cur=cur.parentElement;n++;
 }
 return parts.join(' < ');
}
p('页 url='+location.host+location.pathname+' ready='+document.readyState+
 ' vis='+document.visibilityState+' focus='+document.hasFocus()+
 ' win='+W+'x'+H+' dpr='+(devicePixelRatio||1)+
 ' bodyKids='+(document.body?document.body.children.length:-1)+
 ' textLen='+(document.body?(document.body.textContent||'').length:-1)+
 ' els='+document.querySelectorAll('*').length);
try{var nv=performance.getEntriesByType('navigation')[0];
 if(nv)p('导航 type='+nv.type+' respEnd='+Math.round(nv.responseEnd)+
  ' domReady='+Math.round(nv.domContentLoadedEventEnd)+' loadEnd='+Math.round(nv.loadEventEnd)+
  ' transfer='+(nv.transferSize||0)+' ageMs='+Math.round(performance.now()));}catch(x){}
var names=[];
try{document.querySelectorAll('div,span,p,h1,h2,a,button').forEach(function(e){
 var t=(e.textContent||'').trim();
 if((t==='Muse'||t===(window.__miAssistantName||'Muse'))&&names.length<6)
  names.push(e.tagName+'['+rect(e)+' '+cs(e)+' vis='+vis(e)+']');});}catch(x){}
p('胶囊 名字节点='+names.length+(names.length?' '+names.join(' '):'（一个都没有，页面要么没渲染要么换了结构）')+
 ' 缓存='+(window.__miEls?('name连着='+!!(window.__miEls.name&&window.__miEls.name.isConnected)+
   ' status连着='+!!(window.__miEls.st&&window.__miEls.st.isConnected)):'无')+
 ' 状态长='+(window.__miEls&&window.__miEls.st?(window.__miEls.st.textContent||'').trim().length:-1));
try{p('通话信号 inCallFlag='+window.__miInCall+' route='+(window.__miRoute||'-')+
 ' pc='+(window.__miPc?(window.__miPc.connectionState+'/'+window.__miPc.iceConnectionState+
   '/sig='+window.__miPc.signalingState):'没建过')+
 ' ctx='+(window.__miCtx?window.__miCtx.state:'-')+
 ' 麦轨='+((window.__miMicTracks||[]).map(function(t){
   return t.readyState+(t.enabled?'':'/off')+(t.muted?'/muted':'');}).join(',')||'-')+
 ' 远端轨='+(window.__miRemoteTrack?(window.__miRemoteTrack.readyState+
   (window.__miRemoteTrack.muted?'/muted':'')):'-')+
 ' 音频帧='+(window.__miFrames||0)+
 ' 下行链='+(window.__miLiveInfo||'-')+
 ' 暂停旗='+(window.__miHoldDown||0)+
 ' 增益='+(window.__miDownGain?window.__miDownGain.gain.value:'-')+
 ' 麦表='+(window.__miMicAn?String(window.__miMicAnTrackId||'').slice(0,8):'无'));}catch(x){p('通话信号 读失败 '+x);}
var btns=document.querySelectorAll('button,a,[role=button]');
var vb=[];
btns.forEach(function(e){if(vis(e))vb.push(e);});
p('按钮 总数='+btns.length+' 可见='+vb.length);
vb.slice(0,24).forEach(function(e,i){
 p('钮'+i+' '+e.tagName+' ['+rect(e)+'] '+lab(e)+
  (e.disabled?' disabled':'')+(e.getAttribute('aria-disabled')==='true'?' ariaDisabled':''));});
if(vb.length>24)p('钮 …还有 '+(vb.length-24)+' 个可见按钮没列');
var hang=0,callB=0;
btns.forEach(function(e){
 var s=((e.getAttribute('aria-label')||'')+' '+(e.title||'')+' '+(e.innerText||''));
 if(/挂断|结束通话|end call|hang up/i.test(s))hang++;
 if(/通话|电话|call|voice/i.test(s))callB++;});
p('关键钮 挂断样='+hang+' 通话样='+callB+'（含不可见）');
var sels=['textarea','[contenteditable]','[role="textbox"]','input'];
var seen=[];
sels.forEach(function(s){
 var list=document.querySelectorAll(s);
 p('输入 '+s+' 共'+list.length);
 list.forEach(function(e){
  if(seen.indexOf(e)>=0)return;seen.push(e);
  if(seen.length>10)return;
  var type=(e.getAttribute('type')||'').toLowerCase();
  if(type==='password'){p('框 INPUT type=password 存在['+rect(e)+']（密码框只记存在）');return;}
  if(type==='file'){p('框 INPUT type=file ['+rect(e)+' '+cs(e)+'] accept='+
   (e.getAttribute('accept')||'-').slice(0,40));return;}
  var ph=e.getAttribute('placeholder')||'';
  p('框 '+e.tagName+(type?' type='+type:'')+
   ' editable='+(e.getAttribute('contenteditable')===null?'-':'"'+e.getAttribute('contenteditable')+'"')+
   '/isCE='+!!e.isContentEditable+
   ' ['+rect(e)+' '+cs(e)+']'+(e.disabled?' disabled':'')+(e.readOnly?' readOnly':'')+
   ' '+lab(e)+(ph?' 占位="'+ph.slice(0,24)+'"':'')+
   ' 已有字长='+((e.value!==undefined&&e.tagName!=='DIV'?e.value:(e.innerText||''))||'').length);
  if(!vis(e)||e.getBoundingClientRect().width<=40)
   p('框被藏 祖先链 '+chain(e));
 });});
if(!seen.length)p('框 一个输入元素都没有（没渲染，不是被藏）');
try{
 var dlg=document.querySelectorAll('[role=dialog],[aria-modal="true"],dialog');
 var fx=0,fxBig=[];
 document.querySelectorAll('div').forEach(function(e){
  try{var c=getComputedStyle(e);
   if(c.position==='fixed'&&vis(e)){fx++;
    var r=e.getBoundingClientRect();
    if(r.width>W*0.7&&r.height>H*0.4&&fxBig.length<5)
     fxBig.push('['+rect(e)+' z='+c.zIndex+' '+cs(e)+' 子钮='+
      e.querySelectorAll('button,[role=button]').length+
      ' 子框='+e.querySelectorAll('textarea,[contenteditable],input').length+']');}}catch(x){}});
 p('层 对话框='+dlg.length+' fixed可见='+fx+(fxBig.length?' 大覆盖层 '+fxBig.join(' '):''));
}catch(x){}
try{
 var msgs=document.querySelectorAll('[data-message-id]');
 var last=msgs.length?msgs[msgs.length-1]:null;
 var sub='-';
 if(last){var cnt={};
  last.querySelectorAll('*').forEach(function(e){cnt[e.tagName]=(cnt[e.tagName]||0)+1;});
  sub=Object.keys(cnt).slice(0,14).map(function(k){return k+cnt[k];}).join(' ');
  var ims=last.querySelectorAll('img');
  sub+=' 图='+ims.length+Array.prototype.slice.call(ims,0,3).map(function(m){
   return '(nat'+m.naturalWidth+'x'+m.naturalHeight+' '+
    (/^blob:/.test(m.src||'')?'blob':/^data:/.test(m.src||'')?'data':'https')+')';}).join('');
  var sib=last.nextElementSibling;
  sub+=' 兄弟='+(sib?(sib.tagName+'图'+sib.querySelectorAll('img').length):'-')+
   ' 父图='+(last.parentElement?last.parentElement.querySelectorAll('img').length:-1);}
 p('消息 条数='+msgs.length+' 末条子结构 '+sub+'（只数标签，不读字）');
}catch(x){}
try{
 var vids=document.querySelectorAll('video'),auds=document.querySelectorAll('audio');
 function media(list){return Array.prototype.slice.call(list,0,6).map(function(m){
  return '['+rect(m)+(m.srcObject?' 轨':'')+(m.paused?' 暂停':' 在播')+
   (m.muted?' 静音':'')+' rs'+m.readyState+']';}).join(' ');}
 p('媒体 video='+vids.length+' '+media(vids)+' audio='+auds.length+' '+media(auds));
}catch(x){}
try{p('钩子 轮询='+(window.__miHook?1:0)+' 音频='+(window.__miAudioHook?1:0)+
 ' 电平='+(window.__miLvlHook?1:0)+' 字幕='+(window.__miCapScan?1:0)+
 ' 观察器='+(window.__miObs?1:0)+' 卡片可见='+(window.__miCardVis||0)+
 ' 网络记录攒着='+((window.__miNet||[]).length));}catch(x){}
}catch(err){p('探针自己出错了 '+(err&&err.message||err));}
return JSON.stringify(L);
})()
"""
}
