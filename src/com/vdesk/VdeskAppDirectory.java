package com.vdesk;

import com.sanbuff.ai.platform.AppDirectory;

/** AppDirectory 的宿主实现（应用仓库在 UI/宿主层）。 */
public final class VdeskAppDirectory implements AppDirectory {
    @Override
    public String labelOf(String pkg, String profile) {
        for (AppInfo a : AppRepository.get().getApps()) {
            if (pkg.equals(a.packageName)) {
                return (profile == null || profile.isEmpty()) ? a.label : a.aliasFor(profile);
            }
        }
        return null;
    }
}
