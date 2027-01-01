package com.sanbuff.vdesk.rental;

/** 租赁 loop 线程上下文：当前租约 grant token。
 *  模型调用（VdeskModelClient）据此走租约模型代理（X-Rental-Grant），
 *  VdeskAgentSecurity 据此把租约上下文按云端授权放行。 */
public final class RentalContext {
    private static final ThreadLocal<String> GRANT = new ThreadLocal<>();

    private RentalContext() {
    }

    public static void set(String grant) {
        if (grant == null || grant.isEmpty()) GRANT.remove();
        else GRANT.set(grant);
    }

    public static String grant() {
        String g = GRANT.get();
        return g == null ? "" : g;
    }

    public static boolean active() {
        return !grant().isEmpty();
    }

    public static void clear() {
        GRANT.remove();
    }
}
