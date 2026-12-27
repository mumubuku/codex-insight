package local.insight;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;

@Component
class Monitor {
    private static final Logger LOG=LoggerFactory.getLogger(Monitor.class);
    private static final int MAX_CLIENTS=32;
    private static final Pattern NAME=Pattern.compile("([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})\\.jsonl(?:\\.zst)?$");
    private final Path home;
    final InsightStore store;
    final HistoryIndex fullText;
    private final int interval;
    private final String instance=UUID.randomUUID().toString();
    private final ConcurrentMap<SseEmitter,AtomicBoolean> clients=new ConcurrentHashMap<>();
    // Threads are created only when a browser connects, then retire after an idle period.
    private final ThreadPoolExecutor sender=new ThreadPoolExecutor(2,2,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_CLIENTS), r->{
                Thread thread=new Thread(r,"insight-sse");
                thread.setDaemon(true);
                return thread;
            });
    private final Map<String,Integer> missing=new HashMap<>();
    private Map<String,Map<String,Object>> titles=Collections.emptyMap();
    private volatile Map<String,Object> view=Collections.emptyMap();
    private volatile Map<String,Source> sourcesById=Collections.emptyMap();
    private final AtomicBoolean inspecting=new AtomicBoolean();
    private volatile long lastCheck, revision;
    private long lastHour=-1, catalogTime;
    private boolean catalogAvailable=false, dirty=true;
    private int ioErrors=-1, walkFailures;
    private volatile int found, scanned;
    private volatile boolean ready, closed;
    private volatile boolean healthy=true;

    Monitor(@Value("${insight.home}") String root, @Value("${insight.data}") String data,
            @Value("${insight.interval}") int interval) throws Exception {
        this.home=Paths.get(root).toAbsolutePath().normalize();
        this.store=new InsightStore(Paths.get(data),home);
        this.fullText=new HistoryIndex(store.directory);
        this.interval=interval;
        sender.allowCoreThreadTimeOut(true);
    }
    private static class Source {
        final Path path;
        final long modified,size;
        Source(Path p,BasicFileAttributes attr){path=p;modified=attr.lastModifiedTime().toMillis();size=attr.size();}
    }
    private Map<String,Source> discover() throws IOException {
        Map<String,Source> files=new HashMap<>();
        walkFailures=0;
        for(String folder:Arrays.asList("archived_sessions","sessions")){
            Path dir=home.resolve(folder);
            if(Files.notExists(dir))continue;
            Files.walkFileTree(dir,new SimpleFileVisitor<Path>(){
                @Override public FileVisitResult visitFileFailed(Path path,IOException ex) {
                    walkFailures++;
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path path,IOException ex){
                    if(ex!=null)walkFailures++;
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path path,BasicFileAttributes attr) {
                    Matcher match=NAME.matcher(path.getFileName().toString());
                    if(attr.isRegularFile() && match.find()){
                        Source source=new Source(path,attr);
                        files.merge(match.group(1),source,(a,b)->a.modified>b.modified?a:b);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return files;
    }

    // The display title and project label stay in memory. Logs remain useful without the catalog.
    private void readCatalog() {
        Path state=null; int highest=0;
        Pattern db=Pattern.compile("state_(\\d+)\\.sqlite");
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(home,"state_*.sqlite")){
            for(Path p:stream){
                Matcher m=db.matcher(p.getFileName().toString());
                    if(m.matches() && Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS) && Integer.parseInt(m.group(1))>highest){
                    state=p; highest=Integer.parseInt(m.group(1));
                }
            }
            if(state==null)throw new IOException();
            Map<String,Map<String,Object>> next=new HashMap<>();
            try(Connection ro=DriverManager.getConnection("jdbc:sqlite:"+state.toUri().toASCIIString()+"?mode=ro");
                Statement s=ro.createStatement()){
                s.execute("PRAGMA query_only=ON");
                s.execute("PRAGMA busy_timeout=500");
                try(ResultSet rs=s.executeQuery("SELECT id,substr(title,1,160),cwd,model,archived,created_at FROM threads")){
                    Map<String,String> groups=new LinkedHashMap<>();
                    while(rs.next()){
                        Map<String,Object> meta=new HashMap<>();
                        String cwd=rs.getString(3);
                        if(cwd!=null && !cwd.trim().isEmpty()){
                            String clean=cwd.replace('\\','/').replaceAll("/+$","");
                            String label=clean.substring(clean.lastIndexOf('/')+1);
                            String key=groups.computeIfAbsent(clean,InsightStore::directoryKey);
                            meta.put("directory",key);meta.put("project",label);
                        }
                        String title=rs.getString(2);
                        if(title!=null)meta.put("title",title.replaceAll("\\s+"," ").trim());
                        meta.put("model",rs.getString(4));
                        meta.put("archived",rs.getInt(5)!=0);
                        meta.put("created",rs.getLong(6)*1000);
                        next.put(rs.getString(1),meta);
                    }
                }
                if(!catalogAvailable || !next.equals(titles))dirty=true;
                titles=next; catalogAvailable=true;
            }
        } catch(Exception ex) {
            if(catalogAvailable)dirty=true;
            titles=Collections.emptyMap();
            catalogAvailable=false;
        }
    }
    @Scheduled(fixedDelayString="${insight.interval}")
    synchronized void scan(){
        if(closed)return;
        try {
            long now=System.currentTimeMillis();
            Map<String,Source> sources=discover();
            Map<String,Source> previous=sourcesById;
            sourcesById=sources;
            if(!Files.isDirectory(home.resolve("sessions")) && !Files.isDirectory(home.resolve("archived_sessions")) && sources.isEmpty())throw new IOException();
            boolean isNew=sources.size()!=found;
            found=sources.size();
            if(isNew || now-catalogTime>12500) {readCatalog();catalogTime=now;}
            int failures=walkFailures;
            List<Map.Entry<String,Source>> order=new ArrayList<>(sources.entrySet());
            order.sort(Comparator.comparingLong((Map.Entry<String,Source> e)->e.getValue().modified).reversed());
            int count=0;
            for(Map.Entry<String,Source> entry:order){
                String id=entry.getKey();
                Source f=entry.getValue();
                // Moving a log to or from the archive can preserve its name, size and mtime.
                Source prior=previous.get(id);
                if(prior==null || !prior.path.equals(f.path))dirty=true;
                try {
                    dirty|=store.ingest(id,f.path,f.size,f.modified);
                } catch(Exception e) {
                    if(failures++==0)LOG.warn("Cannot index a session; will retry ({})", e.getClass().getSimpleName());
                }
                missing.remove(id);
                count++;
                if(!ready)scanned=count;
            }
            if(walkFailures==0)for(String sid:store.indexed()){
                if(!sources.containsKey(sid) && missing.merge(sid,1,Integer::sum)>=3) {
                    store.remove(sid);missing.remove(sid);dirty=true;
                }
            }
            if(dirty || failures!=ioErrors || lastHour!=now/3600000L){
                Map<String,Object> next=store.snapshot(titles);
                next.put("catalog",catalogAvailable);
                for(Object row:(List<?>)next.get("sessions")){
                    Map<?,?> item=(Map<?,?>)row;
                    Source file=sources.get(item.get("id"));
                    if(file!=null && file.path.startsWith(home.resolve("archived_sessions"))) markArchived(row);
                }
                next.put("unreadable",failures);
                next.put("interval",interval);
                next.put("revision",++revision);
                view=next;
                dirty=false;ioErrors=failures;lastHour=now/3600000L;
            }
            if(!ready)LOG.info("Local index ready: {} files, {} unavailable",count,failures);
            ready=true;healthy=true;scanned=count;lastCheck=System.currentTimeMillis();
            if(fullText.needsUpdate(revision))fullText.refresh(searchFiles(),revision);
        } catch(Exception e){
            if(healthy)LOG.warn("Scan failed, last successful snapshot preserved ({})",e.getClass().getSimpleName());
            healthy=false;
        }
        clients.forEach(this::ping);
    }
    Map<String,Object> status(){
        Map<String,Object> state=new HashMap<>();
        state.put("instance",instance);
        state.put("ready",ready);state.put("healthy",healthy);
        state.put("checked",lastCheck);state.put("found",found);state.put("scanned",scanned);
        state.put("revision",view.getOrDefault("revision",0));
        return state;
    }
    Map<String,Object> overview(){
        Map<String,Object> snapshot=new HashMap<>(view);
        snapshot.put("status",status());
        return snapshot;
    }
    Map<String,Object> turns(long after,long until) throws SQLException {
        Map<String,Object> v=view;
        long hi=((Number)v.getOrDefault("turnSeq",0)).longValue();
        Map<String,Object> page=store.turns(Math.max(0,after),Math.min(hi,Math.max(0,until)));
        page.put("instance",instance);
        page.put("epoch",v.getOrDefault("turnEpoch",0));
        return page;
    }
    @SuppressWarnings("unchecked")
    private static void markArchived(Object row) { ((Map<String,Object>)row).put("archived",true); }
    Map<String,Path> searchFiles(){
        Map<String,Path> paths=new LinkedHashMap<>();
        if(!closed && healthy)sourcesById.forEach((id,file)->paths.put(id,file.path));
        return paths;
    }
    Set<String> changedFiles(String id,String turn) {
        Source source=sourcesById.get(id);
        if(source==null || turn.isEmpty() || !Files.isRegularFile(source.path,LinkOption.NOFOLLOW_LINKS))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if(!inspecting.compareAndSet(false,true))throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        try {
            return new RolloutReader().changedFiles(source.path,id,turn);
        }catch(IOException ex){
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }finally{inspecting.set(false);}
    }
    SseEmitter subscribe(){
        return subscribe(new SseEmitter(300000L));
    }
    SseEmitter subscribe(SseEmitter e){
        AtomicBoolean pending=new AtomicBoolean();
        synchronized(clients){
            if(sender.isShutdown() || clients.size()>=MAX_CLIENTS)
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            clients.put(e,pending);
        }
        e.onCompletion(()->clients.remove(e));
        e.onTimeout(()->{clients.remove(e); e.complete();});
        e.onError(t->clients.remove(e));
        ping(e,pending);return e;
    }
    private void ping(SseEmitter client,AtomicBoolean pending){
        // Coalesce ticks for a slow client and send the newest revision when its worker runs.
        if(!pending.compareAndSet(false,true))return;
        try{
            sender.execute(()->{
                try{
                    if(clients.containsKey(client))
                        client.send(SseEmitter.event().name("scan").reconnectTime(1200).data(status()));
                } catch(Exception e){
                    clients.remove(client);
                } finally {
                    pending.set(false);
                }
            });
        } catch(RejectedExecutionException full){
            pending.set(false); // Browser can poll or wait for the next scan.
        }
    }
    @PreDestroy synchronized void close() throws SQLException {
        if(closed)return;
        closed=true;
        synchronized(clients){
            sender.shutdownNow();
            clients.forEach((e,pending)->{if(!pending.get())e.complete();});
            clients.clear();
        }
        fullText.close();
        store.close();
    }
}
