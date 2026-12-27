package local.insight;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.github.luben.zstd.ZstdInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.function.Consumer;

/** Emits telemetry, not source content. Text and commands are reduced to local signals at read time. */
public class RolloutReader {
    private static final ObjectReader JSON = new ObjectMapper()
            .disable(JsonParser.Feature.AUTO_CLOSE_SOURCE)
            .setDefaultSetterInfo(JsonSetter.Value.forValueNulls(Nulls.SKIP))
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readerFor(Record.class);

    public static class Result {
        public long offset;
        public int errors;
    }

    public static class Event {
        public String type, id, model, parent;
        public String turn, kind, status, category;
        /** Only on metadata events. The index uses this to derive an anonymous directory key. */
        public String cwd;
        public int chars, images, files;
        transient java.util.Set<String> names;
        transient byte[] commandKey;
        transient boolean readCommand;
        public boolean resume;
        public long ts = -1, input = -1, cached = -1, output = -1, reasoning = -1;
        public long window = -1, used = -1, duration = -1;
    }

    /**
     * Offsets are physical bytes. Plain files resume after the last newline. A zstd archive is
     * immutable in normal use; replay it from the start if replaced, deduplicating by response ID.
     * The caller persists the checkpoint and the events in a single transaction.
     */
    public Result read(Path file, long offset, String threadId, Consumer<Event> sink) throws IOException {
        return read(file,offset,threadId,sink,JSON);
    }
    java.util.Set<String> changedFiles(Path file,String sid,String turn) throws IOException {
        java.util.Set<String> names=new java.util.LinkedHashSet<>();
        String[] active={null};
        read(file,0,sid,e->{
            if("start".equals(e.type))active[0]=e.turn;
            if("end".equals(e.type))active[0]=null;
            if(e.names!=null && ("change".equals(e.type)||"legacyChange".equals(e.type))
                    && turn.equals(e.turn==null?active[0]:e.turn)){
                for(String name:e.names)if(names.size()<50)names.add(name);
            }
        },JSON.withAttribute("inspectBasenames",true));
        return names;
    }
    private Result read(Path file, long offset, String threadId, Consumer<Event> sink,ObjectReader parser) throws IOException {
        Result result = new Result();
        boolean compressed = file.getFileName().toString().endsWith(".zst");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            if (offset == size) {
                result.offset = size;
                return result;
            }
            long start = compressed || offset < 0 || offset > size ? 0 : offset;
            channel.position(start);
            result.offset = start;
            InputStream raw = Channels.newInputStream(channel);
            try (InputStream in = compressed ? new ZstdInputStream(raw).setLongMax(27) : raw) {
                // An active writer must not extend this pass indefinitely. Newly appended bytes
                // (including bytes completing a previously partial line) belong to the next pass.
                Lines lines = new Lines(in, compressed ? Long.MAX_VALUE : size - start);
                while (lines.begin()) {
                    Event event = null;
                    boolean malformed = false;
                    try {
                        Record record = parser.readValue(lines);
                        event = decode(record, threadId);
                    } catch (JsonProcessingException | DateTimeParseException | InvalidRecord ex) {
                        // Never print Jackson's error text: it can contain the original payload.
                        malformed = true;
                    }
                    lines.finish();
                    if (!compressed && !lines.terminated) break; // Writer may still be in the middle of a UTF-8 scalar.
                    if (malformed) result.errors++;
                    if (event != null) sink.accept(event);
                    if (!compressed) result.offset = start + lines.position;
                }
                if (compressed) {
                    if (channel.size() != size) throw new IOException("Archive changed during import");
                    result.offset = size;
                }
            }
        }
        return result;
    }

    private static Event decode(Record record, String thread) throws InvalidRecord {
        if (record == null || record.type == null || record.payload == null) throw new InvalidRecord();
        Payload p = record.payload;
        if (thread != null && p.thread_id != null && !thread.equals(p.thread_id)) return null;
        Event event = new Event();
        event.turn = p.turn_id;
        switch (record.type) {
            case "token_usage_record":
                if (empty(p.response_id) || p.usage == null || p.usage.input_tokens < 0
                        || p.usage.output_tokens < 0) throw new InvalidRecord();
                event.type = "usage";
                event.id = p.response_id;
                event.model = p.model;
                event.input = p.usage.input_tokens;
                event.cached = p.usage.cached_input_tokens;
                event.output = p.usage.output_tokens;
                event.reasoning = p.usage.reasoning_output_tokens;
                break;
            case "session_meta":
                // A fork can include parent session metadata followed by the child's own events.
                if (thread != null && !thread.equals(p.id)) return null;
                event.type = "meta";
                event.id = p.id;
                event.cwd = p.cwd;
                RolloutSignals.metadata(event, p.thread_source, p.source, p.parent_thread_id, p.forked_from_id);
                break;
            case "turn_context":
                if (empty(p.model) && empty(p.turn_id)) return null;
                event.type = "model";
                event.model = p.model;
                break;
            case "compacted":
                event.type = "reset";
                event.id = p.compaction_response_id;
                break;
            case "event_msg":
                if (p.type == null) throw new InvalidRecord();
                switch (p.type) {
                    case "token_count":
                        // Post-compaction estimates can have input=output=0 and a nonzero total.
                        // The cumulative total_token_usage must never be used as window occupancy.
                        if (p.info == null || p.info.last_token_usage == null) return null;
                        event.used = p.info.last_token_usage.total_tokens;
                        if (event.used < 0) return null;
                        event.type = "context";
                        event.window = p.info.model_context_window;
                        break;
                    case "item_completed":
                        if (p.item == null || !RolloutSignals.item(event, p.item)) return null;
                        if ("compaction".equals(event.type) && empty(event.id)) throw new InvalidRecord();
                        if (p.started_at_ms >= 0 && p.completed_at_ms >= p.started_at_ms)
                            event.duration = p.completed_at_ms - p.started_at_ms;
                        break;
                    case "turn_started":
                    case "task_started":
                        event.type = "start";
                        event.id = p.turn_id;
                        event.window = p.model_context_window;
                        break;
                    case "turn_complete":
                    case "task_complete":
                    case "turn_aborted":
                        event.type = "end";
                        event.id = p.turn_id;
                        event.status = "turn_aborted".equals(p.type) ? "interrupted"
                                : p.error != null ? "failed" : "completed";
                        event.category = p.error;
                        event.duration = p.duration_ms;
                        break;
                    // Some imported event streams include explicit requests. The usual
                    // Codex rollout does not persist them; silence never implies approval.
                    case "exec_approval_request":
                    case "request_permissions":
                    case "apply_patch_approval_request":
                        event.type = "waiting"; event.category = "approval"; break;
                    case "request_user_input":
                    case "elicitation_request":
                        event.type = "waiting"; event.category = "input"; break;
                    case "user_input_response":
                    case "request_user_input_response":
                    case "elicitation_abandoned":
                    case "exec_approval_response":
                    case "apply_patch_approval_response":
                        event.type = "reply"; break;
                    default:
                        if (!RolloutSignals.legacy(event, p)) return null;
                        event.duration = p.duration_ms;
                }
                break;
            default: return null;
        }
        if (empty(record.timestamp)) throw new InvalidRecord();
        // Java 8 Instant.parse only accepts the Z suffix, while ISO 8601 also permits offsets.
        event.ts = (record.timestamp.endsWith("Z")
                ? Instant.parse(record.timestamp)
                : OffsetDateTime.parse(record.timestamp).toInstant()).toEpochMilli();
        return event;
    }

    private static boolean empty(String text) {
        return text == null || text.trim().isEmpty();
    }

    private static class InvalidRecord extends Exception {}
    private static class Record {
        public String timestamp, type;
        public Payload payload;
    }
    private static class Payload extends RolloutSignals.Action {
        @JsonAlias("threadId") public String thread_id;
        @JsonAlias("turnId") public String turn_id;
        @JsonAlias("forkedFromId") public String forked_from_id;
        @JsonAlias("parentThreadId") public String parent_thread_id;
        @JsonAlias("threadSource") @JsonDeserialize(using=RolloutSignals.Scalar.class)
        public String thread_source;
        public String model, response_id, compaction_response_id;
        @JsonDeserialize(using=RolloutSignals.Origin.class) public RolloutSignals.Source source;
        @JsonDeserialize(using=RolloutSignals.ErrorCode.class) public String error;
        public long started_at_ms = -1, completed_at_ms = -1, duration_ms = -1, model_context_window = -1;
        public Usage usage;
        public Info info;
        public RolloutSignals.Item item;
    }
    private static class Usage {
        public long input_tokens = -1, cached_input_tokens = -1, output_tokens = -1;
        public long reasoning_output_tokens = -1, total_tokens = -1;
    }
    private static class Info {
        public Usage last_token_usage;
        public long model_context_window = -1;
    }

    /** Present one record at a time without constructing a string for potentially enormous lines. */
    private static class Lines extends InputStream {
        final InputStream source;
        final byte[] block = new byte[64 * 1024];
        int cursor, limit;
        long position, remaining;
        boolean terminated;

        Lines(InputStream source, long remaining) {
            this.source = source;
            this.remaining = remaining;
        }

        boolean begin() throws IOException {
            terminated = false;
            return availableBlock();
        }

        private boolean availableBlock() throws IOException {
            if (cursor >= limit) {
                if (remaining == 0) return false;
                cursor = 0;
                limit = source.read(block, 0, (int)Math.min(remaining, block.length));
                if (limit <= 0) {
                    remaining = 0;
                    return false;
                }
                remaining -= limit;
            }
            return limit > 0;
        }

        @Override public int read() throws IOException {
            if (terminated || !availableBlock()) return -1;
            int ch = block[cursor++] & 0xff;
            position++;
            if (ch == '\n') terminated = true;
            return ch;
        }

        @Override public int read(byte[] target, int off, int len) throws IOException {
            if (len == 0) return 0;
            int first = nextChunk(len);
            if (first < 0) return -1;
            System.arraycopy(block, first, target, off, cursor - first);
            return cursor - first;
        }

        private int nextChunk(int len) throws IOException {
            if (terminated || !availableBlock()) return -1;
            int first = cursor;
            int end = cursor + Math.min(limit - cursor, len);
            while (cursor < end) {
                if (block[cursor++] == '\n') {
                    terminated = true;
                    break;
                }
            }
            position += cursor - first;
            return first;
        }

        void finish() throws IOException {
            // A malformed record may fail parsing before the delimiter. Recover on the next line.
            while (nextChunk(block.length) != -1) { /* drain */ }
        }
    }
}
