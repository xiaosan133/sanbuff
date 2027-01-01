package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;

import com.sanbuff.sdk.virtual.capture.NetCdp;

import com.sanbuff.sdk.virtual.capture.NetSpy;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.sanbuff.sdk.ai.agent.AgentSkillStore;
import com.sanbuff.sdk.ai.agent.TaskRuntime;
import com.sanbuff.sdk.ai.agent.VirtualTaskBackend;
import com.sanbuff.sdk.ai.agent.AgentRuntime;

/**
 * 内置浏览器侧的 AI 执行器：观测走 DOM probe，动作直接 evaluateJavascript。
 * 与虚拟目标用的 AgentHub/AgentLlm 并存，由界面上的「目标」切换决定走哪边。
 *
 * 所有方法都会 post 到主线程调 evaluateJavascript 并等待，**必须在后台线程调用**。
 */
public final class BrowserAgent {
    private static final long JS_TIMEOUT = 8000;

    static final String PROBE =
            "(function(){"
            + "function rc(e){var b=e.getBoundingClientRect();"
            + "return [Math.round(b.left+b.width/2+window.scrollX),"
            + "Math.round(b.top+b.height/2+window.scrollY)];}"
            + "var links=[];var as=document.querySelectorAll('a[href]');"
            + "for(var i=0;i<as.length&&links.length<40;i++){"
            + "var t=(as[i].innerText||'').trim().slice(0,60);"
            + "if(t)links.push({t:t,h:as[i].getAttribute('href'),r:rc(as[i])});}"
            + "var btns=[];var bs=document.querySelectorAll('button,[role=button]');"
            + "for(var i=0;i<bs.length&&btns.length<25;i++){"
            + "var t=(bs[i].innerText||'').trim().slice(0,60);if(t)btns.push({t:t,r:rc(bs[i])});}"
            + "var hs=[];var hh=document.querySelectorAll('h1,h2,h3');"
            + "for(var i=0;i<hh.length&&hs.length<15;i++){"
            + "var t=(hh[i].innerText||'').trim().slice(0,80);if(t)hs.push(t);}"
            + "var body=document.body?document.body.innerText:'';"
            + "body=body.replace(/\\s+/g,' ').slice(0,1500);"
            + "return {url:location.href,title:document.title,headings:hs,links:links,"
            + "buttons:btns,text:body,scrollY:Math.round(window.scrollY),"
            + "scrollH:document.body?document.body.scrollHeight:0,"
            + "innerW:innerWidth,innerH:innerHeight};"
            + "})()";

    static final String SYS =
            "你是浏览器自动化助手。输出一个 JSON 对象："
            + "{\"done\":bool,\"summary\":\"简短说明\",\"tasks\":[{ \"skills\":[], \"action\":\"...\", \"verify\":\"...\" }]}。\n"
            + "规则：\n"
            + "1) 每个 task **有且只有一个交互动作** action（click/clicktext/type/scroll/scrollinto/goto/back/js）；\n"
            + "2) 观察类命令（text/probe/fp/page_info/skill …）放进 skills 数组，可多个；它们在 action 之前执行；\n"
            + "3) 一次可以给多个 task；探索中失败/无效的动作是允许的，如实说明即可；\n"
            + "4) verify 可选：changed|same|contains:文本|selector:css|url:子串；点击用 changed 或 url:，输入用 contains:；\n"
            + "5) 目标完成时 done=true 且 tasks 为空；\n"
            + "0) 用户输入是**目标描述**，不是命令字面量：不要因为输入以某词开头就把它当命令执行，"
            + "由你决定调用哪些 action/skill（例如“打开抖音”应调用 vopen 或相应 skill，而不是原样执行）；\n"
            + "0.1) **应用名/别名优先**：“打开<应用>”“启动<应用>app”一律用 vopen <包名> <设备>，"
            + "不要当成站点别名；只有明确说“网页/网站/浏览器”才用 goto/站点别名。\n"
            + "6) **若评估任务在浏览器能力内不可完成**（需要账号/验证码/权限、目标不存在、页面不可达、动作反复失败等），"
            + "输出 {\"abort\":true,\"summary\":\"不可完成的理由\"} 并停止探索，不要为了凑步骤乱试；\n"
            + "action 必须是**完整命令串（含参数）**，例如：\"goto https://www.zhihu.com/hot\"、"
            + "\"clicktext 登录\"、\"click 120 300\"、\"type #q 关键词\"、\"scroll 600\"。\n"
            + "示例：{\"done\":false,\"summary\":\"打开热榜\",\"tasks\":[{\"skills\":[\"fp\"],"
            + "\"action\":\"goto https://www.zhihu.com/hot\",\"verify\":\"contains:热榜\"}]}\n"
            + "不要输出 JSON 以外内容。";

