package com.jay.kidguard.core;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 控制引擎（v2.3 批次2，纯函数，无 Android 依赖，可 JVM 单测）。
 * 借鉴 planyourtv policy/LocalRules.kt + LocalRestPolicy.kt：
 *   - App 三组：ENTERTAINMENT（计时）/ STUDY（不计时）/ UNLIMITED（不计时可直接用）
 *   - 优先级 study > unlimited > entertainment（与 planyourtv 一致）
 *   - 单次上限：连续会话到点强制结束
 *   - 休息间隔：会话结束后强制休息 N 分钟，期间不累计
 *
 * 硬边界（如实标注）：手机端不是桌面，无法像 TV 那样替换 Launcher。
 * 本引擎只做「裁决」；真正全局拦截其他 App 需无障碍 + 使用情况访问，
 * 且 Force Stop 后失效——不伪造假锁屏。
 */
public final class ControlEngine {

    public enum AppGroup { ENTERTAINMENT, STUDY, UNLIMITED }

    /** App 分组配置。 */
    public static final class AppScope {
        private final Set<String> study = new HashSet<>();
        private final Set<String> unlimited = new HashSet<>();
        private final Set<String> entertainment = new HashSet<>();

        public AppScope(List<String> studyPkgs, List<String> unlimitedPkgs, List<String> entertainmentPkgs) {
            if (studyPkgs != null) study.addAll(studyPkgs);
            if (unlimitedPkgs != null) unlimited.addAll(unlimitedPkgs);
            if (entertainmentPkgs != null) entertainment.addAll(entertainmentPkgs);
        }

        /** 优先级 study > unlimited > entertainment；未列出的包按默认策略处理。 */
        public AppGroup groupOf(String pkg, AppGroup defaultForUnknown) {
            if (pkg == null) return defaultForUnknown;
            if (study.contains(pkg)) return AppGroup.STUDY;
            if (unlimited.contains(pkg)) return AppGroup.UNLIMITED;
            if (entertainment.contains(pkg)) return AppGroup.ENTERTAINMENT;
            return defaultForUnknown;
        }

        /** 该包是否应计入屏幕时间（仅 ENTERTAINMENT 计入）。 */
        public boolean isTimed(String pkg, AppGroup defaultForUnknown) {
            return groupOf(pkg, defaultForUnknown) == AppGroup.ENTERTAINMENT;
        }
    }

    /** 休息状态：结束时刻 + 强制休息秒数。 */
    public static final class RestState {
        public final long endedAtMs;      // 会话结束时刻（wall ms）
        public final long restSeconds;    // 需休息秒数

        public RestState(long endedAtMs, long restSeconds) {
            this.endedAtMs = endedAtMs;
            this.restSeconds = restSeconds;
        }
    }

    /** 当前是否处于休息期 [endedAtMs, endedAtMs + restSeconds)：不允许开始新会话。 */
    public static boolean inRest(RestState s, long nowWallMs) {
        if (s == null || s.restSeconds <= 0) return false;
        return nowWallMs >= s.endedAtMs && nowWallMs < s.endedAtMs + s.restSeconds * 1000L;
    }

    /** 休息剩余秒数（向下取整，UI 显示时可用 Math.max(1, x) 避免显示 0）。 */
    public static long restRemainingSec(RestState s, long nowWallMs) {
        if (!inRest(s, nowWallMs)) return 0L;
        return (s.endedAtMs + s.restSeconds * 1000L - nowWallMs) / 1000L;
    }

    /** 单次上限：会话已用时长是否达到上限（秒）。上限 <=0 表示不限。 */
    public static boolean sessionCapReached(long sessionUsedSec, long sessionCapSec) {
        if (sessionCapSec <= 0) return false;
        return sessionUsedSec >= sessionCapSec;
    }

    /** 有效观看时长判定：仅在「计时组 App 前台 + 未锁屏 + 未休息 + 未阻断」时累加。 */
    public static boolean shouldAccumulate(boolean screenOn, boolean userPresent,
                                           boolean inTimedApp, boolean blocked, boolean inRest) {
        return screenOn && userPresent && inTimedApp && !blocked && !inRest;
    }

    /** 默认分组：未列出的包归入计时组（保守，与现有 v2.2 全机计时口径一致）。 */
    public static AppGroup defaultUnknown() { return AppGroup.ENTERTAINMENT; }
}
