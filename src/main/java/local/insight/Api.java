package local.insight;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.sql.SQLException;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class Api {
    private final Monitor monitor;
    Api(Monitor monitor){this.monitor=monitor;}
    @GetMapping("/overview") public Map<String,Object> overview(){return monitor.overview();}
    @GetMapping("/status") public Map<String,Object> status(){return monitor.status();}
    @GetMapping("/session/{id}/changes") public java.util.Set<String> changes(
            @PathVariable String id,@RequestParam String turn){
        return monitor.changedFiles(id,turn);
    }
    @GetMapping("/turns") public Map<String,Object> turns(
            @RequestParam(defaultValue="0") long after,
            @RequestParam(defaultValue="9223372036854775807") long until) throws SQLException {
        return monitor.turns(after,until);
    }
    @GetMapping(value="/events",produces="text/event-stream") public SseEmitter events(){return monitor.subscribe();}
    @GetMapping("/session/{id}") public Map<String,Object> session(@PathVariable String id) throws SQLException {
        return monitor.store.history(id);
    }
}
