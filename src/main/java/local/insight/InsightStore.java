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
        public String id, parent, model, file;
        public long modified, bytes, offset, updated, measured, used=-1, window=-1;
        public boolean running;
        public int errors;
        public int readerVersion;
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    private final String url;
    private final Connection db;
    private final FileChannel lock;
    private final RolloutReader reader = new RolloutReader();
    private final Map<String,State> states=new HashMap<>();

    InsightStore(Path data,Path home) throws Exception {
        String partition=UUID.nameUUIDFromBytes(home.toString().getBytes(StandardCharsets.UTF_8)).toString();
        Path parent=Files.createDirectories(data.resolve(partition));
        lock=FileChannel.open(parent.resolve("writer.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        if(lock.tryLock()==null){
            lock.close();
            throw new IOException("Another Codex Insight instance owns this index");
        }
        url="jdbc:sqlite:"+parent.resolve("insight.db").toAbsolutePath();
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
            try(ResultSet rs=st.executeQuery("SELECT checkpoint FROM cursor")){
                while(rs.next()) {
                    State state=JSON.readValue(rs.getString(1), State.class);
                    states.put(state.id,state);
                }
            }
        }
    }

    Set<String> indexed(){return new HashSet<>(states.keySet());}

    boolean ingest(String id,Path path,long size,long modified) throws Exception {
        State old=states.get(id);
        String file=path.getFileName().toString();
        boolean same=old!=null && file.equals(old.file) && (old.errors==0 || old.readerVersion>=1);
        if (same && old.bytes==size && old.modified==modified) return false;
        boolean append=same && !file.endsWith(".zst") && size>old.bytes && modified>=old.modified;
        State state=append ? JSON.convertValue(old, State.class) : new State();
        state.id=id; state.file=file; state.modified=modified; state.bytes=size; state.readerVersion=1;
        db.setAutoCommit(false);
        try (PreparedStatement u=db.prepareStatement("INSERT OR IGNORE INTO usage VALUES(?,?,?,?,?,?,?)");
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
                            bind(u,event.id,id,event.ts,event.input,Math.max(0,event.cached),event.output,Math.max(0,event.reasoning));
                            break;
                        case "model": state.model=event.model;break;
                        case "meta": state.parent=event.parent;break;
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
                            bind(c,id,event.id,event.ts,event.duration);
                            break;
                        default: break;
                    }
                } catch (SQLException ex) { throw new IllegalStateException(ex); }
            });
            state.offset=result.offset;
            state.errors+=result.errors;
            // If the file grew while it was open, don't replay a tail already returned by the reader.
            state.bytes=Math.max(state.bytes,state.offset);
            bind(save,id,JSON.writeValueAsString(state));
            db.commit();
            states.put(id,state);
            return true;
        } catch(Exception ex) {
            db.rollback(); throw ex;
        } finally {db.setAutoCommit(true);}
    }

    private static void bind(PreparedStatement st,Object... fields) throws SQLException {
        for (int i=0;i<fields.length;i++) st.setObject(i+1,fields[i]);
        st.executeUpdate();
    }
    private void clear(String id) throws SQLException {
        for(String table:Arrays.asList("usage","sample","pack","cursor")){
            try(PreparedStatement ps=db.prepareStatement("DELETE FROM "+table+" WHERE sid=?")){bind(ps,id);}
        }
    }
    void remove(String id) throws SQLException{
        db.setAutoCommit(false);
        try{clear(id);db.commit();states.remove(id);}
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
    private static final String METRICS="sum(inp) input,sum(cache) cached,sum(outp) output,sum(reason) reasoning,sum(inp+outp) total,count(*) calls";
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
        result.put("errors",errors);
        result.put("daily",rows(db,"SELECT strftime('%Y-%m-%d',ts/1000,'unixepoch','localtime') day,"+METRICS+" FROM usage GROUP BY day ORDER BY day"));
        long firstHour=TimeUnit.HOURS.toMillis(TimeUnit.MILLISECONDS.toHours(System.currentTimeMillis())-23);
        result.put("hours",rows(db,"SELECT (ts/3600000)*3600000 ts,"+METRICS+" FROM usage WHERE ts>=? GROUP BY (ts/3600000) ORDER BY ts",firstHour));
        result.put("packs",rows(db,PACKS+"ORDER BY ts DESC"));
        return result;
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
