package local.insight;

import java.nio.ByteBuffer;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Window statistics over the same committed events used for the per-turn summaries.
 * Reads are serialized per store. Only the latest turn and its predecessor are cached,
 * never any query results whose rolling boundary has moved since the last poll.
 */
final class PulseIndex {
    private final Map<String,Head> heads = new HashMap<>();

    private static final class Head {
        long latestSeq, previousSeq;
        TurnIndex.View latest;
        Map<String,Object> previous;
    }

    List<Map<String,Object>> read(Connection db,int minutes,long now) throws SQLException {
        if(minutes!=5 && minutes!=15 && minutes!=30 && minutes!=60) minutes=15;
        long span=TimeUnit.MINUTES.toMillis(minutes), from=now-span;
        Map<String,Window> data=new LinkedHashMap<>();
        // Resolve the two greatest start times via a covering index. Late updates of
        // earlier turns must not bring a superseded failure back to the work list.
        String top="SELECT seq FROM turns WHERE sid=c.sid ORDER BY started DESC,seq DESC LIMIT 1";
        String query="SELECT sid,json_extract(checkpoint,'$.updated'),json_extract(checkpoint,'$.running'),("+
                top+"),("+top+" OFFSET 1) FROM cursor c";
        try(PreparedStatement body=db.prepareStatement("SELECT body FROM turns WHERE seq=?");
            Statement s=db.createStatement();ResultSet rows=s.executeQuery(query)){
            while(rows.next()){
                String sid=rows.getString(1);
                long latest=rows.getLong(4), previous=rows.getLong(5);
                Head head=heads.get(sid);
                if(head==null || head.latestSeq!=latest || head.previousSeq!=previous){
                    head=new Head();
                    head.latestSeq=latest;head.previousSeq=previous;
                    head.latest=load(body,latest);
                    TurnIndex.View prev=load(body,previous);
                    if(prev!=null){
                        Map<String,Object> p=head.previous=new LinkedHashMap<>();
                        p.put("sid",prev.sid);p.put("key",prev.key);p.put("ts",prev.ts);
                        p.put("last",prev.last);p.put("status",prev.status);p.put("category",prev.category);
                    }
                    heads.put(sid,head);
                }
                Window w=new Window();
                w.row.put("sid",sid);w.row.put("updated",rows.getLong(2));
                w.row.put("running",rows.getBoolean(3));
                w.row.put("latest",head.latest);w.row.put("previous",head.previous);
                data.put(sid,w);
            }
        }
        heads.keySet().retainAll(data.keySet());
        // Bucket zero is (now-span, now]. Compare against nonempty, complete
        // windows of equal length in the preceding seven days, per session.
        // No comparison is needed for a session with no recent usage. Find the
        // active ids using usage_time and only scan their usage_session ranges.
        String usage="SELECT sid,(?-ts)/? bucket,count(*),sum(inp),sum(max(cache,0)),sum(cache<0),sum(outp) "+
                "FROM usage WHERE ts>? AND ts<=? AND sid IN "+
                "(SELECT sid FROM usage WHERE ts>? AND ts<=?) GROUP BY sid,bucket";
        try(PreparedStatement s=db.prepareStatement(usage)){
            s.setLong(1,now);s.setLong(2,span);
            s.setLong(3,from-TimeUnit.DAYS.toMillis(7));s.setLong(4,now);
            s.setLong(5,from);s.setLong(6,now);
            try(ResultSet r=s.executeQuery()){
                while(r.next()){
                    Window w=data.get(r.getString(1));
                    if(r.getInt(2)==0){
                        w.calls=r.getInt(3);w.input=r.getLong(4);w.cached=r.getLong(5);
                        w.unknown=r.getInt(6);w.output=r.getLong(7);
                    } else if(r.getInt(6)==0)w.baseline.add(r.getLong(4)-r.getLong(5));
                }
            }
        }
        try(PreparedStatement s=db.prepareStatement(
                "SELECT sid,count(*) FROM pack WHERE ts>? AND ts<=? GROUP BY sid")){
            s.setLong(1,from);s.setLong(2,now);
            try(ResultSet r=s.executeQuery()){
                while(r.next())data.get(r.getString(1)).packs=r.getInt(2);
            }
        }
        try(PreparedStatement s=db.prepareStatement(
                "SELECT sid,category,count(*) FROM turns WHERE status='failed' AND ended>? AND ended<=? GROUP BY sid,category")){
            s.setLong(1,from);s.setLong(2,now);
            try(ResultSet r=s.executeQuery()){
                while(r.next()){
                    Window w=data.get(r.getString(1));
                    w.failedTurns+=r.getInt(3);
                    // A generic unknown error is not evidence of a repeated cause.
                    if(r.getString(2)!=null && !"other".equals(r.getString(2)))
                        w.sameError=Math.max(w.sameError,r.getInt(3));
                }
            }
        }
        try(PreparedStatement s=db.prepareStatement(
                "SELECT sid,kind,outcome,signature,reading FROM actions WHERE ts>? AND ts<=? ORDER BY ts,rowid")){
            s.setLong(1,from);s.setLong(2,now);
            try(ResultSet r=s.executeQuery()){
                while(r.next())data.get(r.getString(1)).observe(
                        r.getString(2),r.getString(3),r.getBytes(4),r.getBoolean(5));
            }
        }
        List<Map<String,Object>> out=new ArrayList<>(data.size());
        for(Window w:data.values())out.add(w.finish());
        return out;
    }

