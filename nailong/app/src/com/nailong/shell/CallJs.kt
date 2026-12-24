package com.nailong.shell

/**
 * 长按页的页面注入：下行播放链、电平过桥、通话控制、挂断。
 *
 * 0.5.0 第 1 段（通话可信，2026-12-21 探针定因后重写）。16:10 没声的
 * 真因是音频钩子的流 id 守卫：官网重拨复用同一个 MediaStream，第二通
 * 起远端轨整段被跳过、连一行日志都不留，页面自己的 audio 又被咱们静音
 * 防双声，于是网络全通、他什么都听不见。这一版把下行收成一个可重建的
 * 挂载函数，去重只认「同一条轨且链还活着」，存活看帧数涨不涨（3 秒不涨
 * 就是死链，2 帧滑过旧兜底那种事不会再有），麦分析器跟轨走、死了就重建。
 *
 * 声道没动：AudioContext 还是通话前预建的媒体用途，keeper 静音保活、
 * MediaStreamTrackProcessor 加环形缓冲的形状全保留，只修生命周期。
 * 暂停听动的是实际播放链上的增益节点，不是原轨道——克隆轨的 enabled
 * 独立于原轨，旧写法禁原轨停不停得掉环形缓冲里的声音代码上就存疑。
 *
 * 注入脚本全在这个文件里、都是原始字符串，就是为了能整份抽出来过
 * node --check。JS 里不许出现美元号，Kotlin 原始字符串会把它当插值。
 */
object CallJs {

