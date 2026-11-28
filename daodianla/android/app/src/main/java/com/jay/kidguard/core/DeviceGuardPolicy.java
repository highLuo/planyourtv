package com.jay.kidguard.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 常驻防护策略（纯函数，可 JVM 单测）。
 *
 * 只负责「状态判定 + 入口路由 + 自愈触发条件」这些不依赖 Android Framework 的逻辑；
 * 真正的 DeviceAdmin/广播/JobScheduler 在 Android 层组件里调用本类。
 *
 * 平台边界（如实）：
 *   - 无 root/系统签名，无法阻止用户点「强行停止」，只能自愈；
 *   - DeviceAdmin 需用户手动激活，无法静默；
 *   - 拨号盘暗码在 MIUI/EMUI 可能被拦截，故保留多入口。
 */
public final class DeviceGuardPolicy {

    /** 四个家长恢复入口。 */
    public enum Entry {
        LAN_WEB("局域网网页"),
        SECRET_CODE("拨号盘暗码"),
        VISIBLE_ICON("可见图标"),
        NOTIFICATION("通知栏");

        public final String label;
        Entry(String label) { this.label = label; }
    }

    /** 触发自愈的系统事件。 */
    public enum HealEvent {
        BOOT_COMPLETED,
        USER_PRESENT,
        POWER_CONNECTED,
        CONNECTIVITY_RESTORED,
        JOB_PERIODIC,
        MY_PACKAGE_REPLACED
    }

    private DeviceGuardPolicy() {}

    /**
     * 判定某个入口在当前配置下是否可用。
     *
     * @param hiddenIcon 桌面图标是否已隐藏
     * @param lanWebEnabled 局域网家长端是否开启
     * @param secretCodeAvailable 暗码在此 ROM 是否可用（无法可靠探测，由用户实测后传入）
     */
    public static boolean isEntryAvailable(Entry entry, boolean hiddenIcon,
                                           boolean lanWebEnabled, boolean secretCodeAvailable) {
        if (entry == null) return false;
        switch (entry) {
            case LAN_WEB: return lanWebEnabled;
            case SECRET_CODE: return secretCodeAvailable;
            case VISIBLE_ICON: return !hiddenIcon;
            case NOTIFICATION: return true;   // 前台服务通知始终在，只要服务活着
            default: return false;
        }
    }

    /** 至少保留一个可用入口，否则不允许隐藏图标（防止把家长自己锁在外面）。 */
    public static boolean canHideIcon(boolean lanWebEnabled, boolean secretCodeAvailable) {
        // 通知栏入口在图标隐藏后仍存在；但服务被 Force Stop 时通知会消失，
        // 因此隐藏图标前至少要有网页或暗码其中一个「服务死了仍能进」的入口。
        return lanWebEnabled || secretCodeAvailable;
    }

    /** 某个事件是否应触发守护服务自愈。 */
    public static boolean shouldHeal(HealEvent event) {
        return event != null;   // 设计上所有列举事件都触发；保留判定便于后续加白名单事件
    }

    /** 去重后的入口标签列表（按给定顺序），供 UI 展示。 */
    public static List<String> availableEntryLabels(boolean hiddenIcon, boolean lanWebEnabled,
                                                    boolean secretCodeAvailable) {
        Set<String> out = new LinkedHashSet<>();
        for (Entry e : Entry.values()) {
            if (isEntryAvailable(e, hiddenIcon, lanWebEnabled, secretCodeAvailable)) {
                out.add(e.label);
            }
        }
        return new ArrayList<>(out);
    }

    /** 隐藏图标前的风险提示文案（纯函数，便于单测与 UI 一致）。 */
    public static String hideIconWarning(boolean lanWebEnabled, boolean secretCodeAvailable) {
        if (!canHideIcon(lanWebEnabled, secretCodeAvailable)) {
            return "隐藏后将无法恢复：请先开启局域网家长端或确认拨号盘暗码可用";
        }
        List<String> survivors = availableEntryLabels(true, lanWebEnabled, secretCodeAvailable);
        return "图标将被隐藏。恢复入口：" + String.join("、", survivors);
    }

    /** JobScheduler 周期（毫秒）。系统最小 15 分钟，低于会被自动提升。 */
    public static long jobIntervalMs() { return 15L * 60L * 1000L; }

    /** 自愈事件 -> 审计日志标签。 */
    public static String auditTag(HealEvent event) {
        if (event == null) return "HEAL_UNKNOWN";
        switch (event) {
            case BOOT_COMPLETED: return "HEAL_BOOT";
            case USER_PRESENT: return "HEAL_UNLOCK";
            case POWER_CONNECTED: return "HEAL_POWER";
            case CONNECTIVITY_RESTORED: return "HEAL_NETWORK";
            case JOB_PERIODIC: return "HEAL_JOB";
            case MY_PACKAGE_REPLACED: return "HEAL_REPLACE";
            default: return "HEAL_OTHER";
        }
    }

    /** 不可变空列表，供无入口场景使用。 */
    public static List<String> emptyLabels() { return Collections.emptyList(); }
}
