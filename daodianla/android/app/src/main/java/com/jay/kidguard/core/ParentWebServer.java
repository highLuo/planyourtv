package com.jay.kidguard.core;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

/**
 * 局域网家长端 HTTP 服务（v2.3）。
 * 用 Java 标准 ServerSocket 实现，不引入 NanoHTTPD 依赖（避免供应链与构建风险）。
 *
 * 安全设计（对齐 planyourtv PhoneServer.kt / ParentWebAdmin.kt）：
 *   - 绑定 0.0.0.0:8790，仅同 WiFi 可达（无公网端口映射）；
 *   - URL 带随机 token（UUID），token 不匹配直接 403；
 *   - same-origin 校验 Origin 头；
 *   - 命令白名单，敏感命令需家长 PIN 二次确认；
 *   - 默认关闭，家长在设置里手动开启才启动。
 */
public final class ParentWebServer {

    public static final int PORT = 8790;

    private final Context app;
    private ServerSocket server;
    private Thread thread;
    private volatile boolean running;

    public ParentWebServer(Context app) { this.app = app.getApplicationContext(); }

    /** 生成随机 token 并落盘（仅首次）。 */
    public String ensureToken() {
        String token = GuardStore.getWebToken(app);
        if (token == null || token.isEmpty()) {
            token = UUID.randomUUID().toString().replace("-", "");
            GuardStore.setWebToken(app, token);
        }
        return token;
    }

    /** 本机局域网地址（供家长在设置页展示访问 URL）。 */
    public String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> e = java.net.NetworkInterface.getNetworkInterfaces();
            while (e.hasMoreElements()) {
                java.net.NetworkInterface ni = e.nextElement();
                java.util.Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return "127.0.0.1";
    }

    public synchronized void start() {
        if (running) return;
        ensureToken();
        running = true;
        thread = new Thread(() -> {
            try {
                server = new ServerSocket(PORT);
                while (running) {
                    try {
                        Socket client = server.accept();
                        handle(client);
                    } catch (IOException e) {
                        if (running) android.util.Log.e("ParentWebServer", "accept error", e);
                    }
                }
            } catch (IOException e) {
                android.util.Log.e("ParentWebServer", "bind error", e);
            }
        }, "parent-web-server");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (server != null) {
            try { server.close(); } catch (IOException ignored) { }
            server = null;
        }
        thread = null;
    }

