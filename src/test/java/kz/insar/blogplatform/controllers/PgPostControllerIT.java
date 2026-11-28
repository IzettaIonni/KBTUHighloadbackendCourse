package kz.insar.blogplatform.controllers;

import kz.insar.blogplatform.helpers.PgContainer;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * All HTTP tests of PostControllerRESTAssuredIT once more, on PostgreSQL instead of memory:
 * the storage changed, the behaviour of the API must not.
 */
@ActiveProfiles("pg")
public class PgPostControllerIT extends PostControllerRESTAssuredIT {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PgContainer.register(registry, PgContainer.SHARED);
    }
}
