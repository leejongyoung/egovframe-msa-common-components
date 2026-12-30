package egovframework.com.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class EgovSearchClientTest {
    private HttpServer countServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/articles/_count", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, 0);
            try (var out = new GZIPOutputStream(exchange.getResponseBody())) {
                out.write("""
                        {"count":7,"_shards":{"total":1,"successful":1,"failed":0}}
                        """.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        return server;
    }

    private EgovSearchClient config(int port) {
        EgovSearchClient config = new EgovSearchClient();
        ReflectionTestUtils.setField(config, "protocol", "http");
        ReflectionTestUtils.setField(config, "url", "127.0.0.1");
        ReflectionTestUtils.setField(config, "port", port);
        return config;
    }

    @Test
    void readsDocumentCountFromGzipResponse() throws Exception {
        HttpServer server = countServer();
        try {
            OpenSearchClient client = config(server.getAddress().getPort()).openSearchClient();
            try (var transport = client._transport()) {
                assertThat(client.count(request -> request.index("articles")).count()).isEqualTo(7);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void continuesReadingWhenFirstEndpointStops() throws Exception {
        HttpServer first = countServer();
        HttpServer second = countServer();
        try {
            EgovSearchClient config = config(first.getAddress().getPort());
            ReflectionTestUtils.setField(config, "additionalHosts", "127.0.0.1:" + second.getAddress().getPort());
            OpenSearchClient client = config.openSearchClient();
            try (var transport = client._transport()) {
                assertThat(client.count(request -> request.index("articles")).count()).isEqualTo(7);
                first.stop(0);
                assertThat(client.count(request -> request.index("articles")).count()).isEqualTo(7);
                assertThat(client.count(request -> request.index("articles")).count()).isEqualTo(7);
            }
        } finally {
            first.stop(0);
            second.stop(0);
        }
    }

    @Test
    void rejectsNonEndpointSettingsBeforeConnecting() {
        EgovSearchClient config = config(9200);
        for (String invalid : new String[] { "http://other:9200", "user@other:9200", "other:9200/path",
                "other", "other:0", "other:65536", "other:9200," }) {
            ReflectionTestUtils.setField(config, "additionalHosts", invalid);
            assertThatIllegalArgumentException().isThrownBy(config::openSearchClient);
        }
    }
}