    private static TurnIndex.View load(PreparedStatement body,long seq) throws SQLException {
        if(seq==0)return null;
        body.setLong(1,seq);
        try(ResultSet rs=body.executeQuery()){
            if(!rs.next())throw new SQLException("Missing turn summary");
            return TurnIndex.decode(rs.getString(1)).turn;
        }
    }

    private static final class Window {
        final Map<String,Object> row=new LinkedHashMap<>();
        final Map<ByteBuffer,Integer> commandsSeen=new HashMap<>(), failuresSeen=new HashMap<>();
        final List<Long> baseline=new ArrayList<>();
        long input,cached,output;
        int calls,unknown,packs,commands,changes,actions,tools,failures,failedTurns,sameError;
        int repeatCommand,repeatFailure,repeatRead,failureStreak;
        ByteBuffer previousFailure;

        void observe(String kind,String status,byte[] signature,boolean read){
            actions++;
            boolean failed="failed".equals(status);
            if(failed)failures++;
            if("command".equals(kind)){
                commands++;
                if(signature!=null){
                    ByteBuffer key=ByteBuffer.wrap(signature);
                    int n=commandsSeen.merge(key,1,Integer::sum);
                    repeatCommand=Math.max(n,repeatCommand);
                    if(read)repeatRead=Math.max(n,repeatRead);
                    if(failed){
                        repeatFailure=Math.max(repeatFailure,failuresSeen.merge(key,1,Integer::sum));
                        failureStreak=key.equals(previousFailure)?failureStreak+1:1;
                        previousFailure=key;
                        return;
                    }
                }
            }else if("change".equals(kind)){
                if("completed".equals(status))changes++;
            }else if("tool".equals(kind))tools++;
            previousFailure=null;failureStreak=0;
        }

        Map<String,Object> finish(){
            int n=baseline.size();
            Double median=null;
            if(n>0){
                Collections.sort(baseline);
                median=baseline.get((n-1)/2)/2.0+baseline.get(n/2)/2.0;
            }
            row.put("calls",calls);row.put("input",input);row.put("cached",cached);
            row.put("cacheUnknown",unknown);row.put("output",output);row.put("total",input+output);
            row.put("fresh",calls==0||unknown>0?null:input-cached);
            row.put("baselineFresh",median);row.put("baselineCount",n);
            row.put("compactions",packs);row.put("actions",actions);
            row.put("commands",commands);row.put("changes",changes);row.put("tools",tools);
            row.put("failures",failures);row.put("failedTurns",failedTurns);row.put("sameError",sameError);
            row.put("repeatCommand",repeatCommand);row.put("repeatRead",repeatRead);
            row.put("repeatFailure",repeatFailure);row.put("failureStreak",failureStreak);
            return row;
        }
    }
}
