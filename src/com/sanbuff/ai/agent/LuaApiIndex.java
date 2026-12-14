package com.sanbuff.ai.agent;

/** 注入提示词的"底层能力清单"（精简版，只留签名+一句话）。
 *  完整说明见仓库 HANDOFF-20261126-lua-api.md；站点差异交给 skills/use 自行探索。 */
public final class LuaApiIndex {
    private LuaApiIndex() {}

    public static String text() {
        return "底层能力（目标进程 luaskill 内可用，use 技能直接调用）：\n"
                + "- 浏览器抓包: netlog [n] [api|media|doc]（A=接口/M=媒体/D=文档） | netreq [n]（含 POST body） | "
                + "netjson [n] （统一 JSONL）\n"
                + "- cap 支持性: cap status（supported/module/modules/hooked/records）| cap supported()；"
                + "钩子默认安装且覆盖所有已加载的 TLS 实现（app 自带的库晚加载 ⇒ 进 app 后 cap status/start 会补钩），"
                + "start/stop 为软开关\n"
                + "- cap.* 抓包（数据在虚拟目标进程；浏览器后端会自动转发到当前/最近目标）: "
                + "scan() | start([mod]) | stop() | stats() | flows()（仅 h1） | "
                + "video() | save(i[,out]) | saveurl(u[,out]) | clear()；json() 已退役（用 capq raw）\n"
                + "- net.* 网络: get(u[,max])->status,text | fetch(u,out[,ua]) | "
                + "range(u,out,s,e,append[,ua])->http码 | concat(dst,src) | "
                + "download_range(u,out[,chunk,ua])（416=结束） | m3u8(u)->segs,err | download_hls(u,out)\n"
                + "- util: now_ms() | wait_net_idle(quiet,max) | wait_ui_idle(quiet,max) | shot(path[,\"x y w h\"])\n"
                + "- 元数据: netlog api（接口）| netreq（方法/体/头 h）| json.schema(sample[,depth])（字段形状）\n"
                + "- 数据: json.decode/encode | b64.encode/decode | gzip.decode | hash.md5/sha256 | "
                + "url.encode/decode/parse\n"
                + "- 文件: file.list/remove/mkdir/size/head/read(path,off,len)；产物统一写 files/out/\n"
                + "- JS 大结果: 放 window.__vd_buf 再分页读；完整返回值也可 obs get <idx> res 取\n"
                + "- 产物服务: http start [端口，默认8080] | http stop | http status（同网段）"
                + " | http push [文件名|all]（上传云端，保留 15 天，按量扣分）\n"
                + "- dump 缓存: dumps [n]（摘要列表，最近50条）| dumpget <i> [off] [len]（原文切片）\n"
                + "- 抓包库（主进程 SQLite；默认是**解码后的请求/响应对**，gzip 已解压）: "
                + "capq [--url 子串] [--method M] [--status 2xx] [--target key] [--pid N] [--since 5m]"
                + " [--limit 40] | capget <id> [off] [len] | capq raw [--kind W|R] …（原始记录）"
                + " | capq stats\n"
                + "- 全文分页: obs（列出每步观测/结果长度） | obs get <idx> [obs|res] [offset] [len]\n"
                + "- UI: click(i) settext(i,t) swipe(x1,y1,x2,y2[,ms]) back() find(t) nodetext(i) bounds(i) sleep(ms) log(msg)\n"
                + "- 组合: skill(name,\"参数串\")；luaskill 的 args 为参数表。\n"
                + "- 应用: vopen <包名> [设备id]（宿主打开虚拟应用；**不指定设备默认 p0**）| "
                + "suicide / app.exit()（目标自行退出，先回收池槽）\n"
                + "- 细节按需查：apidoc [关键字]（如 apidoc 网络 / apidoc 抓包）；技能清单：skills。\n";
    }
}