    /**
     * 下行播放链安装。定义三个东西：__nlEnsureCtx（媒体声道的
     * AudioContext 预建）、__nlMountRemote（把一条远端轨挂进播放链，
     * 可反复调）、__nlAudioTick（轮询每轮调一次的存活检查）。
     * 钩子本身只装一次，挂载可以重来很多次——旧版把这两件事绑死，
     * 就是 16:10 的全部事故。
     */
    const val AUDIO_INSTALL = """
if(!window.__nlAudioHook){window.__nlAudioHook=1;window.__nlRoute='none';
try{var R=window.__nlRec||function(){};
var __audLog=function(m){R('audio '+m);};
var ce=console.error;console.error=function(){try{R('console-error '+Array.prototype.join.call(arguments,' ').slice(0,180));}catch(e){}return ce.apply(console,arguments);};
// 声道根因(Chromium audio_manager_android.cc MakeLowLatencyOutputStream):低延迟输出流的usage在建流那一刻定死,
// communication_mode_is_on_(getUserMedia开输入流时置位,原生切MODE_NORMAL清不掉)为真就VOICE_COMMUNICATION,否则MEDIA。
// 09:28实证:通话模式前建的流=MEDIA,之后建的4条全VOICE。修法:点通话前就把AudioContext建好并挂静音源让输出流
// 真打开(MEDIA),gum再兜底等流开稳才放麦克风进去。这段一字没改,媒体扬声器是用户确认过的声道。
window.__nlEnsureCtx=function(){try{if(window.__nlCtx){if(window.__nlCtx.state==='suspended'){var r0=window.__nlCtx.resume();if(r0&&r0.catch)r0.catch(function(){});}return window.__nlCtx;}
var AC0=window.AudioContext||window.webkitAudioContext;if(!AC0)return null;var c0=new AC0({latencyHint:'balanced'});window.__nlCtx=c0;window.__nlCtxAt=Date.now();
try{var cs=c0.createConstantSource();cs.offset.value=0;var g0=c0.createGain();g0.gain.value=0;cs.connect(g0);g0.connect(c0.destination);cs.start();}catch(e){}
var r1=c0.resume();if(r1&&r1.catch)r1.catch(function(){});R('call audio ctx precreated state='+c0.state+' sr='+c0.sampleRate);return c0;}catch(e){R('ctx precreate err '+e);return null;}};
if(navigator.mediaDevices&&navigator.mediaDevices.getUserMedia){var og=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
navigator.mediaDevices.getUserMedia=function(c){
   window.__nlOrigConstraints=c;
   if(window.__nlMicYielded){ // s113让行期gUM排队,防官网抢麦
    return new Promise(function(res,rej){var n=0;var iv=setInterval(function(){
     if(!window.__nlMicYielded){clearInterval(iv);
      navigator.mediaDevices.getUserMedia(c).then(res,rej);}
     else if(++n>100){clearInterval(iv);rej(new Error('mic-yielded-timeout'));}
    },100);});
   }R('gum req '+JSON.stringify(c).slice(0,160));window.__nlEnsureCtx();
var wait=Math.max(0,700-(Date.now()-(window.__nlCtxAt||0)));R('gum hold '+wait+'ms for media stream');
return new Promise(function(res){setTimeout(res,wait);}).then(function(){return og(c);}).then(function(st){R('gum ok tracks='+st.getTracks().map(function(t){return t.kind+':'+t.readyState+':'+t.muted;}).join(','));return st;},
function(e){R('gum fail '+(e&&e.name)+':'+(e&&e.message));throw e;});};}
window.__nlPcs=window.__nlPcs||[];
var __liveTrack=function(t){return !!(t&&t.kind==='audio'&&t.readyState==='live');};
var __tid=function(t){return t?String(t.id).slice(0,8):'none';};
// 环形缓冲的worklet模块只注册一次。旧版每挂一次就addModule一次、处理器同名nlrb,
// 第二次注册按规范直接抛NotSupportedError,就算流id守卫放行了也会掉进direct兜底。
var __worklet=function(ctx){
 if(window.__nlWorkletP)return window.__nlWorkletP;
 var code='class B extends AudioWorkletProcessor{constructor(){super();this.cap=sampleRate*2;this.b=new Float32Array(this.cap);this.r=0;this.w=0;this.c=0;this.on=false;this.n=0;this.u=0;this.z=0;this.d=0;this.f=0;var s=this;this.port.onmessage=function(e){var a=e.data;s.f++;for(var i=0;i<a.length;i++){if(s.c>=s.cap){s.r=(s.r+1)%s.cap;s.c--;s.d++;}s.b[s.w]=a[i];s.w=(s.w+1)%s.cap;s.c++;}if(s.c>sampleRate*0.4){var dr=s.c-Math.floor(sampleRate*0.15);s.r=(s.r+dr)%s.cap;s.c-=dr;s.d+=dr;}};}'
 +'post(){this.port.postMessage({n:this.n,u:this.u,z:this.z,d:this.d,f:this.f,ms:Math.round(this.c*1000/sampleRate)});}'
 +'process(i,o){var out=o[0];var L=out[0];this.n++;if(!this.on){if(this.c>=sampleRate*0.12)this.on=true;else{if(this.n%1880===0)this.post();return true;}}'
 +'if(this.c<L.length){this.u++;this.on=false;if(this.n%1880===0)this.post();return true;}'
 +'var a=0;for(var k=0;k<L.length;k++){var v=this.b[this.r];this.r=(this.r+1)%this.cap;this.c--;L[k]=v;a+=Math.abs(v);}'
 +'for(var ch=1;ch<out.length;ch++)out[ch].set(L);if(a===0)this.z++;if(this.n%1880===0)this.post();return true;}}registerProcessor("nlrb",B);';
 window.__nlWorkletP=ctx.audioWorklet.addModule(URL.createObjectURL(new Blob([code],{type:'text/javascript'})));
 window.__nlWorkletP.catch(function(){window.__nlWorkletP=null;});
 return window.__nlWorkletP;
};
// 拆旧链:reader取消、克隆轨停掉、节点断开。原轨绝不动,它是官网的,重挂还要用它。
var __teardown=function(why){
 var L=window.__nlRemoteLive;if(!L)return;
 window.__nlRemoteLive=null;
 try{if(L.reader)L.reader.cancel();}catch(e){}
 try{if(L.clone)L.clone.stop();}catch(e){}
 try{if(L.node)L.node.disconnect();}catch(e){}
 try{if(L.src)L.src.disconnect();}catch(e){}
 __audLog('teardown gen='+L.gen+' mode='+L.mode+' frames='+L.frames+' why='+why);
};
// 把一条远端轨挂进播放链。增益和分析器是常驻的(电平桥读的就是这个分析器,
// 换源不换表),源在环形缓冲和直连之间选。每次挂载一代号,旧代的异步回调
// 迟到了自己作废,不会把新链顶掉。
window.__nlTeardownAudio=__teardown;
window.__nlMountRemote=function(track,st,why,forceDirect){
 try{
  if(!__liveTrack(track)){__audLog('mount skipped track='+(track?track.readyState:'none')+' why='+why);return false;}
  if(!st){try{st=new MediaStream([track]);}catch(e){st=null;}}
  __teardown('remount:'+why);
  var gen=(window.__nlAudioGen||0)+1;window.__nlAudioGen=gen;
  window.__nlLevelLogged=0;window.__nlRemoteTrack=track;
  var L={gen:gen,track:track,stream:st,mode:'pending',frames:0,mountedAt:Date.now(),
   lastFrameAt:0,reader:null,clone:null,node:null,src:null,why:why};
  window.__nlRemoteLive=L;window.__nlFrames=0;
  // Chromium已知坑:WebRTC远端流只接WebAudio会出全零静音,必须同时挂在一个(可静音)在播的media元素上。
  // keeper每次挂载都重新指到当前流,16:10那次keeper抱着旧轨播也是证据之一。
  var keep=window.__nlKeep;
  if(!keep){keep=document.createElement('audio');keep.id='__nlKeep';keep.muted=true;keep.autoplay=true;
   keep.style.display='none';document.documentElement.appendChild(keep);window.__nlKeep=keep;}
  if(st){keep.srcObject=st;keep.muted=true;var kp=keep.play();if(kp&&kp.catch)kp.catch(function(){});}
  if(!window.__nlEnsureCtx()){keep.muted=false;window.__nlRoute='native-keeper';L.mode='native';
   __audLog('audio-route native-keeper gen='+gen);return true;}
  var ctx=window.__nlCtx;var cr=ctx.resume();if(cr&&cr.catch)cr.catch(function(){});
  if(!window.__nlAn||window.__nlAn.context!==ctx){
   var an=ctx.createAnalyser();an.fftSize=512;an.connect(ctx.destination);
   var g=ctx.createGain();g.connect(an);
   window.__nlAn=an;window.__nlDownGain=g;
  }
  // 暂停听的旗子先于链存在:暂停中重挂,新链一出生就是静音的,不会漏一声
  window.__nlDownGain.gain.value=window.__nlHoldDown?0:1;
  var out=window.__nlDownGain;
  var direct=function(dwhy){
   if(window.__nlRemoteLive!==L||L.mode==='direct')return;
   try{if(L.reader)L.reader.cancel();}catch(e){}
   try{if(L.clone)L.clone.stop();}catch(e){}
   try{if(L.node)L.node.disconnect();}catch(e){}
   L.reader=null;L.clone=null;L.node=null;
   L.mode='direct';L.mountedAt=Date.now();
   try{var src=ctx.createMediaStreamSource(st||new MediaStream([track]));src.connect(out);L.src=src;}
   catch(e){__audLog('direct err '+e+' gen='+gen);}
   window.__nlZeroQ='direct gen='+gen;
   __audLog('direct-fallback '+dwhy+' gen='+gen+' track='+__tid(track));
  };
  L.direct=direct;
  track.addEventListener('ended',function(){
   __audLog('remote track ended gen='+gen+' frames='+L.frames+' current='+(window.__nlRemoteLive===L));
  });
  // 沙沙声定案(12:15通话实测):Chromium的WebAudioMediaStreamAudioSink源FIFO不够一整块就整块清零。
  // 不走那条FIFO:MediaStreamTrackProcessor直接拿AudioData帧(排队不清零),喂环形缓冲攒120ms垫子。
  // 失败回退直连,绝不哑。存活不靠这里的一次性定时器了,归__nlAudioTick每轮看帧数。
  if(forceDirect){direct('stall-escalation');}
  else if(window.MediaStreamTrackProcessor&&ctx.audioWorklet){
   L.mode='rb-pending';
   __worklet(ctx).then(function(){
    if(window.__nlRemoteLive!==L)return;
    if(!__liveTrack(track)){__audLog('worklet ready but track ended gen='+gen);return;}
    try{
     var node=new AudioWorkletNode(ctx,'nlrb',{numberOfInputs:0,numberOfOutputs:1,outputChannelCount:[2]});
     node.connect(out);L.node=node;
     node.port.onmessage=function(e){var d=e.data;
      window.__nlZeroQ='rb gen='+gen+' under='+d.u+' zeroOut='+d.z+'/'+d.n+' bufMs='+d.ms+' frames='+d.f+' drop='+d.d;};
     var tr=track.clone();L.clone=tr;
     var pr=new MediaStreamTrackProcessor({track:tr,maxBufferSize:50});
     var rd=pr.readable.getReader();L.reader=rd;L.mode='rb';L.mountedAt=Date.now();
     (function pump(){rd.read().then(function(x){
       if(x.done){if(window.__nlRemoteLive===L)__audLog('ring reader done gen='+gen+' frames='+L.frames);return;}
       var d=x.value;
       if(window.__nlRemoteLive!==L){try{d.close();}catch(e){}return;}
       try{
        L.frames++;window.__nlFrames=L.frames;L.lastFrameAt=Date.now();
        if(L.frames===1)__audLog('first frame gen='+gen+' afterMs='+(Date.now()-L.mountedAt));
        if(L.frames===100)window.__nlStallStreak=0;
        var nf=d.numberOfFrames;var buf=new Float32Array(nf);
        try{d.copyTo(buf,{planeIndex:0,format:'f32-planar'});}catch(e2){d.copyTo(buf,{planeIndex:0});}
        if(d.sampleRate!==ctx.sampleRate){var m=Math.round(nf*ctx.sampleRate/d.sampleRate);
         var o2=new Float32Array(m);
         for(var i=0;i<m;i++)o2[i]=buf[Math.min(nf-1,Math.floor(i*nf/m))];buf=o2;}
        node.port.postMessage(buf,[buf.buffer]);
       }catch(e){}
       try{d.close();}catch(e){}
       pump();
      }).catch(function(e){
       if(window.__nlRemoteLive===L){__audLog('ring reader fail '+e+' gen='+gen+' frames='+L.frames);direct('reader');}
      });})();
     __audLog('ring-buffer on gen='+gen+' sr='+ctx.sampleRate+' baseLat='+(ctx.baseLatency||0));
    }catch(e){direct('worklet-node '+e);}
   }).catch(function(e){if(window.__nlRemoteLive===L)direct('worklet '+e);});
  }else direct('no-track-processor');
  window.__nlRoute='webaudio:'+ctx.state;
  __audLog('audio-route webaudio '+ctx.state+' mount why='+why+' gen='+gen+' track='+__tid(track)
   +' stream='+(st?String(st.id).slice(0,8):'none')+' holdDown='+(window.__nlHoldDown?1:0)
   +' ctxAgeMs='+(Date.now()-(window.__nlCtxAt||0)));
  return true;
 }catch(e){window.__nlRoute='err:'+e;__audLog('mount err '+e);return false;}
};
// 轨死了或者压根没挂上时去哪找替补:新pc的receivers优先(重协商换的轨在这),
// 然后缓存轨,最后keeper身上的。excludeId是刚死的那条,别把尸体捡回来。
var __findRemote=function(excludeId){
 var pcs=window.__nlPcs||[];
 for(var i=pcs.length-1;i>=0;i--){
  try{
   var rs=pcs[i].getReceivers?pcs[i].getReceivers():[];
   for(var j=0;j<rs.length;j++){
    var t=rs[j].track;
    if(__liveTrack(t)&&t.id!==excludeId)return {track:t,stream:null,src:'receiver-pc'+i};
   }
  }catch(e){}
 }
 var t2=window.__nlRemoteTrack;
 if(__liveTrack(t2)&&t2.id!==excludeId)return {track:t2,stream:null,src:'cached'};
 try{var k=window.__nlKeep;
  if(k&&k.srcObject){var ts=k.srcObject.getAudioTracks();
   for(var q=0;q<ts.length;q++)if(__liveTrack(ts[q])&&ts[q].id!==excludeId)
    return {track:ts[q],stream:k.srcObject,src:'keeper'};}}catch(e){}
 return null;
};
// 存活检查,轮询每轮调。判据是探针定的:通话中帧数3秒不涨就是死链,不看是不是零
// (16:10收了2帧正好滑过旧兜底)。轨muted是网络没在送,重建帮不上忙,只记日志等它回来。
// 重建有界:同轨重挂环形缓冲一次,还死就换替补轨、没替补就直连,直连后只盯轨死没死。
window.__nlAudioTick=function(){
 try{
  var L0=window.__nlRemoteLive;
  window.__nlLiveInfo=L0?('gen'+L0.gen+'/'+L0.mode+'/frames='+L0.frames+'/'+L0.track.readyState
   +(L0.track.muted?'/muted':'')):'none';
  if(!window.__nlInCall)return;
  var now=Date.now();
  var ctx=window.__nlCtx;
  if(ctx&&ctx.state==='suspended'){
   var rr=ctx.resume();if(rr&&rr.catch)rr.catch(function(){});
   if(now-(window.__nlCtxLogAt||0)>10000){window.__nlCtxLogAt=now;
    __audLog('ctx suspended in call, resume asked');}
  }
  var L=window.__nlRemoteLive;
  if(!L||L.track.readyState==='ended'){
   if(now-(window.__nlAudioSearchAt||0)<1500)return;window.__nlAudioSearchAt=now;
   var f=__findRemote(L?L.track.id:null);
   if(f){__audLog((L?'mounted track ended':'in call but nothing mounted')+', recovering from '+f.src);
    window.__nlStallStreak=0;
    window.__nlMountRemote(f.track,f.stream,(L?'track-ended:':'tick-no-mount:')+f.src);}
   else if(now-(window.__nlAudioNoTrackAt||0)>10000){window.__nlAudioNoTrackAt=now;
    __audLog('in call, no live remote track anywhere (pcs='+(window.__nlPcs||[]).length+')');}
   return;
  }
  if(L.mode==='direct'||L.mode==='native')return;
  if(L.track.muted){
   if(now-(window.__nlAudioMutedAt||0)>15000){window.__nlAudioMutedAt=now;
    __audLog('remote track muted (network not sending), not rebuilding gen='+L.gen+' frames='+L.frames);}
   return;
  }
  var ref=Math.max(L.lastFrameAt||0,L.mountedAt||0);
  if(now-ref<=3000)return;
  if(now-(window.__nlLastRebuildAt||0)<4000)return;
  window.__nlLastRebuildAt=now;
  var streak=(window.__nlStallStreak||0)+1;window.__nlStallStreak=streak;
  __audLog('stall gen='+L.gen+' mode='+L.mode+' frames='+L.frames+' silentMs='+(now-ref)
   +' streak='+streak+' track='+__tid(L.track));
  if(streak<=1){window.__nlMountRemote(L.track,L.stream,'stall-remount');return;}
  var f2=__findRemote(L.track.id);
  if(f2&&streak<=2){window.__nlMountRemote(f2.track,f2.stream,'stall-switch:'+f2.src);return;}
  window.__nlMountRemote(L.track,L.stream,'stall x'+streak,true);
 }catch(e){}
};
var ORTC=window.RTCPeerConnection;
if(ORTC){var NRTC=function(c){var pc=new ORTC(c);window.__nlPc=pc;
 window.__nlPcs.push(pc);if(window.__nlPcs.length>4)window.__nlPcs.shift();
 R('rtc new pcs='+window.__nlPcs.length);
 pc.addEventListener('connectionstatechange',function(){R('rtc conn='+pc.connectionState+' ice='+pc.iceConnectionState);});
 pc.addEventListener('iceconnectionstatechange',function(){R('rtc ice='+pc.iceConnectionState);});
 pc.addEventListener('track',function(ev){try{
  var st0=(ev.streams&&ev.streams[0])||null;
  R('rtc track '+(ev.track&&ev.track.kind)+' id='+__tid(ev.track)
   +' stream='+(st0?String(st0.id).slice(0,8):'none'));
  if(!ev.track||ev.track.kind!=='audio')return;
  // 去重只认同一条轨且链还活着。流id不参与判定了:官网重拨复用MediaStream,
  // 旧守卫就是这么把第二通起的远端轨全挡在播放链外面的,还一声不吭。
  var L=window.__nlRemoteLive;var now=Date.now();
  var healthy=L&&L.track.id===ev.track.id&&L.track.readyState==='live'
   &&(L.mode==='direct'||L.mode==='native'||L.track.muted
      ||now-Math.max(L.lastFrameAt||0,L.mountedAt||0)<=3000);
  if(healthy){__audLog('duplicate track event, chain healthy gen='+L.gen+' mode='+L.mode
   +' frames='+L.frames);return;}
  window.__nlStallStreak=0;
  window.__nlMountRemote(ev.track,st0,L?'track-event-replace':'track-event');
 }catch(e){__audLog('track handler err '+e);}});
 return pc;};
 NRTC.prototype=ORTC.prototype;try{Object.setPrototypeOf(NRTC,ORTC);}catch(e){}
 window.RTCPeerConnection=NRTC;}
}catch(e){}}
"""

