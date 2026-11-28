package com.jay.kidguard.core;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class DeviceGuardPolicyTest {

    @Test
    public void entryAvailability() {
        assertTrue(DeviceGuardPolicy.isEntryAvailable(DeviceGuardPolicy.Entry.NOTIFICATION, true, false, false));
        assertTrue(DeviceGuardPolicy.isEntryAvailable(DeviceGuardPolicy.Entry.VISIBLE_ICON, false, false, false));
        assertFalse(DeviceGuardPolicy.isEntryAvailable(DeviceGuardPolicy.Entry.VISIBLE_ICON, true, false, false));
        assertTrue(DeviceGuardPolicy.isEntryAvailable(DeviceGuardPolicy.Entry.LAN_WEB, true, true, false));
        assertFalse(DeviceGuardPolicy.isEntryAvailable(DeviceGuardPolicy.Entry.LAN_WEB, true, false, false));
        assertTrue(DeviceGuardPolicy.isEntryAvailable(DeviceGuardPolicy.Entry.SECRET_CODE, true, false, true));
        assertFalse(DeviceGuardPolicy.isEntryAvailable(null, true, false, false));
    }

    @Test
    public void canHideIconNeedsSurvivor() {
        assertFalse("服务死后必须有非通知入口可进", DeviceGuardPolicy.canHideIcon(false, false));
        assertTrue(DeviceGuardPolicy.canHideIcon(true, false));
        assertTrue(DeviceGuardPolicy.canHideIcon(false, true));
    }

    @Test
    public void warningText() {
        String danger = DeviceGuardPolicy.hideIconWarning(false, false);
        assertTrue(danger.contains("无法恢复"));

        String ok = DeviceGuardPolicy.hideIconWarning(true, true);
        assertTrue(ok.contains("局域网网页"));
        assertTrue(ok.contains("拨号盘暗码"));
        assertFalse(ok.contains("可见图标"));
    }

    @Test
    public void labelsDedupAndOrder() {
        List<String> labels = DeviceGuardPolicy.availableEntryLabels(true, true, true);
        assertEquals(3, labels.size());
        assertEquals("局域网网页", labels.get(0));
        assertEquals("拨号盘暗码", labels.get(1));
        assertEquals("通知栏", labels.get(2));

        List<String> all = DeviceGuardPolicy.availableEntryLabels(false, true, true);
        assertEquals(4, all.size());
        assertTrue(all.contains("可见图标"));
    }

    @Test
    public void healEvents() {
        for (DeviceGuardPolicy.HealEvent e : DeviceGuardPolicy.HealEvent.values()) {
            assertTrue(DeviceGuardPolicy.shouldHeal(e));
        }
        assertFalse(DeviceGuardPolicy.shouldHeal(null));
        assertEquals("HEAL_BOOT", DeviceGuardPolicy.auditTag(DeviceGuardPolicy.HealEvent.BOOT_COMPLETED));
        assertEquals("HEAL_JOB", DeviceGuardPolicy.auditTag(DeviceGuardPolicy.HealEvent.JOB_PERIODIC));
        assertEquals("HEAL_UNKNOWN", DeviceGuardPolicy.auditTag(null));
    }

    @Test
    public void jobInterval() {
        assertEquals(15L * 60L * 1000L, DeviceGuardPolicy.jobIntervalMs());
        assertTrue(DeviceGuardPolicy.jobIntervalMs() >= 15L * 60L * 1000L);
    }

    @Test
    public void emptyLabelsImmutable() {
        assertTrue(DeviceGuardPolicy.emptyLabels().isEmpty());
    }
}