    private void handle(Socket client) {
        try (Socket s = client) {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = in.readLine();
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String target = parts[1];

            String origin = null;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.US).startsWith("origin:")) {
                    origin = line.substring(line.indexOf(':') + 1).trim();
                }
            }

            String host = localIp();
            String storedToken = GuardStore.getWebToken(app);
            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;
            String query = q >= 0 ? target.substring(q + 1) : "";
            String urlToken = ParentWebProtocol.queryParam(query, "token");
            ParentWebProtocol.Command cmd = ParentWebProtocol.parseCommand(path);

            String body;
            int status;
            if (!"GET".equals(method) && !"POST".equals(method)) {
                status = 405; body = ParentWebProtocol.resultJson(false, "method not allowed");
            } else if (!ParentWebProtocol.tokenMatches(urlToken, storedToken)) {
                status = 403; body = ParentWebProtocol.resultJson(false, "invalid token");
            } else if (!ParentWebProtocol.sameOriginOk(origin, host, PORT)) {
                status = 403; body = ParentWebProtocol.resultJson(false, "cross-origin rejected");
            } else if (cmd == null) {
                status = 404; body = ParentWebProtocol.resultJson(false, "unknown command");
            } else {
                String[] out = execute(cmd, query);
                status = out[0].equals("ok") ? 200 : 403;
                body = out[1];
            }
            respond(s, status, body);
        } catch (Exception e) {
            android.util.Log.e("ParentWebServer", "handle error", e);
        }
    }

    /** 执行命令，返回 {status("ok"/"denied"), json}。敏感命令必须带 pin 参数。 */
    private String[] execute(ParentWebProtocol.Command cmd, String query) {
        if (ParentWebProtocol.isSensitive(cmd)) {
            String pin = ParentWebProtocol.queryParam(query, "pin");
            if (pin == null || !PinGuard.verify(app, PinGuard.Kind.PARENT, pin)) {
                return new String[]{"denied", ParentWebProtocol.resultJson(false, "parent PIN required")};
            }
        }
        switch (cmd) {
            case STATUS: {
                long usedSec = GuardStore.getDailyUsedMs(app) / 1000L;
                long capSec = GuardStore.getCapSec(app) + GuardStore.getExtSec(app);
                long remaining = Math.max(0, capSec - usedSec);
                String state = GuardStore.getDueLock(app) ? "QUIZ_LOCKED"
                        : GuardStore.getCurfewArmed(app) ? "CURFEW_LOCKED" : "IDLE";
                String json = ParentWebProtocol.statusJson(state, usedSec, remaining,
                        GuardStore.getCurfewEnabled(app), GuardStore.getCurfewStartMin(app),
                        GuardStore.getCurfewEndMin(app), GuardStore.getExtCount(app),
                        GuardStore.getDayKey(app));
                return new String[]{"ok", json};
            }
            case TAKE_OVER: {
                // 家长接管：追加 15 分钟（与本地家长解锁同口径），写审计
                long grant = GuardStore.getUnlockGrantSec(app);
                GuardStore.setExtSec(app, GuardStore.getExtSec(app) + grant);
                GuardStore.setSessionActive(app, true);
                GuardStore.setDueLock(app, false);
                android.util.Log.i("KidGuard", "AUDIT WEB_TAKE_OVER +" + grant + "s");
                return new String[]{"ok", ParentWebProtocol.resultJson(true, "takeover granted")};
            }
            case STOP_TIMER: {
                GuardStore.setSessionActive(app, false);
                GuardStore.setTracking(app, false);
                android.util.Log.i("KidGuard", "AUDIT WEB_STOP_TIMER");
                return new String[]{"ok", ParentWebProtocol.resultJson(true, "timer stopped")};
            }
            case START_MANUAL: {
                // 单次计时：5-120 分钟，参数 min
                String minStr = ParentWebProtocol.queryParam(query, "min");
                int min = 20;
                try { if (minStr != null) min = Integer.parseInt(minStr); } catch (Exception ignored) { }
                if (min < 5) min = 5;
                if (min > 120) min = 120;
                GuardStore.setCapSec(app, min * 60L);
                GuardStore.setSessionActive(app, true);
                GuardStore.setDueLock(app, false);
                android.util.Log.i("KidGuard", "AUDIT WEB_START_MANUAL " + min + "min");
                return new String[]{"ok", ParentWebProtocol.resultJson(true, "manual " + min + "min")};
            }
            case SET_CURFEW: {
                String start = ParentWebProtocol.queryParam(query, "start");
                String end = ParentWebProtocol.queryParam(query, "end");
                try {
                    if (start != null) GuardStore.setCurfewStartMin(app, CurfewEngine.parseTime(start));
                    if (end != null) GuardStore.setCurfewEndMin(app, CurfewEngine.parseTime(end));
                } catch (IllegalArgumentException e) {
                    return new String[]{"denied", ParentWebProtocol.resultJson(false, "invalid time format")};
                }
                return new String[]{"ok", ParentWebProtocol.resultJson(true, "curfew updated")};
            }
            case SET_DAILY_LIMIT: {
                String minStr = ParentWebProtocol.queryParam(query, "min");
                try {
                    int min = Integer.parseInt(minStr);
                    if (min < 10 || min > 600) return new String[]{"denied", ParentWebProtocol.resultJson(false, "min out of range")};
                    GuardStore.setCapSec(app, min * 60L);
                } catch (Exception e) {
                    return new String[]{"denied", ParentWebProtocol.resultJson(false, "invalid min")};
                }
                return new String[]{"ok", ParentWebProtocol.resultJson(true, "daily limit updated")};
            }
            default:
                return new String[]{"denied", ParentWebProtocol.resultJson(false, "unsupported")};
        }
    }

    private void respond(Socket s, int status, String body) throws IOException {
        OutputStream out = s.getOutputStream();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 403 ? "Forbidden"
                : status == 404 ? "Not Found" : status == 405 ? "Method Not Allowed" : "Error";
        String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }
}
