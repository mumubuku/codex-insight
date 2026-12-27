package local.insight;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Single writer, one transaction per file. Queries never read the source catalog. */
final class InsightStore implements AutoCloseable {
    static class State {
        public String id, parent, model, file, activeTurn, directory, kind="unknown";
        public int turns, messages, changes, failed, generated, cacheUnknown;
        public String turnAlias, looseMessage;
        public boolean explicitStart;
        public long edge;
        public long modified, bytes, offset, updated, measured, used=-1, window=-1;
        public boolean running;
        public int errors;
        public int readerVersion;
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    final Path directory;
    private final String url;
    private final Connection db;
    private final FileChannel lock;
    private final RolloutReader reader = new RolloutReader();
    private final PulseIndex pulseIndex = new PulseIndex();
    private final Map<String,State> states=new HashMap<>();
    private long turnEpoch;

    InsightStore(Path data,Path home) throws Exception {
        String partition=UUID.nameUUIDFromBytes(home.toString().getBytes(StandardCharsets.UTF_8)).toString();
        Path parent=Files.createDirectories(data.resolve(partition));
        directory=parent;
        lock=FileChannel.open(parent.resolve("writer.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        if(lock.tryLock()==null){
            lock.close();
            throw new IOException("Another Codex Insight instance owns this index");
        }
        // Rebuild from the original log, leaving all previous checkpoints untouched.
        url="jdbc:sqlite:"+parent.resolve("insight-v3.db").toAbsolutePath();
        db=DriverManager.getConnection(url);
        try(Statement st=db.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA busy_timeout=3000");
            st.execute("CREATE TABLE IF NOT EXISTS cursor(sid TEXT PRIMARY KEY, checkpoint TEXT NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS usage(rid TEXT PRIMARY KEY,sid TEXT,ts INTEGER,inp INTEGER,cache INTEGER,outp INTEGER,reason INTEGER)");
            st.execute("CREATE INDEX IF NOT EXISTS usage_session ON usage(sid,ts)");
            st.execute("CREATE INDEX IF NOT EXISTS usage_time ON usage(ts)");
            st.execute("CREATE TABLE IF NOT EXISTS sample(sid TEXT,ts INTEGER,used INTEGER,win INTEGER)");
            st.execute("CREATE INDEX IF NOT EXISTS sample_session ON sample(sid,ts)");
            st.execute("CREATE TABLE IF NOT EXISTS pack(sid TEXT,eid TEXT,ts INTEGER,duration INTEGER,PRIMARY KEY(sid,eid))");
            st.execute("CREATE INDEX IF NOT EXISTS pack_by_time ON pack(ts)");
            TurnIndex.init(st);
            try(ResultSet rs=st.executeQuery("SELECT checkpoint FROM cursor")){
                while(rs.next()) {
                    State state=JSON.readValue(rs.getString(1), State.class);
                    states.put(state.id,state);
                }
            }
        }
    }

    Set<String> indexed(){return new HashSet<>(states.keySet());}

    // Cheaply distinguish append from truncation followed by rapid regrowth. Hash
    // only the header and the bytes immediately before the committed line boundary.
    static long boundary(Path path,long offset) throws IOException {
        if(offset==0)return 0;
        java.util.zip.CRC32 crc=new java.util.zip.CRC32();
        try(FileChannel source=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
            if(offset>source.size())throw new IOException("File changed during scan");
            for(long start:new long[]{0,Math.max(0,offset-1024)}){
                java.nio.ByteBuffer bytes=java.nio.ByteBuffer.allocate((int)Math.min(1024,offset-start));
                source.position(start);
                while(bytes.hasRemaining())if(source.read(bytes)<0)throw new IOException("Truncated input");
                crc.update(bytes.array());
                if(offset<=1024)break;
            }
        }
        return crc.getValue();
    }
    boolean ingest(String id,Path path,long size,long modified) throws Exception {
        State old=states.get(id);
        String file=path.getFileName().toString();
        boolean same=old!=null && file.equals(old.file) && old.readerVersion==3;
        if (same && old.bytes==size && old.modified==modified) return false;
        boolean append=same && !file.endsWith(".zst") && size>old.bytes && modified>=old.modified &&
                old.edge==boundary(path,old.offset);
        State state=append ? JSON.convertValue(old, State.class) : new State();
        state.id=id; state.file=file; state.modified=modified; state.bytes=size; state.readerVersion=3;
        db.setAutoCommit(false);
        try (TurnIndex turns=new TurnIndex(db,state);
             PreparedStatement u=db.prepareStatement("INSERT OR IGNORE INTO usage VALUES(?,?,?,?,?,?,?)");
             PreparedStatement s=db.prepareStatement("INSERT INTO sample VALUES(?,?,?,?)");
             PreparedStatement c=db.prepareStatement("INSERT OR IGNORE INTO pack VALUES(?,?,?,?)");
             PreparedStatement save=db.prepareStatement("INSERT OR REPLACE INTO cursor VALUES(?,?)")) {
            if (!append && old!=null) clear(id);
            RolloutReader.Result result=reader.read(path, state.offset, id, event->{
                state.updated=Math.max(state.updated,event.ts);
                try {
                    switch(event.type){
                        case "usage":
                            if (event.model!=null) state.model=event.model;
                            if(bind(u,event.id,id,event.ts,event.input,event.cached>event.input?-1:event.cached,event.output,Math.max(0,event.reasoning))==0)return;
                            break;
                        case "model": if(event.model!=null)state.model=event.model;break;
                        case "meta":
                            state.parent=event.parent;
                            if(event.kind!=null)state.kind=event.kind;
                            if(event.cwd!=null&&!event.cwd.trim().isEmpty())state.directory=directoryKey(event.cwd);
                            break;
                        case "start":
                            state.running=true;
                            if(event.window>0 && state.window!=event.window) {
                                state.used=-1; state.measured=0; state.window=event.window;
                            }
                            break;
                        case "end": state.running=false;break;
                        case "context":
                            if(event.window>0) state.window=event.window;
                            state.measured=event.ts; state.used=event.used;
                            bind(s,id,event.ts,event.used,state.window);
                            break;
                        case "reset":
                            state.used=-1; state.measured=0; break;
                        case "compaction":
                            if(bind(c,id,event.id,event.ts,event.duration)==0)return;
                            break;
                        default: break;
                    }
                    turns.accept(event);
                } catch (SQLException ex) { throw new IllegalStateException(ex); }
            });
            turns.flush();
            state.offset=result.offset;
            if(!file.endsWith(".zst"))state.edge=boundary(path,state.offset);
            state.errors+=result.errors;
            // If the file grew while it was open, don't replay a tail already returned by the reader.
            state.bytes=Math.max(state.bytes,state.offset);
            bind(save,id,JSON.writeValueAsString(state));
            db.commit();
            if(old!=null&&!append)turnEpoch++;
            states.put(id,state);
            return true;
        } catch(Exception ex) {
            db.rollback(); throw ex;
        } finally {db.setAutoCommit(true);}
    }

    static String directoryKey(String cwd) {
        String clean=cwd.replace('\\','/').replaceAll("/+$","");
        if(clean.startsWith("//?/"))clean=clean.substring(4);
        if(clean.length()>1&&clean.charAt(1)==':')clean=clean.toLowerCase(Locale.ROOT);
        return UUID.nameUUIDFromBytes(clean.getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static int bind(PreparedStatement st,Object... fields) throws SQLException {
        for (int i=0;i<fields.length;i++) st.setObject(i+1,fields[i]);
        return st.executeUpdate();
    }
    private void clear(String id) throws SQLException {
        for(String table:Arrays.asList("usage","sample","pack","cursor","turns","items","actions")){
            try(PreparedStatement ps=db.prepareStatement("DELETE FROM "+table+" WHERE sid=?")){bind(ps,id);}
        }
    }
    void remove(String id) throws SQLException{
        db.setAutoCommit(false);
        try{clear(id);db.commit();states.remove(id);turnEpoch++;}
        catch(SQLException ex){db.rollback();throw ex;}
        finally{db.setAutoCommit(true);}
    }

    private static List<Map<String,Object>> rows(Connection db,String sql,Object... params) throws SQLException {
        try (PreparedStatement ps=db.prepareStatement(sql)){
            for(int i=0;i<params.length;i++)ps.setObject(i+1,params[i]);
            try(ResultSet rs=ps.executeQuery()){
                List<Map<String,Object>> out=new ArrayList<>();
                ResultSetMetaData labels=rs.getMetaData();
                while(rs.next()){
                    Map<String,Object> r=new LinkedHashMap<>();
                    for(int i=1;i<=labels.getColumnCount();i++)r.put(labels.getColumnLabel(i),rs.getObject(i));
                    out.add(r);
                }
                return out;
            }
        }
    }
    static long midnight() {
        return LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
    private static final String METRICS="sum(inp) input,sum(max(cache,0)) cached,sum(cache<0) cacheUnknown,sum(outp) output,sum(reason) reasoning,sum(inp+outp) total,count(*) calls";
    private static final String PACKS="SELECT sid id,ts,duration FROM pack ";
    Map<String,Object> snapshot(Map<String,Map<String,Object>> catalog) throws SQLException {
        Map<String,Object> result=new LinkedHashMap<>();
        List<Map<String,Object>> sessions=new ArrayList<>();
        int errors=0;
        long day=midnight();
        Map<String,Map<String,Object>> totals=new HashMap<>();
        for(Map<String,Object> row:rows(db,"SELECT sid,"+METRICS+
                ",sum(CASE WHEN ts>=? THEN inp+outp ELSE 0 END) today FROM usage GROUP BY sid",day)){
            totals.put((String)row.remove("sid"),row);
        }
        Map<Object,Object> counts=new HashMap<>();
        for(Map<String,Object> row:rows(db,"SELECT sid,count(*) n FROM pack GROUP BY sid"))counts.put(row.get("sid"),row.get("n"));
        Set<String> ids=new HashSet<>(states.keySet()); ids.addAll(catalog.keySet());
        for(String id:ids) {
            State st=states.get(id);
            boolean missing=st==null;
            if(missing)st=new State();
            Map<String,Object> r=new LinkedHashMap<>();
            r.put("id",id);
            if(st.directory!=null)r.put("directory",st.directory);
            r.put("kind",st.kind);
            r.put("turns",st.turns);
            r.put("messages",st.messages);
            r.put("changes",st.changes);
            r.put("failed",st.failed);
            r.put("cacheUnknown",st.cacheUnknown);
            r.putAll(catalog.getOrDefault(id,Collections.emptyMap()));
            if(st.model!=null)r.put("model",st.model);
            r.put("parent",st.parent);
            r.put("indexed",!missing);
            r.put("updated",st.updated>0?st.updated:r.getOrDefault("created",0));
            r.put("measured",st.measured);
            r.put("used",st.used);r.put("window",st.window);
            r.put("running",st.running);
            r.put("compactions",counts.getOrDefault(id,0));
            r.put("errors",st.errors);errors+=st.errors;
            if(totals.containsKey(id))r.putAll(totals.get(id));
            else for(String k:Arrays.asList("input","cached","output","reasoning","total","calls","today"))r.put(k,0);
            sessions.add(r);
        }
        sessions.sort(Comparator.comparingLong((Map<String,Object> r)->((Number)r.get("updated")).longValue()).reversed());
        result.put("sessions",sessions);
        result.put("turnEpoch",turnEpoch);
        result.put("turnSeq",rows(db,"SELECT coalesce(max(seq),0) n FROM turns").get(0).get("n"));
        result.put("errors",errors);
        result.put("daily",rows(db,"SELECT strftime('%Y-%m-%d',ts/1000,'unixepoch','localtime') day,"+METRICS+" FROM usage GROUP BY day ORDER BY day"));
        long firstHour=TimeUnit.HOURS.toMillis(TimeUnit.MILLISECONDS.toHours(System.currentTimeMillis())-23);
        result.put("hours",rows(db,"SELECT (ts/3600000)*3600000 ts,"+METRICS+" FROM usage WHERE ts>=? GROUP BY (ts/3600000) ORDER BY ts",firstHour));
        result.put("packs",rows(db,PACKS+"ORDER BY ts DESC"));
        return result;
    }

    Map<String,Object> turns(long after,long until) throws SQLException {
        try(Connection conn=DriverManager.getConnection(url)){
            return TurnIndex.page(conn,after,until);
        }
    }
    synchronized List<Map<String,Object>> pulse(int minutes,long now) throws SQLException {
        // A committed WAL snapshot never races the importer's write transaction.
        try(Connection conn=DriverManager.getConnection(url)){
            conn.setAutoCommit(false);
            List<Map<String,Object>> data=pulseIndex.read(conn,minutes,now);
            conn.commit();
            return data;
        }
    }
    Map<String,Object> history(String id) throws SQLException {
        Map<String,Object> out=new LinkedHashMap<>();
        try(Connection conn=DriverManager.getConnection(url)){
            conn.setAutoCommit(false);
            out.put("samples",rows(conn,"SELECT ts,used,win FROM sample WHERE sid=? ORDER BY ts DESC,rowid DESC LIMIT 240",id));
            out.put("responses",rows(conn,"SELECT ts,inp input,cache cached,outp output,reason reasoning FROM usage WHERE sid=? ORDER BY ts DESC,rowid DESC LIMIT 100",id));
            out.put("packs",rows(conn,PACKS+"WHERE sid=? ORDER BY ts DESC LIMIT 100",id));
            out.put("daily",rows(conn,"SELECT strftime('%Y-%m-%d',ts/1000,'unixepoch','localtime') day,"+METRICS+" FROM usage WHERE sid=? GROUP BY day ORDER BY day",id));
            conn.commit();
        }
        return out;
    }
    @Override public void close() throws SQLException {
        try{db.close();} finally{
            try{lock.close();}catch(IOException ex){throw new SQLException(ex);}
        }
    }
}
