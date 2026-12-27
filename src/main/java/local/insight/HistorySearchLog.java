package local.insight;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.util.JsonParserDelegate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.luben.zstd.ZstdInputStream;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import static local.insight.HistorySearch.*;

/** Only typed chat fields are searchable. Never render file contents, tool output or command lines. */
final class HistorySearchLog {
    private static final ObjectMapper JSON = new ObjectMapper(new JsonFactory()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES).disable(JsonFactory.Feature.INTERN_FIELD_NAMES));
    private static final int MAX_LINE = 4 * 1024 * 1024;
    private static final Pattern SPACE = Pattern.compile("[\\s\\p{Z}\\p{Cf}\\p{Cntrl}]+");
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)authorization|bearer\\s|private.key|secret|密码|口令|密钥|令牌|凭据|密文|验证码|cookie|credential"
            + "|passw(?:or)?d|(?:access|api|private|refresh|session|auth)[-_ ]?(?:key|token)|token[\"' ]*[:=]"
            + "|\\bsk[-_]|github_pat_|gh[pousr]_|(?:https?://|[a-z]:[/\\\\]|/users/|/home/)|@|[a-z0-9_./+=-]{28}");
    private static final Pattern WRAPPER = Pattern.compile(
            "(?i)^\\s*(?:# AGENTS\\.md instructions|<(?:environment_context|codex_internal_context|subagent_notification|user_instructions|turn_aborted|request_user_input|send_user_message_question))");

    private final Query q;
    private final Session session;
    private final int limit;
    private final String[] terms;
    private final BooleanSupplier stop;
    private final LinkedHashMap<String,Hit> matches = new LinkedHashMap<>();
    // These fields describe the parser at the last complete newline, for append-only indexing.
    boolean otherSession, otherTurn;
    String active = "";
    long offset;
    interface Sink { void record(String kind, String text, long ts, String turn); }
    private final Sink sink;
    int skipped;
    boolean overflow;

    HistorySearchLog(Query query, Session session, int limit, BooleanSupplier stop) {
        this.q = query;
        this.session = session;
        this.limit = limit;
        this.stop = stop;
        this.sink = null;
        terms = query.query.toLowerCase(Locale.ROOT).trim().split("\\s+");
    }

    HistorySearchLog(Session session, BooleanSupplier stop, Sink sink) {
        this.q = new Query();
        this.session = session;
        this.limit = 0;
        this.stop = stop;
        this.sink = sink;
        terms = new String[0];
    }

    static String display(String text, int max) {
        if (text.isEmpty()) return "";
        if (SENSITIVE.matcher(text).find()) return "已隐藏敏感内容";
        text = SPACE.matcher(text).replaceAll(" ").trim();
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    List<Hit> hits() {
        List<Hit> list = new ArrayList<>(matches.values());
        list.sort(Comparator.comparingLong((Hit h) -> h.ts).reversed());
        return list;
    }

    private boolean includes(String kind) { return q.kind.equals("all") || q.kind.equals(kind); }
    private boolean inRange(long ts) { return ts >= q.from && (q.to == 0 || ts < q.to); }

    private void find(String kind, String text, long ts, String turn) {
        if (!includes(kind) || !inRange(ts) || text == null || text.isEmpty()) return;
        if (sink != null) {
            sink.record(kind, text, ts, turn);
            return;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int first = Integer.MAX_VALUE;
        for (String keyword : terms) {
            int pos = lower.indexOf(keyword);
            if (pos < 0) return;
            first = Math.min(first, pos);
        }
        // Collapse duplicate representations in one turn (message, response_item, item_completed).
        // The hash exists within this file scan only and is never exposed as a stable identifier.
        String key = (turn.isEmpty() ? Long.toString(ts) : turn) + "/" + kind + "/" + text.hashCode();
        if (matches.containsKey(key)) return;
        Hit h = new Hit();
        h.sid = session.sid;
        h.title = session.title;
        h.project = session.project;
        h.archived = session.archived;
        h.profile = session.profile;
        h.ts = ts;
        h.kind = kind;
        h.turn = turn;
        h.excerpt = q.preview ? preview(kind, text, first) : "";
        if (matches.size() >= limit) {
            matches.remove(matches.keySet().iterator().next());
            overflow = true;
        }
        matches.put(key, h);
    }

    private static String preview(String kind, String text, int first) {
        switch (kind) {
            case "title": return "";
            case "command": return "命令匹配，命令行和参数已隐藏";
            case "code": return "代码匹配，补丁内容已隐藏";
            case "file": return display(text.substring(1 + Math.max(text.lastIndexOf('/'), text.lastIndexOf('\\'))), 94);
            case "error": return "错误记录匹配，原始错误和工具输出已隐藏";
            default:
                if (SENSITIVE.matcher(text).find()) return "已隐藏可能包含敏感信息的片段";
                int pos = Math.min(first, text.length());
                int start = Math.max(0, pos - 28);
                int end = Math.min(text.length(), start + 106);
                if (start > 0 && start < text.length() && Character.isLowSurrogate(text.charAt(start))) start--;
                if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
                return (start == 0 ? "" : "…") + display(text.substring(start, end), 106) + (end == text.length() ? "" : "…");
        }
    }

    void title() {
        if (includes("title")) find("title", session.searchTitle + " " + session.sid, session.updated, "");
    }

    void scan() throws IOException {
        if (sink == null) title();
        if (q.kind.equals("title") || session.path == null || stop.getAsBoolean()) return;
        boolean compressed = session.path.toString().endsWith(".zst");
        try (FileChannel ch = FileChannel.open(session.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = ch.size();
            if (offset > size) throw new IOException("Truncated log");
            ch.position(offset);
            InputStream raw = Channels.newInputStream(ch);
            try (InputStream in = compressed ? new ZstdInputStream(raw).setLongMax(27) : raw) {
                read(in, compressed ? Long.MAX_VALUE : size - offset, compressed);
            }
        }
    }

    // Only discard records whose type is established by a real JSON field at the
    // expected nesting level. Reordered or unknown headers fall back to normal parsing.
    private static boolean irrelevant(byte[] bytes, int off, int len) {
        try (JsonParser p = JSON.getFactory().createParser(new ByteArrayInputStream(bytes, off, Math.min(len, 4096)))) {
            if (p.nextToken() != JsonToken.START_OBJECT) return false;
            String type = "";
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String key = p.currentName();
                JsonToken token = p.nextToken();
                if ("type".equals(key) && token == JsonToken.VALUE_STRING) {
                    type = p.getText();
                    if ("compacted".equals(type) || "token_usage_record".equals(type) || "world_state".equals(type))
                        return true;
                    if (!"response_item".equals(type) && !"event_msg".equals(type)) return false;
                } else if ("payload".equals(key) && token == JsonToken.START_OBJECT && !type.isEmpty()) {
                    String event = "";
                    while (p.nextToken() == JsonToken.FIELD_NAME) {
                        String field = p.currentName();
                        JsonToken value = p.nextToken();
                        if ("type".equals(field) && value == JsonToken.VALUE_STRING) {
                            event = p.getText();
                            if ("response_item".equals(type))
                                return "function_call_output".equals(event) || "custom_tool_call_output".equals(event)
                                        || "reasoning".equals(event);
                            if (!"item_completed".equals(event))
                                return "item_started".equals(event) || "token_count".equals(event);
                        } else if ("item".equals(field) && value == JsonToken.START_OBJECT && "item_completed".equals(event)) {
                            while (p.nextToken() == JsonToken.FIELD_NAME) {
                                String name = p.currentName();
                                JsonToken item = p.nextToken();
                                if ("type".equals(name) && item == JsonToken.VALUE_STRING)
                                    return "extension".equalsIgnoreCase(p.getText());
                                p.skipChildren();
                            }
                            return false;
                        } else p.skipChildren();
                    }
                    return false;
                } else p.skipChildren();
            }
        } catch (IOException incompleteHeader) { /* parse the complete record instead */ }
        return false;
    }

    // A large record can contain several inline attachments. Replace only
    // recognized image fields with empty strings. Keep the surrounding text
    // and the original 4 MiB limit for everything except the image bytes.
    private static final class Line {
        private byte[] bytes = new byte[8192];
        private int used;
        private boolean image, escaped, checked, omit, oversized;
        private static final byte[] DATA = "\"data:image/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        private boolean imageStart() {
            if (used <= DATA.length) return false;
            int i = used - DATA.length;
            for (int j = 0; j < DATA.length; j++) if (bytes[i+j] != DATA[j]) return false;
            i--;
            while (i >= 0 && bytes[i] <= ' ') i--;
            if (i >= 0 && bytes[i] == '[') i--;
            while (i >= 0 && bytes[i] <= ' ') i--;
            if (i < 0 || bytes[i--] != ':') return false;
            while (i >= 0 && bytes[i] <= ' ') i--;
            if (i < 0 || bytes[i--] != '"') return false;
            int end = i+1;
            while (i >= 0 && bytes[i] != '"' && end-i <= 16) i--;
            if (i < 0 || bytes[i] != '"' || (i > 0 && bytes[i-1] == '\\')) return false;
            String field = new String(bytes,i+1,end-i-1,java.nio.charset.StandardCharsets.US_ASCII);
            return "image_url".equals(field) || "imageUrl".equals(field) || "image".equals(field)
                    || "images".equals(field) || "url".equals(field) || "data".equals(field);
        }
        void reset() {
            used = 0;
            image = escaped = checked = omit = oversized = false;
        }
        boolean append(byte[] src, int start, int end) {
            for (int j = start; j < end; j++) {
                byte b = src[j];
                if (image) {
                    if (escaped) { escaped=false; continue; }
                    if (b == '\\') { escaped=true; continue; }
                    if (b != '"') continue;
                    image=false;
                }
                if (used == MAX_LINE) { omit=true; return false; }
                if (used == bytes.length) bytes = Arrays.copyOf(bytes, bytes.length*2);
                bytes[used++] = b;
                if (!checked && used == 4096) {
                    checked=true;
                    if (irrelevant(bytes,0,used)) { omit=true; break; }
                }
                if (b == '/' && imageStart()) {
                    used -= DATA.length-1;
                    image = true;
                }
            }
            return true;
        }
    }

    // Cap memory per record, preserve UTF-8 across block boundaries and stop at the initial EOF.
    private void read(InputStream in, long remaining, boolean archive) throws IOException {
        byte[] bytes = new byte[64*1024];
        Line line = new Line();
        long position = offset;
        while (remaining > 0 && !stop.getAsBoolean()) {
            int n = in.read(bytes, 0, (int)Math.min(bytes.length, remaining));
            if (n < 0) break;
            remaining -= n;
            for (int start = 0; start < n;) {
                int i = start;
                while (i < n && bytes[i] != '\n') i++;
                int len = i - start;
                if (!line.omit) {
                    if (line.used == 0 && i < n) {
                        if (len > 0 && (len < 4096 || !irrelevant(bytes,start,len))) parse(bytes, start, len);
                    } else {
                        if (!line.append(bytes,start,i)) line.oversized = true;
                        if (i < n && !line.omit) parse(line.bytes, 0, line.used);
                    }
                }
                if (i < n) {
                    if (line.oversized) skipped++;
                    if (!archive) offset = position + i + 1;
                    line.reset();
                }
                start = i + 1;
            }
            position += n;
        }
        if (archive && line.used > 0 && !stop.getAsBoolean()) {
            if (line.oversized) skipped++;
            if (!line.omit) parse(line.bytes, 0, line.used);
        }
    }

    private static final class BoundedParser extends JsonParserDelegate {
        int depth, tokens;
        BoundedParser(JsonParser p) { super(p); }
        @Override public JsonToken nextToken() throws IOException {
            JsonToken token = super.nextToken();
            if (token != null) {
                if (token.isStructStart()) depth++;
                if (token.isStructEnd()) depth--;
                if (++tokens > 32000 || depth > 48) throw new IOException("Large record");
            }
            return token;
        }
    }

    private void parse(byte[] body, int off, int len) {
        if (len == 0) return;
        // Use an explicitly bounded stream. Older Jackson reader backends may otherwise
        // continue past the requested byte-array slice while checking for trailing tokens.
        try (JsonParser parser = new BoundedParser(JSON.getFactory().createParser(new ByteArrayInputStream(body, off, len)))) {
            JsonNode row = JSON.readTree(parser);
            if (row == null || !row.isObject() || parser.nextToken() != null) { skipped++; return; }
            String type = row.path("type").asText();
            JsonNode p = row.path("payload");
            switch (type) {
                case "session_meta":
                    otherSession = !session.sid.equals(p.path("id").asText(session.sid));
                    active = ""; otherTurn = false;
                    return;
                case "turn_context": case "event_msg": case "response_item": break;
                default: return;
            }
            if (otherSession) return;
            String parent = p.path("thread_id").asText(p.path("threadId").asText(""));
            String explicit = p.path("turn_id").asText(p.path("turnId").asText(""));
            if (explicit.length() > 128) explicit = "";
            boolean foreign = !parent.isEmpty() && !session.sid.equals(parent);
            String event = p.path("type").asText("");
            if ("task_started".equals(event) || "turn_context".equals(type)) {
                otherTurn = foreign;
                if (foreign || !explicit.isEmpty() || "task_started".equals(event)) active = foreign ? "" : explicit;
                return;
            }
            if (foreign || otherTurn) return;
            String turn = explicit.isEmpty() ? active : explicit;
            if ("task_complete".equals(event) || "turn_aborted".equals(event)) active = "";
            if ("token_count".equals(event) || "item_started".equals(event)) return;
            String time = row.path("timestamp").asText();
            long ts = (time.endsWith("Z") ? Instant.parse(time) : OffsetDateTime.parse(time).toInstant()).toEpochMilli();
            if (!inRange(ts)) return;
            if ("response_item".equals(type)) response(p, event, ts, turn);
            else event(p, event, ts, turn);
        } catch (DateTimeParseException | IOException | IllegalArgumentException ignored) {
            skipped++;
        }
    }

    private void response(JsonNode p, String event, long ts, String turn) {
        if ("message".equals(event)) {
            String role = p.path("role").asText();
            if ("user".equals(role) || "assistant".equals(role))
                message(role, p.path("content"), ts, turn);
        } else if ("function_call".equals(event) && includes("command")) {
            String name = p.path("name").asText();
            if (!("exec_command".equals(name) || "shell".equals(name) || "shell_command".equals(name))) return;
            JsonNode args = p.path("arguments");
            if (args.isTextual() && args.asText().length() <= 65536) {
                try (JsonParser parser = new BoundedParser(JSON.getFactory().createParser(args.asText()))) {
                    args = JSON.readTree(parser);
                } catch (IOException invalid) { return; }
            }
            if (args != null) command(args,ts,turn);
        }
    }

    private void event(JsonNode p, String event, long ts, String turn) {
        JsonNode item = "item_completed".equals(event) ? p.path("item") : p;
        String type = item.path("type").asText().toLowerCase(Locale.ROOT).replace("_","").replace("-","");
        switch (type) {
            case "usermessage": case "agentmessage": case "assistantmessage":
                message("usermessage".equals(type) ? "user" : "assistant", item, ts, turn);
                break;
            case "commandexecution": case "execcommandend":
                command(item, ts, turn);
                break;
            case "filechange": case "patchapplyend":
                JsonNode changes = item.path("changes");
                if (changes.isArray()) {
                    for (JsonNode change : changes) patch(change.path("path").asText(change.asText("")),change,ts,turn);
                } else if (changes.isObject()) {
                    changes.fields().forEachRemaining(entry -> patch(entry.getKey(), entry.getValue(),ts,turn));
                }
                break;
            case "error": case "streamerror": case "taskcomplete": case "turnaborted":
            case "mcptoolcall": case "dynamictoolcall":
                if (includes("error")) {
                    JsonNode failure = item.path("error");
                    if (!failure.isMissingNode() && !failure.isNull() && !failure.isBoolean()) find("error",failure.toString(),ts,turn);
                    if ("error".equals(type) || "streamerror".equals(type))
                        find("error", item.path("message").asText()+" "+item.path("codex_error_info").asText(),ts,turn);
                }
                break;
            default: break;
        }
    }

    private void message(String role, JsonNode body, long ts, String turn) {
        if (!includes(role) && !("assistant".equals(role) && q.kind.equals("code"))) return;
        StringBuilder b = new StringBuilder();
        textPart(body,b,0);
        String text = b.toString().trim();
        if (text.isEmpty() || "user".equals(role) && WRAPPER.matcher(text).find()) return;
        if (text.startsWith("# Files mentioned by the user:") || text.startsWith("<in-app-browser-context")) {
            int start = text.lastIndexOf("## My request for Codex:");
            if (start >= 0) text = text.substring(start+"## My request for Codex:".length()).trim();
            else if (text.contains("</in-app-browser-context>"))
                text = text.substring(text.indexOf("</in-app-browser-context>")+"</in-app-browser-context>".length()).trim();
            else return;
        }
        accept(role, text, ts, turn);
    }

    // A fenced block is its own result only in code mode. The index stores the assistant
    // message once, then reuses the same code extraction and final match as a live scan.
    void accept(String role, String text, long ts, String turn) {
        if (q.kind.equals("code") && "assistant".equals(role)) {
            int pos = 0, marker;
            while ((marker = text.indexOf("\u0060\u0060\u0060", pos)) != -1) {
                int end = text.indexOf("\u0060\u0060\u0060", marker + 3);
                find("code", text.substring(marker + 3, end < 0 ? text.length() : end), ts, turn);
                if (end < 0) break;
                pos = end + 3;
            }
        } else find(role,text,ts,turn);
    }

    private static void textPart(JsonNode node, StringBuilder out, int depth) {
        if (depth > 6) return;
        if (node.isTextual()) {
            if (out.length() != 0) out.append(' ');
            out.append(node.asText());
        } else if (node.isArray()) {
            for (JsonNode part : node) textPart(part, out, depth+1);
        } else if (node.isObject()) {
            String kind = node.path("type").asText("").toLowerCase(Locale.ROOT);
            if (kind.contains("image") || kind.contains("audio") || kind.contains("reasoning")) return;
            for (String key : new String[]{"text","content","message"}) {
                if (node.hasNonNull(key)) { textPart(node.get(key),out,depth+1); break; }
            }
        }
    }

    private void patch(String path, JsonNode change, long ts, String turn) {
        find("file", path, ts, turn);
        if (!includes("code")) return;
        for (String k : new String[]{"diff","unified_diff","unifiedDiff","content"})
            if (change.hasNonNull(k)) find("code",change.get(k).asText(),ts,turn);
    }

    private void command(JsonNode item, long ts, String turn) {
        if (includes("command")) {
            JsonNode cmd = item.has("command") ? item.path("command") : item.path("cmd");
            StringBuilder b = new StringBuilder();
            textPart(cmd,b,0);
            find("command",b.toString().trim(),ts,turn);
        }
        if (!includes("error")) return;
        int exit = item.path("exit_code").asInt(item.path("exitCode").asInt(0));
        if (exit == 0 && !"failed".equalsIgnoreCase(item.path("status").asText())) return;
        StringBuilder failure = new StringBuilder("exit ").append(exit);
        for (String key : new String[]{"stderr", "aggregated_output", "aggregatedOutput", "error"}) {
            if (item.hasNonNull(key)) failure.append(' ').append(item.get(key).asText());
        }
        find("error",failure.toString(),ts,turn);
    }
}
