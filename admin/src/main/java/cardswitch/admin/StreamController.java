package cardswitch.admin;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The live figures as server-sent events. */
@RestController
class StreamController {

  private final Streams streams;

  StreamController(Streams streams) {
    this.streams = streams;
  }

  /** Writes on the request's own virtual thread until the caller leaves or the program ends. */
  @GetMapping("/api/stream")
  void stream(HttpServletRequest request, HttpServletResponse response)
      throws HttpRequestMethodNotSupportedException {
    // Spring sends HEAD here too, and the server drops the body of its answer: no write would ever
    // reach the caller or fail, so the place would be taken for good.
    if (!request.getMethod().equals("GET")) {
      throw new HttpRequestMethodNotSupportedException(request.getMethod(), List.of("GET"));
    }
    Query.of(request.getParameterMap());
    try (Streams.Feed feed = streams.open().orElseThrow(TooManyStreams::new)) {
      response.setContentType("text/event-stream");
      // The headers at once, so that the caller knows it is connected.
      response.flushBuffer();
      OutputStream out = response.getOutputStream();
      for (byte[] events = feed.next(); events != null; events = feed.next()) {
        out.write(events);
        out.flush();
      }
    } catch (IOException e) {
      // The caller left, or took nothing for the server's write timeout. The request line says it.
    }
  }
}
