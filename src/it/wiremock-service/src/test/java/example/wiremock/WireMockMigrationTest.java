package example.wiremock;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WireMockMigrationTest extends AbstractIntegrationTest {
    @Autowired
    @Qualifier("wireMockServer")
    WireMockServer wireMockServer;

    @Value("${wiremock.server.port}")
    int port;

    @Test
    void servesBothDiscoveredAndDefaultMappings() throws Exception {
        assertEquals(port, wireMockServer.port());
        try (var client = HttpClient.newHttpClient()) {
            assertStub(client, "/nested-stub", "from the old classpath pattern");
            assertStub(client, "/default-stub", "from the default body directory");
        }
    }

    private void assertStub(HttpClient client, String path, String expected) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals(expected, response.body().strip());
    }
}
