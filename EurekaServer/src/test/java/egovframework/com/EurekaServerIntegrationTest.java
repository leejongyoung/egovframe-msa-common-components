package egovframework.com;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.http.MediaType;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@AutoConfigureRestTestClient
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "eureka.client.enabled=true"
})
class EurekaServerIntegrationTest {

    @Test
    void returnsAnEmptyApplicationListBeforeRegistration(@Autowired RestTestClient http) {
        http.get().uri("/eureka/apps").accept(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.applications.application").isArray()
                .jsonPath("$.applications.application").isEmpty();
    }
}
