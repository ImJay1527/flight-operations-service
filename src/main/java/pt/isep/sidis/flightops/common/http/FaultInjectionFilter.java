package pt.isep.sidis.flightops.common.http;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Profile "fault-injection", for demonstrations only: part of the requests to /api/** fail with 500, although the
 * instance is healthy and ready. It plays the faulty new version in the canary demonstration (k8s/canary.sh), which
 * the probes alone would let through.
 */
@Component
@Profile("fault-injection")
public class FaultInjectionFilter extends OncePerRequestFilter {

    private final double errorRate;

    public FaultInjectionFilter(@Value("${flightops.fault-injection.error-rate:0.5}") double errorRate) {
        this.errorRate = errorRate;
        LoggerFactory.getLogger(FaultInjectionFilter.class).warn("FAULT INJECTION: {} of the requests fail", errorRate);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (ThreadLocalRandom.current().nextDouble() < errorRate) {
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Injected fault");
            return;
        }
        chain.doFilter(request, response);
    }
}
