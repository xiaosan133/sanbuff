(function(){
  window.AGENT_BASE = window.AGENT_BASE || {};
  /* 按文本点任意元素（含 div/span；先精确匹配，再包含匹配） */
  window.AGENT_BASE['click_text'] = function(arg){
    var want=(arg||'').trim(); if(!want) return 'ERR need text';
    var es=document.querySelectorAll('body *'), exact=null, loose=null;
    for(var i=0;i<es.length&&i<4000;i++){
      var e=es[i]; if(e.children.length>3) continue;
      var t=(e.innerText||'').trim(); if(!t) continue;
      if(t===want){exact=e;break;}
      if(!loose&&t.indexOf(want)>=0) loose=e;
    }
    var el=exact||loose; if(!el) return 'ERR not found: '+want;
    try{el.click();}catch(e){}
    return 'ok:'+el.tagName+(exact?'':'~');
  };
})()
