package local.insight;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import static local.insight.RolloutReader.Event;

/**
 * Per-file transaction companion. Only derived counters, times and opaque identifiers are
 * retained. A turn may span several incremental reads, including a process restart.
 */
final class TurnIndex implements AutoCloseable {
    private static final ObjectMapper JSON=new ObjectMapper();
    static final int PAGE_SIZE=500;
    private final PreparedStatement read, put, seen, action, dropLegacy;
    private final InsightStore.State state;
    private final Map<String,Entry> pending=new LinkedHashMap<>();

    static void init(Statement st) throws SQLException {
        // A new sequence number on each replacement makes incremental reads independent
        // of clock skew, old timestamps, and the order in which archives were discovered.
        st.execute("CREATE TABLE IF NOT EXISTS turns(seq INTEGER PRIMARY KEY AUTOINCREMENT,"+
                "sid TEXT NOT NULL,tkey TEXT NOT NULL,body TEXT NOT NULL,started INTEGER,ended INTEGER,"+
                "status TEXT,category TEXT,UNIQUE(sid,tkey))");
        st.execute("CREATE INDEX IF NOT EXISTS turns_by_time ON turns(sid,started DESC,seq DESC)");
        st.execute("CREATE INDEX IF NOT EXISTS turns_failed ON turns(ended) WHERE status='failed'");
        st.execute("CREATE TABLE IF NOT EXISTS items(sid TEXT,kind TEXT,id TEXT,PRIMARY KEY(sid,kind,id)) WITHOUT ROWID");
        st.execute("CREATE TABLE IF NOT EXISTS actions(sid TEXT,tkey TEXT,ts INTEGER,kind TEXT,outcome TEXT,signature BLOB,reading INTEGER)");
        st.execute("CREATE INDEX IF NOT EXISTS actions_by_time ON actions(ts)");
        st.execute("CREATE INDEX IF NOT EXISTS actions_by_turn ON actions(sid,tkey,kind)");
    }
    TurnIndex(Connection db, InsightStore.State state) throws SQLException {
        this.state=state;
        read=db.prepareStatement("SELECT body FROM turns WHERE sid=? AND tkey=?");
        put=db.prepareStatement("INSERT OR REPLACE INTO turns(sid,tkey,body,started,ended,status,category) VALUES(?,?,?,?,?,?,?)");
        seen=db.prepareStatement("INSERT OR IGNORE INTO items VALUES(?,?,?)");
        action=db.prepareStatement("INSERT INTO actions VALUES(?,?,?,?,?,?,?)");
        dropLegacy=db.prepareStatement("DELETE FROM actions WHERE sid=? AND tkey=? AND kind=?");
    }
    public static class Activity {
        public String kind,status;
        public long ts;
        public int files;
    }
    public static class View {
        public String sid,key,status="unknown",category;
        public String waiting;
        public long waitingAt=-1;
        public boolean inferred,resume;
        public long ts=-1,last=-1,duration=-1,firstAt=-1,lastAt=-1;
        public long input,cached,output,reasoning,firstInput=-1,firstCached=-1,secondInput=-1,secondCached=-1;
        public long used=-1,window=-1;
        public int messages,images,illustrated,chars,textCount,commands,changes,files,tools,compactions,calls,cacheUnknown;
        public Map<String,Integer> topics=new TreeMap<>();
        public Map<String,Integer> actions=new TreeMap<>();
        public List<Activity> activity=new ArrayList<>();
        public long lastChangeAt=-1,lastCheckAt=-1;
        public int actionFailures;
    }
    public static class Channel {
        public int count,files,failures;
        public long changed=-1,checked=-1;
        public boolean legacy;
        public Map<String,Integer> actions=new TreeMap<>();
        public List<Activity> events=new ArrayList<>();
    }
    public static class Entry {
        public View turn=new View();
        public long ended=-1;
        public Map<String,Channel> channels=new HashMap<>();
    }
    private Entry load(String key) throws SQLException {
        Entry e=pending.get(key);
        if(e!=null)return e;
        if(pending.size()>=256)flush();
        read.setString(1,state.id);read.setString(2,key);
        try(ResultSet rs=read.executeQuery()){
            if(rs.next()){
                e=decode(rs.getString(1));
                summary(e.turn,-1);
            }else{
                e=new Entry(); e.turn.sid=state.id; e.turn.key=key;
                e.turn.inferred=key.startsWith("~");
            }
        }
        pending.put(key,e);
        return e;
    }
    private void summary(View t,int sign) {
        state.turns+=sign;
        state.messages+=sign*t.messages;
        state.changes+=sign*t.changes;
        state.cacheUnknown+=sign*t.cacheUnknown;
        if("failed".equals(t.status))state.failed+=sign;
    }
    void accept(Event ev) throws SQLException {
        String type=ev.type;
        if("meta".equals(type))return;
        if("model".equals(type)){
            // A turn_context may be the only identifier in an older file. Merely
            // seeing it does not imply a new task or a response.
            if(ev.turn!=null&&!ev.turn.isEmpty()&&!state.explicitStart){
                if(state.activeTurn!=null && state.activeTurn.startsWith("~") && state.turnAlias==null)
                    state.turnAlias=ev.turn;
                else if(!ev.turn.equals(state.turnAlias)){
                    state.activeTurn=ev.turn;state.turnAlias=null;state.looseMessage=null;
                }
            }
            return;
        }
        boolean legacy=type.startsWith("legacy");
        if(legacy)type=type.substring(6).toLowerCase(Locale.ROOT);
        if(("message".equals(type)||"command".equals(type)||"change".equals(type)||"tool".equals(type))
                && ev.id!=null && !ev.id.isEmpty()){
            seen.setString(1,state.id);seen.setString(2,ev.type);seen.setString(3,ev.id);
            if(seen.executeUpdate()==0)return;
        }
        String key=resolveTurn(ev,type);
        if(key==null)return;
        Entry e=load(key);
        View r=e.turn;
        if(r.ts<0 || ev.ts<r.ts)r.ts=ev.ts;
        r.last=Math.max(ev.ts,r.last);
        if(r.waiting!=null && ev.ts>=r.waitingAt && !"context".equals(type) && !"reset".equals(type)){
            r.waiting=null;r.waitingAt=-1;
        }
        switch(type) {
            case "start":
                r.ts=ev.ts; r.status="running"; r.window=ev.window;
                e.ended=-1; r.category=null;break;
            case "waiting":
                if(e.ended<0 && ev.ts>=r.last){
                    r.status="running";r.waiting=ev.category;r.waitingAt=ev.ts;
                }
                break;
            case "end":
                e.ended=ev.ts;r.waiting=null;r.waitingAt=-1;
                r.status=ev.status==null?"unknown":ev.status;
                r.category=ev.category;r.duration=ev.duration;
                if(key.equals(state.activeTurn)){
                    state.activeTurn=state.turnAlias=state.looseMessage=null;
                    state.explicitStart=false;
                }
                break;
            case "context": r.used=ev.used; r.window=state.window; break;
            case "reset": r.used=-1; break;
            case "compaction": r.compactions++; break;
            case "usage":
                long cache=ev.cached>=0 && ev.cached<=ev.input?ev.cached:-1;
                if(cache<0)r.cacheUnknown++;
                if(r.calls==0){r.firstAt=ev.ts;r.firstInput=ev.input;r.firstCached=cache;}
                if(r.calls==1){r.secondInput=ev.input;r.secondCached=cache;}
                r.calls++;r.lastAt=ev.ts; r.input+=ev.input;r.cached+=Math.max(0,cache);
                r.output+=ev.output;r.reasoning+=Math.max(0,ev.reasoning);
                break;
            case "message": case "command": case "tool": case "change":
                addItem(e,type,legacy,ev);break;
            default:break;
        }
    }
    private String resolveTurn(Event ev,String type) {
        String key=ev.turn==null||ev.turn.isEmpty()?null:ev.turn;
        boolean start="start".equals(type), message="message".equals(type);
        if("reply".equals(type) && state.activeTurn==null) return null;
        if(!start && key==null && state.activeTurn==null &&
                ("context".equals(type)||"reset".equals(type)||"end".equals(type)))return null;
        // Older writers may omit the turn id on start, then include it on items.
        if(!start && state.activeTurn!=null && state.activeTurn.startsWith("~") && key!=null){
            if(state.turnAlias==null && (state.explicitStart||!message||state.looseMessage==null))
                state.turnAlias=key;
            if(key.equals(state.turnAlias))key=state.activeTurn;
        }
        // Without explicit boundaries, a second user item in the same format begins
        // a new estimated turn. A legacy + structured pair still describes one message.
        boolean nextLoose=key==null && message && !state.explicitStart && ev.type.equals(state.looseMessage);
        if(key==null)key=start||state.activeTurn==null||nextLoose?"~"+(++state.generated):state.activeTurn;
        if(start || state.activeTurn==null || nextLoose || (!state.explicitStart&&message&&!key.equals(state.activeTurn))){
            state.activeTurn=key;state.turnAlias=null;state.looseMessage=null;state.explicitStart=start;
        }
        if(message&&state.looseMessage==null)state.looseMessage=ev.type;
        return key;
    }
    private void addItem(Entry e,String type,boolean legacy,Event ev) throws SQLException {
        View r=e.turn;
        Channel c=e.channels.get(type);
        if(c!=null && !c.legacy && legacy)return;
        // Some writers emit both legacy and structured events, even across file appends.
        if(c==null||c.legacy!=legacy){
            if(c!=null && !"message".equals(type)){
                dropLegacy.setString(1,r.sid); dropLegacy.setString(2,r.key);
                dropLegacy.setString(3,type); dropLegacy.executeUpdate();
            }
            c=new Channel(); c.legacy=legacy;
            e.channels.put(type,c);
            if("message".equals(type)){
                r.messages=r.images=r.illustrated=r.chars=r.textCount=0;
                r.topics.clear();r.resume=false;
            }
        }
        c.count++;
        if("message".equals(type)){
            if(r.messages==0)r.resume=ev.resume;
            r.messages++;r.images+=ev.images; r.chars+=ev.chars;
            if(ev.chars>0)r.textCount++;
            if(ev.images>0)r.illustrated++;
            r.topics.merge(ev.category==null?"other":ev.category,1,Integer::sum);
            return;
        }
        Activity a=new Activity();
        a.kind="command".equals(type) && ev.category!=null && !"other".equals(ev.category)?ev.category:type;
        a.ts=ev.ts;a.status=ev.status==null?"unknown":ev.status;a.files=ev.files;
        action.setString(1,r.sid); action.setString(2,r.key); action.setLong(3,a.ts);
        action.setString(4,type); action.setString(5,a.status);
        byte[] key=null;
        if("command".equals(type)&&ev.commandKey!=null){
            // Only compare operations inside one session. The digest never leaves the local index.
            MessageDigest digest=RolloutSignals.sha256();
            digest.update(r.sid.getBytes(StandardCharsets.UTF_8));
            key=digest.digest(ev.commandKey);
        }
        action.setBytes(6,key);
        action.setInt(7,ev.readCommand?1:0); action.executeUpdate();
        c.events.add(a);
        if(c.events.size()>8)c.events.remove(0);
        c.files+=a.files;
        c.actions.merge(a.kind,1,Integer::sum);
        if("failed".equals(a.status))c.failures++;
        if("change".equals(type)&&!"failed".equals(a.status))c.changed=ev.ts;
        if(("test".equals(a.kind)||"build".equals(a.kind))&&"completed".equals(a.status))c.checked=ev.ts;
    }
    private static void project(Entry e) {
        View t=e.turn;
        t.activity.clear();t.actions.clear();t.actionFailures=0;
        t.lastCheckAt=t.lastChangeAt=-1;
        for(Map.Entry<String,Channel> kv:e.channels.entrySet()){
            Channel c=kv.getValue();
            switch(kv.getKey()){
                case "command": t.commands=c.count;break;
                case "change": t.changes=c.count;t.files=c.files;break;
                case "tool": t.tools=c.count;break;
                default: continue;
            }
            t.activity.addAll(c.events);
            t.actions.putAll(c.actions);
            t.lastCheckAt=Math.max(t.lastCheckAt,c.checked);
            t.lastChangeAt=Math.max(t.lastChangeAt,c.changed);
            t.actionFailures+=c.failures;
        }
        t.activity.sort(Comparator.comparingLong(a->a.ts));
        if(t.activity.size()>8)t.activity.subList(0,t.activity.size()-8).clear();
    }
    void flush() throws SQLException {
        for(Entry e:pending.values()){
            project(e);
            summary(e.turn,1);
            put.setString(1,state.id);put.setString(2,e.turn.key);
            try{put.setString(3,JSON.writeValueAsString(e));}
            catch(IOException ex){throw new SQLException("Cannot save turn");}
            put.setLong(4,e.turn.ts);put.setLong(5,e.ended);
            put.setString(6,e.turn.status);put.setString(7,e.turn.category);
            put.executeUpdate();
        }
        pending.clear();
    }
    static Entry decode(String encoded) throws SQLException {
        try{return JSON.readValue(encoded,Entry.class);}
        catch(IOException ex){throw new SQLException("Cannot read turn");}
    }
    static Map<String,Object> page(Connection db,long after,long until) throws SQLException {
        List<View> data=new ArrayList<>();
        long next=after;
        try(PreparedStatement ps=db.prepareStatement("SELECT seq,body FROM turns WHERE seq>? AND seq<=? ORDER BY seq LIMIT ?")){
            ps.setLong(1,Math.max(0,after));ps.setLong(2,until);ps.setInt(3,PAGE_SIZE);
            try(ResultSet rs=ps.executeQuery()){
                while(rs.next()){
                    next=rs.getLong(1);
                    data.add(decode(rs.getString(2)).turn);
                }
            }
        }
        Map<String,Object> page=new HashMap<>();
        page.put("turns",data);page.put("next",data.size()<PAGE_SIZE?until:next);
        return page;
    }
    @Override public void close() throws SQLException {
        try{read.close();}finally{
            try{put.close();}finally{
                try{seen.close();}finally{try{action.close();}finally{dropLegacy.close();}}
            }
        }
    }
}
