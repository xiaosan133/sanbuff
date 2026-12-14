package com.sanbuff.ai.agent;

import org.json.JSONObject;

/**
 * 任务执行后端：浏览器 WebView 与虚拟目标（native executor）共用同一套 run/task/plan 语义。
 *
 * task 的动作/观察命令是**后端方言**：同一个 task 模型，后端各自解释命令与指纹。
 * 校验仍统一在 TaskRuntime（指纹比对、contains/url 等），虚拟目标只负责“采集”。
 */
public interface TaskBackend {
    /** 后端标识：browser / virtual:<targetKey>。 */
    String id();

    /** 当前状态（给模型看）：浏览器返回页面 JSON，虚拟目标返回 UI dump 摘要 JSON。 */
    String probe();

    /** 执行一条命令；失败返回 ERR…。 */
    String exec(String cmd);

    /** 指纹 {url,title,n,h}；采集失败返回 null。 */
    JSONObject fp();

    /** 等页面/UI 稳定：指纹连续 quietMs 不变，最多 maxMs。 */
    JSONObject settle(long quietMs, long maxMs);

    /** 该后端认的交互动作头（click/type/goto…）。 */
    boolean interactive(String head);

    /** 现有 UI/页面里是否包含某段文本（verify contains: 用）。 */
    boolean containsText(String text);

    /** 是否存在选择器（只有浏览器支持）。 */
    boolean selectorExists(String css);

    /** 给模型的方言提示（动作/观察命令怎么写）。 */
    String hint();

    /** 平台标识：browser / virtual（skills 的 platform 字段与它对应）。 */
    String platform();

    /** 某个动作执行完后是否把后续任务切到另一个后端（vopen 成功 → 该虚拟目标）。
     *  null = 不切。 */
    TaskBackend handoffAfter(String action, String result);
}
