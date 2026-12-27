package local.insight;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.luben.zstd.ZstdOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.*;
import java.sql.Connection;
import java.util.*;
import static local.insight.HistorySearch.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class HistoryIndexTest {
    @TempDir Path tmp;
    private final String sid = UUID.randomUUID().toString();
    private final ObjectMapper json = new ObjectMapper();

    private String event(String payload) {
        return "{\"type\":\"event_msg\",\"timestamp\":\"2026-04-07T18:05:00Z\",\"payload\":{" + payload + "}}\n";
    }
    private String msg(String text) {
        return event("\"type\":\"user_message\",\"message\":\"" + text + "\"");
    }
    private String start(String name) {
        return event("\"type\":\"task_started\",\"turn_id\":\"" + name + "\"");
    }
    private Query query(String term, String kind) {
        Query q = new Query();
        q.query = term;
        q.kind = kind;
        q.profile = "demo";
        q.preview = true;
        return q;
    }
    private Session session(Path log) {
        Map<String,Object> meta = new HashMap<>();
        meta.put("id",sid);
        meta.put("title","历史中文");
        return new Session("demo",meta,log);
    }
    private HistorySearchLog cached(Connection db, Query q, Session session) throws Exception {
        HistorySearchLog result = TextCatalog.search(db, q, session, 480, () -> false);
        db.commit();
        return result;
    }
    private void equivalent(Connection db, Session session, Query q) throws Exception {
        HistorySearchLog original = new HistorySearchLog(q, session, 480, () -> false);
        original.scan();
        HistorySearchLog copy = cached(db,q,session);
        assertNotNull(copy, q.query);
        assertEquals(json.writeValueAsString(original.hits()),json.writeValueAsString(copy.hits()),q.query);
        assertEquals(original.skipped,copy.skipped);
    }

    @Test void literalSearchMatchesOriginalParserForCjkPunctuationDatesCodeAndPreview() throws Exception {
        String fence = "\u0060\u0060\u0060";
        String content = start("demo") + msg("历史中文词 Alpha中文 𠀀$%_quote\\\" #t") + msg("历史中文词 Alpha中文 𠀀$%_quote\\\" #t")
                + msg("SQL OR (NEAR + file-path.c++)") + msg("differing orders and apple pie") + "{broken}\n"
                + event("\"type\":\"agent_message\",\"text\":\"one " + fence + "js\\nfunction parseThis(){}" + fence + "\"")
                + event("\"type\":\"exec_command_end\",\"command\":[\"echo\", \"HIDDEN_ARGUMENT\"],\"exit_code\":1,\"stderr\":\"E466\"")
                + event("\"type\":\"item_completed\",\"item\":{\"type\":\"FileChange\",\"changes\":[{\"path\":\"/private/Catalog.js\",\"diff\":\"some_code\"}]}")
                + event("\"type\":\"user_message\",\"content\":[{\"type\":\"input_image\",\"image_url\":\"IMAGE_MARKER\"}]")
                + event("\"type\":\"reasoning\",\"text\":\"PRIVATE_REASONING\"")
                + msg("<environment_context>PRIVATE_SYSTEM");
        Path db = tmp.resolve("中文 空格.db"), log = tmp.resolve("archive.jsonl.zst");
        try (ZstdOutputStream z = new ZstdOutputStream(Files.newOutputStream(log))) { z.write(content.getBytes(UTF_8)); }
        try (TextCatalog index = new TextCatalog(db)) {
            // The raw stream contains two representations of the same message. As in a live
            // scan, de-duplication happens after filtering by timestamp and turn.
            assertEquals(9,index.sync(sid,log,()->false));
            Session source = session(log);
            try (Connection read = TextCatalog.openReader(db)) {
                for (String term : Arrays.asList("历史中文", "历史中", "中", "史中", "中文 ALPHA", "HISTORY", "𠀀$%", "%_quote\"",
                        "SQL OR (NEAR", "file-path.c++", "orders pie", "alpha中文", "hidden_argument", "E466", "some_code")) {
                    equivalent(read,source,query(term,"all"));
                }
                for (String kind : Arrays.asList("assistant","code","all")) equivalent(read,source,query("parsethis",kind));
                equivalent(read,source,query("catalog.js","file"));
                equivalent(read,source,query("HIDDEN_ARGUMENT","command"));
                equivalent(read,source,query("E466","error"));
                Query q = query("alpha中文","user");
                assertEquals(1,cached(read,q,source).hits().size());
                q.from = Long.MAX_VALUE - 1;
                equivalent(read,source,q);
                q.from = 0;
                q.to = 1;
                equivalent(read,source,q);
                q.to = 0;
                q.preview = false;
                assertEquals("",cached(read,q,source).hits().get(0).excerpt);
            }
        }
        String data = new String(Files.readAllBytes(db),UTF_8);
        assertFalse(data.contains("PRIVATE_REASONING"));
        assertFalse(data.contains("IMAGE_MARKER"));
        assertFalse(data.contains("PRIVATE_SYSTEM"));
        assertFalse(data.contains("HISTORY"));
    }

    @Test void incrementalCheckpointPreservesTurnsRejectsStaleResultsAndReplacesDeletedFiles() throws Exception {
        Path db = tmp.resolve("search.db");
        Path log = tmp.resolve("live.jsonl");
        Files.write(log,(start("turn-a")+msg("alpha")+msg("beta").trim()).getBytes(UTF_8));
        Session source = session(log);
        try (TextCatalog catalog = new TextCatalog(db)) {
            assertEquals(1,catalog.sync(sid,log,()->false));
        }
        try (TextCatalog catalog = new TextCatalog(db); Connection read = TextCatalog.openReader(db)) {
            assertEquals(0,cached(read,query("beta","user"),source).hits().size());
            Files.write(log,("\n"+msg("gamma")).getBytes(UTF_8),StandardOpenOption.APPEND);
            assertNull(cached(read,query("alpha","all"),source));
            assertEquals(3,catalog.sync(sid,log,()->false));
            assertEquals("turn-a",cached(read,query("beta","user"),source).hits().get(0).turn);
            assertEquals("turn-a",cached(read,query("gamma","user"),source).hits().get(0).turn);
            Files.write(log,(start("turn-b")+msg("replacement")).getBytes(UTF_8));
            assertNull(cached(read,query("alpha","all"),source));
            assertEquals(1,catalog.sync(sid,log,()->false));
            assertTrue(cached(read,query("alpha","all"),source).hits().isEmpty());
            assertEquals("turn-b",cached(read,query("replacement","all"),source).hits().get(0).turn);
            catalog.remove(sid);
            assertNull(cached(read,query("replacement","all"),source));
            assertTrue(catalog.sessions().isEmpty());
        }
    }

    private HistoryIndex.Status waitFor(Monitor m) throws Exception {
        for (int i = 0; i < 200; i++) {
            HistoryIndex.Status s = m.fullText.status("demo",m.status());
            if ("ready".equals(s.state)) return s;
            Thread.sleep(25);
        }
        fail(json.writeValueAsString(m.fullText.status("demo",m.status())));
        return null;
    }
    private Page find(Map<String,Monitor> sources, String text) {
        Job job = new Job(query(text,"all"),sources);
        job.run();
        return job.page(0);
    }

    @Test void optInIsPerEnvironmentSurvivesRestartAndRemovalDoesNotTouchLogsOrMetrics() throws Exception {
        Map<String,Monitor> sources = new LinkedHashMap<>();
        String stats = tmp.resolve("data").toString();
        try {
            for (String name : Arrays.asList("one","two")) {
                Path home = tmp.resolve(name);
                Path log = Files.createDirectories(home.resolve("sessions")).resolve(sid+".jsonl");
                Files.write(log,(start(name) + msg("common phrase " + name)).getBytes(UTF_8));
                Monitor monitor = new Monitor(home.toString(),stats,2000);
                sources.put(name,monitor);
                monitor.scan();
                assertFalse(Files.exists(monitor.store.directory.resolve(HistoryIndex.DB)));
            }
            Monitor m = sources.get("one");
            assertEquals(0,find(sources,"common").indexed);
            m.fullText.configure("enable");
            m.scan();
            assertEquals(1, waitFor(m).records);
            Page page = find(sources,"common");
            assertEquals(1,page.indexed);
            assertEquals(2,page.count);
            assertEquals("two",find(sources,"phrase two").hits.get(0).profile);
            m.close();
            m = new Monitor(tmp.resolve("one").toString(),stats,2000);
            sources.put("one",m);
            m.scan();
            waitFor(m);
            assertEquals(1,find(sources,"common").indexed);
            Path file = m.searchFiles().get(sid);
            Files.write(file,msg("appended").getBytes(UTF_8),StandardOpenOption.APPEND);
            assertEquals(1,find(sources,"appended").count);
            assertEquals(0,find(sources,"appended").indexed);
            m.scan();
            assertEquals(2,waitFor(m).records);
            assertEquals(1,find(sources,"appended").indexed);
            m.fullText.configure("rebuild");
            m.scan();
            assertEquals(2,waitFor(m).records);
            m.fullText.configure("disable");
            assertFalse(m.fullText.status("demo",m.status()).enabled);
            try (DirectoryStream<Path> files = Files.newDirectoryStream(m.store.directory,"history-*")) {
                assertFalse(files.iterator().hasNext());
            }
            assertTrue(Files.exists(m.store.directory.resolve("insight-v3.db")));
            assertTrue(Files.exists(file));
            assertEquals(2,find(sources,"common").count);
            assertEquals(0,find(sources,"common").indexed);
        } finally {
            for (Monitor m : sources.values()) m.close();
        }
    }

    @Test void damagedIndexFallsBackToSourceAndCanBeRebuiltWithoutLosingStatistics() throws Exception {
        Path home = tmp.resolve("demo"), data = tmp.resolve("data");
        Path log = Files.createDirectories(home.resolve("sessions")).resolve(sid+".jsonl");
        Files.write(log,(start("a")+msg("usable fallback")).getBytes(UTF_8));
        Monitor initial = new Monitor(home.toString(),data.toString(),2000);
        try {
            initial.fullText.configure("enable");
            initial.scan();
            waitFor(initial);
        } finally {
            initial.close();
        }
        Files.write(initial.store.directory.resolve(HistoryIndex.DB),"damaged for test".getBytes(UTF_8));
        Monitor m = new Monitor(home.toString(),data.toString(),2000);
        try {
            m.scan();
            for (int i=0; i<200 && m.fullText.status("demo",m.status()).failed==0; i++) Thread.sleep(25);
            assertEquals("error",m.fullText.status("demo",m.status()).state);
            assertTrue((Boolean)m.status().get("healthy"));
            Page raw = find(Collections.singletonMap("demo",m),"usable");
            assertEquals(1,raw.count);
            assertEquals(0,raw.indexed);
            m.fullText.configure("rebuild");
            m.scan();
            waitFor(m);
            Page current = find(Collections.singletonMap("demo",m),"usable");
            assertEquals(1,current.indexed);
            assertEquals(1,current.count);
            assertTrue(Files.exists(log));
        } finally { m.close(); }
    }

    @Test void deletionFailureIsVisibleAndRetriableEvenAfterRestart() throws Exception {
        Map<String,Object> status = new HashMap<>();
        status.put("found",0);
        Path conflict = tmp.resolve(HistoryIndex.DB+"-journal");
        try (HistoryIndex index = new HistoryIndex(tmp)) {
            index.configure("enable");
            Files.createDirectory(conflict);
            Files.createFile(conflict.resolve("leave-alone"));
            assertThrows(ResponseStatusException.class,()->index.configure("disable"));
            assertFalse(index.status("demo",status).enabled);
            assertEquals("error",index.status("demo",status).state);
        }
        try (HistoryIndex index = new HistoryIndex(tmp)) {
            assertFalse(index.status("demo",status).enabled);
            assertEquals("error",index.status("demo",status).state);
            Files.delete(conflict.resolve("leave-alone"));
            Files.delete(conflict);
            index.configure("disable");
            assertEquals("off",index.status("demo",status).state);
        }
    }

    @Test void invalidActionsCannotEnableAndAnInterruptedBuildCannotRestoreDeletedIndex() throws Exception {
        try (HistoryIndex index = new HistoryIndex(tmp)) {
            assertThrows(ResponseStatusException.class,()->index.configure("on"));
            assertThrows(ResponseStatusException.class,()->index.configure("rebuild"));
            assertFalse(Files.exists(tmp.resolve(HistoryIndex.DB)));
            Path log = tmp.resolve("test.jsonl");
            Files.write(log,(start("test") + msg("test")).getBytes(UTF_8));
            index.configure("enable");
            index.refresh(Collections.singletonMap(sid,log),1);
            index.configure("disable");
        }
        assertFalse(Files.exists(tmp.resolve(HistoryIndex.DB)));
        assertTrue(Files.exists(tmp.resolve("test.jsonl")));
    }
}
