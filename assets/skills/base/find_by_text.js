(function(){
  window.AGENT_BASE = window.AGENT_BASE || {};
  /* 文本 → 元素：返回可复用的选择器 + 中心坐标（选择器只用于回读/复核，点击用坐标） */
  window.AGENT_BASE['find_by_text'] = function(arg){
    var want=(arg||'').trim(); if(!want) return 'ERR need text';
    function path(e){
      var parts=[];
      while(e&&e.nodeType===1&&parts.length<6){
        var s=e.tagName.toLowerCase();
        if(e.id){s+='#'+e.id;parts.unshift(s);break;}
        var cls=(typeof e.className==='string')?e.className.trim().split(/\s+/)[0]:'';
        if(cls)s+='.'+cls;
        var p=e.parentElement;
        if(p){
          var same=0,idx=0;
          for(var i=0;i<p.children.length;i++){
            if(p.children[i].tagName===e.tagName){same++;if(p.children[i]===e)idx=same;}
          }
          if(same>1)s+=':nth-of-type('+idx+')';
        }
        parts.unshift(s); e=p;
      }
      return parts.join(' > ');
    }
    var es=document.querySelectorAll('body *'), best=null, exact=false;
    for(var i=0;i<es.length&&i<4000;i++){
      var e=es[i]; if(e.children.length>3) continue;
      var t=(e.innerText||'').trim(); if(!t) continue;
      if(t===want){best=e;exact=true;break;}
      if(!best&&t.indexOf(want)>=0) best=e;
    }
    if(!best) return 'ERR not found: '+want;
    var b=best.getBoundingClientRect();
    return {sel:path(best),k:best.tagName.toLowerCase(),exact:exact,
            r:[Math.round(b.left+b.width/2),Math.round(b.top+b.height/2)],
            t:(best.innerText||'').trim().slice(0,80)};
  };
})()
