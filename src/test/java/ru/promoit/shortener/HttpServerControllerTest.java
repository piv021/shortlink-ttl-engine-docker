package ru.promoit.shortener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.promoit.shortener.config.AppConfig;
import ru.promoit.shortener.core.service.UrlShortenerService;
import ru.promoit.shortener.infra.InMemoryLinkRepository;
import ru.promoit.shortener.infra.InMemoryNotificationAdapter;
import ru.promoit.shortener.infra.ShortCodeGenerator;
import ru.promoit.shortener.ui.HttpServerController;

class HttpServerControllerTest {
    private static final Pattern CODE_PATTERN = Pattern.compile("\"code\":\"([^\"]+)\"");

    private HttpServerController controller;
    private HttpClient client;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        AppConfig config = new AppConfig("clck.ru/", 6, Duration.ofHours(24), 3, 60);
        InMemoryNotificationAdapter notifications = new InMemoryNotificationAdapter();
        UrlShortenerService service = new UrlShortenerService(
                new InMemoryLinkRepository(),
                notifications,
                _ -> {},
                new ShortCodeGenerator(),
                config,
                Clock.systemUTC());
        controller = new HttpServerController(service, notifications, config, 0);
        controller.start();
        baseUrl = "http://127.0.0.1:" + controller.getPort();
        client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @AfterEach
    void tearDown() {
        controller.stop();
    }

    @Test
    @DisplayName("E2E HTTP: health, UI, create, list, redirect, click limit, notifications, update, delete")
    void shouldExecuteFullHttpEndToEndFlow() throws Exception {
        HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        assertTrue(health.body().contains("\"status\":\"UP\""));

        HttpResponse<String> ui = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ui.statusCode());
        assertTrue(ui.body().contains("ShortLink TTL Engine"));

        UUID userUuid = UUID.randomUUID();
        String createBody = "{\"url\":\"https://example.com/docs\",\"maxClicks\":1,\"userUuid\":\""
                + userUuid + "\"}";
        HttpResponse<String> created = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/links"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(createBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, created.statusCode());
        Matcher matcher = CODE_PATTERN.matcher(created.body());
        assertTrue(matcher.find());
        String code = matcher.group(1);

        HttpResponse<String> listed = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/links?userUuid=" + userUuid))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listed.statusCode());
        assertTrue(listed.body().contains(code));

        HttpResponse<String> redirect = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/r/" + code)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(302, redirect.statusCode());
        assertEquals("https://example.com/docs", redirect.headers().firstValue("Location").orElse(""));

        HttpResponse<String> exhausted = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/r/" + code)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(410, exhausted.statusCode());

        HttpResponse<String> notes = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/notifications?userUuid=" + userUuid))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, notes.statusCode());
        assertTrue(notes.body().contains(code));

        HttpResponse<String> updated = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/links/" + code + "/limit"))
                        .header("Content-Type", "application/json")
                        .header("X-User-Uuid", userUuid.toString())
                        .POST(HttpRequest.BodyPublishers.ofString("{\"maxClicks\":3}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, updated.statusCode());

        HttpResponse<String> secondRedirect = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/r/" + code)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(302, secondRedirect.statusCode());

        HttpResponse<String> deleted = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/links/" + code))
                        .header("X-User-Uuid", userUuid.toString())
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, deleted.statusCode());

        HttpResponse<String> missing = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/r/" + code)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missing.statusCode());
    }

    @Test
    @DisplayName("HTTP error handling: 400 invalid URL, 403 non-owner, 404 unknown code")
    void shouldReturnProperHttpErrorStatuses() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();

        HttpResponse<String> invalid = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/links"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"ftp://bad\",\"userUuid\":\"" + owner + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, invalid.statusCode());

        HttpResponse<String> created = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/links"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"https://ok.ru\",\"userUuid\":\"" + owner + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        Matcher matcher = CODE_PATTERN.matcher(created.body());
        assertTrue(matcher.find());
        String code = matcher.group(1);

        HttpResponse<String> forbidden = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/links/" + code))
                        .header("X-User-Uuid", stranger.toString())
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, forbidden.statusCode());

        HttpResponse<String> notFound = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/r/doesnotexist")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, notFound.statusCode());
    }
}
