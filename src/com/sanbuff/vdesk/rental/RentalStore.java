package com.sanbuff.vdesk.rental;

import android.content.Context;
import android.content.SharedPreferences;

/** 出租模式状态（进程重启后仍有效；取消出租前 app 处于锁定状态）。 */
public final class RentalStore {
    private static final String PREF = "rental_mode";
    private static final String K_ACTIVE = "active";
    private static final String K_PROFILE = "profile";
    private static final String K_NOTE = "note";
    private static final String K_PRICE = "price_per_min";
    private static final String K_END = "end_at";
    private static final String K_START = "start_at";
    /* 实际租约状态（云端轮询回填）：一次挂牌可多次出租，时长合并统计。 */
    private static final String K_RENTING = "renting";
    private static final String K_RENTED_BASE = "rented_base";
    private static final String K_LEASE_START = "lease_start";
    private static final String K_LEASE_END = "lease_end";
    private static final String K_LEASE_ID = "lease_id";
    private static final String K_LEASE_GRANTEE = "lease_grantee";

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static boolean active(Context c) {
        return prefs(c).getBoolean(K_ACTIVE, false);
    }

    public static String profile(Context c) {
        return prefs(c).getString(K_PROFILE, "");
    }

    public static String note(Context c) {
        return prefs(c).getString(K_NOTE, "");
    }

    public static int pricePerMin(Context c) {
        return prefs(c).getInt(K_PRICE, 0);
    }

    public static long endAt(Context c) {
        return prefs(c).getLong(K_END, 0L);
    }

    public static long startAt(Context c) {
        return prefs(c).getLong(K_START, 0L);
    }

    /** 当前是否有人租（云端回填）。 */
    public static boolean renting(Context c) {
        return prefs(c).getBoolean(K_RENTING, false);
    }

    /** 本次挂牌下已结束租约的计费分钟数（不含进行中的这一段）。 */
    public static long rentedBaseMin(Context c) {
        return prefs(c).getLong(K_RENTED_BASE, 0L);
    }

    public static long leaseStart(Context c) {
        return prefs(c).getLong(K_LEASE_START, 0L);
    }

    public static long leaseEnd(Context c) {
        return prefs(c).getLong(K_LEASE_END, 0L);
    }

    public static String leaseId(Context c) {
        return prefs(c).getString(K_LEASE_ID, "");
    }

    public static String leaseGrantee(Context c) {
        return prefs(c).getString(K_LEASE_GRANTEE, "");
    }

    public static void setLease(Context c, boolean renting, String id,
                                long startMs, long endMs, String grantee,
                                long baseMin) {
        prefs(c).edit()
                .putBoolean(K_RENTING, renting)
                .putLong(K_RENTED_BASE, Math.max(0L, baseMin))
                .putLong(K_LEASE_START, renting ? Math.max(0L, startMs) : 0L)
                .putLong(K_LEASE_END, renting ? Math.max(0L, endMs) : 0L)
                .putString(K_LEASE_ID, renting && id != null ? id : "")
                .putString(K_LEASE_GRANTEE,
                        renting && grantee != null ? grantee : "")
                .apply();
    }

    public static void clearLease(Context c) {
        prefs(c).edit()
                .remove(K_RENTING)
                .remove(K_RENTED_BASE)
                .remove(K_LEASE_START)
                .remove(K_LEASE_END)
                .remove(K_LEASE_ID)
                .remove(K_LEASE_GRANTEE)
                .apply();
    }

    public static void begin(Context c, String profile, int minutes,
                             int pricePerMin, String note) {
        long now = System.currentTimeMillis();
        prefs(c).edit()
                .putBoolean(K_ACTIVE, true)
                .putString(K_PROFILE, profile == null ? "" : profile)
                .putString(K_NOTE, note == null ? "" : note)
                .putInt(K_PRICE, Math.max(0, pricePerMin))
                .putLong(K_START, now)
                .putLong(K_END, now + Math.max(1, minutes) * 60000L)
                .remove(K_RENTING)
                .remove(K_RENTED_BASE)
                .remove(K_LEASE_START)
                .remove(K_LEASE_END)
                .remove(K_LEASE_ID)
                .remove(K_LEASE_GRANTEE)
                .apply();
    }

    public static void clear(Context c) {
        prefs(c).edit().clear().apply();
    }

    private RentalStore() {
    }
}
