-- dy_video_save.lua — 抖音：从抓包里取第一条视频 URL，交给 base 技能下载
-- 前提：先 cap.start()（任意模块）或 cap.start("<cap scan 到的模块>")，并让 app 播放过视频
local list = cap.video() or ""
local host, path = nil, nil
for line in list:gmatch("[^\r\n]+") do
  local h, p = line:match("^%[%d+%] ([^/]+)(/.+)$")
  if h and p and (line:find("video_mp4") or line:find("/video/")) then
    host, path = h, p:gsub("  range=.*$", "")
    break
  end
end
if not host then log("ERR 没有捕获到视频 URL（先播放视频再试）") return end
local url = "https://" .. host .. path
log("picked " .. url:sub(1, 80) .. "…")
skill("save_media", url)
