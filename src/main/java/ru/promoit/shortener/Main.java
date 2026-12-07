package ru.promoit.shortener;

import java.io.IOException;
import java.time.Clock;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import ru.promoit.shortener.config.AppConfig;
import ru.promoit.shortener.core.port.BrowserPort;
import ru.promoit.shortener.core.port.LinkRepository;
import ru.promoit.shortener.core.port.NotificationPort;
import ru.promoit.shortener.core.service.UrlShortenerService;
import ru.promoit.shortener.infra.DesktopBrowserAdapter;
import ru.promoit.shortener.infra.InMemoryLinkRepository;
import ru.promoit.shortener.infra.InMemoryNotificationAdapter;
import ru.promoit.shortener.infra.ShortCodeGenerator;
import ru.promoit.shortener.ui.ConsoleController;
import ru.promoit.shortener.ui.HttpServerController;

public class Main {
    public static void main(String[] args) throws IOException, InterruptedException {
        boolean cliMode = Arrays.asList(args).contains("--cli")
                || "cli".equalsIgnoreCase(System.getenv("APP_MODE"));

        AppConfig config = new AppConfig("application.properties");
        LinkRepository repository = new InMemoryLinkRepository();
        NotificationPort notificationPort = new InMemoryNotificationAdapter();
        BrowserPort browserPort = cliMode ? new DesktopBrowserAdapter() : _ -> {};
        ShortCodeGenerator codeGenerator = new ShortCodeGenerator();

        UrlShortenerService service = new UrlShortenerService(
                repository, notificationPort, browserPort, codeGenerator, config, Clock.systemUTC());

        // Фабрика легковесных виртуальных потоков (Java 21-25)
        ThreadFactory virtualThreadFactory = Thread.ofVirtual().name("ttl-cleanup-vt-", 0).factory();

        try (ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(virtualThreadFactory)) {
            scheduler.scheduleAtFixedRate(
                    service::cleanupExpiredLinks,
                    config.cleanupIntervalSeconds(),
                    config.cleanupIntervalSeconds(),
                    TimeUnit.SECONDS);

            if (cliMode) {
                ConsoleController controller = new ConsoleController(service, notificationPort);
                controller.start();
                return;
            }

            int port = resolvePort(System.getenv("PORT"));
            HttpServerController httpController = new HttpServerController(service, notificationPort, config, port);
            CountDownLatch shutdownLatch = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                httpController.stop();
                shutdownLatch.countDown();
            }));
            httpController.start();
            System.out.println("ShortLink TTL Engine HTTP server started on port " + httpController.getPort());
            shutdownLatch.await();
        }
    }

    static int resolvePort(String rawPort) {
        if (rawPort == null || rawPort.isBlank()) {
            return 8080;
        }
        int parsed = Integer.parseInt(rawPort.trim());
        if (parsed <= 0 || parsed > 65535) {
            throw new IllegalArgumentException("Некорректный порт: " + rawPort);
        }
        return parsed;
    }
}
