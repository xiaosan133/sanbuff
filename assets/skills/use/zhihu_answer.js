(function(){
  /* 知乎回答编辑器：聚焦 contenteditable 后交给 base 的 fill_field 写入 */
  var t = window.AGENT_ARG || "";
  if (!t) return "ERR need text";
  var ed = document.querySelector("[contenteditable=true]");
  if (!ed) return "ERR no editor";
  ed.focus();
  return window.AGENT_BASE.fill_field(t);
})()
