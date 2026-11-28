package com.jay.kidguard.core;

/**
 * App 打开密码引擎（纯函数，无 Android 依赖）。
 * 需求：打开本 App 需先输入密码，默认 900408（家长设置，孩子不可见）。
 * 与家长 PIN 区分：APP_OPEN_PIN 是"进入 App"的门禁；家长 PIN 是"内部操作授权"。
 * 正式版应把密码存 PBKDF2 加盐哈希并支持家长修改；此处按用户指定固定 900408。
 */
public final class AppLockEngine {

    public static final String APP_OPEN_PIN = "900408";   // 用户指定 App 打开密码

    private AppLockEngine() {}

    /** 校验打开密码。 null/空/不符 均返回 false。 */
    public static boolean verify(String input) {
        return input != null && APP_OPEN_PIN.equals(input.trim());
    }

    /** 密码格式是否为 6 位数字（供输入框预校验）。 */
    public static boolean isSixDigits(String input) {
        return input != null && input.matches("\\d{6}");
    }
}
