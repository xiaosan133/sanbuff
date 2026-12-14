package com.sanbuff.ai.platform;

/** 平台层需要的应用档案查询端口；由宿主实现并注入（platform 不直接依赖宿主仓库）。 */
public interface AppDirectory {
    /** 目标应用在指定档案下的显示名；未知返回 null。 */
    String labelOf(String pkg, String profile);
}
