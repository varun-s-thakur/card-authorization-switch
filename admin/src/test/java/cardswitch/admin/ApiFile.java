package cardswitch.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * {@code admin/openapi.yaml}, to check answers against. The file allows fields that it doesn't
 * name, so a column that leaked would pass: this adds that no answer has any other field.
 */
final class ApiFile {

  static final JsonMapper JSON = JsonMapper.builder().build();

  private static final Path FILE = Path.of("openapi.yaml");

  // IssuerNow is one half of Issuer, which is closed as a whole instead.
  private static final String COMPOSED = "IssuerNow";

  private final JsonNode file = YAMLMapper.builder().build().readTree(FILE.toFile());
  private final SchemaRegistry registry =
      SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
  private final ObjectNode components;

  ApiFile() {
    components = (ObjectNode) file.get("components").deepCopy();
    ObjectNode schemas = (ObjectNode) components.get("schemas");
    schemas
        .properties()
        .forEach(schema -> {
          if (!schema.getKey().equals(COMPOSED)) {
            close(schema.getValue());
          }
        });
    ((ObjectNode) schemas.get("Issuer")).put("unevaluatedProperties", false);
  }

  private static void close(JsonNode node) {
    if (node instanceof ObjectNode object && object.has("properties") && !object.has("allOf")) {
      object.put("additionalProperties", false);
    }
  }

  /**
   * Asserts that the answer is one that the file declares for this path and status.
   *
   * @param template the path as the file writes it
   */
  void check(String template, int status, String contentType, String body) {
    JsonNode response = file.at("/paths").get(template).at("/get/responses/" + status);
    assertThat(response.isMissingNode()).as("%s declares %s", template, status).isFalse();
    if (response.has("$ref")) {
      response = file.at(response.get("$ref").asString().substring(1));
    }
    String declared = response.get("content").propertyNames().iterator().next();
    assertThat(contentType).as("content type of %s %s", template, status).startsWith(declared);
    String reference = response.get("content").get(declared).at("/schema/$ref").asString();
    assertThat(errors(reference, body)).as("%s %s: %s", template, status, body).isEmpty();
  }

  List<Error> errors(String reference, String body) {
    ObjectNode root = JSON.createObjectNode();
    root.put("$ref", reference);
    root.set("components", components);
    Schema schema = registry.getSchema(root);
    return schema.validate(
        JSON.readTree(body),
        context -> context.executionConfig(config -> config.formatAssertionsEnabled(true)));
  }
}
