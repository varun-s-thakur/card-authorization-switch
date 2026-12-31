package cardswitch.admin;

import static java.lang.System.Logger.Level.INFO;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Refuses a request for another host than this machine and every {@code HEAD} and {@code OPTIONS},
 * sets the headers that every answer has, and writes one line for each request.
 *
 * <p>There is no login. Without the check of the host a page on the internet could point a name of
 * its own at this address and read the journal through a browser here.
 *
 * <p>The line names the path as it is declared, such as {@code /api/transactions/{id}}, and never
 * what was sent: someone will paste a card number into a field one day.
 *
 * <p>Spring would send a {@code HEAD} to the method of the {@code GET}, and the server drops the
 * body of its answer: on the stream no write would ever reach the caller or fail. An {@code
 * OPTIONS} it would answer itself, with a 200.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestGuard extends OncePerRequestFilter {

  private static final System.Logger LOG = System.getLogger(RequestGuard.class.getName());

  /**
   * The console loads scripts, styles and data from its own address only; the one image that is not
   * from there is the empty icon of {@code index.html}. No other page may frame it.
   */
  private static final String CONTENT_POLICY =
      "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:;"
          + " connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

  /** Any other method finds no handler and is refused there. */
  private static final Set<String> ANSWERED_BY_SPRING = Set.of("HEAD", "OPTIONS");

  private static final Pattern HOST = Pattern.compile("(localhost|127\\.0\\.0\\.1)(:[0-9]{1,5})?");

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    long start = System.nanoTime();
    try {
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("X-Content-Type-Options", "nosniff");
      response.setHeader("Content-Security-Policy", CONTENT_POLICY);
      String host = request.getHeader("Host");
      if (host == null || !HOST.matcher(host).matches()) {
        refuse(
            response,
            Problem.of(400, "Bad Request", "The Host header must name localhost or 127.0.0.1."));
      } else if (ANSWERED_BY_SPRING.contains(request.getMethod())) {
        response.setHeader("Allow", "GET");
        refuse(response, Problem.of(405, "Method Not Allowed", "This API only reads."));
      } else {
        chain.doFilter(request, response);
      }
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

  private static void refuse(HttpServletResponse response, Problem problem) throws IOException {
    response.setStatus(problem.status());
    response.setContentType(Problem.MEDIA_TYPE);
    response.getWriter().write(problem.json());
  }

  private static String pattern(HttpServletRequest request) {
    Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    return pattern == null ? "other" : pattern.toString();
  }
}