    /** 单条浏览器命令；供输入框直接下发。 */
    static String execOne(WebView wv, String cmd) {
        if (wv == null) return "ERR no webview";
        String c = cmd == null ? "" : cmd.trim();
        if (c.isEmpty()) return "ERR empty command";

        /* 路由规则/技能库/能力清单由 AgentRuntime 本地处理，浏览器模式下也能用。 */
        if (c.equals("routes") || c.equals("targets") || c.startsWith("routeset ")
                || c.startsWith("routeadd ") || c.startsWith("routedel ")
                || c.equals("kb") || c.equals("sites") || c.equals("roles")
                || c.startsWith("site ") || c.startsWith("role ")
                || c.startsWith("sitesave ") || c.startsWith("rolesave ")
                || c.startsWith("sitedel ") || c.startsWith("roledel ")
                || c.equals("skills") || c.startsWith("skills ")
                || c.startsWith("skillget ") || c.startsWith("skillmeta ")
                || c.startsWith("skillsave ") || c.startsWith("skilldel ")
                || c.equals("quickmenu") || c.startsWith("quickmenu ")
                || c.equals("caps") || c.startsWith("caps ")
                || c.equals("session") || c.equals("sessionclear")) {
            return AgentRuntime.exec(c);
        }

        if (c.equals("task") || c.startsWith("task ")) {
            String rest = c.length() > 5 ? c.substring(5).trim() : "";
            String[] toks = rest.split("\\s+");
            String role = null;
            String planName = null;
            String saveName = null;
            String target = null;
            boolean allowAuto = true;
            long budget = 180000L;          /* 墙钟预算；超时停在 timeout，可 taskresume */
            int steps = 10;                 /* 默认步数；上限 30 */
            int ti = 0;
            for (; ti < toks.length; ti++) {
                String t = toks[ti];
                if ("--role".equals(t) && ti + 1 < toks.length) { role = toks[++ti]; continue; }
                if ("--max".equals(t) && ti + 1 < toks.length) {
                    try { budget = Math.max(10, Integer.parseInt(toks[++ti])) * 1000L; }
                    catch (Throwable ignored) { }
                    continue;
                }
                if ("--no-plan".equals(t)) { allowAuto = false; continue; }
                if ("--target".equals(t) && ti + 1 < toks.length) { target = toks[++ti]; continue; }
                if ("--plan".equals(t) && ti + 1 < toks.length) { planName = toks[++ti]; continue; }
                if ("--save".equals(t) && ti + 1 < toks.length) { saveName = toks[++ti]; continue; }
                if ("--steps".equals(t) && ti + 1 < toks.length) {
                    try { steps = Math.max(1, Math.min(30, Integer.parseInt(toks[++ti]))); }
                    catch (Throwable ignored) { }
                    continue;
                }
                if (ti == 0 && t.matches("\\d{1,2}")) {
                    try { steps = Math.max(1, Math.min(30, Integer.parseInt(t))); }
                    catch (Throwable ignored) { }
                    continue;
                }
                break;
            }
            StringBuilder g = new StringBuilder();
            for (int i = ti; i < toks.length; i++) {
                if (g.length() > 0) g.append(' ');
                g.append(toks[i]);
            }
            String goal = g.toString().trim();
            if (goal.isEmpty() && (planName == null || planName.isEmpty()))
                return "ERR 用法: task [--role 角色] [--max 秒] [--steps N] [N] [--plan 计划] [--save 名字] <目标>";
            return TaskRuntime.run(backendFor(wv, target), goal, role, steps, budget,
                    null, planName, saveName, allowAuto);
        }
        /* 宿主本地命令（模型可直接调用）：打开应用 / 自杀 / 能力文档 */
        if (c.equals("vopen") || c.startsWith("vopen ")) return AgentRuntime.exec(c);
        if (c.equals("showbrowser")) return AgentRuntime.exec(c);
        /* 抓包命令发往虚拟目标（cap 的数据在目标进程里；浏览器后端只做转发） */
        if (c.equals("cap") || c.startsWith("cap ")) return AgentRuntime.exec(c);
        if (c.equals("lua") || c.startsWith("lua ")) return AgentRuntime.exec(c);   /* 内联 Lua → 虚拟目标 */
        if (c.equals("suicide") || c.equals("exit")) return AgentRuntime.exec(c);
        if (c.equals("dumps") || c.startsWith("dumps ")
                || c.equals("dumpget") || c.startsWith("dumpget ")
                || c.equals("dumpsclear")) return AgentRuntime.exec(c);
        if (c.equals("apidoc") || c.startsWith("apidoc ")) return AgentRuntime.exec(c);
        if (c.equals("shell") || c.startsWith("shell ")) return AgentRuntime.exec(c);
        if (c.equals("probe") || c.equals("page")) {
            return evalJs(wv, PROBE, JS_TIMEOUT);
        }
        if (c.equals("fp")) return fpJson(wv);
        if (c.startsWith("netlog")) {
            int n = 0;
            String kind = null;
            String rest = c.substring(6).trim();
            if (!rest.isEmpty()) {
                String[] t = rest.split("\\s+");
                try { n = Integer.parseInt(t[0]); } catch (Throwable ignored) { }
                if (t.length > 1) kind = t[1];
            }
            return NetSpy.dump(n, kind);
        }
        if (c.startsWith("fetchurl ")) {
            /* 用法: fetchurl <url> [maxBytes]
             * 在页面上下文里 fetch（带 cookie/同源凭据），结果先落到 window.__vd_fetch，
             * 再轮询取回（WebView.evaluateJavascript 不 await Promise）。 */
            String rest = c.substring(9).trim();
            int sp = rest.indexOf(' ');
            String u = sp > 0 ? rest.substring(0, sp) : rest;
            int max = 4000;
            if (sp > 0) { try { max = Integer.parseInt(rest.substring(sp + 1).trim()); } catch (Throwable ignored) { } }
            if (u.isEmpty()) return "ERR 用法: fetchurl <url> [maxBytes]";
            if (max <= 0 || max > 65536) max = 65536;
            String start = "window.__vd_fetch={done:false,status:0,body:'',err:''};"
                    + "fetch(" + q(u) + ",{credentials:'include'}).then(r=>{window.__vd_fetch.status=r.status;"
                    + "return r.text();}).then(t=>{window.__vd_fetch.body=t.length>" + max
                    + "?t.slice(0," + max + "):t;window.__vd_fetch.done=true;})"
                    + ".catch(e=>{window.__vd_fetch.err=''+e;window.__vd_fetch.done=true;});"
                    + "'started'";
            evalJs(wv, "(function(){" + start + "})()", 4000);
            return waitFetch(wv);
        }
        if (c.startsWith("posturl ")) {
            /* posturl <url> <body> [contentType]：页面上下文发 POST（带 cookie/同源） */
            String rest = c.substring(8).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: posturl <url> <body> [contentType]";
            String u = rest.substring(0, sp);
            String tail = rest.substring(sp + 1).trim();
            String ctype = "application/json";
            int sp2 = tail.indexOf(' ');
            if (sp2 > 0 && tail.substring(sp2 + 1).trim().contains("/")) {
                ctype = tail.substring(sp2 + 1).trim();
                tail = tail.substring(0, sp2);
            }
            String body = tail;
            String js = "window.__vd_fetch={done:false,status:0,body:'',err:''};"
                    + "fetch(" + q(u) + ",{method:'POST',credentials:'include',"
                    + "headers:{'Content-Type':" + q(ctype) + "},body:" + q(body) + "})"
                    + ".then(r=>{window.__vd_fetch.status=r.status;return r.text();})"
                    + ".then(t=>{window.__vd_fetch.body=t.length>4000?t.slice(0,4000):t;"
                    + "window.__vd_fetch.done=true;})"
                    + ".catch(e=>{window.__vd_fetch.err=''+e;window.__vd_fetch.done=true;});'started'";
            evalJs(wv, "(function(){" + js + "})()", 4000);
            return waitFetch(wv);
        }
        if (c.startsWith("netjson")) {
            int n = 60;
            String rest = c.substring(7).trim();
            if (!rest.isEmpty()) { try { n = Integer.parseInt(rest); } catch (Throwable ignored) { } }
            return NetSpy.json(n);
        }
        if (c.startsWith("netreq")) {
            int n = 60;
            String rest = c.substring(6).trim();
            if (!rest.isEmpty()) { try { n = Integer.parseInt(rest); } catch (Throwable ignored) { } }
            if (n <= 0 || n > 200) n = 200;
            String r = evalJs(wv, "(window.__vd_req?JSON.stringify(window.__vd_req.slice(-"
                    + n + ")):'[]')", 6000);
            if (r == null) return "ERR no result";
            r = r.replace("\\\"", "\"");
            if (r.startsWith("\"") && r.endsWith("\"")) r = r.substring(1, r.length() - 1);
            r = r.replace("\\n", "\n").replace("\\\"", "\"");
            return "#netreq\n" + r;
        }
        if (c.startsWith("netcdp")) {
            int n = 0;
            String rest = c.substring(6).trim();
            if (!rest.isEmpty()) { try { n = Integer.parseInt(rest); } catch (Throwable ignored) { } }
            return NetCdp.dump(n);
        }
        if (c.startsWith("vprobe ")) {
            String t = c.substring(7).trim();
            String key = AgentRuntime.resolveTarget(t);
            com.sanbuff.Sdk.TaskBackend be = new VirtualTaskBackend(key == null || key.isEmpty() ? t : key);
            return be.probe();
        }
        if (c.startsWith("vshotpx ")) {
            String target = c.substring(8).trim();
            if (target.isEmpty()) return "ERR 用法: vshotpx <目标>";
            android.content.Context ctx = com.sanbuff.sdk.virtual.VApp.getAppContext();
            if (ctx == null) return "ERR no context";
            java.io.File d = new java.io.File(ctx.getFilesDir(), "shots");
            if (!d.exists()) d.mkdirs();
            String name = "shotpx_" + System.currentTimeMillis() + ".png";
            String path = new java.io.File(d, name).getAbsolutePath();
            String r = backendFor(wv, target).exec("shotpx " + path);
            return r + " | " + name;
        }
        if (c.startsWith("vshot ")) {
            String rest = c.substring(6).trim();
            String[] toks = rest.split("\\s+");
            String target = toks.length > 0 ? toks[0] : "";
            if (target.isEmpty()) return "ERR 用法: vshot <目标> [x y w h]";
            android.content.Context ctx = com.sanbuff.sdk.virtual.VApp.getAppContext();
            if (ctx == null) return "ERR no context";
            java.io.File d = new java.io.File(ctx.getFilesDir(), "shots");
            if (!d.exists()) d.mkdirs();
            String name = "shot_" + System.currentTimeMillis() + ".png";
            StringBuilder sc = new StringBuilder("shot ")
                    .append(new java.io.File(d, name).getAbsolutePath());
            for (int i = 1; i < toks.length; i++) sc.append(' ').append(toks[i]);
            String r = backendFor(wv, target).exec(sc.toString());
            return r + " | " + name;
        }
        if (c.startsWith("vfp ")) {
            String t = c.substring(4).trim();
            String key = AgentRuntime.resolveTarget(t);
            com.sanbuff.Sdk.TaskBackend be = new VirtualTaskBackend(key == null || key.isEmpty() ? t : key);
            JSONObject f = be.fp();
            return f == null ? "ERR fp null" : f.toString();
        }
        if (c.equals("waitidle") || c.startsWith("waitidle ")) {
            long quiet = 350, max = 4000;
            String rest = c.length() > 8 ? c.substring(8).trim() : "";
            String[] toks = rest.isEmpty() ? new String[0] : rest.split("\\s+");
            try {
                if (toks.length > 0) quiet = Long.parseLong(toks[0]);
                if (toks.length > 1) max = Long.parseLong(toks[1]);
            } catch (Throwable ignored) { }
            JSONObject f = settleWeb(wv, quiet, max);
            return f == null ? "ERR fp null" : "ok:" + f.optString("h") + ":" + f.optInt("n");
        }
        if (c.equals("templates")) return TaskRuntime.templateList();
        if (c.startsWith("templateget ")) {
            JSONObject t = TaskRuntime.templateGet(c.substring(12).trim());
            return t == null ? "ERR no template" : t.toString();
        }
        if (c.startsWith("templatedel ")) return TaskRuntime.templateDel(c.substring(12).trim());
        if (c.equals("plan list")) return TaskRuntime.planList();
        if (c.equals("plan test") || c.startsWith("plan test ")) {
            String rest = c.length() > 9 ? c.substring(9).trim() : "";
            String[] toks = rest.isEmpty() ? new String[0] : rest.split("\\s+");
            String nm = null, target = null;
            for (int i = 0; i < toks.length; i++) {
                if ("--target".equals(toks[i]) && i + 1 < toks.length) { target = toks[++i]; continue; }
                if (nm == null) nm = toks[i];
            }
            if (nm == null || nm.isEmpty()) return "ERR 用法: plan test <名字> [--target 目标]";
            com.sanbuff.Sdk.TaskBackend be = target != null ? backendFor(wv, target)
                    : backendById(wv, TaskRuntime.planGet(nm) == null ? ""
                    : TaskRuntime.planGet(nm).optString("backend", ""));
            return TaskRuntime.planSelfTest(be, nm, TaskRuntime.TEST_ROUNDS).toString();
        }
        if (c.startsWith("plan get ")) return planJson(TaskRuntime.planGet(c.substring(9).trim()));
        if (c.startsWith("plan del ")) return TaskRuntime.planDel(c.substring(9).trim());
        if (c.startsWith("plan export ")) return TaskRuntime.planExport(c.substring(12).trim());
        if (c.startsWith("plan literal ")) {
            String rest = c.substring(13).trim();
            int sp = rest.indexOf(' ');
            return TaskRuntime.planSaveLiteral(sp > 0 ? rest.substring(0, sp) : rest,
                    sp > 0 ? rest.substring(sp + 1).trim() : "");
        }
        if (c.startsWith("plan generalize ")) {
            String rest = c.substring(16).trim();
            int sp = rest.indexOf(' ');
            return TaskRuntime.planSaveGeneralized(new BrowserTaskBackend(wv),
                    sp > 0 ? rest.substring(sp + 1).trim() : "",
                    sp > 0 ? rest.substring(0, sp) : rest);
        }
        if (c.startsWith("plan save ")) {
            String rest = c.substring(10).trim();
            String[] toks = rest.split("\\s+");
            String nm = null, runId = null, target = null;
            for (int i = 0; i < toks.length; i++) {
                if ("--target".equals(toks[i]) && i + 1 < toks.length) { target = toks[++i]; continue; }
                if (nm == null) { nm = toks[i]; continue; }
                if (runId == null) runId = toks[i];
            }
            if (nm == null || nm.isEmpty())
                return "ERR 用法: plan save <名字> [runid] [--target 目标]";
            com.sanbuff.Sdk.TaskBackend be;
            if (target != null) {
                be = backendFor(wv, target);
            } else if (runId != null) {
                JSONObject run = TaskRuntime.loadRun(runId);
                be = backendById(wv, run == null ? "" : run.optString("backend", ""));
            } else {
                be = new BrowserTaskBackend(wv);
            }
            return TaskRuntime.planSaveGeneralized(be, nm, runId == null ? "" : runId);
        }
        if (c.startsWith("plan run ")) {
            String rest = c.substring(9).trim();
            String[] toks = rest.split("\\s+");
            String nm = null, target = null;
            StringBuilder args = new StringBuilder();
            for (int i = 0; i < toks.length; i++) {
                if ("--target".equals(toks[i]) && i + 1 < toks.length) { target = toks[++i]; continue; }
                if (nm == null) { nm = toks[i]; continue; }
                if (args.length() > 0) args.append(' ');
                args.append(toks[i]);
            }
            if (nm == null || nm.isEmpty()) return "ERR 用法: plan run <名字> [参数...] [--target 目标]";
            com.sanbuff.Sdk.TaskBackend be;
            if (target != null) {
                be = backendFor(wv, target);
            } else {
                JSONObject plan = TaskRuntime.planGet(nm);
                be = backendById(wv, plan == null ? "" : plan.optString("backend", ""));
            }
            return TaskRuntime.planRun(be, nm, args.toString());
        }
        if (c.startsWith("plansave ")) {
            String rest = c.substring(9).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: plansave <名字> <json>";
            try {
                JSONObject o = new JSONObject(rest.substring(sp + 1).trim());
                if (!o.has("name")) o.put("name", rest.substring(0, sp));
                return TaskRuntime.planPut(o) ? "ok" : "ERR save";
            } catch (Throwable t) {
                return "ERR json: " + t;
            }
        }
        if (c.startsWith("step ")) {
            String rest = c.substring(5).trim();
            String target = null;
            if (rest.startsWith("--target ")) {
                int sp = rest.indexOf(' ', 9);
                target = sp > 0 ? rest.substring(9, sp) : rest.substring(9);
                rest = sp > 0 ? rest.substring(sp + 1).trim() : "";
            }
            if (rest.isEmpty()) return "ERR 用法: step [--target 目标] <动作>";
            return TaskRuntime.runSingleTask(backendFor(wv, target), rest);
        }
        if (c.startsWith("goto ") || c.startsWith("navigate ")) {
            String url = c.substring(c.indexOf(' ') + 1).trim();
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                String mapped = VdeskKb.resolveSite(url);       /* 网址导航：别名/关键词 → URL */
                if (mapped != null) return loadAndWait(wv, mapped);
            }
            return loadAndWait(wv, url);
        }
        if (c.startsWith("clicktext ")) {
            String t = c.substring(10).trim();
            /* 打分选择：文本精确匹配 > 可导航(<a href>) > 文本更短；点击后若 900ms 内没跳转且是链接，
             * 直接 location.href（SPA 里某些 click 不触发导航，知乎搜索结果页实测踩过）。 */
            String js = "(function(){var t=" + q(t) + ";"
                    + "var es=document.querySelectorAll('a[href],button,[role=button]');"
                    + "var best=null,bs=-1;"
                    + "for(var i=0;i<es.length;i++){var e=es[i];var r=e.getBoundingClientRect();"
                    + "if(!(r.width>0&&r.height>0))continue;"
                    + "var s=(e.innerText||e.getAttribute('aria-label')||'').replace(/\\s+/g,' ').trim();"
                    + "if(!s||s.indexOf(t)<0)continue;"
                    + "var sc=0;if(s===t)sc+=10;if(e.tagName==='A'&&e.href)sc+=5;"
                    + "sc-=Math.min(5,Math.floor(s.length/40));"
                    + "if(sc>bs){bs=sc;best=e;}}"
                    + "if(!best)return 'ERR 未找到文本 '+t+'（先 probe 看页面文本，或换更短的关键词/用 click 坐标）';"
                    + "var href=(best.tagName==='A')?best.href:'';var before=location.href;"
                    + "try{best.click();}catch(e){}"
                    + "if(href)setTimeout(function(){if(location.href===before)location.href=href;},900);"
                    + "return 'true:'+best.tagName.toLowerCase()+(href?(' '+href.slice(0,80)):'');})()";
            return evalJs(wv, js, JS_TIMEOUT);
        }
        if (c.startsWith("scroll ")) {
            String v = c.substring(7).trim();
            int dy;
            if ("down".equals(v)) dy = 600;
            else if ("up".equals(v)) dy = -600;
            else {
                try {
                    dy = Integer.parseInt(v);
                } catch (Throwable t) {
                    return "ERR 用法: scroll <像素|down|up>";
                }
            }
            return evalJs(wv, "(function(){window.scrollBy(0," + dy
                    + ");return window.scrollY;})()", JS_TIMEOUT);
        }
        if (c.startsWith("scrollinto ")) {
            String key = c.substring(11).trim();
            String js = "(function(){var k=" + q(key) + ";var e=null;"
                    + "try{e=document.querySelector(k);}catch(x){}"
                    + "if(!e){var es=document.querySelectorAll('body *');"
                    + "for(var i=0;i<es.length&&i<4000;i++){var t=(es[i].innerText||'').trim();"
                    + "if(t&&t.indexOf(k)>=0&&es[i].children.length<=3){e=es[i];break;}}}"
                    + "if(!e)return 'ERR not found';"
                    + "e.scrollIntoView({block:'center',inline:'center'});"
                    + "var r=e.getBoundingClientRect();return 'ok:'+Math.round(r.top);})()";
            return evalJs(wv, js, JS_TIMEOUT);
        }
        if (c.equals("back")) {
            wv.post(new BackTask(wv));
            waitReady(wv, 10000);
            return "ok";
        }
        if (c.equals("tasklist")) return TaskRuntime.list(10);
        if (c.startsWith("taskget ")) return TaskRuntime.get(c.substring(8).trim());
        if (c.startsWith("taskevents ")) return TaskRuntime.eventsOf(c.substring(11).trim(), 200);
        if (c.startsWith("taskdel ")) return TaskRuntime.del(c.substring(8).trim());
        if (c.equals("taskcancel")) { TaskRuntime.cancel(); return "ok"; }
        if (c.equals("taskresume") || c.startsWith("taskresume ")) {
            String rest = c.length() > 10 ? c.substring(10).trim() : "";
            String[] toks = rest.isEmpty() ? new String[0] : rest.split("\\s+");
            long budget = 180000L;          /* 续跑给一份新预算 */
            String id = "";
            String target = null;
            for (int i = 0; i < toks.length; i++) {
                if ("--target".equals(toks[i]) && i + 1 < toks.length) { target = toks[++i]; continue; }
                if ("--max".equals(toks[i]) && i + 1 < toks.length) {
                    try { budget = Math.max(10, Integer.parseInt(toks[++i])) * 1000L; }
                    catch (Throwable ignored) { }
                } else if (id.isEmpty()) {
                    id = toks[i];
                }
            }
            if (id.isEmpty()) id = TaskRuntime.lastUnfinished();
            if (id == null || id.isEmpty()) return "ERR 没有可续跑的 run";
            JSONObject t = TaskRuntime.loadRun(id);
            if (t == null) return "ERR no run: " + id;
            return TaskRuntime.run(backendFor(wv, target), t.optString("goal"), t.optString("role"),
                    t.optInt("max_tasks", 10), budget, id, null, null, false);
        }
        if (c.startsWith("type ")) {
            String rest = c.substring(5).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: type <css选择器> <文本>";
            return typeInto(wv, rest.substring(0, sp).trim(), rest.substring(sp + 1));
        }
        if (c.startsWith("click ")) {
            String rest = c.substring(6).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: click <x> <y>";
            try {
                return clickAt(wv, Integer.parseInt(rest.substring(0, sp).trim()),
                        Integer.parseInt(rest.substring(sp + 1).trim()));
            } catch (Throwable t) {
                return "ERR 用法: click <x> <y>";
            }
        }
        if (c.startsWith("waitfor ")) return waitFor(wv, c.substring(8).trim());
        if (c.startsWith("text ")) {
            String sel = c.substring(5).trim();
            if (sel.isEmpty()) return "ERR 用法: text <css选择器>";
            return evalJs(wv, "(function(){var e;try{e=document.querySelector(" + q(sel)
                    + ");}catch(x){return 'ERR selector';}if(!e)return 'ERR no element';"
                    + "var t=(e.innerText||e.value||e.textContent||'').trim();"
                    + "return t.slice(0,4000);})()", JS_TIMEOUT);
        }
        if (c.startsWith("skill ")) {
            String rest = c.substring(6).trim();
            int sp = rest.indexOf(' ');
            String name = sp > 0 ? rest.substring(0, sp) : rest;
            String arg = sp > 0 ? rest.substring(sp + 1) : "";
            return runSkill(wv, name, arg);
        }
        if (c.startsWith("js ")) return evalJs(wv, c.substring(3), JS_TIMEOUT);
        return "ERR 浏览器后端不认这个命令（" + c.split(" ")[0] + "）。"
                + "可用：goto/clicktext/click/type/scroll/scrollinto/back/waitfor/text/probe/fp/waitidle/js/skill/task/plan；"
                + "插件能力用 mcp__plugin__* 工具与插件自报文档；"
                + "打开应用用 vopen，能力细节见 apidoc。";
    }

    /** cap 转发：没有运行中的目标时给出可操作指引（而不是让模型反复试）。 */
    private static String capForward(String c) {
        String r = AgentRuntime.exec(c);
        if (r == null) return "ERR cap 无返回";
        if (r.contains("执行器未注册") || r.contains("no executor")) {
            StringBuilder sb = new StringBuilder(
                    "ERR 当前没有运行中的虚拟目标。标准步骤：");
            sb.append("① vopen <应用名>（可用：");
            int n = 0;
            try {
                for (AppInfo a : AppRepository.get().getApps()) {
                    if (n++ >= 8) break;
                    sb.append(n > 1 ? "、" : "").append(a.label);
                }
            } catch (Throwable ignored) { }
            sb.append("）；② 等目标注册；③ 按插件自报文档使用对应插件工具。");
            return sb.toString();
        }
        return r;
    }

    /** 运行技能。分类：base = 通用底座（发布后基本稳定）；use = 站点/业务技能（动态维护）；
     *  tools（预留）= 本质也是 base 的一类。
     *  **use 可以调 base，base 调不到 use**：跑 use 时先把全部 base 定义注入 `window.AGENT_BASE`，
     *  跑 base 时页面里只有 base 自己的代码（不存在任何 use 实现）。 */
    static String runSkill(WebView wv, String name, String arg) {
        int version = 0;
        int at = name.lastIndexOf('@');
        if (at > 0) {
            try { version = Integer.parseInt(name.substring(at + 1)); } catch (Throwable ignored) { }
            name = name.substring(0, at);
        }
        com.sanbuff.sdk.ai.agent.ResolvedSkill sk = AgentSkillStore.resolve(name, version);
        if (sk == null) return "ERR 技能不可用（本地无且拉取失败）: " + name;
        String pf = sk.platform();
        if (!"browser".equals(pf) && !"any".equals(pf))
            return "ERR 技能平台不符: " + name + "（platform=" + pf + "）";
        String code = sk.code;
        if (code == null) return "ERR no skill: " + name;
        String kind = sk.meta.optString("kind", "use");
        StringBuilder js = new StringBuilder();
        js.append("window.AGENT_ARG=").append(q(arg)).append(";");
        js.append("window.AGENT_BASE=window.AGENT_BASE||{};");
        String[] bases = AgentSkillStore.namesOfKind("base");
        for (String b : bases) {
            String bc = AgentSkillStore.readCode(b);
            if (bc != null && bc.length() > 0) js.append("\ntry{").append(bc).append("}catch(e){}");
        }
        if ("base".equals(kind)) {
            js.append("\n(function(){try{return window.AGENT_BASE[").append(q(name))
              .append("](window.AGENT_ARG);}catch(e){return 'ERR '+e}})()");
        } else {
            js.append("\n(function(){try{return (").append(code)
              .append(");}catch(e){return 'ERR '+e}})()");
        }
        return evalJs(wv, js.toString(), JS_TIMEOUT);
    }

    /* ---------------- 同步 JS / 页面等待 ---------------- */

    /** 轮询 window.__vd_fetch（WebView 不 await Promise，只能两段式）。 */
    private static String waitFetch(WebView wv) {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            String r = evalJs(wv, "(window.__vd_fetch&&window.__vd_fetch.done)?"
                    + "JSON.stringify(window.__vd_fetch):''", 4000);
            if (r != null && r.length() > 2 && !"null".equals(r)) {
                r = r.replace("\\\"", "\"");
                if (r.startsWith("\"") && r.endsWith("\"")) r = r.substring(1, r.length() - 1);
                return r.replace("\\n", "\n").replace("\\\"", "\"");
            }
            try { Thread.sleep(200); } catch (InterruptedException e) { break; }
        }
        return "ERR fetch timeout";
    }

    /** 把浏览器 WebView 画成 PNG（主线程执行，阻塞等待）。 */
    public static String screenshot(WebView wv, java.io.File out) {
        if (wv == null || out == null) return "ERR no webview";
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        final String[] res = new String[]{"ERR"};
        wv.post(new ShotTask(wv, out, latch, res));
        try {
            if (!latch.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                return "ERR shot timeout";
            }
        } catch (InterruptedException e) {
            return "ERR " + e;
        }
        return res[0];
    }

    private static final class ShotTask implements Runnable {
        final WebView wv;
        final java.io.File out;
        final java.util.concurrent.CountDownLatch latch;
        final String[] res;

        ShotTask(WebView wv, java.io.File out,
                 java.util.concurrent.CountDownLatch latch, String[] res) {
            this.wv = wv;
            this.out = out;
            this.latch = latch;
            this.res = res;
        }

        @Override
        public void run() {
            try {
                int w = wv.getWidth();
                int h = wv.getHeight();
                if (w <= 0 || h <= 0) {
                    res[0] = "ERR webview size 0";
                    return;
                }
                Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(b);
                wv.draw(c);
                java.io.FileOutputStream o = new java.io.FileOutputStream(out);
                b.compress(Bitmap.CompressFormat.PNG, 100, o);
                o.close();
                b.recycle();
                res[0] = "ok";
            } catch (Throwable t) {
                res[0] = "ERR " + t;
            } finally {
                latch.countDown();
            }
        }
    }

    /** 当前打开的浏览器 WebView（供 agent 指令执行；未打开返回 null）。 */
    public static WebView activeWebView() {
        return AgentBrowserActivity.sWeb;
    }

    /* ---------------- 浏览器页面指纹（任务校验用，宿主专属） ---------------- */

    public static final String FP_JS =
            "(function(){"
            + "function fnv(s){var h=0x811c9dc5;for(var i=0;i<s.length;i++){"
            + "h^=s.charCodeAt(i);h=(h*0x01000193)>>>0;}return h.toString(16);}"
            + "var es=document.querySelectorAll('a[href],button,[role=button],input,textarea,[contenteditable=true]');"
            + "var parts=[];var n=0;"
            + "for(var i=0;i<es.length&&parts.length<80;i++){"
            + "var e=es[i];var b=e.getBoundingClientRect();"
            + "if(!(b.width>0&&b.height>0))continue;"
            + "var t=(e.innerText||e.value||e.getAttribute('aria-label')||'').replace(/\\s+/g,' ').trim().slice(0,40);"
            + "parts.push(e.tagName.toLowerCase()+'|'+t+'|'+Math.round(b.left/40)+'|'+Math.round(b.top/40));n++;}"
            + "parts.sort();"
            + "var body=document.body?document.body.innerText.replace(/\\s+/g,' ').trim():'';"
            + "return JSON.stringify({url:location.href,title:document.title,n:n,h:fnv(parts.join(';')),len:body.length});"
            + "})()";

    public static JSONObject fpWeb(WebView wv) {
        String r = evalJs(wv, FP_JS, 6000);
        if (r == null) return null;
        try {
            String v = r;
            if (v.length() >= 2 && v.charAt(0) == '"' && v.charAt(v.length() - 1) == '"') {
                v = v.substring(1, v.length() - 1).replace("\\\"", "\"");
            }
            return new JSONObject(v);
        } catch (Throwable t) {
            return null;
        }
    }

    public static String fpJson(WebView wv) {
        JSONObject o = fpWeb(wv);
        return o == null ? "ERR fp null" : o.toString();
    }

    public static JSONObject settleWeb(WebView wv, long quietMs, long maxMs) {
        long end = System.currentTimeMillis() + maxMs;
        JSONObject last = null;
        long lastChange = System.currentTimeMillis();
        while (System.currentTimeMillis() < end) {
            JSONObject cur = fpWeb(wv);
            if (cur != null) {
                if (last == null || !cur.optString("h").equals(last.optString("h"))) {
                    last = cur;
                    lastChange = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastChange >= quietMs) {
                    return cur;
                }
            }
            try { Thread.sleep(120); } catch (InterruptedException e) { break; }
        }
        return last != null ? last : fpWeb(wv);
    }

    public static String evalJs(WebView wv, String code, long timeoutMs) {
        if (wv == null) return "ERR no webview";
        CountDownLatch latch = new CountDownLatch(1);
        Holder h = new Holder(latch);
        wv.post(new EvalTask(wv, code, h));
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS))
                return "ERR js timeout（页面可能繁忙：先 waitidle 或稍后重试；异步请把结果写 window.__vd_* 再分次读）";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERR interrupted";
        }
        return h.value == null ? "null" : h.value;
    }

    /* ---------------- 输入 / 坐标点击 / 等待 ---------------- */

    private static String q(String s) { return JSONObject.quote(s == null ? "" : s); }

    /** 由后端 id 还原后端实现：browser / virtual:<key>。 */
    private static com.sanbuff.Sdk.TaskBackend backendById(WebView wv, String id) {
        if (id == null || id.isEmpty() || "browser".equals(id)) return new BrowserTaskBackend(wv);
        if (id.startsWith("virtual:")) return new VirtualTaskBackend(id.substring(8));
        return new VirtualTaskBackend(id);
    }

    /** --target <id> → 虚拟目标后端；否则浏览器后端。 */
    private static com.sanbuff.Sdk.TaskBackend backendFor(WebView wv, String target) {
        if (target == null || target.isEmpty()) return new BrowserTaskBackend(wv);
        String key = AgentRuntime.resolveTarget(target);
        return new VirtualTaskBackend(key == null || key.isEmpty() ? target : key);
    }

    private static String planJson(JSONObject o) {
        return o == null ? "ERR no plan" : o.toString();
    }

    /** 页面输入：INPUT/TEXTAREA 走原生 setter + input/change（React 受控组件可识别），
     *  contenteditable 走 execCommand('insertText')（编辑器一般是这类）。 */
    static String typeInto(WebView wv, String sel, String text) {
        String js = "(function(){"
                + "var el;try{el=document.querySelector(" + q(sel) + ");}catch(e){return 'ERR selector';}"
                + "if(!el)return 'ERR no element';"
                + "try{el.focus();}catch(e){}"
                + "var t=" + q(text) + ";"
                + "if(el.isContentEditable){"
                + " var r=document.createRange();r.selectNodeContents(el);"
                + " var s=window.getSelection();s.removeAllRanges();s.addRange(r);"
                + " var ok=false;try{ok=document.execCommand('insertText',false,t);}catch(e){}"
                + " if(!ok)el.textContent=t;"
                + " el.dispatchEvent(new Event('input',{bubbles:true}));"
                + " return 'ok:editable:'+((el.innerText||'').length);}"
                + "if(el.tagName==='INPUT'||el.tagName==='TEXTAREA'){"
                + " var p=(el.tagName==='TEXTAREA')?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                + " var d=Object.getOwnPropertyDescriptor(p,'value');"
                + " if(d&&d.set)d.set.call(el,t);else el.value=t;"
                + " el.dispatchEvent(new Event('input',{bubbles:true}));"
                + " el.dispatchEvent(new Event('change',{bubbles:true}));"
                + " return 'ok:value:'+el.value.length;}"
                + "return 'ERR not editable: '+el.tagName;})()";
        return evalJs(wv, js, JS_TIMEOUT);
    }

    /** 坐标点击（CSS px，相对可视区）：elementFromPoint + 合成指针/鼠标事件序列。
     *  绝大多数页面（含 React 的事件委托）都能被这条路径触发。 */
    static String clickAt(WebView wv, int x, int y) {
        String js = "(function(){var x=" + x + ",y=" + y + ";"
                /* 坐标按“文档坐标”理解（PROBE 已含 scrollX/Y）：视口内直接用，
                 * 视口外先滚到中间再来；兼容旧调用（传视口坐标）时第一枪就能命中。 */
                + "var hit=document.elementFromPoint(x,y);"
                + "if(!hit){var sy=Math.max(0,y-Math.round(innerHeight/2));"
                + "window.scrollTo(window.scrollX,sy);"
                + "var vy=y-window.scrollY,vx=x-window.scrollX;"
                + "hit=document.elementFromPoint(vx,vy);if(hit){x=vx;y=vy;}}"
                + "if(!hit)return 'ERR no element at '+x+','+y+'（坐标可能失效：先 probe 重新取坐标，或 scrollinto 再点）';"
                + "var el=hit;"
                + "try{el=hit.closest('a,button,[role=button],label,input,select,textarea,[onclick]')||hit;}catch(e){}"
                + "var o={bubbles:true,cancelable:true,composed:true,clientX:x,clientY:y,"
                + "screenX:x,screenY:y,view:window,button:0};"
                + "function fire(node,type,ctor,extra){var oo=Object.assign({},o,extra||{});var ev;"
                + " try{ev=new window[ctor](type,oo);}catch(e){"
                + "  ev=document.createEvent('MouseEvents');"
                + "  ev.initMouseEvent(type,true,true,window,1,0,0,x,y,false,false,false,false,0,null);}"
                + " node.dispatchEvent(ev);}"
                + "fire(el,'pointerover','PointerEvent',{buttons:0});"
                + "fire(el,'pointerdown','PointerEvent',{buttons:1});"
                + "fire(el,'mousedown','MouseEvent',{buttons:1});"
                + "fire(el,'pointerup','PointerEvent',{buttons:0});"
                + "fire(el,'mouseup','MouseEvent',{buttons:0});"
                + "try{el.click();}catch(e){}"
                /* 记录兜底导航信息：有些卡片只走内部路由或依赖 isTrusted，合成事件不跳转 */
                + "var href='',tgt='';try{var a=el.closest('a');if(a&&a.href){href=a.href;tgt=a.target||'';}"
                + "else{var q=el.querySelector('a[href]');if(q){href=q.href;tgt=q.target||'';}}}catch(e){}"
                + "window.__vd_click_before=location.href;window.__vd_click_href=href;"
                /* WebView 没实现 WebChromeClient.onCreateWindow：target=_blank 点了也不会跳，
                 * 直接在同一个 WebView 里导航 */
                + "if(href&&tgt==='_blank'){location.href=href;return 'ok:blank->'+href.slice(0,80);}"
                + "var c=(typeof el.className==='string')?el.className:'';"
                + "return 'ok:'+el.tagName+(el.id?'#'+el.id:'')+(c?'.'+c.slice(0,32):'')+(href?' href='+href.slice(0,80):'');})()";
        String r = evalJs(wv, js, JS_TIMEOUT);
        if (r != null && r.startsWith("ok:")) {
            try { Thread.sleep(800); } catch (InterruptedException ignored) { }
            String nav = evalJs(wv, "(function(){if(window.__vd_click_href&&location.href===window.__vd_click_before){"
                    + "try{document.location.assign(window.__vd_click_href);}catch(e){location.href=window.__vd_click_href;}"
                    + "return 'nav:'+window.__vd_click_href.slice(0,80);}"
                    + "return 'stay';})()", JS_TIMEOUT);
            if (nav != null && nav.startsWith("nav:")) r += " → " + nav;
        }
        return r;
    }

    /** 等元素或页面文本出现（250ms 轮询）。用法：waitfor <css选择器|文本> [毫秒] */
    static String waitFor(WebView wv, String spec) {
        long timeout = 8000;
        String key = spec;
        int sp = spec.lastIndexOf(' ');
        if (sp > 0) {
            String tail = spec.substring(sp + 1).trim();
            if (tail.matches("\\d{2,6}")) {
                try { timeout = Long.parseLong(tail); } catch (Throwable ignored) { }
                key = spec.substring(0, sp).trim();
            }
        }
        if (key.isEmpty()) return "ERR 用法: waitfor <选择器或文本> [毫秒]";
        String js = "(function(){var k=" + q(key) + ";"
                + "try{if(document.querySelector(k))return 'sel';}catch(e){}"
                + "var b=document.body?document.body.innerText:'';"
                + "if(b.indexOf(k)>=0)return 'text';"
                + "if((document.title||'').indexOf(k)>=0)return 'title';"
                + "return '';})()";
        long t0 = System.currentTimeMillis();
        long end = t0 + timeout;
        while (System.currentTimeMillis() < end) {
            String r = evalJs(wv, js, 2000);
            if (r != null && r.indexOf("ERR") < 0) {
                String v = r.replace("\"", "");
                if ("sel".equals(v) || "text".equals(v) || "title".equals(v))
                    return "ok:" + v + ":" + (System.currentTimeMillis() - t0) + "ms";
            }
            try { Thread.sleep(250); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return "timeout:" + timeout + "ms";
    }

    static String loadAndWait(WebView wv, String url) {
        final WebView w = wv;
        final String u = url.startsWith("http://") || url.startsWith("https://")
                ? url : "https://" + url;
        wv.post(new LoadTask(w, u.replace(" ", "%20")));
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERR interrupted";
        }
        waitReady(wv, 10000);
        return "ok";
    }

    static void waitReady(WebView wv, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String s = evalJs(wv, "document.readyState", 1500);
            if (s != null && s.contains("complete")) return;
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /* ---------------- 静态嵌套类（d8 约束） ---------------- */

    private static final class Holder {
        final CountDownLatch latch;
        volatile String value;

        Holder(CountDownLatch l) {
            latch = l;
        }
    }

    private static final class EvalTask implements Runnable {
        private final WebView mWv;
        private final String mCode;
        private final Holder mH;

        EvalTask(WebView wv, String code, Holder h) {
            mWv = wv;
            mCode = code;
            mH = h;
        }

        @Override
        public void run() {
            mWv.evaluateJavascript(mCode, new Cb(mH));
        }
    }

    @SuppressWarnings("rawtypes")
    private static final class Cb implements android.webkit.ValueCallback {
        private final Holder mH;

        Cb(Holder h) {
            mH = h;
        }

        @Override
        public void onReceiveValue(Object value) {
            mH.value = value instanceof String ? (String) value : String.valueOf(value);
            mH.latch.countDown();
        }
    }

    private static final class BackTask implements Runnable {
        private final WebView mWv;

        BackTask(WebView wv) {
            mWv = wv;
        }

        @Override
        public void run() {
            if (mWv.canGoBack()) mWv.goBack();
        }
    }

    private static final class LoadTask implements Runnable {
        private final WebView mWv;
        private final String mUrl;

        LoadTask(WebView wv, String url) {
            mWv = wv;
            mUrl = url;
        }

        @Override
        public void run() {
            mWv.loadUrl(mUrl);
        }
    }

    private BrowserAgent() {
    }
}
