package local.insight;

import com.github.luben.zstd.ZstdOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.APPEND;
import static org.junit.jupiter.api.Assertions.*;

class RolloutReaderTest {
    private static final String TS = "2026-12-27T08:17:34.234Z";
    private final RolloutReader reader = new RolloutReader();
    private final List<RolloutReader.Event> events = new ArrayList<>();
    @TempDir Path dir;

    private static String line(String type, String fields) {
        return "{\"timestamp\":\"" + TS + "\",\"type\":\"" + type + "\",\"payload\":{" + fields + "}}\n";
    }

    private static String message(String fields) {
        return line("event_msg", "\"type\":" + fields);
    }

    private static String usage(String thread) {
        return line("token_usage_record", "\"thread_id\":\"" + thread + "\",\"model\":\"test\","
            + "\"response_id\":\"r1\",\"usage\":{\"input_tokens\":1234,\"cached_input_tokens\":1100,"
            + "\"output_tokens\":50,\"reasoning_output_tokens\":20},"
            + "\"thread_token_usage\":{\"total_tokens\":900000},\"turn_token_usage\":{\"total_tokens\":55555}");
    }

    private static String context() {
        return message("\"token_count\",\"info\":{\"model_context_window\":258400,"
            + "\"total_token_usage\":{\"total_tokens\":800000},"
            + "\"last_token_usage\":{\"input_tokens\":0,\"output_tokens\":0,\"total_tokens\":33000}}");
    }

    private List<String> types() {
        return events.stream().map(e -> e.type).collect(Collectors.toList());
    }

    // 2.0 event extraction
    private void inspect(String source) throws IOException {
        Path path = Files.write(dir.resolve("events.jsonl"), source.getBytes(UTF_8));
        RolloutReader.Result result = reader.read(path, 0, "child", events::add);
        assertEquals(0,result.errors);
        assertEquals(Files.size(path), result.offset);
    }

    private static String item(String fields) {
        return message("\"item_completed\",\"turn_id\":\"turn1\",\"item\":{" + fields + "}");
    }

    @Test void distinguishesForksFromSubagentsAndReviewSources() throws Exception {
        inspect(line("session_meta","\"id\":\"child\",\"source\":\"cli\",\"cwd\":\"/work\",\"forked_from_id\":\"origin\"")
                + line("session_meta","\"id\":\"child\",\"source\":{\"subagent\":{\"thread_spawn\":{\"parent_thread_id\":\"spawned\"}}},\"forked_from_id\":\"fork\"")
                + line("session_meta","\"id\":\"child\",\"thread_source\":\"guardian_review\",\"parent_thread_id\":\"audit\",\"source\":{\"subagent\":{\"other\":\"guardian_review\"}}")
                + line("session_meta","\"id\":\"child\""));
        assertEquals(Arrays.asList("user","agent","review","unknown"),
            events.stream().map(e -> e.kind).collect(Collectors.toList()));
        assertEquals("origin",events.get(0).parent);
        assertEquals("/work",events.get(0).cwd);
        assertEquals("spawned",events.get(1).parent);
        assertEquals("audit",events.get(2).parent);
        assertNull(events.get(3).parent);
    }

