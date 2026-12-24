package com.musicdata.catalog.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the caller's ids on every log line of a request, and gives a request without one its own. The
 * answer carries the id too, so a user can report it.
 */
@Component
public class CorrelationFilter extends OncePerRequestFilter {

  static final String CORRELATION_HEADER = "X-Correlation-Id";
  static final String IMPORT_HEADER = "X-Import-Id";

  /** Anything else could forge log entries. */
  private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String id = valid(request.getHeader(CORRELATION_HEADER));
    if (id == null) {
      id = UUID.randomUUID().toString();
    }
    response.setHeader(CORRELATION_HEADER, id);
    try (var correlation = MDC.putCloseable("correlationId", id);
        var imported = MDC.putCloseable("importId", valid(request.getHeader(IMPORT_HEADER)))) {
      chain.doFilter(request, response);
    }
  }

  private static String valid(String id) {
    return id != null && ID.matcher(id).matches() ? id : null;
  }
}
