package com.jay.kidguard.core;

import java.util.Locale;

/**
 * 局域网家长端协议（v2.3，纯函数，无 Android 依赖，可 JVM 单测）。
 * 借鉴 planyourtv wallpaper/PhoneServer.kt + web/ParentWebAdmin.kt：
 *   - 随机 token 必须匹配（恒定时间比较）
 *   - same-origin 校验（Origin 头必须为空或等于本机地址）
 *   - 敏感命令需家长 PIN 二次确认（由调用方 PinGuard 执行）
 *   - 命令白名单，未知命令拒绝
 */
public final class ParentWebProtocol {

    public enum Command {
        STATUS,          // 读状态（今日已用/剩余/状态），只读
        TAKE_OVER,       // 临时解锁（敏感）
        STOP_TIMER,      // 结束计时（敏感）
        START_MANUAL,    // 开始单次计时（敏感）
        SET_CURFEW,      // 改宵禁起止（敏感）
        SET_DAILY_LIMIT  // 改日上限（敏感）
    }

    private ParentWebProtocol() {}

    /** token 恒定时间比较，防时序侧信道。 */
    public static boolean tokenMatches(String urlToken, String storedToken) {
        if (urlToken == null || storedToken == null || storedToken.isEmpty()) return false;
        return PinVault.constantTimeEquals(urlToken, storedToken);
    }

    /** same-origin：Origin 为空（同源表单/直接访问）或严格等于 http://host:port 才放行。 */
    public static boolean sameOriginOk(String originHeader, String host, int port) {
        if (originHeader == null || originHeader.trim().isEmpty()) return true;
        String expected = "http://" + host.toLowerCase(Locale.US) + ":" + port;
        String actual = originHeader.trim().toLowerCase(Locale.US);
        // 允许尾部斜杠
        if (actual.endsWith("/")) actual = actual.substring(0, actual.length() - 1);
        return expected.equals(actual);
    }

    /** 命令白名单解析：路径段 -> Command，未知返回 null。 */
    public static Command parseCommand(String path) {
        if (path == null) return null;
        String p = path.toLowerCase(Locale.US);
        if (p.startsWith("/")) p = p.substring(1);
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        if (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        switch (p) {
            case "status": return Command.STATUS;
            case "takeover": return Command.TAKE_OVER;
            case "stoptimer": return Command.STOP_TIMER;
            case "startmanual": return Command.START_MANUAL;
            case "setcurfew": return Command.SET_CURFEW;
            case "setdailylimit": return Command.SET_DAILY_LIMIT;
            default: return null;
        }
    }

    /** 是否敏感命令（需家长 PIN 二次确认）。STATUS 是唯一只读命令。 */
    public static boolean isSensitive(Command c) {
        return c != null && c != Command.STATUS;
    }

    /** 从查询串取参数（简单 key=value&...，URL 解码交给调用方）。 */
    public static String queryParam(String query, String key) {
        if (query == null || key == null) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            if (pair.substring(0, eq).equals(key)) return pair.substring(eq + 1);
        }
        return null;
    }

    /** JSON 字符串转义（防注入到状态响应）。 */
    public static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 构造状态响应 JSON（字段固定，值转义）。 */
    public static String statusJson(String state, long usedSec, long remainingSec,
                                    boolean curfewEnabled, int curfewStartMin, int curfewEndMin,
                                    int extCount, String dayKey) {
        return "{\"ok\":true,\"state\":\"" + jsonEscape(state) + "\","
                + "\"usedSec\":" + usedSec + ",\"remainingSec\":" + remainingSec + ","
                + "\"curfewEnabled\":" + curfewEnabled + ","
                + "\"curfewStartMin\":" + curfewStartMin + ",\"curfewEndMin\":" + curfewEndMin + ","
                + "\"extCount\":" + extCount + ","
                + "\"dayKey\":\"" + jsonEscape(dayKey) + "\"}";
    }

    /** 构造统一结果 JSON。 */
    public static String resultJson(boolean ok, String message) {
        return "{\"ok\":" + ok + ",\"message\":\"" + jsonEscape(message) + "\"}";
    }
}
