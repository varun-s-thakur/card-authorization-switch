package cardswitch.admin;

import static java.lang.System.Logger.Level.INFO;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Refuses a request for another host than this machine, and writes one line for each request.
 *
 * <p>There is no login. Without the check of the host a page on the internet could point a name of
 * its own at this address and read the journal through a browser here.
 *
 * <p>The line names the path as it is declared, such as {@code /api/transactions/{id}}, and never
 * what was sent: someone will paste a card number into a field one day.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestGuard extends OncePerRequestFilter {

  private static final System.Logger LOG = System.getLogger(RequestGuard.class.getName());

  private static final Pattern HOST = Pattern.compile("(localhost|127\\.0\\.0\\.1)(:[0-9]{1,5})?");

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    long start = System.nanoTime();
    try {
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("X-Content-Type-Options", "nosniff");
      String host = request.getHeader("Host");
      if (host == null || !HOST.matcher(host).matches()) {
        response.setStatus(400);
        response.setContentType(Problem.MEDIA_TYPE);
        response
            .getWriter()
            .write(
                Problem.of(400, "Bad Request", "The Host header must name localhost or 127.0.0.1.")
                    .json());
        return;
      }
      chain.doFilter(request, response);
    } finally {
      LOG.log(
          INFO,
          "event=request method="
              + (request.getMethod().equals("GET") ? "GET" : "other")
              + " path="
              + pattern(request)
              + " status="
              + response.getStatus()
              + " ms="
              + NANOSECONDS.toMillis(System.nanoTime() - start));
    }
  }

  private static String pattern(HttpServletRequest request) {
    Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    return pattern == null ? "other" : pattern.toString();
  }
}
