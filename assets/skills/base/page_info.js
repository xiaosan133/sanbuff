(function(){
  window.AGENT_BASE = window.AGENT_BASE || {};
  /* 页面信息压缩：标题/地址/可视交互元素（带中心坐标）/正文摘要 */
  window.AGENT_BASE['page_info'] = function(arg){
    var lim = parseInt(arg || '40', 10); if (!(lim > 0)) lim = 40;
    function rc(e){var b=e.getBoundingClientRect();return [Math.round(b.left+b.width/2),Math.round(b.top+b.height/2)];}
    function vis(e){var b=e.getBoundingClientRect();return b.width>0&&b.height>0&&b.bottom>0&&b.right>0&&b.top<innerHeight&&b.left<innerWidth;}
    var items=[];
    var es=document.querySelectorAll('a[href],button,[role=button],input,textarea,[contenteditable=true]');
    for(var i=0;i<es.length&&items.length<lim;i++){
      var e=es[i]; if(!vis(e)) continue;
      var t=(e.innerText||e.value||e.getAttribute('aria-label')||e.getAttribute('placeholder')||'').trim().slice(0,60);
      if(!t && e.tagName!=='INPUT') continue;
      items.push({t:t,k:e.tagName.toLowerCase(),r:rc(e)});
    }
    var body=document.body?document.body.innerText:'';
    body=body.replace(/\s+/g,' ').slice(0,800);
    return {url:location.href,title:document.title,w:innerWidth,h:innerHeight,
            scrollY:Math.round(window.scrollY),items:items,text:body};
  };
})()