    /** 电平桥：双路 RMS + 16 频段，30Hz 小包。装在音频钩子之后。 */
    const val LEVEL_INSTALL = """
try{if(!window.__nlLvlHook){window.__nlLvlHook=1;
var __lvlLog=function(m){try{window.NailongBridge.captionDiag('levels '+m);}catch(e){}};
// 麦分析器跟轨走。旧版只建一次(!window.__nlMicAn才建),第二通起电平桥读的是
// 第一通那条死轨,光圈和能量条在重拨后不可信。现在轨换了就重建、轨死了就清掉
// 如实报零,ctx迟到也有定时器补建。
var __ensureMicAn=function(why){
 try{
  var tracks=(window.__nlMicTracks||[]).filter(function(t){return t&&t.readyState==='live';});
  if(!tracks.length){
   if(window.__nlMicAn){
    try{if(window.__nlMicSrc)window.__nlMicSrc.disconnect();}catch(e){}
    window.__nlMicAn=null;window.__nlMicSrc=null;window.__nlMicAnTrackId='';
    __lvlLog('mic analyser cleared, no live track ('+why+')');
   }
   return;
  }
  var ctx=window.__nlCtx;if(!ctx)return;
  var id=tracks[0].id;
  if(window.__nlMicAn&&window.__nlMicAnTrackId===id)return;
  try{if(window.__nlMicSrc)window.__nlMicSrc.disconnect();}catch(e){}
  var st=window.__nlMicStream;
  if(!st||!st.getAudioTracks().some(function(t){return t.id===id&&t.readyState==='live';}))
   st=new MediaStream(tracks);
  var src=ctx.createMediaStreamSource(st);
  var an=ctx.createAnalyser();an.fftSize=512;an.smoothingTimeConstant=0.55;
  src.connect(an);
  window.__nlMicSrc=src;window.__nlMicAn=an;window.__nlMicAnTrackId=id;
  __lvlLog('mic analyser built track='+String(id).slice(0,8)+' why='+why);
 }catch(e){__lvlLog('mic analyser err '+e);}
};
window.__nlEnsureMicAn=__ensureMicAn;
try{
 if(navigator.mediaDevices&&navigator.mediaDevices.getUserMedia){
  var __og=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
  navigator.mediaDevices.getUserMedia=function(c){
   window.__nlOrigConstraints=c;
   if(window.__nlMicYielded){ // s113让行期gUM排队,防官网抢麦
    return new Promise(function(res,rej){var n=0;var iv=setInterval(function(){
     if(!window.__nlMicYielded){clearInterval(iv);
      navigator.mediaDevices.getUserMedia(c).then(res,rej);}
     else if(++n>100){clearInterval(iv);rej(new Error('mic-yielded-timeout'));}
    },100);});
   }
   return __og(c).then(function(st){
    try{
     window.__nlMicTracks=st.getAudioTracks();
     window.__nlMicStream=st;
     window.__nlMicTracks.forEach(function(t){
      t.addEventListener('ended',function(){__ensureMicAn('mic-track-ended');});});
     __ensureMicAn('gum');
    }catch(e){__lvlLog('mic analyser err '+e);}
    return st;
   });
  };
 }
}catch(e){__lvlLog('gum wrap err '+e);}
var __tdBuf=null,__fdBuf=null;
var __rmsOf=function(an){
 if(!an)return 0;
 if(!__tdBuf||__tdBuf.length<an.fftSize)__tdBuf=new Float32Array(an.fftSize);
 var b=__tdBuf;
 an.getFloatTimeDomainData(b);
 var s=0,pk=0;for(var i=0;i<b.length;i++){s+=b[i]*b[i];var a=b[i]<0?-b[i]:b[i];if(a>pk)pk=a;}
 window.__nlLastPeak=pk;
 return Math.sqrt(s/b.length);
};
var __bandsOf=function(an){
 var out=[];
 if(!an){for(var i=0;i<16;i++)out.push('0');return out.join(',');}
 if(!__fdBuf||__fdBuf.length<an.frequencyBinCount)__fdBuf=new Uint8Array(an.frequencyBinCount);
 var f=__fdBuf;
 an.getByteFrequencyData(f);
 for(var i=0;i<16;i++){
  var lo=Math.floor(2*Math.pow(1.38,i));
  var hi=Math.max(lo+1,Math.floor(2*Math.pow(1.38,i+1)));
  if(hi>f.length)hi=f.length;
  var m=0;for(var j=lo;j<hi;j++)if(f[j]>m)m=f[j];
  out.push((m/255).toFixed(3));
 }
 return out.join(',');
};
var __lvlN=0;
window.__nlLvlTimer=setInterval(function(){
 try{
  if(!window.NailongBridge||!window.NailongBridge.levels)return;
  __lvlN++;
  if(__lvlN%30===0&&(window.__nlInCall||window.__nlMicAn))__ensureMicAn('tick');
  if(!window.__nlAn&&!window.__nlMicAn)return;
  if(window.__nlInCall===false&&Date.now()-(window.__nlLvlLoudAt||0)>2500)return;
  var mic=__rmsOf(window.__nlMicAn);
  var micPeak=window.__nlMicAn?(window.__nlLastPeak||0):0;
  var rem=__rmsOf(window.__nlAn);
  var remPeak=window.__nlAn?(window.__nlLastPeak||0):0;
  if(mic>0.004||rem>0.004)window.__nlLvlLoudAt=Date.now();
  var src=rem>=mic?'remote':'mic';
  window.NailongBridge.levels(mic,rem,
   __bandsOf(src==='remote'?window.__nlAn:window.__nlMicAn),src,micPeak,remPeak);
 }catch(e){}
},33);
__lvlLog('bridge installed interval=33ms');
}}catch(e){}
"""

