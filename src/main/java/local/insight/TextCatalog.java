package local.insight;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * The plaintext of searchable fields is stored only once. SQLite FTS5 keeps
 * candidate row ids for lowercase characters and pairs. The ordinary log matcher always
 * rechecks literal substrings, dates, kind, duplicate turns and excerpt policy.
 */
final class TextCatalog implements AutoCloseable {
    private static final int FORMAT = 1;
    private static final String METADATA = "SELECT seq,source,modified,bytes,off,edge,active,alien,foreignTurn,"
            + "skipped,amount FROM files WHERE sid=?";
    private final Connection db;

    private static Connection open(Path path, boolean read) throws IOException, SQLException {
        if (Files.isSymbolicLink(path)) throw new IOException("Invalid index");
        String uri = path.toAbsolutePath().toUri().toASCIIString() + (read ? "?mode=ro" : "?mode=rwc");
        Connection db = DriverManager.getConnection("jdbc:sqlite:" + uri);
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA busy_timeout=1000");
            s.execute("PRAGMA temp_store=MEMORY");
            int version, tables;
            try (ResultSet r = s.executeQuery("PRAGMA user_version")) {
                version = r.next() ? r.getInt(1) : -1;
            }
            try (ResultSet r = s.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('records','grams','files')")) {
                tables = r.next() ? r.getInt(1) : -1;
            }
            boolean fresh = version == 0 && tables == 0;
            if ((read || !fresh) && (version != FORMAT || tables != 3)) throw new SQLException("Rebuild required");
            if (read) s.execute("PRAGMA query_only=ON");
            else {
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
            }
            db.setAutoCommit(false);
            if (fresh) {
                s.execute("CREATE TABLE IF NOT EXISTS files(seq INTEGER PRIMARY KEY, sid TEXT UNIQUE,"
                        + "source TEXT,modified TEXT,bytes INTEGER,off INTEGER,edge INTEGER,active TEXT,"
                        + "alien INTEGER,foreignTurn INTEGER,skipped INTEGER,amount INTEGER)");
                s.execute("CREATE TABLE IF NOT EXISTS records(id INTEGER PRIMARY KEY, kind TEXT,ts INTEGER,turn TEXT,body TEXT)");
                s.execute("CREATE VIRTUAL TABLE IF NOT EXISTS grams USING fts5(term, content='',"
                        + "contentless_delete=1, tokenize='trigram case_sensitive 1', detail=none)");
                s.execute("PRAGMA user_version=" + FORMAT);
                db.commit();
            }
            return db;
        } catch (SQLException failure) {
            db.close();
            throw failure;
        }
    }

    TextCatalog(Path file) throws SQLException, IOException { db = open(file, false); }

    static Connection openReader(Path file) throws SQLException, IOException { return open(file, true); }

    @Override public void close() throws SQLException { db.close(); }

    Set<String> sessions() throws SQLException {
        Set<String> result = new HashSet<>();
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT sid FROM files")) {
            while (r.next()) result.add(r.getString(1));
        }
        return result;
    }

    private static final class Stamp {
        final String source, modified;
        final long bytes;
        Stamp(Path path) throws IOException {
            BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile()) throw new IOException("Invalid source");
            bytes = a.size();
            Object identity = a.fileKey() == null ? a.creationTime() : a.fileKey();
            source = InsightStore.directoryKey(path.toAbsolutePath().normalize().toString() + "#" + identity);
            modified = a.lastModifiedTime().toString();
        }
        boolean matches(Stamp next) {
            return bytes == next.bytes && source.equals(next.source) && modified.equals(next.modified);
        }
    }

    // Give each source a row-id range. This keeps append, replacement and MATCH
    // bounded to one session without string filters or one FTS table per file.
    private static final class FileRow {
        long base, bytes, offset, edge, amount;
        int skipped;
        boolean otherSession, otherTurn;
        String source, modified, active;
        FileRow(ResultSet r) throws SQLException {
            base = r.getLong(1) << 32;
            source = r.getString(2);
            modified = r.getString(3);
            bytes = r.getLong(4);
            offset = r.getLong(5);
            edge = r.getLong(6);
            active = r.getString(7);
            otherSession = r.getBoolean(8);
            otherTurn = r.getBoolean(9);
            skipped = r.getInt(10);
            amount = r.getLong(11);
        }
        boolean current(Stamp s) {
            return s.source.equals(source) && s.bytes == bytes && s.modified.equals(modified);
        }
    }

    private static FileRow lookup(Connection db, String sid) throws SQLException {
        try (PreparedStatement s = db.prepareStatement(METADATA)) {
            s.setString(1,sid);
            try (ResultSet r = s.executeQuery()) { return r.next() ? new FileRow(r) : null; }
        }
    }

    private void clear(FileRow row) throws SQLException {
        for (String table : Arrays.asList("grams","records")) {
            try (PreparedStatement s = db.prepareStatement("DELETE FROM " + table + " WHERE rowid BETWEEN ? AND ?")) {
                s.setLong(1,row.base + 1);
                s.setLong(2,row.base + row.amount);
                s.executeUpdate();
            }
        }
    }

    void remove(String sid) throws SQLException {
        FileRow row = lookup(db,sid);
        if (row == null) return;
        clear(row);
        try (PreparedStatement s = db.prepareStatement("DELETE FROM files WHERE sid=?")) {
            s.setString(1,sid);
            s.executeUpdate();
        }
        db.commit();
    }

    long sync(String sid, Path path, BooleanSupplier aborted) throws SQLException, IOException {
        Stamp stamp = new Stamp(path);
        FileRow row = lookup(db,sid);
        if (row != null && row.current(stamp)) return row.amount;
        try {
            if (row == null) {
                try (PreparedStatement s = db.prepareStatement("INSERT INTO files(sid) VALUES(?)")) {
                    s.setString(1,sid);
                    s.executeUpdate();
                }
                row = lookup(db,sid);
            }
            boolean compressed = path.toString().endsWith(".zst");
            boolean append = !compressed && stamp.source.equals(row.source) && stamp.bytes > row.bytes
                    && row.edge == InsightStore.boundary(path,row.offset);
            if (!append && row.amount > 0) clear(row);
            HistorySearch.Session session = new HistorySearch.Session("",Collections.singletonMap("id",sid),path);
            final long base = row.base;
            long[] count = {append ? row.amount : 0};
            HistorySearchLog log;
            try (PreparedStatement body = db.prepareStatement("INSERT INTO records VALUES(?,?,?,?,?)");
                 PreparedStatement posting = db.prepareStatement("INSERT INTO grams(rowid,term) VALUES(?,?)")) {
                log = new HistorySearchLog(session, aborted, (kind,text,ts,turn) -> {
                    try {
                        if (++count[0] >= (1L << 32)) throw new SQLException("Session too large");
                        long id = base + count[0];
                        body.setLong(1,id);
                        body.setString(2,kind);
                        body.setLong(3,ts);
                        body.setString(4,turn);
                        body.setString(5,text);
                        body.executeUpdate();
                        posting.setLong(1,id);
                        posting.setString(2,encode(text.toLowerCase(Locale.ROOT)));
                        posting.executeUpdate();
                    } catch (SQLException ex) {
                        throw new IllegalStateException(ex);
                    }
                });
                if (append) {
                    log.offset = row.offset;
                    log.active = row.active;
                    log.otherSession = row.otherSession;
                    log.otherTurn = row.otherTurn;
                    log.skipped = row.skipped;
                }
                log.scan();
            }
            long edge = compressed ? 0 : InsightStore.boundary(path,log.offset);
            if (aborted.getAsBoolean() || !stamp.matches(new Stamp(path))) {
                db.rollback();
                return -1;
            }
            try (PreparedStatement s = db.prepareStatement("UPDATE files SET source=?,modified=?,bytes=?,off=?,"
                    + "edge=?,active=?,alien=?,foreignTurn=?,skipped=?,amount=? WHERE sid=?")) {
                s.setString(1,stamp.source);
                s.setString(2,stamp.modified);
                s.setLong(3,stamp.bytes);
                s.setLong(4,log.offset);
                s.setLong(5,edge);
                s.setString(6,log.active);
                s.setBoolean(7,log.otherSession);
                s.setBoolean(8,log.otherTurn);
                s.setInt(9,log.skipped);
                s.setLong(10,count[0]);
                s.setString(11,sid);
                s.executeUpdate();
            }
            db.commit();
            return count[0];
        } catch (SQLException | IOException | RuntimeException ex) {
            db.rollback();
            throw ex;
        }
    }

    // SQLite's tokenizer emits three-codepoint sequences. Interleaving a separator
    // gives us both single-character and adjacent-pair postings, so even "中" and
    // "查找" benefit from the index. All candidates are checked against original text.
    private static final char SEP = '\u0001';
    private static String encode(String lower) {
        char[] result = new char[2 * lower.length() + 1];
        int n = 0;
        result[n++] = SEP;
        for (int i = 0; i < lower.length();) {
            int point = lower.codePointAt(i);
            i += Character.charCount(point);
            n += Character.toChars(point == 0 ? ' ' : point, result, n);
            result[n++] = SEP;
        }
        return new String(result,0,n);
    }

    // With detail=none the MATCH expression accepts exactly one trigram per phrase.
    // Sampling the beginning, middle and end keeps the candidate filter short.
    static String grams(String query) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String word : query.toLowerCase(Locale.ROOT).trim().split("\\s+")) {
            int[] points = encode(word).codePoints().toArray();
            int last = points.length - 3;
            if (last < 0) continue;
            for (int pos : last == 0 ? new int[]{0} : new int[]{1,(last/2)|1,last-1}) {
                tokens.add("\"" + new String(points,pos,3).replace("\"","\"\"") + "\"");
            }
        }
        return String.join(" AND ",tokens);
    }

    static HistorySearchLog search(Connection db, HistorySearch.Query q, HistorySearch.Session session,
                                   int capacity, BooleanSupplier stop) throws SQLException, IOException {
        FileRow row = lookup(db,session.sid);
        if (row == null || !row.current(new Stamp(session.path))) return null;
        HistorySearchLog result = new HistorySearchLog(q,session,capacity,stop);
        result.title();
        result.skipped = row.skipped;
        String match = grams(q.query);
        String sql = "SELECT r.kind,r.body,r.ts,r.turn FROM " + (match.isEmpty() ?
                "records r WHERE r.id" :
                "grams g CROSS JOIN records r ON r.id=g.rowid WHERE grams MATCH ? AND g.rowid")
                + " BETWEEN ? AND ? AND r.ts>=?" + (q.to > 0 ? " AND r.ts<?" : "")
                + ("all".equals(q.kind) ? "" : "code".equals(q.kind) ? " AND r.kind IN ('code','assistant')" : " AND r.kind=?")
                + " ORDER BY " + (match.isEmpty() ? "r.id" : "g.rowid");
        try (PreparedStatement s = db.prepareStatement(sql)) {
            int i = 0;
            if (!match.isEmpty()) s.setString(++i,match);
            s.setLong(++i,row.base + 1);
            s.setLong(++i,row.base + row.amount);
            s.setLong(++i,q.from);
            if (q.to > 0) s.setLong(++i,q.to);
            if (!"all".equals(q.kind) && !"code".equals(q.kind)) s.setString(++i,q.kind);
            try (ResultSet r = s.executeQuery()) {
                while (!stop.getAsBoolean() && r.next())
                    result.accept(r.getString(1),r.getString(2),r.getLong(3),r.getString(4));
            }
        }
        return row.current(new Stamp(session.path)) ? result : null;
    }
}
