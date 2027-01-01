-- v_clear <节点号>：清空该输入框
local i = tonumber(args[1])
if not i then error("用法: v_clear <节点号>") end
settext(i, "")
