package cardswitch.admin;

import static java.lang.System.Logger.Level.ERROR;

import java.sql.SQLException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;

/**
 * Turns every exception into a {@link Problem}. An exception's message is never logged or sent, as
 * it can hold what the request held.
 */
@RestControllerAdvice
class Errors {

  private static final System.Logger LOG = System.getLogger(Errors.class.getName());

  @ExceptionHandler(BadRequest.class)
  ResponseEntity<Problem> badRequest(BadRequest e) {
    return answer(400, "Bad Request", e.getMessage());
  }

  /** The server could not read the parameters, for example a broken {@code %} escape. */
  @ExceptionHandler(IllegalStateException.class)
  ResponseEntity<Problem> unreadable(IllegalStateException e) {
    if (e.getClass().getSimpleName().equals("InvalidParameterException")) {
      return answer(400, "Bad Request", "The query can't be read.");
    }
    return failed(e);
  }

  @ExceptionHandler(NoHandlerFoundException.class)
  ResponseEntity<Problem> noSuchPath(NoHandlerFoundException e) {
    return answer(404, "Not Found", "There is nothing at this address.");
  }

  @ExceptionHandler(NotFound.class)
  ResponseEntity<Problem> notFound(NotFound e) {
    return answer(404, "Not Found", "No transaction has this id.");
  }

  @ExceptionHandler(TooManyStreams.class)
  ResponseEntity<Problem> tooManyStreams(TooManyStreams e) {
    return answer(503, "Service Unavailable", "All streams are taken. Try again later.");
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  ResponseEntity<Problem> notGet(HttpRequestMethodNotSupportedException e) {
    return ResponseEntity.status(405)
        .header("Allow", "GET")
        .header("Content-Type", Problem.MEDIA_TYPE)
        .body(Problem.of(405, "Method Not Allowed", "This API only reads."));
  }

  /** The database can't be read, or a statement took too long. */
  @ExceptionHandler({DataAccessException.class, TransactionException.class})
  ResponseEntity<Problem> unavailable(RuntimeException e) {
    Throwable cause = e;
    while (cause.getCause() != null && !(cause instanceof SQLException)) {
      cause = cause.getCause();
    }
    String state = cause instanceof SQLException sql ? String.valueOf(sql.getSQLState()) : "none";
    LOG.log(
        ERROR,
        "event=database_failure error=" + e.getClass().getSimpleName() + " sqlstate=" + state);
    return answer(
        503,
        "Service Unavailable",
        "The database can't be read now. Try again, or narrow the search.");
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Problem> failed(Exception e) {
    LOG.log(ERROR, "event=bug error=" + e.getClass().getName());
    return answer(500, "Internal Server Error", "The request failed.");
  }

  private static ResponseEntity<Problem> answer(int status, String title, String detail) {
    return ResponseEntity.status(status)
        .header("Content-Type", Problem.MEDIA_TYPE)
        .body(Problem.of(status, title, detail));
  }
}
