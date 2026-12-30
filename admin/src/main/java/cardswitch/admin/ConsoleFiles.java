package cardswitch.admin;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Answers with the built console (docs/design.md section 46). Its files are read at the start, so a
 * request never reaches the disk and no address can lead out of the folder.
 *
 * <p>An address that is no file gives {@code index.html}, as the console's own router knows the
 * screens. What is under {@code /api/}, and a missing file under {@code /assets/}, is passed on and
 * ends as a {@code 404}.
 */
final class ConsoleFiles extends OncePerRequestFilter {

  /** The console is a handful of files; more than this is the wrong folder. */
  private static final int MOST_FILES = 100;

  private static final long MOST_BYTES = 10_000_000;

  /** How Vite names a file: a change of the content changes the name. */
  private static final Pattern HASHED = Pattern.compile("/assets/.+-[A-Za-z0-9_-]{8}\\.[a-z0-9]+");

  private static final String INDEX = "/index.html";

  private static final Map<String, String> TYPES =
      Map.of(
          "html", "text/html;charset=utf-8",
          "js", "text/javascript;charset=utf-8",
          "css", "text/css;charset=utf-8",
          "svg", "image/svg+xml",
          "png", "image/png");

  private final Map<String, byte[]> files;

  private ConsoleFiles(Map<String, byte[]> files) {
    this.files = files;
  }

  /** Without a console: every request is passed on. */
  static ConsoleFiles none() {
    return new ConsoleFiles(Map.of());
  }

  /** Reads the folder that {@code npm run build} makes. */
  static ConsoleFiles read(Path folder) {
    Map<String, byte[]> files = new HashMap<>();
    long bytes = 0;
    try (Stream<Path> walk = Files.walk(folder)) {
      List<Path> found =
          walk.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
              .limit(MOST_FILES + 1)
              .toList();
      if (found.size() > MOST_FILES) {
        throw new IllegalStateException("the console folder holds too many files");
      }
      for (Path file : found) {
        bytes += Files.size(file);
        if (bytes > MOST_BYTES) {
          throw new IllegalStateException("the console folder is too large");
        }
        String address = "/" + folder.relativize(file).toString().replace('\\', '/');
        files.put(address, Files.readAllBytes(file));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("the console folder can't be read", e);
    }
    if (!files.containsKey(INDEX)) {
      throw new IllegalStateException("the console folder has no index.html");
    }
    return new ConsoleFiles(Map.copyOf(files));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String address = request.getRequestURI();
    byte[] content = null;
    if (request.getMethod().equals("GET")
        && !address.equals("/api")
        && !address.startsWith("/api/")) {
      content = files.get(address);
      if (content == null && !address.startsWith("/assets/")) {
        address = INDEX;
        content = files.get(INDEX);
      }
    }
    if (content == null) {
      chain.doFilter(request, response);
      return;
    }
    // For the line of the request, which never names what was sent.
    request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "console");
    String type = TYPES.get(address.substring(address.lastIndexOf('.') + 1));
    response.setContentType(type == null ? "application/octet-stream" : type);
    // Every other answer keeps "no-store", so a new index.html is seen at once.
    if (HASHED.matcher(address).matches()) {
      response.setHeader("Cache-Control", "public, max-age=31536000, immutable");
    }
    response.setContentLength(content.length);
    response.getOutputStream().write(content);
  }
}
