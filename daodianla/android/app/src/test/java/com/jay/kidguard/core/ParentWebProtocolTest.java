package com.jay.kidguard.core;

import org.junit.Test;
import static org.junit.Assert.*;

/** 局域网家长端协议单测：token / same-origin / 命令白名单 / 注入防护。 */
public class ParentWebProtocolTest {

    @Test
    public void tokenMatchConstantTime() {
        assertTrue(ParentWebProtocol.tokenMatches("abc123", "abc123"));
        assertFalse(ParentWebProtocol.tokenMatches("abc124", "abc123"));
        assertFalse(ParentWebProtocol.tokenMatches(null, "abc123"));
        assertFalse(ParentWebProtocol.tokenMatches("abc123", ""));
    }

    @Test
    public void sameOriginRules() {
        assertTrue(ParentWebProtocol.sameOriginOk(null, "192.168.1.5", 8790));   // 同源直访
        assertTrue(ParentWebProtocol.sameOriginOk("", "192.168.1.5", 8790));
        assertTrue(ParentWebProtocol.sameOriginOk("http://192.168.1.5:8790", "192.168.1.5", 8790));
        assertTrue(ParentWebProtocol.sameOriginOk("http://192.168.1.5:8790/", "192.168.1.5", 8790));
        assertFalse(ParentWebProtocol.sameOriginOk("http://evil.com:8790", "192.168.1.5", 8790));
        assertFalse(ParentWebProtocol.sameOriginOk("http://192.168.1.5:9999", "192.168.1.5", 8790));
    }

    @Test
    public void commandWhitelist() {
        assertEquals(ParentWebProtocol.Command.STATUS, ParentWebProtocol.parseCommand("/status"));
        assertEquals(ParentWebProtocol.Command.TAKE_OVER, ParentWebProtocol.parseCommand("/takeover?pin=1"));
        assertEquals(ParentWebProtocol.Command.SET_CURFEW, ParentWebProtocol.parseCommand("/setcurfew"));
        assertNull(ParentWebProtocol.parseCommand("/admin"));      // 未列入白名单
        assertNull(ParentWebProtocol.parseCommand("/../etc/passwd"));
        assertNull(ParentWebProtocol.parseCommand(null));
    }

    @Test
    public void sensitiveCommandsNeedPin() {
        assertFalse(ParentWebProtocol.isSensitive(ParentWebProtocol.Command.STATUS));
        assertTrue(ParentWebProtocol.isSensitive(ParentWebProtocol.Command.TAKE_OVER));
        assertTrue(ParentWebProtocol.isSensitive(ParentWebProtocol.Command.SET_DAILY_LIMIT));
    }

    @Test
    public void queryParamParsing() {
        assertEquals("890408", ParentWebProtocol.queryParam("pin=890408&min=30", "pin"));
        assertEquals("30", ParentWebProtocol.queryParam("pin=890408&min=30", "min"));
        assertNull(ParentWebProtocol.queryParam("pin=890408", "missing"));
    }

    @Test
    public void jsonEscapeBlocksInjection() {
        assertEquals("a\\\"b", ParentWebProtocol.jsonEscape("a\"b"));
        assertEquals("a\\\\b", ParentWebProtocol.jsonEscape("a\\b"));
        assertEquals("a\\nb", ParentWebProtocol.jsonEscape("a\nb"));
        assertEquals("", ParentWebProtocol.jsonEscape(null));
    }

    @Test
    public void statusJsonIsValidShape() {
        String json = ParentWebProtocol.statusJson("IDLE", 60L, 300L, true, 1320, 360, 2, "2026-11-28");
        assertTrue(json.startsWith("{\"ok\":true"));
        assertTrue(json.contains("\"state\":\"IDLE\""));
        assertTrue(json.contains("\"usedSec\":60"));
        assertTrue(json.contains("\"remainingSec\":300"));
        assertTrue(json.contains("\"dayKey\":\"2026-11-28\""));
        assertFalse(json.contains("\n"));   // 无裸换行，合法 JSON
    }
}
