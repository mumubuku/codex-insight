package local.insight;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import javax.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.*;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

/** A tab selects an id, never a global mutable "active" database. */
@Component
final class ProfileRegistry {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final Path data, homes, config;
    private final int interval;
    private final Map<String,Entry> entries=new LinkedHashMap<>();
    private final ScheduledThreadPoolExecutor workers=new ScheduledThreadPoolExecutor(2,ProfileRegistry::newWorker);
    private static Thread newWorker(Runnable task){
        Thread t=new Thread(task,"insight-profile");t.setDaemon(true);return t;
    }
    private final String primary;
    private boolean locked;
    static final class Entry {
        public String home,name;
        public boolean managed;
        transient Monitor monitor;
        transient ScheduledFuture<?> job;
        public Entry(){}
        Entry(Path home,String name,boolean managed) {
            this.home=home.toString();this.name=name;this.managed=managed;
        }
        String id(){return InsightStore.directoryKey(home);}
    }
    static final class Problem extends RuntimeException {
        Problem(String message){super(message);}
    }
    ProfileRegistry(Monitor original,@Value("${insight.home}") String root,@Value("${insight.data}") String index,
                    @Value("${insight.homes}") String managed,@Value("${insight.interval}") int interval) {
        this.interval=interval;
        workers.setRemoveOnCancelPolicy(true);
        data=Paths.get(index).toAbsolutePath().normalize();
        homes=Paths.get(managed).toAbsolutePath().normalize();
        Path main=Paths.get(root).toAbsolutePath().normalize();
        try{main=main.toRealPath();}catch(IOException ignored){}
        Entry first=new Entry(main,"默认环境",false);
        first.monitor=original;
        primary=first.id();entries.put(primary,first);
        config=data.resolve("profiles-"+primary+".json");
        if(Files.notExists(config))return;
        try {
            if(!Files.isRegularFile(config,LinkOption.NOFOLLOW_LINKS)||Files.size(config)>256*1024)throw new IOException();
            Entry[] list=JSON.readValue(config.toFile(),Entry[].class);
            if(list.length>12)throw new IOException();
            for(Entry e:list){
                if(e.name==null||e.home==null||!Paths.get(e.home).isAbsolute()||e.home.startsWith("\\\\")||e.home.startsWith("//"))throw new IOException();
                if(primary.equals(e.id())){first.name=e.name;continue;}
                if(entries.containsKey(e.id()))throw new IOException();
                entries.put(e.id(),e);
                attach(e);
            }
        } catch(Exception ex){locked=true;} // Never overwrite a partially unreadable registry.
    }
    static Path directory(String raw){
        if(raw==null||raw.trim().isEmpty()||raw.length()>4096||raw.matches("(?s).*\\p{Cntrl}.*"))
            throw new Problem("请输入有效的本机绝对目录。");
        String clean=raw.trim();
        if(clean.startsWith("\\\\")||clean.startsWith("//"))throw new Problem("仅支持本机目录。");
        try {
            Path p=Paths.get(clean);
            if(!p.isAbsolute()||!Files.isDirectory(p)||!Files.isReadable(p))throw new IOException();
            return p.toRealPath();
        } catch(InvalidPathException|IOException e){throw new Problem("请输入可读的本地绝对目录。");}
    }
    private void attach(Entry e) {
        try{
            Monitor m=new Monitor(e.home,data.toString(),interval);
            e.monitor=m;
            e.job=workers.scheduleWithFixedDelay(m::scan,0,Math.max(300,interval),TimeUnit.MILLISECONDS);
        }catch(Exception ex){e.monitor=null;}
    }
    private void detach(Entry e) {
        if(e.job!=null)e.job.cancel(false);
        if(e.monitor!=null)try{e.monitor.close();}catch(SQLException ignored){}
        e.job=null;e.monitor=null;
    }
    private void persist(Collection<Entry> rows) {
        if(locked)throw new Problem("环境清单无法读取，已暂停修改以保护原文件。");
        try {
            Files.createDirectories(data);
            Path stage=Files.createTempFile(data,".profiles-", ".tmp");
            try{
                JSON.writerWithDefaultPrettyPrinter().writeValue(stage.toFile(),rows);
                try{Files.move(stage,config,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
                catch(AtomicMoveNotSupportedException ex){Files.move(stage,config,StandardCopyOption.REPLACE_EXISTING);}
            }finally{Files.deleteIfExists(stage);}
        }catch(IOException ex){throw new Problem("无法保存环境清单，请检查索引目录的写入权限。");}
    }
    private String name(String text,Entry self) {
        String n=text==null?"":text.trim();
        if(n.isEmpty()||n.length()>36||n.matches("(?s).*\\p{Cntrl}.*"))throw new Problem("请为环境填写 1 至 36 个字符的别名。");
        for(Entry e:entries.values())if(e!=self&&n.equalsIgnoreCase(e.name))throw new Problem("环境名称已经存在。");
        return n;
    }
    synchronized String add(String alias,String path,boolean create) {
        if(locked)throw new Problem("环境清单暂时不可写。");
        if(entries.size()>=12)throw new Problem("已达到同时监控的环境上限。");
        String n=name(alias,null);
        Path p;
        if(create){
            try{
                Files.createDirectories(homes);
                p=Files.createDirectory(homes.resolve("home-"+UUID.randomUUID())).toRealPath();
                Files.createDirectory(p.resolve("sessions"));
            }catch(IOException e){throw new Problem("无法创建独立环境，请检查 INSIGHT_HOMES 的写入权限。");}
        }else{
            p=directory(path);
            if(!Files.isDirectory(p.resolve("sessions"),LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(p.resolve("archived_sessions"),LinkOption.NOFOLLOW_LINKS))
                throw new Problem("请选择包含 sessions 或 archived_sessions 的 Codex 根目录。");
        }
        Entry e=new Entry(p,n,create);
        if(entries.containsKey(e.id()))throw new Problem("已连接该目录，可在列表中直接切换。");
        attach(e);
        if(e.monitor==null)throw new Problem("无法打开统计索引，请检查权限或是否已有实例占用。");
        List<Entry> rows=new ArrayList<>(entries.values());rows.add(e);
        try {persist(rows);}catch(RuntimeException ex){detach(e);throw ex;}
        entries.put(e.id(),e);
        return e.id();
    }
    synchronized void rename(String id,String alias){
        Entry e=find(id);String old=e.name;e.name=name(alias,e);
        try{persist(entries.values());}catch(RuntimeException ex){e.name=old;throw ex;}
    }
    void remove(String id){
        Entry e;
        synchronized(this){
            e=find(id);
            if(primary.equals(id))throw new Problem("默认环境由 CODEX_HOME 决定，不能移除。");
            List<Entry> rows=new ArrayList<>(entries.values());rows.remove(e);persist(rows);
            entries.remove(id);
        }
        detach(e);
    }
    private Entry find(String id){
        Entry e=entries.get(id);
        if(e==null)throw new Problem("环境已移除，请刷新。");
        return e;
    }
    synchronized Path home(String id){return directory(find(id).home);}
    synchronized Monitor monitor(String id){
        Entry e=entries.get(id==null||id.isEmpty()?primary:id);
        if(e==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if(e.monitor==null)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return e.monitor;
    }
    synchronized Map<String,Monitor> monitors(){
        Map<String,Monitor> copy=new LinkedHashMap<>();
        entries.forEach((k,e)->{if(e.monitor!=null)copy.put(k,e.monitor);});
        return copy;
    }
    synchronized List<Map<String,Object>> list(){
        List<Map<String,Object>> rows=new ArrayList<>();
        for(Entry e:entries.values()){
            Map<String,Object> m=new LinkedHashMap<>();
            m.put("id",e.id());m.put("name",e.name);m.put("home",e.home);
            m.put("primary",e.id().equals(primary));m.put("managed",e.managed);
            Map<String,Object> v=e.monitor==null?Collections.emptyMap():e.monitor.overview();
            if(e.monitor!=null)m.putAll(e.monitor.status());
            else{m.put("healthy",false);m.put("ready",false);m.put("unavailable",true);}
            long total=0,calls=0,today=0,active=0,indexed=0;
            for(Object item:(List<?>)v.getOrDefault("sessions",Collections.emptyList())){
                Map<?,?> row=(Map<?,?>)item;
                if(!Boolean.TRUE.equals(row.get("indexed")))continue;
                indexed++;
                total+=((Number)row.get("total")).longValue();
                calls+=((Number)row.get("calls")).longValue();
                today+=((Number)row.get("today")).longValue();
                if(((Number)row.get("updated")).longValue()>System.currentTimeMillis()-300000)active++;
            }
            m.put("total",total);m.put("today",today);m.put("calls",calls);m.put("sessions",indexed);
            m.put("active",active);m.put("catalog",v.get("catalog"));
            m.put("errors",v.get("errors"));m.put("unreadable",v.get("unreadable"));rows.add(m);
        }
        return rows;
    }
    boolean isLocked(){return locked;}
    @PreDestroy synchronized void close(){
        workers.shutdown();
        entries.forEach((id,e)->{if(!id.equals(primary))detach(e);});
    }
}
