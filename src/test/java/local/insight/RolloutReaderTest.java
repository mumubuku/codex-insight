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
