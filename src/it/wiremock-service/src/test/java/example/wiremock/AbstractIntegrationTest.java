package example.wiremock;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.contract.wiremock.AutoConfigureWireMock;

@SpringBootTest(classes = AbstractIntegrationTest.TestApplication.class)
@AutoConfigureWireMock(port = 0, stubs = "classpath*:wiremock/**/*.json")
abstract class AbstractIntegrationTest {
    @SpringBootConfiguration
    static class TestApplication {
    }
}
