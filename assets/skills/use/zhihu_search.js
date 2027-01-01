(function(){
  var q = window.AGENT_ARG || "";
  if (!q) return "ERR need query";
  location.href = "https://www.zhihu.com/search?q=" + encodeURIComponent(q);
  return "ok:goto-search";
})()
