package com.jay.kidguard.core;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 设备管理员（防卸载）。
 *
 * 策略集为空（res/xml/device_admin.xml），只利用系统行为：
 * 激活后用户想卸载必须先到「设置 → 设备管理员」取消激活，多一道门槛。
 * 不索取 wipe/password/lock 等危险权限，攻击面最小。
 *
 * 边界（如实）：
 *  - 无法静默激活，必须由家长在系统弹窗里点「激活」；
 *  - 用户仍可取消激活后卸载，做不到「绝对删不掉」；
 *  - 无法阻止 Force Stop。
 */
public class GuardDeviceAdmin extends DeviceAdminReceiver {
    @Override
    public void onEnabled(Context context, Intent intent) {
        super.onEnabled(context, intent);
        Log.i("GuardAdmin", "AUDIT DEVICE_ADMIN_ENABLED");
    }

    @Override
    public CharSequence onDisableRequested(Context context, Intent intent) {
        Log.i("GuardAdmin", "AUDIT DEVICE_ADMIN_DISABLE_REQUESTED");
        return "取消后「到点啦」将可以被卸载，儿童守护会失效。确定继续吗？";
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        super.onDisabled(context, intent);
        Log.i("GuardAdmin", "AUDIT DEVICE_ADMIN_DISABLED");
    }
}
