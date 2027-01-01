-- 定位样例（target 进程插件）：在「应用设置」启用本插件后，用 api.service 拦截
-- ILocationManager.getLastLocation 回包，读回真实 Location（或 null 时用 jobject 构造一个），
-- 调 Java setter 改写坐标后写回。坐标由个性化设置页（内嵌地图）写入 plugin_data/<id>/config.json。
local lat, lng, enabled = 0, 0, false

local hid, herr = api.service.register("android.location.ILocationManager", "getLastLocation", {
  after = function(ctx, ret, info)
    if not enabled then return nil end
    local loc = ret
    if type(loc) ~= "userdata" then
      local o, e = ctx:jnew("android.location.Location", "(Ljava/lang/String;)V", "gps")
      if not o then
        api.log("location jnew failed: " .. tostring(e))
        return nil
      end
      loc = o
    end
    local _, e1 = ctx:jcall(loc, "android.location.Location", "setLatitude", "(D)V", lat)
    local _, e2 = ctx:jcall(loc, "android.location.Location", "setLongitude", "(D)V", lng)
    if e1 or e2 then
      api.log("location jcall failed: " .. tostring(e1) .. "," .. tostring(e2))
      return nil
    end
    return loc
  end,
})

api.on("init", function(api)
  local ctx = api.context or {}
  local prof = tostring(ctx.profile or "")
  local vlat, vlng = nil, nil
  if prof ~= "" then
    vlat = api.settings.get("global", prof .. "_lat")
    vlng = api.settings.get("global", prof .. "_lng")
  end
  if vlat == nil or vlng == nil then
    vlat = api.settings.get("global", "lat")
    vlng = api.settings.get("global", "lng")
  end
  local nlat = tonumber(vlat)
  local nlng = tonumber(vlng)
  if nlat ~= nil and nlng ~= nil then
    lat, lng, enabled = nlat, nlng, true
    api.log("location applied pkg=" .. tostring(ctx.pkg) .. " profile=" .. tostring(ctx.profile)
        .. ": " .. lat .. "," .. lng)
  else
    enabled = false
    api.log("location_target init pkg=" .. tostring(ctx.pkg) .. " profile=" .. tostring(ctx.profile)
        .. " hook=" .. tostring(hid) .. " err=" .. tostring(herr) .. " 未设置坐标")
  end
end)
