package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

import java.util.*;

/** 控制引擎单测：分组优先级、单次上限、休息间隔、有效时长判定。 */
public class ControlEngineTest {

    @Test
    public void groupPriorityStudyOverUnlimited() {
        ControlEngine.AppScope scope = new ControlEngine.AppScope(
                Arrays.asList("com.study"), Arrays.asList("com.study", "com.maps"),
                Arrays.asList("com.game"));
        // 同包同时出现在 study/unlimited，study 优先
        assertEquals(ControlEngine.AppGroup.STUDY, scope.groupOf("com.study", ControlEngine.defaultUnknown()));
        assertEquals(ControlEngine.AppGroup.UNLIMITED, scope.groupOf("com.maps", ControlEngine.defaultUnknown()));
        assertEquals(ControlEngine.AppGroup.ENTERTAINMENT, scope.groupOf("com.game", ControlEngine.defaultUnknown()));
    }

    @Test
    public void onlyEntertainmentIsTimed() {
        ControlEngine.AppScope scope = new ControlEngine.AppScope(
                Arrays.asList("com.study"), Arrays.asList("com.maps"), Arrays.asList("com.game"));
        assertTrue(scope.isTimed("com.game", ControlEngine.defaultUnknown()));
        assertFalse(scope.isTimed("com.study", ControlEngine.defaultUnknown()));
        assertFalse(scope.isTimed("com.maps", ControlEngine.defaultUnknown()));
    }

    @Test
    public void unknownPkgDefaultsToTimed() {
        ControlEngine.AppScope scope = new ControlEngine.AppScope(null, null, Arrays.asList("com.game"));
        // 保守：未列入的包按计时组，与 v2.2 全机计时口径一致
        assertTrue(scope.isTimed("com.unknown", ControlEngine.defaultUnknown()));
    }

    @Test
    public void sessionCap() {
        assertFalse(ControlEngine.sessionCapReached(59, 60));
        assertTrue(ControlEngine.sessionCapReached(60, 60));
        assertTrue(ControlEngine.sessionCapReached(61, 60));
        assertFalse(ControlEngine.sessionCapReached(9999, 0));  // 0=不限
        assertFalse(ControlEngine.sessionCapReached(9999, -1));
    }

    @Test
    public void restWindow() {
        long end = 1_000_000L;
        ControlEngine.RestState r = new ControlEngine.RestState(end, 600);  // 休息 10 分钟
        assertFalse(ControlEngine.inRest(r, end - 1));
        assertTrue(ControlEngine.inRest(r, end));
        assertTrue(ControlEngine.inRest(r, end + 599_000L));
        assertEquals(60L, ControlEngine.restRemainingSec(r, end + 540_000L));
        assertFalse(ControlEngine.inRest(r, end + 600_000L));
        assertEquals(0L, ControlEngine.restRemainingSec(r, end + 600_000L));
    }

    @Test
    public void effectiveAccumulation() {
        assertTrue(ControlEngine.shouldAccumulate(true, true, true, false, false));
        assertFalse(ControlEngine.shouldAccumulate(false, true, true, false, false));  // 灭屏
        assertFalse(ControlEngine.shouldAccumulate(true, false, true, false, false));  // 未解锁
        assertFalse(ControlEngine.shouldAccumulate(true, true, false, false, false));  // 非娱乐App
        assertFalse(ControlEngine.shouldAccumulate(true, true, true, true, false));    // 阻断态
        assertFalse(ControlEngine.shouldAccumulate(true, true, true, false, true));    // 休息期
    }

    @Test
    public void zeroRestNeverBlocks() {
        ControlEngine.RestState r = new ControlEngine.RestState(1_000_000L, 0);
        assertFalse(ControlEngine.inRest(r, 1_000_000L));
        assertFalse(ControlEngine.inRest(null, 1_000_000L));
    }
}
