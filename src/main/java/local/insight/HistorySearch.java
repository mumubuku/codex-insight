package local.insight;

import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Explicit search. Only opted-in monitors cache text. Queries and results remain in memory. */
@RestController
@RequestMapping("/api/search")
class HistorySearch {
    static final int PAGE = 12, MAX_RESULTS = 480;
    private static final int MAX_JOBS = 8;
    private static final long IDLE_MS = 150_000L, RUN_NS = TimeUnit.MINUTES.toNanos(5);
    private static final Set<String> KINDS = new HashSet<>(Arrays.asList(
            "all","title","user","assistant","file","command","error","code"));

    private final Supplier<Map<String,Monitor>> sources;
    private final Map<String,Job> jobs = new LinkedHashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), r -> {
                Thread thread = new Thread(r, "insight-history-search");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });

    HistorySearch(ProfileRegistry profiles) {
        sources = profiles::monitors;
        worker.allowCoreThreadTimeOut(true);
    }

    public static final class Query {
        public String profile, query, kind = "all", scope = "", archive = "any";
        public boolean allProfiles, includeAgents, preview;
        public long from, to;
    }

    public static final class Cursor {
        public String job;
        public int offset;
    }

    public static final class IndexRequest {
        public String profile, action;
    }

    private Monitor source(String profile) {
        if (profile == null || profile.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Monitor monitor = sources.get().get(profile);
        if (monitor == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return monitor;
    }

    @GetMapping("/index")
    HistoryIndex.Status status(@RequestParam String profile) {
        Monitor monitor = source(profile);
        return monitor.fullText.status(profile, monitor.status());
    }

    @PostMapping("/index")
    HistoryIndex.Status index(@RequestBody IndexRequest request) {
        Monitor monitor = source(request.profile);
        Map<String,Object> status = monitor.status();
        monitor.fullText.configure(request.action);
        if (Boolean.TRUE.equals(status.get("ready")) && Boolean.TRUE.equals(status.get("healthy"))) {
            monitor.fullText.refresh(monitor.searchFiles(), ((Number)status.get("revision")).longValue());
        }
        return monitor.fullText.status(request.profile, status);
    }

    public static final class Hit {
        public String profile, sid, turn, title, project, kind, excerpt;
        public boolean archived;
        public long ts;
    }

    public static final class Page {
        public String job;
        public boolean done, limited;
        public int count, next, total, checked, indexed, skipped, failures, unavailable;
        public List<Hit> hits;
    }

    static final class Session {
        final String profile, sid, title, project, searchTitle;
        final boolean archived;
        final Path path;
        final long updated;
        Session(String profile, Map<?,?> data, Path path) {
            this.profile = profile;
            this.path = path;
            sid = value(data.get("id"));
            searchTitle = value(data.get("title"));
            title = HistorySearchLog.display(searchTitle, 96);
            project = HistorySearchLog.display(value(data.get("project")), 72);
            updated = data.get("updated") instanceof Number ? ((Number)data.get("updated")).longValue() : 0;
            boolean archivedPath = false;
            for (Path dir = path == null ? null : path.getParent(); dir != null && dir.getFileName() != null; dir = dir.getParent()) {
                if ("archived_sessions".equals(dir.getFileName().toString())) { archivedPath = true; break; }
                if ("sessions".equals(dir.getFileName().toString())) break;
            }
            archived = archivedPath || Boolean.TRUE.equals(data.get("archived"));
        }
        private static String value(Object o) { return o instanceof String ? (String)o : ""; }
    }

    static void validate(Query q) {
        if (q == null || q.profile == null || q.profile.isEmpty() || q.profile.length() > 128 ||
                q.query == null || q.query.length() > 160 || q.query.trim().isEmpty() ||
                q.query.trim().split("\\s+").length > 8 || q.scope == null || q.scope.length() > 128 ||
                !KINDS.contains(q.kind) || !Arrays.asList("any","active","archived").contains(q.archive) ||
                q.from < 0 || q.to < 0 || q.to > 0 && q.from >= q.to)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    @PostMapping
    synchronized Page start(@RequestBody Query q) {
        validate(q);
        expire();
        Map<String,Monitor> available = new LinkedHashMap<>(sources.get());
        if (!available.containsKey(q.profile)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!q.allProfiles) available.keySet().retainAll(Collections.singleton(q.profile));
        Job job = new Job(q, available);
        if (jobs.size() >= MAX_JOBS) {
            Optional<Job> old = jobs.values().stream().filter(j -> j.done)
                    .min(Comparator.comparingLong(j -> j.touched));
            old.ifPresent(this::forget);
        }
        try {
            worker.execute(job);
        } catch (RejectedExecutionException busy) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        jobs.put(job.id, job);
        return job.page(0);
    }

    @PostMapping("/page")
    synchronized Page page(@RequestBody Cursor cursor) {
        expire();
        Job job = jobs.get(cursor.job);
        if (job == null) throw new ResponseStatusException(HttpStatus.GONE);
        Map<String,Monitor> available = sources.get();
        for (Map.Entry<String,Monitor> source : job.monitors.entrySet()) {
            if (available.get(source.getKey()) != source.getValue()) {
                forget(job);
                throw new ResponseStatusException(HttpStatus.GONE);
            }
        }
        return job.page(cursor.offset);
    }

    @PostMapping("/cancel")
    synchronized Map<String,Boolean> cancel(@RequestBody Cursor cursor) {
        Job job = jobs.get(cursor.job);
        if (job != null) forget(job);
        return Collections.singletonMap("cancelled", true);
    }

    private void forget(Job job) {
        job.cancelled = true;
        worker.remove(job);
        jobs.remove(job.id);
    }

    @Scheduled(fixedDelay = 30_000L)
    synchronized void expire() {
        long now = System.currentTimeMillis();
        for (Job job : new ArrayList<>(jobs.values()))
            if (now - job.touched > IDLE_MS) forget(job);
    }

    @PreDestroy
    synchronized void close() {
        for (Job job : new ArrayList<>(jobs.values())) forget(job);
        worker.shutdownNow();
    }

    static final class Job implements Runnable {
        final String id = UUID.randomUUID().toString();
        final Map<String,Monitor> monitors;
        private final List<Hit> results = new ArrayList<>();
        private Query query;
        private long start;
        volatile boolean done, cancelled, limited;
        volatile long touched = System.currentTimeMillis();
        volatile int total, checked, indexed, skipped, failures, unavailable;
        Job(Query q, Map<String,Monitor> monitors) {
            this.query = q;
            this.monitors = monitors;
        }
        private List<Session> candidates() {
            List<Session> sessions = new ArrayList<>();
            String scope = query.scope.trim().toLowerCase(Locale.ROOT);
            for (Map.Entry<String,Monitor> entry : monitors.entrySet()) {
                Monitor m = entry.getValue();
                Map<String,Object> overview = m.overview();
                Object rows = overview.get("sessions");
                if (!(rows instanceof List<?>) || !Boolean.TRUE.equals(m.status().get("healthy"))) {
                    unavailable++;
                    continue;
                }
                Map<String,Path> paths = m.searchFiles();
                for (Object row : (List<?>)rows) {
                    Map<?,?> data = (Map<?,?>)row;
                    if (!query.includeAgents && ("agent".equals(data.get("kind")) || "review".equals(data.get("kind")))) continue;
                    Session s = new Session(entry.getKey(), data, paths.get(data.get("id")));
                    if ("active".equals(query.archive) && s.archived || "archived".equals(query.archive) && !s.archived) continue;
                    if (!scope.isEmpty() && !(s.sid+" "+Session.value(data.get("project"))+" "+s.searchTitle)
                            .toLowerCase(Locale.ROOT).contains(scope)) continue;
                    sessions.add(s);
                }
            }
            sessions.sort(Comparator.comparingLong((Session s) -> s.updated).reversed()
                    .thenComparing(s -> s.profile).thenComparing(s -> s.sid));
            return sessions;
        }
        boolean stopped() {
            if (!cancelled && System.nanoTime() - start > RUN_NS) limited = true;
            return limited || cancelled || Thread.currentThread().isInterrupted();
        }
        @Override public void run() {
            start = System.nanoTime();
            try {
                List<Session> sessions = candidates();
                total = sessions.size();
                for (Session s : sessions) {
                    if (stopped()) break;
                    int capacity = MAX_RESULTS - results.size();
                    HistorySearchLog search = monitors.get(s.profile).fullText.search(query, s, capacity, this::stopped);
                    boolean usedIndex = search != null;
                    try {
                        if (!usedIndex) {
                            search = new HistorySearchLog(query, s, capacity, this::stopped);
                            search.scan();
                        }
                    } catch (Exception readFailed) {
                        // A parse error can include the source text. Report counts only.
                        failures++;
                    }
                    if (cancelled) return;
                    skipped += search.skipped;
                    synchronized (this) {
                        results.addAll(search.hits());
                        if (usedIndex) indexed++;
                        checked++;
                        if (search.overflow || results.size() >= MAX_RESULTS && checked < total) limited = true;
                    }
                }
            } catch (RuntimeException failed) {
                failures++;
            } finally {
                query = null;
                done = true;
            }
        }
        synchronized Page page(int offset) {
            if (offset < 0 || offset > results.size()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            touched = System.currentTimeMillis();
            Page p = new Page();
            p.job = id;
            p.done = done;
            p.limited = limited;
            p.count = results.size();
            p.total = total;
            p.checked = checked;
            p.indexed = indexed;
            p.skipped = skipped;
            p.failures = failures;
            p.unavailable = unavailable;
            p.next = Math.min(offset + PAGE, results.size());
            p.hits = new ArrayList<>(results.subList(offset, p.next));
            return p;
        }
    }
}
