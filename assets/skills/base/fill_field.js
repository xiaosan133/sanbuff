(function(){
  window.AGENT_BASE = window.AGENT_BASE || {};
  /* 写入当前输入框/富文本编辑器（先清空）：INPUT/TEXTAREA 走原生 setter，
     contenteditable 走 execCommand('insertText') */
  window.AGENT_BASE['fill_field'] = function(arg){
    var t=arg||''; if(!t) return 'ERR need text';
    var cands=[document.activeElement].concat(Array.prototype.slice.call(
        document.querySelectorAll('[contenteditable=true],textarea,input[type=text]')));
    var el=null;
    for(var i=0;i<cands.length;i++){
      var e=cands[i]; if(!e) continue;
      if(e.isContentEditable||e.tagName==='TEXTAREA'||e.tagName==='INPUT'){el=e;break;}
    }
    if(!el) return 'ERR no editable';
    el.focus();
    if(el.isContentEditable){
      var r=document.createRange();r.selectNodeContents(el);
      var s=window.getSelection();s.removeAllRanges();s.addRange(r);
      var ok=false;try{ok=document.execCommand('insertText',false,t);}catch(e){}
      if(!ok)el.textContent=t;
      el.dispatchEvent(new Event('input',{bubbles:true}));
      return 'ok:editable:'+(el.innerText||'').length;
    }
    var p=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
    var d=Object.getOwnPropertyDescriptor(p,'value');
    if(d&&d.set)d.set.call(el,t);else el.value=t;
    el.dispatchEvent(new Event('input',{bubbles:true}));
    el.dispatchEvent(new Event('change',{bubbles:true}));
    return 'ok:value:'+el.value.length;
  };
})()