    /**
     * 暂停听/静音。麦轨先验活，死了去 pc 的 senders 里找替补，死轨当没轨
     * 报 ok=0——旧版对着死轨道翻 enabled 还数出 micTracks=1 报成功。
     * 下行暂停动播放链增益，链还没挂上时旗子先记下，新链出生就是静音的。
     * 原生侧只认 ok=1，失败把界面翻回去。
     */
    fun controlJs(hold: Boolean, muted: Boolean): String = """
(function(){
 try{
  var hold=$hold,muted=$muted;
  var live=function(t){return !!(t&&t.kind==='audio'&&t.readyState==='live');};
  var mic=(window.__nlMicTracks||[]).filter(live);
  var micSrc='gum';
  if(!mic.length){
   var pcs=(window.__nlPcs||[]).slice();
   if(window.__nlPc&&pcs.indexOf(window.__nlPc)<0)pcs.push(window.__nlPc);
   for(var i=pcs.length-1;i>=0&&!mic.length;i--){
    try{
     var ss=pcs[i].getSenders?pcs[i].getSenders():[];
     for(var j=0;j<ss.length;j++)if(live(ss[j].track))mic.push(ss[j].track);
     if(mic.length)micSrc='sender';
    }catch(e){}
   }
   if(mic.length){
    window.__nlMicTracks=mic;window.__nlMicStream=null;
    if(window.__nlEnsureMicAn)window.__nlEnsureMicAn('control-recover');
   }
  }
  var n=0,states=[];
  mic.forEach(function(t){
   try{t.enabled=!(hold||muted);n++;
    states.push(String(t.id).slice(0,6)+':'+t.readyState+':en='+(t.enabled?1:0));}catch(e){}
  });
  window.__nlHoldDown=hold?1:0;
  var down='flag';
  if(window.__nlDownGain){
   try{window.__nlDownGain.gain.value=hold?0:1;down='gain='+window.__nlDownGain.gain.value;}
   catch(e){down='gain-err';}
  }
  var L=window.__nlRemoteLive;
  var rem=L?(L.mode+'/'+L.track.readyState+'/frames='+L.frames):'none';
  var ok=(n>0&&down!=='gain-err')?1:0;
  return 'ok='+ok+' hold='+hold+' muted='+muted+' micTracks='+n+' micSrc='+micSrc
   +' mic=['+states.join(' ')+'] down='+down+' remote='+rem;
 }catch(e){return 'ok=0 err '+e;}
})()
"""

