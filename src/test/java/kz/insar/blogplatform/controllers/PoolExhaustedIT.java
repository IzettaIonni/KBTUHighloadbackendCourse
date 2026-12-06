package kz.insar.blogplatform.controllers;

import kz.insar.blogplatform.helpers.PgContainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;

import static io.restassured.module.mockmvc.RestAssuredMockMvc.given;
import static io.restassured.module.mockmvc.RestAssuredMockMvc.mockMvc;
import static org.hamcrest.Matchers.equalTo;

/**
 * An exhausted connection pool is an overload, not a bug: the request gets 503 + Retry-After at once (and nothing is
 * logged at ERROR). In the SIS #4 load test it surfaced as a 500 whose stack-trace logging slowed the pod further.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("pg")
class PoolExhaustedIT {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PgContainer.register(registry, PgContainer.SHARED);
        registry.add("blog.db.pool-size", () -> "1");
        registry.add("blog.db.connection-timeout", () -> "300ms");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private DataSource dataSource;

    @Test
    void testRead_ShouldAnswer503WhenNoConnectionIsFree() throws Exception {
        mockMvc(mvc);
        try (var held = dataSource.getConnection(); var statement = held.createStatement()) {
            statement.execute("SELECT 1");          // the only connection of the pool is now taken

            given()
            .when()
                    .get("/posts/1")
            .then()
                    .assertThat()
                    .status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header("Retry-After", "1")
                    .body("code", equalTo("unavailable"));
        }
    }
}
