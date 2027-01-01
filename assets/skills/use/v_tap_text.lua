-- v_tap_text <文本>：按文本找节点，按坐标轻点（节点本身不可点时也可用）
local want = table.concat(args, " ", 1)
if want == "" then error("用法: v_tap_text <文本>") end
local i = find(want)
if not i then error("找不到节点: " .. want) end
local x, y, w, h = bounds(i)
if not x then error("节点没有几何信息: " .. want) end
swipe(x + math.floor(w / 2), y + math.floor(h / 2), x + math.floor(w / 2), y + math.floor(h / 2), 60)
