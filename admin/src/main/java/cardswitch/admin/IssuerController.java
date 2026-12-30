package cardswitch.admin;

import cardswitch.admin.Answers.IssuerList;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The health of each issuer. */
@RestController
class IssuerController {

  private final Issuers issuers;

  IssuerController(Issuers issuers) {
    this.issuers = issuers;
  }

  @GetMapping("/api/issuers")
  IssuerList list(HttpServletRequest request) {
    Query.of(request.getParameterMap());
    return issuers.read();
  }
}
