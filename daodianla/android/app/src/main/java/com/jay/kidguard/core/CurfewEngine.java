package com.jay.kidguard.core;

import java.util.Calendar;
import java.util.Locale;

/**
 * 最晚时间（宵禁）裁决引擎（纯函数，无 Android 依赖）。
 *
 * 需求：默认晚上 22:00 后不准再用各类 App，仅允许通话、短信。
 * 设计要点：
 *   - 可配置起止时间（默认 22:00 起、次日 06:00 止）；支持跨午夜时段。
 *   - 白名单：通话（拨号器/电话）、短信。其余一律视为受限。
 *   - 判定纯函数：给定当前"分钟数(0-1439)"与配置，返回是否处于宵禁。
 *   - 边界：START==END 视为不宵禁；跨午夜用 (now>=start || now<end)。
 *
 * 能力边界（如实标注，设计文档 §3.5.5 降级红线）：
 *   - 本引擎只做"是否应锁定"的裁决；真正的"全局拦截其他 App"需系统级权限
 *     （无障碍服务/Device Admin/应用锁），由 UI 层引导家长开启，不伪造假锁屏。
 */
public final class CurfewEngine {

    public static final int DEFAULT_START_MIN = 22 * 60;   // 22:00
    public static final int DEFAULT_END_MIN = 6 * 60;      // 次日 06:00

    /** 宵禁判定结果。 */
    public static final class Status {
        public final boolean inCurfew;
        public final int startMin;
        public final int endMin;
        public final int nowMin;
        public final boolean crossMidnight;

        public Status(boolean inCurfew, int startMin, int endMin, int nowMin, boolean crossMidnight) {
            this.inCurfew = inCurfew;
            this.startMin = startMin;
            this.endMin = endMin;
            this.nowMin = nowMin;
            this.crossMidnight = crossMidnight;
        }
    }

    /** 允许的 App 类别（白名单匹配用）。 */
    public enum AppKind {
        PHONE,      // 通话/拨号器 —— 允许
        SMS,        // 短信 —— 允许
        OTHER       // 其他 App —— 宵禁期间受限
    }

    private CurfewEngine() {}

    /** "HH:mm" -> 分钟数(0-1439)。非法输入抛 IllegalArgumentException。 */
    public static int parseTime(String hhmm) {
        if (hhmm == null || !hhmm.matches("\\d{1,2}:\\d{2}"))
            throw new IllegalArgumentException("时间格式应为 HH:mm，实际: " + hhmm);
        String[] p = hhmm.split(":");
        int h = Integer.parseInt(p[0]);
        int m = Integer.parseInt(p[1]);
        if (h < 0 || h > 23 || m < 0 || m > 59)
            throw new IllegalArgumentException("时间越界: " + hhmm);
        return h * 60 + m;
    }

    /** 分钟数 -> "HH:mm"。 */
    public static String formatTime(int minute) {
        int m = ((minute % 1440) + 1440) % 1440;
        return String.format(Locale.CHINA, "%02d:%02d", m / 60, m % 60);
    }

    /** 是否跨午夜（start > end）。START==END 视为关闭。 */
    public static boolean isCrossMidnight(int startMin, int endMin) {
        return startMin > endMin;
    }

    /** 核心判定：当前分钟是否处于 [start,end) 宵禁时段。 */
    public static boolean isCurfew(int nowMin, int startMin, int endMin) {
        if (startMin == endMin) return false;           // 关闭
        if (startMin > endMin) {                        // 跨午夜：22:00-06:00
            return nowMin >= startMin || nowMin < endMin;
        }
        return nowMin >= startMin && nowMin < endMin;   // 同日：如 01:00-03:00
    }

    /** 完整裁决。 */
    public static Status evaluate(int nowMin, int startMin, int endMin) {
        return new Status(isCurfew(nowMin, startMin, endMin),
                startMin, endMin, nowMin, isCrossMidnight(startMin, endMin));
    }

    /** 给定 Calendar 的当前分钟数（便于 Android 层调用，逻辑仍可单测）。 */
    public static int minuteOfDay(Calendar cal) {
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
    }

    /** 宵禁期间是否放行该 App。仅 PHONE/SMS 放行。 */
    public static boolean allowedDuringCurfew(AppKind kind) {
        return kind == AppKind.PHONE || kind == AppKind.SMS;
    }
}
