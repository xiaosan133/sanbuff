-- save_media.lua — 通用：把媒体 URL 分段下载到本地并校验（base 技能，任何站都能用）
-- 参数：args[1]=url  args[2]=outfile(可选)  args[3]=chunk(可选，默认 256KB)
local url = args[1]
if not url or url == "" then log("ERR 用法: save_media <url> [outfile] [chunk]") return end
local out = args[2]
if not out or out == "" then
  local base = url:match("([^/?#]+)%.%w+") or "media"
  out = "/data/user/0/com.sanbuff.vdesk/files/out/saved_" .. base .. ".mp4"
end
local chunk = tonumber(args[3] or "") or 262144
local r = net.download_range(url, out, chunk)
log(r)
local h = file.head(out, 12)
if h and h:find("ftyp") then
  log("OK media out=" .. out .. " size=" .. tostring(file.size(out)))
else
  log("ERR 产物不像 mp4（头部=" .. tostring(#h) .. " 字节）")
end