    /**
     * 键盘语音输入让麦（v40）：enabled=false 只是发静音、采集设备还占着，
     * 输入法照样录不到。真让行 = sender.replaceTrack(null) + 轨 stop，
     * 设备当场释放；键盘落下重新 getUserMedia 接回 sender。
     * 接不回就明说 ok=0，僵尸判死/重拨兜底，不装没事。
     */
    fun micYieldJs(yieldMic: Boolean, hold: Boolean, muted: Boolean): String = """
(function(){
 try{
  if($yieldMic){
   // s276:不许already-yielded早退。让行后页面轨可能被重新造出,
   // 每次让行都真停全部轨并校验liveLeft,去重只会把轨留下来静音输入法。
   var pcs=(window.__nlPcs||[]).slice();
   if(window.__nlPc&&pcs.indexOf(window.__nlPc)<0)pcs.push(window.__nlPc);
   var senders=[];
   pcs.forEach(function(pc){try{(pc.getSenders?pc.getSenders():[]).forEach(function(sn){
     if(sn.track&&sn.track.kind==='audio')senders.push(sn);});}catch(e){}});
   window.__nlYieldSenders=senders;
   // s78:replaceTrack(null)只断发送不释放设备。sender轨、gUM轨、
   // stream轨去重后全 stop，通话麦才真还给输入法语音。
   var seen={},tracks=[];
   var add=function(t){if(t&&t.kind==='audio'&&!seen[t.id]){seen[t.id]=1;tracks.push(t);}};
   senders.forEach(function(sn){add(sn.track);});
   (window.__nlMicTracks||[]).forEach(add);
   if(window.__nlMicStream)window.__nlMicStream.getAudioTracks().forEach(add);
   // s276:没轨也置让行旗,挡住官网在输入法在场时凭空gUM造麦;
   // 落下接回由原生通话闸决定,无通话走STOP_PAGE_MIC清旗不造麦。
   if(!senders.length&&!tracks.length){window.__nlMicYielded=1;return 'ok=1 no-tracks yielded';}
   senders.forEach(function(sn){try{sn.replaceTrack(null);}catch(e){}});
   var stopped=0;tracks.forEach(function(t){try{t.stop();stopped++;}catch(e){}});
   if(window.__nlMicSrc){try{window.__nlMicSrc.disconnect();}catch(e){}}
   window.__nlMicAn=null;window.__nlMicSrc=null;window.__nlMicAnTrackId='';
   window.__nlMicTracks=[];window.__nlMicStream=null;window.__nlMicYielded=1;
   var liveLeft=tracks.filter(function(t){return t.readyState==='live';}).length;
   return 'ok='+(liveLeft?0:1)+' yielded senders='+senders.length+' stopped='+stopped+' liveLeft='+liveLeft;
  }
  if(!window.__nlMicYielded)return 'ok=1 not-yielded';
  window.__nlMicYielded=0;
  window.__nlMicYielding=1;
  // s153:同步回报,异步接回结果记__nlMicResumeErr。旧版return Promise,
  // evaluateJavascript拿到{}误判失败600ms重试,反复gUM搅键盘
  navigator.mediaDevices.getUserMedia(window.__nlOrigConstraints||{audio:true}).then(function(st){
   var t=st.getAudioTracks()[0];
   window.__nlMicTracks=[t];window.__nlMicStream=st;
   t.enabled=!($hold||$muted);
   (window.__nlYieldSenders||[]).forEach(function(sn){
     sn.replaceTrack(t).catch(function(e){window.__nlMicResumeErr=''+e;});});
   if(window.__nlEnsureMicAn)window.__nlEnsureMicAn('keyboard-yield-resume');
  }).catch(function(e){window.__nlMicResumeErr='resume-failed '+e;});
  return 'ok=1 resuming';
 }catch(e){return 'ok=0 err '+e;}
})()
"""

