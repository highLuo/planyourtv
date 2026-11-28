package com.jay.kidguard.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 拨号盘暗码入口：拨号盘输入 *#*#900408#*#* 唤起家长界面。
 *
 * 边界（如实）：AOSP/多数 ROM 会广播 android_secret_code，但 MIUI/EMUI 可能拦截；
 * 因此这是「尽力而为」入口，另三个入口（局域网网页/可见图标/通知栏）冗余保障。
 */
public class SecretCodeReceiver extends BroadcastReceiver {
    public static final String SECRET = "900408";

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("SecretCode", "AUDIT SECRET_CODE_ENTRY");
        Intent i = new Intent(context, com.jay.kidguard.ui.MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        i.putExtra("parent_entry", "secret_code");
        context.startActivity(i);
    }
}
