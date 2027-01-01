(function(){
  var n = parseInt(window.AGENT_ARG || "0", 10) || 0;
  var as = document.querySelectorAll("a[href*='/question/']");
  var seen = {}, qs = [];
  for (var i = 0; i < as.length && qs.length < 50; i++) {
    var h = as[i].href || "";
    var m = h.match(/question\/(\d+)/);
    if (!m || seen[m[1]]) continue;
    seen[m[1]] = 1; qs.push(as[i]);
  }
  if (!qs[n]) return "ERR no question #" + n + " (found " + qs.length + ")";
  qs[n].click();
  return "ok:clicked-" + n + "/" + qs.length;
})()
