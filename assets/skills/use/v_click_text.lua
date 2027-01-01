-- v_click_text <文本>：按文本找节点并点击（找不到就报错）
local want = table.concat(args, " ", 1)
if want == "" then error("用法: v_click_text <文本>") end
local i = find(want)
if not i then error("找不到节点: " .. want) end
click(i)
