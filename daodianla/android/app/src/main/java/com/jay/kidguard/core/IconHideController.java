package com.jay.kidguard.core;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

/** 桌面图标隐藏/恢复（家长 PIN 保护由调用方 MainActivity 负责）。 */
public final class IconHideController {

    private IconHideController() {}

    private static ComponentName launcher(Context c) {
        return new ComponentName(c.getPackageName(), "com.jay.kidguard.ui.MainActivity");
    }

    public static boolean isHidden(Context c) {
        int state = c.getPackageManager().getComponentEnabledSetting(launcher(c));
        return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    }

    /**
     * 隐藏/恢复桌面入口。
     * DONT_KILL_APP 很关键：禁用组件时不要杀进程，否则守护服务会被一起干掉。
     * 隐藏前须由调用方用 DeviceGuardPolicy.canHideIcon 校验至少有一个存活入口。
     */
    public static void setHidden(Context c, boolean hidden) {
        int state = hidden
                ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        c.getPackageManager().setComponentEnabledSetting(launcher(c), state,
                PackageManager.DONT_KILL_APP);
        Log.i("IconHide", "AUDIT ICON_HIDDEN=" + hidden);
    }
}
