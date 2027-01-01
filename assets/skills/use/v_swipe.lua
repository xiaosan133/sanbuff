-- v_swipe <x1> <y1> <x2> <y2> [ms]：滑动（默认 300ms）
local x1, y1, x2, y2 = tonumber(args[1]), tonumber(args[2]), tonumber(args[3]), tonumber(args[4])
if not (x1 and y1 and x2 and y2) then error("用法: v_swipe <x1> <y1> <x2> <y2> [ms]") end
local ms = tonumber(args[5]) or 300
swipe(x1, y1, x2, y2, ms)
