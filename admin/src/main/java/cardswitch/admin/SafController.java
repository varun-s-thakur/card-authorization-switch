package cardswitch.admin;

import cardswitch.admin.Answers.AdvicePage;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The reversal advices that wait for an issuer or for a person. */
@RestController
class SafController {

  private final Journal journal;

  SafController(Journal journal) {
    this.journal = journal;
  }

  @GetMapping("/api/saf")
  AdvicePage list(HttpServletRequest request) {
    Query query = Query.of(request.getParameterMap(), "state", "cursor", "limit");
    OpenAdviceState state =
        query
            .choice("state", OpenAdviceState.class)
            .orElseThrow(() -> new BadRequest("The parameter state is missing."));
    return journal.advices(state, query.cursor(), query.limit());
  }
}
