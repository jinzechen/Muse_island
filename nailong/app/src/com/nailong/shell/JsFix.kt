package com.nailong.shell

/**
 * 六问题修复的页面侧小库。判定规矩跟 [FixPolicies] 的纯函数一份数：
 * JS 这边负责在 DOM 里量实物并按同一套分层过滤选，原生侧的纯函数
 * 是规矩的正本，桩测两边都跑，数字对不上桩测先红。
 */
object JsFix {

    /**
     * 有效透明度连乘 + 选源。旧 visSt 只有一刀切，交叉淡化中间两条
     * 都是 0.5 上下、都过线，评分只看几何，轮询撞上过渡就选旧的那条。
     */
    const val AVATAR_LIB = """
try{if(!window.__nlEffOpacity){
window.__nlEffOpacity=function(e){try{
 var n=e,dep=0,o=1;
 while(n&&n.nodeType===1&&dep<7){var cs=getComputedStyle(n);
  if(cs.display==='none'||cs.visibility==='hidden'||cs.visibility==='collapse')return 0;
  var v=parseFloat(cs.opacity||'1');if(isNaN(v))v=1;o*=v;
  n=n.parentElement;dep++;}
 return o;}catch(err){return 0;}};
// 分层过滤+迟滞,数字跟原生 AvatarPick 一份:透明度地板0.05、几何平局0.1、
// 迟滞0.15、在任者跌破0.5不保。全部出局回 null,调用方保留上一条
window.__nlPickAvatar=function(cands,incId){
 var ok=cands.filter(function(c){
  if(c.effOpacity<0.05)return false;
  if(c.isVideo&&(c.paused||c.ended||c.readyState<2))return false;
  return true;});
 if(!ok.length)return null;
 var vids=ok.filter(function(c){return c.isVideo;});
 var pool=vids.length?vids:ok;
 pool=pool.slice().sort(function(a,b){
  var d=b.effOpacity-a.effOpacity;
  if(Math.abs(d)>=0.1)return d>0?1:-1;
  return a.geom-b.geom;});
 var best=pool[0];
 var inc=null;for(var i=0;i<pool.length;i++)if(pool[i].id===incId)inc=pool[i];
 if(!inc||inc.id===best.id)return best;
 return (best.effOpacity-inc.effOpacity>0.15||inc.effOpacity<0.5)?best:inc;};
}}catch(e){}
"""

    /**
     * 认真滚动容器。旧循环把内容溢出但滚不动的祖先也算容器，remain
     * 每爬一层被覆盖，最后留下的 7500 是最外层溢出高度，永远不变小。
     * 真容器 = 祖先里 overflowY 是 auto/scroll 且真溢出的最近一层。
     */
    const val SCROLL_LIB = """
try{if(!window.__nlScroller){
window.__nlScroller=function(anchor){
 var e=anchor;
 for(var d=0;d<14&&e;d++,e=e.parentElement){
  if(!(e.scrollHeight>e.clientHeight+40))continue;
  var oy='';try{oy=getComputedStyle(e).overflowY||'';}catch(x){}
  if(oy==='auto'||oy==='scroll')return e;}
 return null;};
window.__nlScrollerName=function(e){
 if(!e)return '';
 var c=String(e.className||'').split(' ').filter(function(x){return x;}).slice(0,2).join('.');
 return e.tagName.toLowerCase()+(c?'.'+c:'');};
}}catch(e){}
"""
}
