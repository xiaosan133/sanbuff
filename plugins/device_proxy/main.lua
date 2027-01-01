-- 设备代理（target 进程 Lua 插件）：在应用设置中启用后，按当前虚拟设备档案在插件配置里保存的
-- HTTP 代理作用于本应用进程：
--   · bind_applied：插件自己在目标进程主线程设置 System 属性与默认 ProxySelector；
--   · ConnectivityManager 的 getProxyForNetwork/getGlobalProxy 回包由本脚本用 api.service 覆盖。
-- 配置存在 plugin_data/device_proxy/config.json（个性化设置页经 VDeskPlugin.saveConfig 写入）。
local g_enabled, g_host, g_port = false, "", 0

local function proxy_reply(ctx, ret, info)
  if not g_enabled or g_host == "" or g_port <= 0 then return nil end
  local pi, err = ctx:jstatic("android.net.ProxyInfo", "buildDirectProxy",
      "(Ljava/lang/String;I)Landroid/net/ProxyInfo;", g_host, g_port)
  if pi then return pi end
  api.log("device_proxy build ProxyInfo failed: " .. tostring(err))
  return nil
end

api.service.register("android.net.IConnectivityManager", "getProxyForNetwork", {
  after = proxy_reply,
})
api.service.register("android.net.IConnectivityManager", "getGlobalProxy", {
  after = proxy_reply,
})

local function apply_java_proxy(api, ctx)
  if not g_enabled or g_host == "" or g_port <= 0 then return end
  if not ctx then
    api.log("device_proxy: bind_applied 无 ctx")
    return
  end
  local props = {
    { "http.proxyHost", g_host },
    { "http.proxyPort", tostring(g_port) },
    { "https.proxyHost", g_host },
    { "https.proxyPort", tostring(g_port) },
    { "http.nonProxyHosts", "localhost|127.0.0.1|[::1]" },
  }
  for _, kv in ipairs(props) do
    local _, e = ctx:jstatic("java.lang.System", "setProperty",
        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", kv[1], kv[2])
    if e then
      api.log("device_proxy setProperty " .. kv[1] .. " failed: " .. tostring(e))
    end
  end
  local sel, err = ctx:jnew("com.sanbuff.sdk.virtual.ProxySelector",
      "(Ljava/lang/String;I)V", g_host, g_port)
  if not sel then
    api.log("device_proxy ProxySelector failed: " .. tostring(err))
    return
  end
  local _, e = ctx:jstatic("java.net.ProxySelector", "setDefault",
      "(Ljava/net/ProxySelector;)V", sel)
  if e then
    api.log("device_proxy setDefault failed: " .. tostring(e))
    return
  end
  api.log("device_proxy bind_applied applied " .. g_host .. ":" .. tostring(g_port))
end

api.on("bind_applied", apply_java_proxy)

api.on("init", function(api)
  local ctx = api.context or {}
  local prof = tostring(ctx.profile or "")
  local en, host, port = false, "", 0
  if prof ~= "" then
    en = api.settings.get("global", prof .. "_proxy_enabled")
    host = api.settings.get("global", prof .. "_proxy_host")
    port = api.settings.get("global", prof .. "_proxy_port")
  end
  local p = tonumber(port) or 0
  if en == true and host and host ~= "" and p > 0 then
    g_enabled, g_host, g_port = true, tostring(host), p
    api.log("device_proxy init profile=" .. prof .. ": " .. g_host .. ":" .. tostring(g_port))
  else
    g_enabled, g_host, g_port = false, "", 0
    api.log("device_proxy: profile=" .. prof .. " 未启用代理")
  end
end)
