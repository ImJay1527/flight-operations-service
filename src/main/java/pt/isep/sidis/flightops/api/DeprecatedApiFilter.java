package pt.isep.sidis.flightops.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Version 2 of the flight operations API ({@code /api/scheduled-flights}) still works, but every answer says that it is
 * deprecated and until when it is kept (Assignment 3, WP5; plan in ADR 0017):
 * <ul>
 *   <li>{@code Deprecation: @<Unix time>} (RFC 9745) - deprecated since then;</li>
 *   <li>{@code Sunset: <HTTP date>} (RFC 8594) - may be removed from then on;</li>
 *   <li>{@code Link: ...; rel="successor-version"} - version 3.</li>
 * </ul>
 * Runs before Spring Security, so a 401 or 403 carries them too.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DeprecatedApiFilter extends OncePerRequestFilter {

    static final String V2 = "/api/scheduled-flights";
    static final String SUCCESSOR = "/api/v3/flight-operations";
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ENGLISH);

    private final String deprecation;
    private final String sunset;

    public DeprecatedApiFilter(@Value("${flightops.api.v2.deprecated-on:2026-12-29}") String deprecatedOn,
                               @Value("${flightops.api.v2.sunset-on:2027-06-30}") String sunsetOn) {
        this.deprecation = "@" + LocalDate.parse(deprecatedOn).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
        this.sunset = LocalDate.parse(sunsetOn).atStartOfDay(ZoneOffset.UTC).format(HTTP_DATE);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.equals(V2) && !path.startsWith(V2 + "/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Deprecation", deprecation);
        response.setHeader("Sunset", sunset);
        response.addHeader(HttpHeaders.LINK, "<" + SUCCESSOR + ">; rel=\"successor-version\"");
        chain.doFilter(request, response);
    }
}
