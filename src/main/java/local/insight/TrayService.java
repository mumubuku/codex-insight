package local.insight;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletRequest;
import java.awt.AWTError;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;

@RestController
@RequestMapping("/api/tray")
final class TrayService {
    interface Notifier {
        void install(int port,Runnable toggle,Runnable test,Runnable exit) throws Exception;
        void update(boolean enabled,boolean paused,int pending);
        void show(int added);
        void close();
    }

    private final boolean requested;
    private final Path file;
    private final IntFunction<Map<String,Object>> snapshot;
    private final Supplier<String> instance;
    private final Runnable exit;
    private final Notifier desktop;
    private final AtomicBoolean stopping=new AtomicBoolean();
    private final TraySignals signals=new TraySignals();
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{
        Thread thread=new Thread(r,"insight-tray");
        thread.setDaemon(true);
        return thread;
    });
    private TraySettings settings;
    private boolean available, closed, failed;
    private String desktopError="", settingsError="";
    private int pending;
    private long checked, notified, lastNotice;

    static boolean requested(String[] args) {
        String value=System.getProperty("insight.tray",System.getenv("INSIGHT_TRAY"));
        for (String arg:args) if (arg.startsWith("--insight.tray=")) value=arg.substring("--insight.tray=".length());
        return value!=null && Arrays.asList("true","on","yes","1").contains(value.trim().toLowerCase(Locale.ROOT));
    }

    @Autowired
    TrayService(Api api,ProfileRegistry profiles,@Value("${insight.data}") String data,
                @Value("${insight.tray:false}") boolean requested) {
        this(requested,Paths.get(data).toAbsolutePath().resolve("tray-"+profiles.list().get(0).get("id")+".json"),
                api::desk,()->(String)api.status("").get("instance"),()->System.exit(0),new TrayDesktop());
    }

    TrayService(boolean requested,Path path,IntFunction<Map<String,Object>> snapshot,
                Supplier<String> instance,Runnable exit,Notifier desktop) {
        this.requested=requested;
        this.file=path;
        this.snapshot=snapshot;
        this.instance=instance;
        this.exit=exit;
        this.desktop=desktop;
        try { settings=TraySettings.load(file); }
        catch (IOException|IllegalArgumentException ex) {
            settings=new TraySettings();
            settingsError="无法读取托盘设置。请重新保存提醒规则。";
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void ready(ApplicationReadyEvent event) {
        if (requested && event.getApplicationContext() instanceof ServletWebServerApplicationContext) {
            int port=((ServletWebServerApplicationContext)event.getApplicationContext()).getWebServer().getPort();
            install(port);
        }
    }

    synchronized void install(int port) {
        if (!requested || closed || available) return;
        try {
            desktop.install(port,()->enqueue(this::toggle),()->enqueue(this::test),this::shutdown);
            desktop.update(settings.enabled,settings.paused,0);
            available=true;
            worker.scheduleWithFixedDelay(this::sample,0,8,TimeUnit.SECONDS);
        } catch (Exception|AWTError|LinkageError ex) {
            desktopError="当前系统托盘不可用，可在浏览器中接收提醒。";
        }
    }
    private void enqueue(Runnable task) {
        try { worker.execute(task); }
        catch (RejectedExecutionException ignored) { /* closing */ }
    }

    synchronized void sample() {
        if (closed || !available || !settings.enabled || settings.paused) return;
        try {
            TraySignals.Result result=signals.evaluate(snapshot.apply(settings.options.minutes),settings);
            checked=System.currentTimeMillis();
            pending=result.pending;
            desktop.update(true,false,pending);
            if (result.added>0) {
                desktop.show(result.added);
                notified++;
                lastNotice=checked;
            }
            failed=false;
        } catch (RuntimeException ex) {
            // Suppress replay of stale alerts when the scan recovers.
            signals.reset();
            failed=true;
        }
    }

    private synchronized void toggle() {
        if (closed) return;
        try {
            save(TraySettings.JSON.createObjectNode().put("enabled",true)
                    .put("paused",settings.enabled && !settings.paused));
        } catch (IOException ex) {
            settingsError="无法保存托盘设置，请检查数据目录的写入权限。";
        }
    }
    private synchronized void test() {
        if (closed || !available) throw new ResponseStatusException(HttpStatus.CONFLICT);
        desktop.show(0);
    }

    @GetMapping
    synchronized Map<String,Object> status() {
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("requested",requested);
        out.put("available",available);
        out.put("enabled",settings.enabled);
        out.put("paused",settings.paused);
        out.put("options",settings.options);
        out.put("marks",settings.marks);
        out.put("pending",pending);
        out.put("checked",checked);
        out.put("notified",notified);
        out.put("lastNotice",lastNotice);
        out.put("error",!desktopError.isEmpty()?desktopError:failed?"工作台暂时不可用，稍后将自动重试。":settingsError);
        return out;
    }

    @PostMapping
    synchronized Map<String,Object> update(@RequestBody JsonNode patch) {
        if (!patch.isObject() || patch.has("test") && !patch.get("test").isBoolean())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            if (patch.path("test").asBoolean()) test();
            else if (patch.size()>0) save(patch);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        } catch (IOException ex) {
            settingsError="无法保存托盘设置，请检查数据目录的写入权限。";
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
        }
        return status();
    }

    private void save(JsonNode patch) throws IOException {
        TraySettings next=settings.changed(patch);
        if (settingsError.isEmpty() && TraySettings.JSON.valueToTree(settings).equals(TraySettings.JSON.valueToTree(next)))
            return;
        boolean rearm=next.enabled!=settings.enabled || next.paused!=settings.paused ||
                !TraySettings.JSON.valueToTree(settings.options).equals(TraySettings.JSON.valueToTree(next.options));
        next.save(file);
        settings=next;
        settingsError="";
        if (rearm) {
            pending=0;
            failed=false;
            signals.reset();
        }
        if (available) desktop.update(settings.enabled,settings.paused,pending);
        // Prime before acknowledging enablement. Mark changes retain the existing baseline.
        sample();
    }

    // A stale stop script cannot close a new instance on the same port,
    // even when it has already read the new client token.
    @PostMapping("/exit")
    Map<String,Boolean> stop(@RequestBody JsonNode body,HttpServletRequest request) {
        if (request.getHeader("Origin")!=null || request.getHeader("Sec-Fetch-Site")!=null ||
                !InsightApplication.allowRequest(request.getRemoteAddr(),request.getServerName(),request.getRequestURI(),null) ||
                !InsightApplication.CLIENT_TOKEN.equals(request.getHeader("X-Insight-Token")))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String current=instance.get();
        if (current==null || !current.equals(body.path("instance").textValue()))
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        shutdown();
        return Collections.singletonMap("stopping",true);
    }
    private void shutdown() {
        if (!stopping.compareAndSet(false,true)) return;
        // Let the HTTP response finish and keep JVM shutdown hooks off the AWT thread.
        Thread thread=new Thread(()->{
            try { Thread.sleep(250); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            exit.run();
        },"insight-exit");
        thread.start();
    }

    @PreDestroy
    synchronized void close() {
        closed=true;
        worker.shutdownNow();
        if (available) desktop.close();
        available=false;
    }
}
