package local.insight;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.server.ConfigurableServletWebServerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.context.annotation.Bean;
import javax.servlet.*;
import javax.servlet.http.*;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;

@SpringBootApplication
@EnableScheduling
public class InsightApplication {
    static final String CLIENT_TOKEN=java.util.UUID.randomUUID().toString();
    public static void main(String[] args) {
        SpringApplication app=new SpringApplication(InsightApplication.class);
        // Spring sets java.awt.headless before its environment is ready.
        app.setHeadless(!TrayService.requested(args));
        app.run(args);
    }

    // Applied after Boot's server properties, including SERVER_ADDRESS or a command-line override.
    @Bean
    public WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> loopbackOnly()
            throws UnknownHostException {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        return factory -> factory.setAddress(loopback);
    }

    static boolean allowRequest(String remote, String host, String uri, String site) {
        if (!"127.0.0.1".equals(remote)) return false;
        if (!"127.0.0.1".equals(host) && !"localhost".equalsIgnoreCase(host)) return false;
        return !uri.startsWith("/api/") || site == null || "same-origin".equals(site) || "none".equals(site);
    }

    @Bean
    public OncePerRequestFilter localRequests() {
        return new OncePerRequestFilter() {
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                if (!allowRequest(req.getRemoteAddr(), req.getServerName(), req.getRequestURI(),
                        req.getHeader("Sec-Fetch-Site"))) {
                    res.sendError(403);
                    return;
                }
                String origin=req.getHeader("Origin");
                if(!"GET".equals(req.getMethod()) && !"HEAD".equals(req.getMethod()) &&
                        (!"POST".equals(req.getMethod()) || !CLIENT_TOKEN.equals(req.getHeader("X-Insight-Token")) ||
                         origin!=null && !origin.equalsIgnoreCase("http://"+req.getHeader("Host")))){
                    res.sendError(403);
                    return;
                }
                res.setHeader("Cache-Control","no-store");
                res.setHeader("X-Content-Type-Options","nosniff");
                res.setHeader("Referrer-Policy","no-referrer");
                res.setHeader("Content-Security-Policy", "default-src 'self'; object-src 'none'; base-uri 'none'; "+
                        "style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'");
                chain.doFilter(req, res);
            }
        };
    }
}
