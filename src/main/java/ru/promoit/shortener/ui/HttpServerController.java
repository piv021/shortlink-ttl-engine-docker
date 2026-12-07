package ru.promoit.shortener.ui;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import ru.promoit.shortener.config.AppConfig;
import ru.promoit.shortener.core.exception.AccessDeniedException;
import ru.promoit.shortener.core.exception.LinkExpiredException;
import ru.promoit.shortener.core.exception.LinkNotFoundException;
import ru.promoit.shortener.core.model.ShortLink;
import ru.promoit.shortener.core.port.NotificationPort;
import ru.promoit.shortener.core.service.UrlShortenerService;

public class HttpServerController {
    private static final int MAX_BODY_BYTES = 16 * 1024;

    private final UrlShortenerService service;
    private final NotificationPort notificationPort;
    private final AppConfig config;
    private final HttpServer server;

    public HttpServerController(
            UrlShortenerService service,
            NotificationPort notificationPort,
            AppConfig config,
            int port)
            throws IOException {
        this.service = Objects.requireNonNull(service);
        this.notificationPort = Objects.requireNonNull(notificationPort);
        this.config = Objects.requireNonNull(config);
        this.server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        registerRoutes();
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    private void registerRoutes() {
        server.createContext("/", this::handleRoot);
        server.createContext("/health", this::handleHealth);
        server.createContext("/api/links", this::handleLinks);
        server.createContext("/api/notifications", this::handleNotifications);
        server.createContext("/r/", this::handleRedirect);
    }

    private void handleRoot(HttpExchange exchange) throws IOException {
        if (!"/".equals(exchange.getRequestURI().getPath())) {
            sendJson(exchange, 404, jsonError("Маршрут не найден"));
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, jsonError("Метод не поддерживается"));
            return;
        }
        sendHtml(exchange, 200, buildIndexHtml());
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, jsonError("Метод не поддерживается"));
            return;
        }
        String body = "{\"status\":\"UP\",\"service\":\"shortlink-ttl-engine\",\"version\":\"1.0.0\",\"java\":\""
                + escapeJson(System.getProperty("java.version", "25"))
                + "\"}";
        sendJson(exchange, 200, body);
    }

    private void handleLinks(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod().toUpperCase();
        try {
            if ("/api/links".equals(path)) {
                if ("GET".equals(method)) {
                    UUID userUuid = resolveUserUuid(exchange, null);
                    List<ShortLink> links = service.getUserLinks(userUuid);
                    sendJson(exchange, 200, serializeLinks(links));
                    return;
                }
                if ("POST".equals(method)) {
                    Map<String, String> payload = parseJsonObject(readBody(exchange));
                    String url = payload.get("url");
                    UUID userUuid = resolveOptionalUserUuid(exchange, payload.get("userUuid"));
                    Integer maxClicks = parseOptionalPositiveInt(payload.get("maxClicks"));
                    ShortLink created = service.createShortLink(url, userUuid, maxClicks);
                    sendJson(exchange, 201, serializeLink(created));
                    return;
                }
                sendJson(exchange, 405, jsonError("Метод не поддерживается"));
                return;
            }

            if (path.startsWith("/api/links/")) {
                String tail = path.substring("/api/links/".length());
                if (tail.endsWith("/limit") && "POST".equals(method)) {
                    String code = sanitizeCode(tail.substring(0, tail.length() - "/limit".length()));
                    updateLinkLimit(exchange, code);
                    return;
                }
                String code = sanitizeCode(tail);
                if ("PATCH".equals(method) || "PUT".equals(method)) {
                    updateLinkLimit(exchange, code);
                    return;
                }
                if ("DELETE".equals(method)) {
                    UUID userUuid = resolveUserUuid(exchange, null);
                    String shortUrl = config.baseDomain() + code;
                    service.deleteLink(shortUrl, userUuid);
                    sendJson(exchange, 200, "{\"deleted\":true,\"code\":\"" + escapeJson(code) + "\"}");
                    return;
                }
                sendJson(exchange, 405, jsonError("Метод не поддерживается"));
                return;
            }

            sendJson(exchange, 404, jsonError("Маршрут не найден"));
        } catch (Exception e) {
            handleException(exchange, e);
        }
    }

    private void updateLinkLimit(HttpExchange exchange, String code) throws IOException {
        Map<String, String> payload = parseJsonObject(readBody(exchange));
        UUID userUuid = resolveUserUuid(exchange, payload.get("userUuid"));
        Integer newLimit = parseOptionalPositiveInt(payload.get("maxClicks"));
        if (newLimit == null) {
            throw new IllegalArgumentException("Поле maxClicks обязательно и должно быть положительным числом.");
        }
        String shortUrl = config.baseDomain() + code;
        service.updateMaxClicks(shortUrl, userUuid, newLimit);
        String response = "{\"updated\":true,\"code\":\"" + escapeJson(code) + "\",\"maxClicks\":" + newLimit + "}";
        sendJson(exchange, 200, response);
    }

    private void handleNotifications(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, jsonError("Метод не поддерживается"));
            return;
        }
        try {
            UUID userUuid = resolveUserUuid(exchange, null);
            List<String> notes = notificationPort.consumeUserNotifications(userUuid);
            StringBuilder sb = new StringBuilder();
            sb.append("{\"userUuid\":\"").append(escapeJson(userUuid.toString())).append("\",\"notifications\":[");
            for (int i = 0; i < notes.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(escapeJson(notes.get(i))).append('"');
            }
            sb.append("]}");
            sendJson(exchange, 200, sb.toString());
        } catch (Exception e) {
            handleException(exchange, e);
        }
    }

    private void handleRedirect(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, jsonError("Метод не поддерживается"));
            return;
        }
        try {
            String path = exchange.getRequestURI().getPath();
            String code = sanitizeCode(path.substring("/r/".length()));
            String shortUrl = config.baseDomain() + code;
            String originalUrl = service.navigate(shortUrl);
            exchange.getResponseHeaders().set("Location", originalUrl);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            sendJson(exchange, 302, "{\"redirectUrl\":\"" + escapeJson(originalUrl) + "\"}");
        } catch (Exception e) {
            handleException(exchange, e);
        }
    }

    private void handleException(HttpExchange exchange, Exception e) throws IOException {
        int status = switch (e) {
            case IllegalArgumentException _ -> 400;
            case AccessDeniedException _ -> 403;
            case LinkNotFoundException _ -> 404;
            case LinkExpiredException _ -> 410;
            default -> 500;
        };
        String message = status == 500 ? "Внутренняя ошибка сервера" : e.getMessage();
        sendJson(exchange, status, jsonError(message));
    }

    private UUID resolveOptionalUserUuid(HttpExchange exchange, String bodyValue) {
        String raw = firstNonBlank(bodyValue, exchange.getRequestHeaders().getFirst("X-User-Uuid"));
        if (raw == null) {
            raw = queryParams(exchange.getRequestURI().getRawQuery()).get("userUuid");
        }
        if (raw == null || raw.isBlank()) {
            return UUID.randomUUID();
        }
        return parseUuid(raw);
    }

    private UUID resolveUserUuid(HttpExchange exchange, String bodyValue) {
        String raw = firstNonBlank(bodyValue, exchange.getRequestHeaders().getFirst("X-User-Uuid"));
        if (raw == null) {
            raw = queryParams(exchange.getRequestURI().getRawQuery()).get("userUuid");
        }
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Параметр userUuid (или заголовок X-User-Uuid) обязателен.");
        }
        return parseUuid(raw);
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException _) {
            throw new IllegalArgumentException("Некорректный формат UUID: " + raw);
        }
    }

    private static Integer parseOptionalPositiveInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            if (val <= 0) {
                throw new IllegalArgumentException("Значение maxClicks должно быть больше 0.");
            }
            return val;
        } catch (NumberFormatException _) {
            throw new IllegalArgumentException("Ожидалось целое число для maxClicks.");
        }
    }

    private static String sanitizeCode(String rawCode) {
        if (rawCode == null || rawCode.isBlank() || rawCode.contains("/")) {
            throw new IllegalArgumentException("Некорректный код короткой ссылки.");
        }
        return rawCode.trim();
    }

    private String extractCode(String shortUrl) {
        if (shortUrl.startsWith(config.baseDomain())) {
            return shortUrl.substring(config.baseDomain().length());
        }
        int idx = shortUrl.lastIndexOf('/');
        return idx >= 0 ? shortUrl.substring(idx + 1) : shortUrl;
    }

    private String serializeLink(ShortLink link) {
        String code = extractCode(link.getShortUrl());
        return "{"
                + "\"code\":\"" + escapeJson(code) + "\","
                + "\"shortUrl\":\"" + escapeJson(link.getShortUrl()) + "\","
                + "\"redirectPath\":\"/r/" + escapeJson(code) + "\","
                + "\"originalUrl\":\"" + escapeJson(link.getOriginalUrl()) + "\","
                + "\"ownerUuid\":\"" + escapeJson(link.getOwnerUuid().toString()) + "\","
                + "\"maxClicks\":" + link.getMaxClicks() + ","
                + "\"currentClicks\":" + link.getCurrentClicks() + ","
                + "\"createdAt\":\"" + escapeJson(link.getCreatedAt().toString()) + "\","
                + "\"expiresAt\":\"" + escapeJson(link.getExpiresAt().toString()) + "\""
                + "}";
    }

    private String serializeLinks(List<ShortLink> links) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < links.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(serializeLink(links.get(i)));
        }
        sb.append(']');
        return sb.toString();
    }

    private static String jsonError(String message) {
        return "{\"error\":\"" + escapeJson(message == null ? "Ошибка" : message) + "\"}";
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            byte[] bytes = is.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new IllegalArgumentException("Превышен допустимый размер тела запроса.");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> queryParams(String rawQuery) {
        Map<String, String> result = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                result.put(k, v);
            }
        }
        return result;
    }

    static Map<String, String> parseJsonObject(String json) {
        Map<String, String> map = new HashMap<>();
        if (json == null) {
            return map;
        }
        String trimmed = json.trim();
        if (trimmed.isEmpty()) {
            return map;
        }
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            throw new IllegalArgumentException("Ожидался корректный JSON-объект.");
        }
        int i = 1;
        int len = trimmed.length() - 1;
        while (i < len) {
            i = skipWhitespace(trimmed, i, len);
            if (i >= len) break;
            if (trimmed.charAt(i) == ',') {
                i++;
                continue;
            }
            if (trimmed.charAt(i) != '"') {
                throw new IllegalArgumentException("Некорректный ключ JSON.");
            }
            int[] keyEnd = new int[1];
            String key = readJsonString(trimmed, i, len, keyEnd);
            i = skipWhitespace(trimmed, keyEnd[0], len);
            if (i >= len || trimmed.charAt(i) != ':') {
                throw new IllegalArgumentException("Ожидался ':' после ключа JSON.");
            }
            i = skipWhitespace(trimmed, i + 1, len);
            if (i >= len) {
                throw new IllegalArgumentException("Отсутствует значение JSON.");
            }
            char ch = trimmed.charAt(i);
            if (ch == '"') {
                int[] valEnd = new int[1];
                String value = readJsonString(trimmed, i, len, valEnd);
                map.put(key, value);
                i = valEnd[0];
            } else {
                int start = i;
                while (i < len && trimmed.charAt(i) != ',' && !Character.isWhitespace(trimmed.charAt(i))) {
                    i++;
                }
                String token = trimmed.substring(start, i);
                if (!"null".equals(token)) {
                    map.put(key, token);
                }
            }
        }
        return map;
    }

    private static int skipWhitespace(String s, int idx, int len) {
        while (idx < len && Character.isWhitespace(s.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static String readJsonString(String s, int startQuote, int len, int[] outNextIdx) {
        StringBuilder sb = new StringBuilder();
        int i = startQuote + 1;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
                if (i >= len) {
                    throw new IllegalArgumentException("Незавершённая escape-последовательность в JSON.");
                }
                char esc = s.charAt(i);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (i + 4 >= len) {
                            throw new IllegalArgumentException("Некорректный unicode escape в JSON.");
                        }
                        sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                        i += 4;
                    }
                    default -> throw new IllegalArgumentException("Неподдерживаемый escape-символ в JSON.");
                }
                i++;
            } else if (c == '"') {
                outNextIdx[0] = i + 1;
                return sb.toString();
            } else {
                sb.append(c);
                i++;
            }
        }
        throw new IllegalArgumentException("Незакрытая строка в JSON.");
    }

    private static String escapeJson(String input) {
        if (input == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 8);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendHtml(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String buildIndexHtml() {
        return """
                <!DOCTYPE html>
                <html lang="ru">
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1.0">
                  <title>ShortLink TTL Engine</title>
                  <style>
                    body { font-family: system-ui, -apple-system, sans-serif; background: #0f172a; color: #e2e8f0; margin: 0; padding: 24px; }
                    .container { max-width: 860px; margin: 0 auto; }
                    .card { background: #1e293b; border: 1px solid #334155; border-radius: 12px; padding: 20px; margin-bottom: 18px; }
                    h1 { margin: 0 0 8px 0; font-size: 1.5rem; color: #60a5fa; }
                    .muted { color: #94a3b8; font-size: 0.9rem; }
                    .row { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 12px; }
                    input { background: #0f172a; color: #f8fafc; border: 1px solid #475569; border-radius: 8px; padding: 10px 12px; font-size: 0.95rem; }
                    input[type="url"] { flex: 1 1 360px; }
                    input[type="number"] { width: 130px; }
                    button { background: #2563eb; color: #fff; border: none; border-radius: 8px; padding: 10px 16px; font-weight: 600; cursor: pointer; }
                    button.secondary { background: #334155; }
                    button.danger { background: #dc2626; padding: 6px 10px; font-size: 0.85rem; }
                    table { width: 100%; border-collapse: collapse; margin-top: 12px; font-size: 0.9rem; }
                    th, td { text-align: left; padding: 8px; border-bottom: 1px solid #334155; }
                    a { color: #38bdf8; }
                    .status { margin-top: 10px; color: #34d399; min-height: 20px; }
                    .status.err { color: #f87171; }
                  </style>
                </head>
                <body>
                  <div class="container">
                    <div class="card">
                      <h1>ShortLink TTL Engine (Java 25 LTS)</h1>
                      <div class="muted">UUID пользователя: <code id="uuidLabel"></code>
                        <button type="button" class="secondary" onclick="refreshLinks()" style="margin-left:8px;padding:4px 10px;">Обновить</button>
                      </div>
                      <form class="row" onsubmit="createLink(event)">
                        <input id="urlInput" type="url" placeholder="https://example.com/long-path" required>
                        <input id="limitInput" type="number" min="1" value="5" required>
                        <button type="submit">Сократить</button>
                      </form>
                      <div id="statusMsg" class="status"></div>
                    </div>
                    <div class="card">
                      <h2 style="margin:0 0 8px 0;font-size:1.1rem;">Активные ссылки</h2>
                      <table>
                        <thead><tr><th>Короткая ссылка</th><th>Исходный URL</th><th>Переходы</th><th>Действие</th></tr></thead>
                        <tbody id="linksBody"></tbody>
                      </table>
                    </div>
                  </div>
                  <script>
                    let userUuid = localStorage.getItem('shortlink_uuid');
                    if (!userUuid) {
                      userUuid = (crypto.randomUUID ? crypto.randomUUID() : '11111111-1111-4111-8111-111111111111');
                      localStorage.setItem('shortlink_uuid', userUuid);
                    }
                    document.getElementById('uuidLabel').textContent = userUuid;

                    function setStatus(text, isErr) {
                      const el = document.getElementById('statusMsg');
                      el.textContent = text;
                      el.className = isErr ? 'status err' : 'status';
                    }

                    async function createLink(e) {
                      e.preventDefault();
                      const url = document.getElementById('urlInput').value.trim();
                      const maxClicks = parseInt(document.getElementById('limitInput').value, 10);
                      const res = await fetch('/api/links', {
                        method: 'POST',
                        headers: {'Content-Type': 'application/json'},
                        body: JSON.stringify({url, maxClicks, userUuid})
                      });
                      const data = await res.json();
                      if (!res.ok) {
                        setStatus(data.error || 'Ошибка создания ссылки', true);
                        return;
                      }
                      setStatus('Создана ссылка: ' + data.shortUrl, false);
                      document.getElementById('urlInput').value = '';
                      await refreshLinks();
                    }

                    async function deleteLink(code) {
                      await fetch('/api/links/' + encodeURIComponent(code), {
                        method: 'DELETE',
                        headers: {'X-User-Uuid': userUuid}
                      });
                      await refreshLinks();
                    }

                    async function refreshLinks() {
                      const res = await fetch('/api/links?userUuid=' + encodeURIComponent(userUuid));
                      const links = await res.json();
                      const tbody = document.getElementById('linksBody');
                      tbody.replaceChildren();
                      for (const item of links) {
                        const tr = document.createElement('tr');
                        const tdShort = document.createElement('td');
                        const a = document.createElement('a');
                        a.href = item.redirectPath;
                        a.target = '_blank';
                        a.rel = 'noopener noreferrer';
                        a.textContent = item.shortUrl;
                        tdShort.appendChild(a);

                        const tdOrig = document.createElement('td');
                        tdOrig.textContent = item.originalUrl;

                        const tdClicks = document.createElement('td');
                        tdClicks.textContent = item.currentClicks + ' / ' + item.maxClicks;

                        const tdAct = document.createElement('td');
                        const btn = document.createElement('button');
                        btn.className = 'danger';
                        btn.textContent = 'Удалить';
                        btn.onclick = () => deleteLink(item.code);
                        tdAct.appendChild(btn);

                        tr.append(tdShort, tdOrig, tdClicks, tdAct);
                        tbody.appendChild(tr);
                      }
                    }

                    refreshLinks();
                  </script>
                </body>
                </html>
                """;
    }
}
