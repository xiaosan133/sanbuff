-- v_tap <x> <y>：在原坐标轻点（swipe 起终点相同，60ms）
local x = tonumber(args[1])
local y = tonumber(args[2])
if not x or not y then error("用法: v_tap <x> <y>") end
swipe(x, y, x, y, 60)
