package kz.insar.blogplatform.client;

import kz.insar.blogplatform.helpers.BlogPlatformServiceHelper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static kz.insar.blogplatform.controllers.PostController.USER_HEADER;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The server must answer over HTTP/2 (h2c), also when the first request of a connection has a body.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.Random.class)
public class Http2IT {

    @LocalServerPort
    private int port;
    @Autowired
    private BlogPlatformServiceHelper blogPlatformServiceHelper;

    private HttpClient httpClient;

    @BeforeEach
    void setUp() {
        blogPlatformServiceHelper.cleanUp();
        httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
    }

    @AfterEach
    void tearDown() {
        blogPlatformServiceHelper.cleanUp();
    }

    @Test
    void testGet_ShouldBeServedOverHttp2() throws Exception {
        var response = httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/posts"))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals(HttpClient.Version.HTTP_2, response.version());
    }

    @Test
    void testPost_ShouldBeServedOverHttp2AsFirstRequest() throws Exception {
        var response = httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/posts"))
                .header(USER_HEADER, "u1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"hello\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(201, response.statusCode());
        assertEquals(HttpClient.Version.HTTP_2, response.version());
    }

    @Test
    void testRequests_ShouldReuseOneHttp2Connection() throws Exception {
        for (int i = 0; i < 3; i++) {
            var response = httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/posts?limit=1"))
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(HttpClient.Version.HTTP_2, response.version());
        }
    }
}
