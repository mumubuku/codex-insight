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
    @GetMapping(value="/events",produces="text/event-stream") public SseEmitter events(){return monitor.subscribe();}
    @GetMapping("/session/{id}") public Map<String,Object> session(@PathVariable String id) throws SQLException {
        return monitor.store.history(id);
    }
}