    /**
     * s276 无通话释放页面麦：停全部音轨、断 sender、清让行旗，
     * 绝不 getUserMedia。键盘落下/面板隐藏/模式看门狗在无通话时走这里，
     * 不再走 micYieldJs(false) 的接回路（那是 23:24 无通话造麦源头）。
     */
    const val STOP_PAGE_MIC_JS = """
(function(){
 try{
  var pcs=(window.__nlPcs||[]).slice();
  if(window.__nlPc&&pcs.indexOf(window.__nlPc)<0)pcs.push(window.__nlPc);
  var senders=[];
  pcs.forEach(function(pc){try{(pc.getSenders?pc.getSenders():[]).forEach(function(sn){
    if(sn.track&&sn.track.kind==='audio')senders.push(sn);});}catch(e){}});
  var seen={},tracks=[];
  var add=function(t){if(t&&t.kind==='audio'&&!seen[t.id]){seen[t.id]=1;tracks.push(t);}};
  senders.forEach(function(sn){add(sn.track);});
  (window.__nlMicTracks||[]).forEach(add);
  if(window.__nlMicStream)window.__nlMicStream.getAudioTracks().forEach(add);
  senders.forEach(function(sn){try{sn.replaceTrack(null);}catch(e){}});
  var stopped=0;tracks.forEach(function(t){try{t.stop();stopped++;}catch(e){}});
  if(window.__nlMicSrc){try{window.__nlMicSrc.disconnect();}catch(e){}}
  window.__nlMicAn=null;window.__nlMicSrc=null;window.__nlMicAnTrackId='';
  window.__nlMicTracks=[];window.__nlMicStream=null;
  window.__nlMicYielded=0;window.__nlYieldSenders=[];
  var liveLeft=tracks.filter(function(t){return t.readyState==='live';}).length;
  return 'ok='+(liveLeft?0:1)+' stopped-page-mic senders='+senders.length
   +' stopped='+stopped+' liveLeft='+liveLeft;
 }catch(e){return 'ok=0 err '+e;}
})()
"""

