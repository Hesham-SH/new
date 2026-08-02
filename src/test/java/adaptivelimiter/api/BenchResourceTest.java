package adaptivelimiter.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BenchResourceTest {

    @Test
    @DisplayName("lists the available scenarios")
    void listsScenarios() {
        given()
                .when().get("/bench/scenarios")
                .then()
                .statusCode(200)
                .body(containsString("steady"))
                .body(containsString("overload"))
                .body(containsString("capacity-loss"));
    }

    @Test
    @DisplayName("reports an unknown scenario as 404, not as a server error")
    void rejectsUnknownScenario() {
        given()
                .when().post("/bench/run/does-not-exist")
                .then()
                .statusCode(404);
    }

    @Test
    @DisplayName("serves the metrics endpoint alongside the benchmark endpoints")
    void servesMetricsEndpoint() {
        given()
                .when().get("/q/metrics")
                .then()
                .statusCode(200);
    }
}
