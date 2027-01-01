-- v_click <节点号>：点击 dump 里的节点（等价原生 click <i>）
local i = tonumber(args[1])
if not i then error("用法: v_click <节点号>") end
click(i)