    @Test void stripsTemplatesAndClassifiesUserInputWithoutSavingTextOrImages() throws Exception {
        String secret = "sensitive-value";
        String raw = new String(new char[1024*1024]).replace('\0','q');
        inspect(item("\"type\":\"user_message\",\"id\":\"u1\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"# Files mentioned by the user:\\n" + secret + "\\n## My request:\\n继续吧。\"}]")
            + item("\"type\":\"UserMessage\",\"id\":\"u2\",\"content\":[{\"type\":\"local_image\",\"path\":\"" + secret + "\"},"
                + "{\"type\":\"image\",\"image_url\":\"" + raw + "\"},"
                + "{\"type\":\"text\",\"text\":\"<in-app-browser-context>debug</in-app-browser-context>\\n## My request:\\nWhy this?\"}]")
            + item("\"type\":\"userMessage\",\"id\":\"u3\",\"content\":[{\"type\":\"text\",\"text\":\"<send_user_message_question_response>\"}]")
            + item("\"type\":\"UserMessage\",\"id\":\"u4\",\"content\":[{\"type\":\"input_text\",\"text\":\"Please continue!\"}]")
            + item("\"type\":\"UserMessage\",\"id\":\"u5\",\"content\":[{\"type\":\"text\",\"text\":\"继续处理报错 🔧\"}]")
            + item("\"type\":\"UserMessage\",\"id\":\"u6\",\"content\":[{\"type\":\"text\",\"text\":\"继续\"},{\"type\":\"localImage\"}]")
            + item("\"type\":\"UserMessage\",\"id\":\"u7\",\"content\":[{\"type\":\"text\",\"text\":\"# Files mentioned by the user:\\nfile\\n## My request for Codex:\\n\"}]"));
        assertEquals(6,events.size());
        assertTrue(events.stream().allMatch(e -> "turn1".equals(e.turn) && "message".equals(e.type)));
        assertEquals("u1",events.get(0).id);
        assertEquals(4,events.get(0).chars);
        assertTrue(events.get(0).resume);
        assertEquals(2,events.get(1).images);
        assertEquals("explain",events.get(1).category);
        assertEquals(9,events.get(1).chars);
        assertTrue(events.get(2).resume);
        assertFalse(events.get(3).resume);
        assertEquals(8,events.get(3).chars);
        assertEquals("debug",events.get(3).category);
        assertFalse(events.get(4).resume);
        assertEquals(0,events.get(5).chars);
        String stored = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(events);
        assertFalse(stored.contains(secret));
        assertFalse(stored.contains("继续"));
        assertTrue(stored.length()<5000);
    }

    @Test void turnsIncludeOnlyCoarseErrorCategoriesAndOutcomes() throws Exception {
        inspect(message("\"task_started\",\"turn_id\":\"t\"")
                + usage("child").replace("\"response_id\"", "\"turn_id\":\"t\",\"response_id\"")
                + message("\"task_complete\",\"turn_id\":\"t\",\"duration_ms\":97,\"error\":{\"codex_error_info\":\"usage_limit_exceeded\",\"message\":\"private\"}")
                + message("\"task_complete\",\"error\":\"HTTP 429\"")
                + message("\"task_complete\",\"error\":{\"codexErrorInfo\":{\"httpConnectionFailed\":{\"httpStatusCode\":503}}}")
                + message("\"task_complete\",\"error\":{\"codex_error_info\":\"context_window_exceeded\"}")
                + message("\"task_complete\",\"error\":{\"message\":\"stream disconnected\"}")
                + message("\"task_complete\",\"error\":\"unauthorized\"")
                + message("\"task_complete\",\"error\":\"unknown\"")
                + message("\"task_complete\",\"error\":null")
                + message("\"turn_aborted\",\"duration_ms\":17"));
        assertTrue(events.subList(0,3).stream().allMatch(e -> "t".equals(e.turn)));
        assertEquals(97,events.get(2).duration);
        assertTrue(events.subList(2,9).stream().allMatch(e -> "failed".equals(e.status)));
        assertEquals(Arrays.asList("limit","rate","server","context","network","auth","other"),
            events.subList(2,9).stream().map(e -> e.category).collect(Collectors.toList()));
        assertEquals("completed",events.get(9).status);
        assertEquals("interrupted",events.get(10).status);
    }

    @Test void itemCompletionCountsFilesAndDetectsLikelyCommandsConservatively() throws Exception {
        inspect(item("\"type\":\"CommandExecution\",\"id\":\"cmd\",\"command\":[\"mvn\",\"clean\",\"package\"],\"status\":\"completed\"")
                + item("\"type\":\"command_execution\",\"command\":[\"pwsh.exe\",\"-Command\",\"cd src; npm test\"],\"exit_code\":1")
                + item("\"type\":\"command_execution\",\"command\":\"svn commit --file private\",\"exit_code\":0")
                + item("\"type\":\"CommandExecution\",\"command\":\"kubectl apply -f file.yaml\"")
                + item("\"type\":\"CommandExecution\",\"command\":[\"powershell.exe\",\"-Command\",\"Test-Path D:/test/deploy; Get-Content file; # npm test\"]")
                + item("\"type\":\"CommandExecution\",\"command\":\"echo 'note; git push'\"")
                + item("\"type\":\"CommandExecution\",\"command\":\"cat test.log\"")
                + item("\"type\":\"file_change\",\"id\":\"patch\",\"changes\":{\"a\":{\"diff\":\"sensitive\"},\"b\":{}},\"status\":\"failed\"")
                + item("\"type\":\"mcpToolCall\",\"status\":\"completed\",\"arguments\":{\"token\":\"private\"}"));
        assertEquals(Arrays.asList("build","test","commit","deploy","other","other","other"),
            events.subList(0,7).stream().map(e -> e.category).collect(Collectors.toList()));
        assertEquals("command", events.get(0).type);
        assertEquals("cmd",events.get(0).id);
        assertEquals("completed",events.get(0).status);
        assertEquals("failed",events.get(1).status);
        assertEquals("completed",events.get(2).status);
        assertEquals("unknown",events.get(3).status);
        assertEquals("change",events.get(7).type);
        assertEquals(2,events.get(7).files);
        assertEquals("failed", events.get(7).status);
        assertEquals("tool",events.get(8).type);
    }

    @Test void legacyVariantsRetainSeparateChannelsForTurnLevelDeduplication() throws Exception {
        inspect(message("\"user_message\",\"message\":{\"text\":\"继续\"},\"images\":[\"one\"],\"local_images\":[\"two\"]")
                + message("\"user_message\",\"message\":\"Go on!\"")
                + message("\"exec_command_end\",\"call_id\":\"old\",\"command\":[\"bash\",\"-lc\",\"pytest\"],\"exit_code\":0")
                + message("\"patch_apply_end\",\"changes\":[{\"kind\":\"add\"}],\"success\":false")
                + message("\"mcp_tool_call_end\",\"status\":{\"unexpected\":true}")
                + item("\"type\":\"UserMessage\",\"content\":[{\"type\":\"text\",\"text\":\"继续\"}]"));
        assertEquals(Arrays.asList("legacyMessage","legacyMessage","legacyCommand","legacyChange","legacyTool","message"),types());
        assertEquals(2,events.get(0).images);
        assertFalse(events.get(0).resume);
        assertTrue(events.get(1).resume);
        assertEquals("old",events.get(2).id);
        assertEquals("test",events.get(2).category);
        assertEquals(1,events.get(3).files);
        assertEquals("failed",events.get(3).status);
        assertEquals("unknown",events.get(4).status);
    }

    @Test void isoOffsetsPreserveTheSameInstant() throws IOException {
        String records = context() + context().replace(TS,"2026-12-27T08:17:34.234500+00:00")
                + context().replace(TS,"2026-12-27T16:17:34.234+08:00");
        Path path = Files.write(dir.resolve("offset.jsonl"),records.getBytes(UTF_8));
        assertEquals(0, reader.read(path,0,"child",events::add).errors);
        assertEquals(3, events.size());
        for (RolloutReader.Event e : events) assertEquals(Instant.parse(TS).toEpochMilli(),e.ts);
    }

    @Test void branchSkipsForeignTelemetryAndNeverAddsCumulativeUsage() throws IOException {
        String content = line("session_meta", "\"id\":\"child\",\"forked_from_id\":\"other\"")
                + line("session_meta", "\"id\":\"other\"")
                + usage("other") + usage("child")
                + message("\"item_completed\",\"thread_id\":\"other\","
                    + "\"item\":{\"type\":\"ContextCompaction\",\"id\":\"comp-parent\"}")
                + message("\"token_count\",\"info\":null")
                + context();
        Path path = Files.write(dir.resolve("fork.jsonl"), content.getBytes(UTF_8));
        RolloutReader.Result result = reader.read(path, 0, "child", events::add);
        assertEquals(0, result.errors);
        assertEquals(Arrays.asList("meta", "usage", "context"), types());
        assertEquals("other", events.get(0).parent);
        RolloutReader.Event u = events.get(1);
        assertEquals(Instant.parse(TS).toEpochMilli(), u.ts);
        assertEquals("r1", u.id);
        assertEquals("test", u.model);
        assertEquals(1234, u.input);
        assertEquals(1100, u.cached);
        assertEquals(50, u.output);
        assertEquals(20, u.reasoning);
        assertEquals(33000, events.get(2).used);
        assertEquals(258400, events.get(2).window);
    }

    @Test void incompleteUtf8AndNewlineWaitForNextPhysicalAppend() throws IOException {
        byte[] head = message("\"task_started\",\"model_context_window\":475000")
            .replace("\n", "\r\n").getBytes(UTF_8);
        byte[] tail = line("turn_context", "\"model\":\"测试模型\"").getBytes(UTF_8);
        int split = 0;
        while (tail[split] >= 0) split++;
        Path path = Files.write(dir.resolve("incremental.jsonl"), head);
        Files.write(path, Arrays.copyOf(tail, split + 1), APPEND);
        RolloutReader.Result start = reader.read(path, 0, "child", events::add);
        assertEquals(head.length, start.offset);
        assertEquals(0, start.errors);
        assertEquals(475000, events.get(0).window);
        Files.write(path, Arrays.copyOfRange(tail, split + 1, tail.length - 1), APPEND);
        assertEquals(start.offset, reader.read(path, start.offset, "child", events::add).offset);
        Files.write(path, ("\n" + message("\"task_complete\",\"duration_ms\":1200")).getBytes(UTF_8), APPEND);
        RolloutReader.Result end = reader.read(path, start.offset, "child", events::add);
        assertEquals(Files.size(path), end.offset);
        reader.read(path, end.offset, "child", events::add);
        assertEquals(Arrays.asList("start", "model", "end"), types());
        assertEquals("测试模型", events.get(1).model);
        assertEquals(1200, events.get(2).duration);
        Files.write(path, message("\"turn_aborted\"").getBytes(UTF_8));
        assertEquals(Files.size(path), reader.read(path, end.offset, "child", events::add).offset);
        assertEquals("end", events.get(3).type);
    }

    @Test void skipsMalformedWholeLinesWithoutPoisoningLaterRecords() throws IOException {
        String broken = "{broken" + new String(new char[150000]).replace('\0', 'x') + "\n"
            + "bad\n" + context().trim() + " {}\n" + context().replace(TS, "not-a-date")
            + line("token_usage_record", "\"usage\":null") + usage("child")
            + message("\"token_count\",\"info\":{\"model_context_window\":null,"
                + "\"last_token_usage\":{\"total_tokens\":101}}");
        Path p = Files.write(dir.resolve("bad.jsonl"), broken.getBytes(UTF_8));
        RolloutReader.Result result = reader.read(p, 0, "child", events::add);
        assertEquals(Files.size(p), result.offset);
        assertEquals(5, result.errors);
        assertEquals(Arrays.asList("usage", "context"), types());
        assertEquals(-1, events.get(1).window);
    }

    @Test void concurrentWriterIsPickedUpByTheNextPass() throws IOException {
        byte[] original = usage("child").getBytes(UTF_8);
        Path path = Files.write(dir.resolve("growing.jsonl"), original);
        RolloutReader.Result first = reader.read(path, 0, "child", event -> {
            events.add(event);
            if ("usage".equals(event.type)) {
                assertDoesNotThrow(() -> Files.write(path, context().getBytes(UTF_8), APPEND));
            }
        });
        assertEquals(original.length, first.offset);
        assertEquals(Arrays.asList("usage"), types());
        RolloutReader.Result next = reader.read(path, first.offset, "child", events::add);
        assertEquals(Files.size(path), next.offset);
        assertEquals(Arrays.asList("usage", "context"), types());
    }

    @Test void readsZstdTelemetryWithoutMaterializingReplacementHistory() throws IOException {
        Path path = dir.resolve("rollout.jsonl.zst");
        try (OutputStream out = new ZstdOutputStream(Files.newOutputStream(path))) {
            out.write(("{\"type\":\"compacted\",\"timestamp\":\"" + TS
                + "\",\"payload\":{\"replacement_history\":[{\"text\":\"").getBytes(UTF_8));
            byte[] block = new byte[8192];
            Arrays.fill(block, (byte)'a');
            for (int i = 0; i < 256; i++) out.write(block);
            out.write("\"}],\"compaction_response_id\":\"resp\"}}\n".getBytes(UTF_8));
            out.write(context().getBytes(UTF_8));
            out.write(message("\"item_completed\",\"thread_id\":\"child\",\"started_at_ms\":1000,"
                + "\"completed_at_ms\":2500,\"item\":{\"type\":\"ContextCompaction\",\"id\":\"c1\"}").getBytes(UTF_8));
        }
        RolloutReader.Result result = reader.read(path, 0, "child", events::add);
        assertEquals(Files.size(path), result.offset);
        assertEquals(0, result.errors);
        reader.read(path, result.offset, "child", events::add);
        assertEquals(Arrays.asList("reset", "context", "compaction"), types());
        assertEquals("resp", events.get(0).id);
        assertEquals("c1", events.get(2).id);
        assertEquals(1500, events.get(2).duration);
    }
}