    /** 通话收尾：下行增益和暂停旗子复位，下一通不许继承上一通的静音。 */
    const val RESET_DOWN_JS =
        "try{window.__nlHoldDown=0;if(window.__nlDownGain)window.__nlDownGain.gain.value=1;}catch(e){}"

    /**
     * 通话结束释放页面音频占用（v39 音量病根配套）：keeper 还挂着
     * 远端流、AudioContext 还 running，就会留一路 started 的
     * VOICE_COMMUNICATION AAudio 占着通信态。挂断/自终时拆下行链、
     * keeper 停播清 srcObject、ctx suspend（不 close，下一通
     * __nlEnsureCtx 会 resume；预建 MEDIA 流的形状保留）。
     * 官网自己的麦轨不替它停——那是官网通话状态机的事。
     */
    const val RELEASE_AUDIO_JS = """
try{
 if(window.__nlTeardownAudio)window.__nlTeardownAudio('call-end');
 var keep=window.__nlKeep;
 if(keep){try{keep.pause();}catch(e){} try{keep.srcObject=null;}catch(e){}}
 if(window.__nlMicSrc){try{window.__nlMicSrc.disconnect();}catch(e){}
  window.__nlMicSrc=null;window.__nlMicAn=null;window.__nlMicAnTrackId='';}
 if(window.__nlCtx&&window.__nlCtx.state==='running'){
  var sp=window.__nlCtx.suspend();if(sp&&sp.catch)sp.catch(function(){});}
 try{var seen={},all=[];var addT=function(t){if(t&&t.kind==='audio'&&!seen[t.id]){seen[t.id]=1;all.push(t);}};
  (window.__nlMicTracks||[]).forEach(addT);
  if(window.__nlMicStream)window.__nlMicStream.getAudioTracks().forEach(addT);
  all.forEach(function(t){try{t.stop();}catch(e){}});
  window.__nlMicTracks=[];window.__nlMicStream=null;}catch(e){}
 window.__nlRoute='none';
}catch(e){}
"""

