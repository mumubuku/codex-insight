package local.insight;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Only allow the numerical rules and opaque task decisions used by desk.js. */
final class TraySettings {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern KEY = Pattern.compile("[a-z0-9]{1,7}-[a-z0-9]{1,7}");
    private static final Set<String> REASONS = new HashSet<>(
            Arrays.asList("", "input", "approval", "failed", "interrupted", "check"));

    public boolean enabled, paused;
    public Options options = new Options();
    public Map<String,Mark> marks = new LinkedHashMap<>();

    static final class Options {
        public int minutes=15, days=7, failures=3, repeats=6, quiet=30, multiple=4;
        public long fresh=500000, output=50000, total=10000000, minimum=50000;
        public boolean archived, includeAgents;

        void update(JsonNode node) {
            require(node.isObject());
            minutes=(int)number(node, "minutes", minutes, 60);
            days=(int)number(node, "days", days, 30);
            require(Arrays.asList(5,15,30,60).contains(minutes));
            require(Arrays.asList(0,1,7,30).contains(days));
            failures=(int)number(node, "failures", failures, 500);
            repeats=(int)number(node, "repeats", repeats, 1000);
            quiet=(int)number(node, "quiet", quiet, 1440);
            multiple=(int)number(node, "multiple", multiple, 1000);
            fresh=number(node, "fresh", fresh, 10_000_000_000L);
            output=number(node, "output", output, 10_000_000_000L);
            minimum=number(node, "minimum", minimum, 10_000_000_000L);
            total=number(node, "total", total, 100_000_000_000L);
            archived=flag(node, "archived", archived);
            includeAgents=flag(node, "includeAgents", includeAgents);
        }
    }

    static final class Mark {
        public boolean done;
        public long until;
        public String reason;
        Mark(JsonNode node) {
            require(node.isObject());
            done=flag(node, "done", false);
            until=number(node, "until", 0, 9_007_199_254_740_991L);
            reason=node.path("reason").asText("");
            require(REASONS.contains(reason));
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid tray preferences");
    }
    private static long number(JsonNode node,String key,long fallback,long max) {
        JsonNode n=node.get(key);
        if (n==null) return fallback;
        require(n.isIntegralNumber() && n.canConvertToLong() && n.longValue()>=0 && n.longValue()<=max);
        return n.longValue();
    }
    private static boolean flag(JsonNode node,String key,boolean fallback) {
        JsonNode n=node.get(key);
        if (n==null) return fallback;
        require(n.isBoolean());
        return n.booleanValue();
    }

    TraySettings update(JsonNode patch) {
        require(patch!=null && patch.isObject());
        enabled=flag(patch, "enabled", enabled);
        paused=enabled && flag(patch, "paused", paused);
        if (patch.has("options")) options.update(patch.get("options"));
        if (patch.has("marks")) {
            JsonNode values=patch.get("marks");
            require(values.isObject() && values.size()<=2000);
            marks.clear();
            values.fields().forEachRemaining(e -> {
                require(KEY.matcher(e.getKey()).matches());
                marks.put(e.getKey(), new Mark(e.getValue()));
            });
        }
        return this;
    }

    TraySettings changed(JsonNode patch) {
        return new TraySettings().update(JSON.valueToTree(this)).update(patch);
    }

    static TraySettings load(Path path) throws IOException {
        if (Files.notExists(path,LinkOption.NOFOLLOW_LINKS)) return new TraySettings();
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path)>512*1024)
            throw new IOException("Invalid tray file");
        return new TraySettings().update(JSON.readTree(path.toFile()));
    }

    void save(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        Path pending=Files.createTempFile(path.getParent(),".tray-", ".tmp");
        try {
            JSON.writeValue(pending.toFile(), this);
            try {
                Files.move(pending,path,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(pending,path,StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
