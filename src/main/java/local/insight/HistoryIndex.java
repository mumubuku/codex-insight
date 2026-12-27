package local.insight;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * One opt-in index per monitor, under the same exclusive directory lock as its
 * statistics. The scanner only schedules work. A build cannot block its next tick.
 */
final class HistoryIndex implements AutoCloseable {
    static final String DB = "history-v1.db";
    // Profiles share the same VM heap. Decode large compressed records for only
    // one background build at a time, without blocking the interactive search.
    private static final Semaphore BUILD_SLOT = new Semaphore(1,true);
    private final Path directory, file, consent;
    private final Object writerLock = new Object(), readerLock = new Object();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), action -> {
                Thread thread = new Thread(action, "insight-history-index");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });

    private volatile boolean enabled, closed, building;
    private volatile int indexed, failed;
    private volatile long generation, revision = -1, records, updated, retry;
    private Connection reader;

    public static final class Status {
        public String profile, state;
        public boolean enabled;
        public int total, indexed, failed;
        public long records, bytes, updated;
    }

    HistoryIndex(Path directory) {
        this.directory = directory;
        file = directory.resolve(DB);
        consent = directory.resolve("history-v1.enabled");
        enabled = Files.isRegularFile(consent, LinkOption.NOFOLLOW_LINKS);
        building = enabled;
        worker.allowCoreThreadTimeOut(true);
    }

    Status status(String profile, Map<String,Object> monitor) {
        Status s = new Status();
        s.profile = profile;
        s.enabled = enabled;
        s.total = ((Number)monitor.get("found")).intValue();
        s.indexed = Math.min(indexed, s.total);
        s.failed = failed;
        s.records = records;
        s.updated = updated;
        boolean remains = false;
        for (String suffix : Arrays.asList("", "-wal", "-shm", "-journal")) {
            Path part = directory.resolve(DB + suffix);
            if (Files.notExists(part, LinkOption.NOFOLLOW_LINKS)) continue;
            remains = true;
            if (Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS)) {
                try { s.bytes += Files.size(part); } catch (IOException ignored) { /* changing WAL */ }
            }
        }
        if (!enabled) s.state = remains || failed > 0 ? "error" : "off";
        else if (!Boolean.TRUE.equals(monitor.get("healthy")) || failed > 0) s.state = "error";
        else if (building || !Boolean.TRUE.equals(monitor.get("ready")) || indexed < s.total ||
                revision != ((Number)monitor.get("revision")).longValue()) s.state = "building";
        else s.state = "ready";
        return s;
    }

    synchronized void configure(String action) {
        if (closed || "rebuild".equals(action) && !enabled) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (!Arrays.asList("enable","rebuild","disable").contains(action))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if ("enable".equals(action)) {
            if (enabled) return;
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        stop();
        try {
            // Remove consent before attempting cleanup. A locked file must not resume
            // collection on restart. A subsequent disable retries any failed deletion.
            deleteFile(consent);
            for (String suffix : Arrays.asList("-wal", "-shm", "-journal", ""))
                deleteFile(directory.resolve(DB + suffix));
            if (!"disable".equals(action)) {
                Files.createFile(consent);
                building = true;
                enabled = true;
            }
        } catch (IOException failure) {
            failed = 1;
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    private static void deleteFile(Path path) throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid index file");
        Files.deleteIfExists(path);
    }

    private void stop() {
        enabled = false;
        generation++;
        synchronized (writerLock) {
            synchronized (readerLock) { closeReader(); }
            building = false;
            indexed = failed = 0;
            records = updated = retry = 0;
            revision = -1;
        }
    }

    boolean needsUpdate(long next) {
        if (!enabled || closed || busy.get()) return false;
        return System.currentTimeMillis() >= retry && (revision != next || failed > 0 ||
                !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS));
    }

    void refresh(Map<String,Path> files, long next) {
        long epoch = generation;
        if (!needsUpdate(next) || !busy.compareAndSet(false,true)) return;
        try {
            worker.execute(() -> {
                try {
                    BUILD_SLOT.acquire();
                    try {
                        synchronized (writerLock) {
                            if (enabled && epoch == generation && !closed) sync(files, next, epoch);
                        }
                    } finally {
                        BUILD_SLOT.release();
                    }
                } catch (InterruptedException stopping) {
                    Thread.currentThread().interrupt();
                } finally {
                    busy.set(false);
                }
            });
        } catch (RejectedExecutionException stopped) {
            busy.set(false);
        }
    }

    private void sync(Map<String,Path> files, long next, long epoch) {
        BooleanSupplier aborted = () -> closed || !enabled || generation != epoch;
        building = true;
        indexed = failed = 0;
        records = 0;
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            synchronized (readerLock) { closeReader(); }
        }
        boolean changed = false;
        try (TextCatalog catalog = new TextCatalog(file)) {
            Set<String> removed = catalog.sessions();
            removed.removeAll(files.keySet());
            for (String sid : removed) {
                if (aborted.getAsBoolean()) return;
                catalog.remove(sid);
            }
            for (Map.Entry<String,Path> entry : files.entrySet()) {
                if (aborted.getAsBoolean()) return;
                try {
                    long count = catalog.sync(entry.getKey(), entry.getValue(), aborted);
                    if (count < 0) {
                        changed = true;
                        continue;
                    }
                    records += count;
                    indexed++;
                } catch (IOException | SQLException | RuntimeException unavailable) {
                    // Never log a parse failure, SQL value, source path or query text.
                    failed++;
                }
            }
            revision = changed ? -1 : next;
            updated = System.currentTimeMillis();
        } catch (IOException | SQLException | RuntimeException unavailable) {
            failed++;
        } finally {
            retry = failed > 0 ? System.currentTimeMillis() + 30_000 : 0;
            building = false;
        }
    }

    // Each session uses one read transaction. On any stale stamp or query failure the
    // caller discards the partial result and transparently reads the original log.
    HistorySearchLog search(HistorySearch.Query query, HistorySearch.Session session,
                            int capacity, BooleanSupplier stop) {
        if (!enabled || session.path == null || "title".equals(query.kind)) return null;
        synchronized (readerLock) {
            if (!enabled || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                closeReader();
                return null;
            }
            try {
                if (reader == null) reader = TextCatalog.openReader(file);
                HistorySearchLog match = TextCatalog.search(reader, query, session, capacity,
                        () -> !enabled || stop.getAsBoolean());
                reader.commit();
                if (match == null && !building) revision = -1;
                return enabled ? match : null;
            } catch (IOException | SQLException | RuntimeException unavailable) {
                closeReader();
                if (!building) revision = -1;
                return null;
            }
        }
    }

    private void closeReader() {
        if (reader != null) {
            try { reader.close(); } catch (SQLException ignored) { }
            reader = null;
        }
    }

    @Override public synchronized void close() {
        closed = true;
        worker.shutdownNow();
        stop();
    }
}
