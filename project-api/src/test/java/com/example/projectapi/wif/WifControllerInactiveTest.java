package com.example.projectapi.wif;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** Without WIF_ISSUER nothing of the validator exists: the app behaves as before. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WifControllerInactiveTest {

    @LocalServerPort
    int port;

    @Autowired
    ApplicationContext context;

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theEndpointDoesNotExist() throws Exception {
        assertThat(System.getenv("WIF_ISSUER")).isNull();

        assertThat(get("/api/wif/whoami").statusCode()).isEqualTo(404);
        assertThat(context.getBeansOfType(WifValidator.class)).isEmpty();
        assertThat(context.getBeansOfType(WifLog.class)).isEmpty();
    }

    @Test
    void theExistingRoutesWork() throws Exception {
        HttpResponse<String> response = get("/api/projects");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Phoenix");
    }
}
