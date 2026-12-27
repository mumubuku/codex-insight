package local.insight;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MonitorTest {
    @TempDir Path temp;

    private Monitor monitor() throws Exception {
        Files.createDirectories(temp.resolve("sessions"));
        return new Monitor(temp.toString(), temp.resolve("index").toString(), 2000);
    }

    private void addLog(String id) throws IOException {
        String row = "{\"timestamp\":\"2026-12-27T08:10:00.000Z\",\"type\":\"session_meta\","
                + "\"payload\":{\"id\":\"" + id + "\"}}\n";
        Files.write(temp.resolve("sessions").resolve(id + ".jsonl"), row.getBytes(UTF_8));
    }

    private Map<?,?> find(Monitor source, String id) {
        for (Object item : (List<?>) source.overview().get("sessions")) {
            Map<?,?> row = (Map<?,?>) item;
            if (id.equals(row.get("id"))) return row;
        }
        throw new AssertionError("Missing test session");
    }

    @Test void loopbackBindingAndHttpChecksAreIndependent() throws Exception {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
        factory.setAddress(InetAddress.getByAddress(new byte[4]));
        new InsightApplication().loopbackOnly().customize(factory);
        assertEquals("127.0.0.1", factory.getAddress().getHostAddress());
        assertTrue(InsightApplication.allowRequest("127.0.0.1", "localhost", "/api/overview", "same-origin"));
        assertTrue(InsightApplication.allowRequest("127.0.0.1", "127.0.0.1", "/api/status", null));
        assertFalse(InsightApplication.allowRequest("192.0.2.1", "localhost", "/api/status", null));
        assertFalse(InsightApplication.allowRequest("127.0.0.1", "example.invalid", "/", null));
        assertFalse(InsightApplication.allowRequest("127.0.0.1", "localhost", "/api/status", "cross-site"));
    }

    @Test void catalogFailureDropsCachedLabelsAndRecoversWithoutRestart() throws Exception {
        String id = UUID.randomUUID().toString();
        Path catalog = temp.resolve("state_5.sqlite");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + catalog);
             Statement s = db.createStatement()) {
            s.execute("CREATE TABLE threads (id TEXT,title TEXT,cwd TEXT,model TEXT,archived INTEGER,created_at INTEGER)");
            s.execute("INSERT INTO threads VALUES ('" + id + "','test-title','/test/project','model',0,1)");
        }
        Monitor m = monitor();
        try {
            addLog(id);
            m.scan();
            assertEquals("test-title", find(m, id).get("title"));
            assertEquals("project", find(m, id).get("project"));
            Path moved = Files.move(catalog, temp.resolve("offline.sqlite"));
            addLog(UUID.randomUUID().toString()); // New logs force a catalog refresh.
            m.scan();
            assertEquals(false, m.overview().get("catalog"));
            assertEquals(true, m.status().get("healthy"));
            assertNull(find(m, id).get("title"));
            assertNull(find(m, id).get("project"));
            Files.move(moved, catalog);
            addLog(UUID.randomUUID().toString());
            m.scan();
            assertEquals("test-title", find(m, id).get("title"));
        } finally {
            m.close();
        }
    }

    @Test void movingUnchangedLogUpdatesArchiveStatusWithoutCatalog() throws Exception {
        Monitor m = monitor();
        try {
            String id = UUID.randomUUID().toString();
            addLog(id);
            Path current = temp.resolve("sessions").resolve(id + ".jsonl");
            Path archive = Files.createDirectories(temp.resolve("archived_sessions")).resolve(current.getFileName());
            m.scan();
            assertFalse(Boolean.TRUE.equals(find(m, id).get("archived")));
            Files.move(current, archive);
            m.scan();
            assertEquals(true, find(m, id).get("archived"));
            assertEquals(archive, m.searchFiles().get(id));
            Files.move(archive, current);
            m.scan();
            assertFalse(Boolean.TRUE.equals(find(m, id).get("archived")));
            assertEquals(current, m.searchFiles().get(id));
        } finally {
            m.close();
        }
    }

    @Test void restartChangesInstanceEvenWhenRevisionMatches() throws Exception {
        Monitor first = monitor();
        Object instance;
        try {
            instance = first.status().get("instance");
            assertNotNull(instance);
            first.scan();
            assertEquals(instance, first.status().get("instance"));
        } finally {
            first.close();
        }
        Monitor second = monitor();
        try {
            second.scan();
            assertNotEquals(instance, second.status().get("instance"));
        } finally {
            second.close();
        }
    }

    @Test void slowBrowserDoesNotBlockScanOrOtherBrowser() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch received = new CountDownLatch(1);
        Monitor m = monitor();
        try {
            m.subscribe(new SseEmitter() {
                @Override public void send(SseEventBuilder event) throws IOException {
                    started.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IOException(ex);
                    }
                }
            });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            String id = UUID.randomUUID().toString();
            addLog(id);
            assertTimeoutPreemptively(Duration.ofSeconds(2), m::scan);
            assertEquals(true, find(m, id).get("indexed"));
            m.subscribe(new SseEmitter() {
                @Override public void send(SseEventBuilder event) {
                    received.countDown();
                }
            });
            assertTrue(received.await(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            m.close();
        }
    }
}
