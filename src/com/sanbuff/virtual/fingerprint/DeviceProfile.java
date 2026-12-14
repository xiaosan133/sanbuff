package com.sanbuff.virtual.fingerprint;

 
public class DeviceProfile {
     
    public String id;

     
    public boolean locationSet;
    public double latitude;
    public double longitude;
    public boolean proxyEnabled;
    public String proxyHost = "";
    public int proxyPort;

    public DeviceProfile() {
    }

    public String locationText() {
        return locationSet ? String.format(java.util.Locale.US, "%.6f, %.6f", latitude, longitude)
                : "未设置";
    }

    public String proxyText() {
        if (!proxyEnabled) return "未启用";
        if (proxyHost == null || proxyHost.isEmpty() || proxyPort <= 0) return "已启用（未填完整）";
        return proxyHost + ":" + proxyPort;
    }

     
    private static final int PRESET_COUNT = 10;

     
    public static DeviceProfile preset(int i) {
        DeviceProfile p = new DeviceProfile();
        if (i >= 0 && i < PRESET_COUNT) {
            p.id = "p" + i;
        }
        return p;
    }

     
    public static int presetCount() {
        return PRESET_COUNT;
    }

     
    public static String allocateId(java.util.List<DeviceProfile> existing) {
        int max = -1;
        if (existing != null) {
            for (DeviceProfile p : existing) {
                if (p.id == null || p.id.length() <= 1 || !p.id.startsWith("p")) {
                    continue;
                }
                try {
                    int n = Integer.parseInt(p.id.substring(1));
                    if (n > max) {
                        max = n;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return "p" + (max + 1);
    }
}
