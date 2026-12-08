package xyz.oxalic.weblink.audio;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class PacketFilter implements Filter {
    private static final String PREFIX = "/v4/weblink/packets/";

    private final PrepareController controller;

    public PacketFilter(PrepareController controller) {
        this.controller = controller;
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
        throws IOException, ServletException {
        if (!(req instanceof HttpServletRequest request) || !(res instanceof HttpServletResponse response)) {
            chain.doFilter(req, res);
            return;
        }

        String path = request.getRequestURI();
        String method = request.getMethod();
        if (path != null && path.startsWith(PREFIX) && ("GET".equals(method) || "HEAD".equals(method))) {
            String rest = path.substring(PREFIX.length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                String jobId = rest.substring(0, slash);
                String kind = rest.substring(slash + 1);
                if ("first".equals(kind)) {
                    try {
                        controller.getFirst(jobId, request, response);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        response.sendError(503, "Interrupted");
                    }
                    return;
                }
                if ("second".equals(kind)) {
                    try {
                        controller.getSecond(jobId, request, response);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        response.sendError(503, "Interrupted");
                    }
                    return;
                }
                if (kind.startsWith("segments/")) {
                    try {
                        int segIndex = Integer.parseInt(kind.substring("segments/".length()));
                        controller.getSegment(jobId, segIndex, request, response);
                    } catch (NumberFormatException e) {
                        response.sendError(400, "Invalid segment index");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        response.sendError(503, "Interrupted");
                    }
                    return;
                }
            }
        }

        chain.doFilter(req, res);
    }
}
