-- v_fill <节点号> <文本...>：把文本写进该节点的输入框（等价原生 type <i> <text>）
local i = tonumber(args[1])
if not i then error("用法: v_fill <节点号> <文本>") end
local t = {}
for k = 2, #args do t[#t + 1] = args[k] end
if #t == 0 then error("用法: v_fill <节点号> <文本>") end
settext(i, table.concat(t, " "))
