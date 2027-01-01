(function(){
  var want = (window.AGENT_ARG || "").trim();
  var es = document.querySelectorAll("button,[role=button]");
  for (var i = 0; i < es.length; i++) {
    var t = (es[i].innerText || "").trim();
    if (!t) continue;
    if (want && t.indexOf(want) >= 0) { es[i].click(); return "ok:" + t; }
    if (!want && (t === "发布" || t === "发布回答")) { es[i].click(); return "ok:" + t; }
  }
  return "ERR publish button not found";
})()
