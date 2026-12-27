package local.insight;

import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.*;

/** Browser-independent evaluation of the same desk snapshot and signal codes as desk.js. */
final class TraySignals {
    private Map<String,Set<String>> previous=Collections.emptyMap();
    private static final long MINUTE=60000L;

    static final class Result {
        int pending, added;
    }
    void reset() { previous=Collections.emptyMap(); }

    // JSON.stringify([profile,id,row?.key,row?.ts]) followed by JS 32-bit arithmetic.
    static String taskKey(String profile,String id,TurnIndex.View row) {
        String text;
        try {
            text=TraySettings.JSON.writeValueAsString(new Object[]{profile,id,
                    row==null?null:row.key,row==null?null:row.ts});
        } catch(JsonProcessingException e) { throw new IllegalStateException(e); }
        int a=0x811c9dc5, b=5381;
        for (int i=0;i<text.length();i++) {
            int c=text.charAt(i);
            a=(a^c)*16777619;
            b=(b*33)^c;
        }
        return Integer.toUnsignedString(a,36)+"-"+Integer.toUnsignedString(b,36);
    }

    private static long number(Map<?,?> map,String key) {
        Object n=map==null?null:map.get(key);
        return n instanceof Number?((Number)n).longValue():0;
    }
    private static boolean meets(long value,long threshold) {
        return threshold>0 && value>=threshold;
    }
    static Set<String> signals(TurnIndex.View t, boolean priorFailed, Map<?,?> p,
                               TraySettings.Options cfg, long now) {
        Set<String> codes=new LinkedHashSet<>();
        if (t!=null) {
            boolean running="running".equals(t.status), failed="failed".equals(t.status);
            boolean waiting=running && ("approval".equals(t.waiting)||"input".equals(t.waiting));
            if (waiting) codes.add(t.waiting);
            if (failed || "interrupted".equals(t.status)) {
                codes.add(t.status);
                if (t.lastChangeAt>0 && t.lastCheckAt<=t.lastChangeAt) codes.add("check");
            }
            if (running && !waiting && t.last>0 && meets(now-Math.max(t.last,t.ts),cfg.quiet*MINUTE))
                codes.add("quiet");
            if ((running||failed) && !waiting && p!=null) {
                boolean failedNow=failed || t.actionFailures>0;
                if (failedNow && meets(number(p,"failureStreak"),cfg.failures)) codes.add("streak");
                else if (failedNow && meets(number(p,"repeatFailure"),cfg.failures)) codes.add("retry");
                else if (failed && priorFailed && meets(number(p,"sameError"),cfg.failures)) codes.add("same");
                boolean repeated=meets(number(p,"repeatCommand"),cfg.repeats)
                        || meets(number(p,"repeatRead"),cfg.repeats);
                if (running && repeated && number(p,"changes")==0 && t.lastChangeAt<=now-cfg.minutes*MINUTE &&
                        ((number(p,"failures")>0 && t.actionFailures>0) ||
                         (number(p,"compactions")>0 && t.compactions>0))) codes.add("loop");
            }
        }
        if (number(p,"calls")>0) {
            if (number(p,"cacheUnknown")==0 && p.get("fresh") instanceof Number) {
                long fresh=number(p,"fresh");
                if (meets(fresh,cfg.fresh)) codes.add("fresh");
                Object ref=p.get("baselineFresh");
                if (cfg.multiple>0 && number(p,"baselineCount")>=3 && ref instanceof Number) {
                    double median=((Number)ref).doubleValue();
                    if (median>0 && fresh>=cfg.minimum && fresh>=cfg.multiple*median) codes.add("baseline");
                }
            }
            if (meets(number(p,"output"),cfg.output)) codes.add("output");
            if (meets(number(p,"total"),cfg.total)) codes.add("total");
        }
        return codes;
    }

    Result evaluate(Map<String,Object> snapshot, TraySettings settings) {
        Result result=new Result();
        Map<String,Set<String>> next=new HashMap<>();
        long now=number(snapshot,"now");
        TraySettings.Options cfg=settings.options;
        for (Object item:(List<?>)snapshot.get("profiles")) {
            Map<?,?> env=(Map<?,?>)item, status=(Map<?,?>)env.get("status");
            if (Boolean.TRUE.equals(env.get("error")) || !Boolean.TRUE.equals(status.get("ready")) ||
                    !Boolean.TRUE.equals(status.get("healthy"))) continue;
            String profile=(String)env.get("id"), instance=profile+"/"+status.get("instance");
            Set<String> cur=new HashSet<>(), old=previous.get(instance);
            next.put(instance,cur);
            Map<String,Map<?,?>> pulse=new HashMap<>();
            for (Object x:(List<?>)env.get("pulse")) {
                Map<?,?> row=(Map<?,?>)x;
                pulse.put((String)row.get("sid"),row);
            }
            // Api.desk returns the latest turn as a full View and only its predecessor as a map.
            Map<String,TurnIndex.View> latest=new HashMap<>();
            Set<String> priorFailed=new HashSet<>();
            for (Object turn:(List<?>)env.get("turns")) {
                if (turn instanceof TurnIndex.View) {
                    TurnIndex.View t=(TurnIndex.View)turn;
                    latest.put(t.sid,t);
                } else if (turn instanceof Map) {
                    Map<?,?> row=(Map<?,?>)turn;
                    if ("failed".equals(row.get("status"))) priorFailed.add((String)row.get("sid"));
                }
            }
            for (Object x:(List<?>)env.get("sessions")) {
                Map<?,?> s=(Map<?,?>)x;
                if (!cfg.archived && Boolean.TRUE.equals(s.get("archived"))) continue;
                if (!cfg.includeAgents && ("agent".equals(s.get("kind"))||"review".equals(s.get("kind")))) continue;
                String id=(String)s.get("id");
                Map<?,?> p=pulse.get(id);
                TurnIndex.View t=latest.get(id);
                long updated=Math.max(t==null?0:Math.max(t.ts,t.last),number(p,"updated"));
                if (cfg.days>0 && updated<now-cfg.days*86400000L) continue;
                Set<String> codes=signals(t,priorFailed.contains(id),p,cfg,now);
                if (codes.isEmpty()) continue;
                String key=taskKey(profile,id,t);
                TraySettings.Mark mark=settings.marks.get(key);
                String reason=codes.iterator().next();
                boolean review="failed".equals(reason)||"interrupted".equals(reason)||
                        "input".equals(reason)||"approval".equals(reason);
                if (mark!=null && (!review||reason.equals(mark.reason)) && (mark.done||mark.until>now)) continue;
                result.pending++;
                boolean added=false;
                for (String code:codes) {
                    String signal=key+"/"+code;
                    cur.add(signal);
                    if (old!=null && !old.contains(signal)) added=true;
                }
                if (added) result.added++;
            }
        }
        previous=next;
        return result;
    }
}