    /**
     * 挂断的单次尝试（回执和重试节奏归 WebCapsule）。探针证明「点中可见钮」
     * 也不够——16:12 到 16:13 四次 visible=true，通话一次没结束。所以策略
     * 逐次升级且有界：第 1 次点缓存的可见钮（缓存失效才扫描，扫描要求可见、
     * 没禁用、rect 非零、opacity 不是 0），第 2 次先查确认弹窗、没有就对同一个
     * 目标发完整 pointer 序列，第 3/4 次换没点过的候选。每次都把候选清单和
     * 实际目标回报，日志里能看清到底点了谁、页面里到底有几个挂断钮。
     */
    fun hangupJs(attempt: Int): String = """
(function(){
 try{
  var attempt=$attempt;
  if(attempt<=1)window.__nlHangTried=[];
  var tried=window.__nlHangTried||(window.__nlHangTried=[]);
  var labOf=function(e){
   return ((e.getAttribute('aria-label')||'')+' '+(e.title||'')+' '
    +((e.innerText||'').trim().slice(0,60))).trim();};
  var usable=function(e){
   if(!e||!e.isConnected)return null;
   var r=e.getBoundingClientRect();
   if(r.width<=0||r.height<=0)return null;
   if(e.disabled||e.getAttribute('aria-disabled')==='true')return null;
   var cs=null;try{cs=getComputedStyle(e);}catch(x){}
   if(cs&&(cs.display==='none'||cs.visibility==='hidden'
     ||parseFloat(cs.opacity||'1')<=0.05))return null;
   return r;
  };
  var desc=function(e,r){
   return e.tagName+' "'+labOf(e).slice(0,30)+'" rect='+Math.round(r.left)+','
    +Math.round(r.top)+','+Math.round(r.width)+'x'+Math.round(r.height);};
  var pointerSeq=function(e,r){
   var x=r.left+r.width/2,y=r.top+r.height/2;
   try{e.focus();}catch(x2){}
   var base={bubbles:true,cancelable:true,composed:true,view:window,
    clientX:x,clientY:y,screenX:x,screenY:y,button:0,buttons:1};
   var fire=function(Ctor,type,extra){
    try{
     var o={};for(var k in base)o[k]=base[k];
     for(var k2 in (extra||{}))o[k2]=extra[k2];
     e.dispatchEvent(new Ctor(type,o));
    }catch(x3){}
   };
   var ptr={pointerId:1,pointerType:'touch',isPrimary:true};
   if(window.PointerEvent){
    fire(PointerEvent,'pointerover',ptr);
    fire(PointerEvent,'pointerdown',ptr);
   }
   fire(MouseEvent,'mousedown',{});
   if(window.PointerEvent)
    fire(PointerEvent,'pointerup',{pointerId:1,pointerType:'touch',isPrimary:true,buttons:0});
   fire(MouseEvent,'mouseup',{buttons:0});
   fire(MouseEvent,'click',{buttons:0,detail:1});
  };
  var dialogNote='';
  if(attempt>=2){
   var dlgs=document.querySelectorAll('[role=dialog],[role=alertdialog],[aria-modal=true]');
   for(var d=0;d<dlgs.length;d++){
    if(!usable(dlgs[d]))continue;
    var bs=dlgs[d].querySelectorAll('button,[role=button]');
    var names=[];
    for(var i=0;i<bs.length;i++){
     var r=usable(bs[i]);if(!r)continue;
     var lab=labOf(bs[i]);names.push(lab.slice(0,16));
     if(/取消|cancel|返回|继续通话|keep talking/i.test(lab))continue;
     if(/挂断|结束|确认|确定|是的|end|confirm|yes|ok/i.test(lab)||lab==='是'){
      pointerSeq(bs[i],r);tried.push(bs[i]);
      return 'attempt='+attempt+' action=confirm-dialog target='+desc(bs[i],r)
       +' dialogBtns=['+names.join('/')+']';
     }
    }
    if(names.length)dialogNote=' dialogSeen=['+names.join('/').slice(0,120)+']';
   }
  }
  var hangRe=/挂断|结束通话|end call|hang up/i;
  var cands=[],rejected=0;
  var cached=window.__nlHangBtn;
  var cr=(cached&&hangRe.test(labOf(cached)))?usable(cached):null;
  if(cr)cands.push({e:cached,r:cr,src:'cached'});
  var btns=document.querySelectorAll('button,[role=button]');
  for(var i=0;i<btns.length;i++){
   if(!hangRe.test(labOf(btns[i])))continue;
   if(cached&&btns[i]===cached)continue;
   var r2=usable(btns[i]);
   if(!r2){rejected++;continue;}
   cands.push({e:btns[i],r:r2,src:'scan'});
  }
  var head=(cands.length&&cands[0].src==='cached')?[cands[0]]:[];
  var rest=cands.slice(head.length)
   .sort(function(a,b){return b.r.width*b.r.height-a.r.width*a.r.height;});
  cands=head.concat(rest);
  var evidence=' cands='+cands.length+' rejected='+rejected
   +' list=['+cands.map(function(c){return c.src+':'+desc(c.e,c.r);}).join(' | ').slice(0,300)+']'
   +dialogNote;
  if(!cands.length)return 'attempt='+attempt+' action=none notfound'+evidence;
  var pick=null,action='';
  if(attempt<=1){pick=cands[0];action='click';}
  else if(attempt===2){pick=cands[0];action='pointer';}
  else{
   for(var i=0;i<cands.length;i++)if(tried.indexOf(cands[i].e)<0){pick=cands[i];break;}
   if(pick)action='pointer-next';else{pick=cands[0];action='pointer-repeat';}
  }
  tried.push(pick.e);
  if(action==='click')pick.e.click();else pointerSeq(pick.e,pick.r);
  return 'attempt='+attempt+' action='+action+' target='+pick.src+':'
   +desc(pick.e,pick.r)+evidence;
 }catch(e){return 'attempt=$attempt err '+e;}
})()
"""

}
