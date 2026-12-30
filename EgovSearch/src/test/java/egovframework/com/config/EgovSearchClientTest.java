package egovframework.com.config;

import com.sun.net.httpserver.HttpServer;
import org.apache.hc.core5.http2.impl.nio.ProtocolNegotiationException;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.transport.OpenSearchTransport;
import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    private HttpServer searchServer(AtomicBoolean available, long count) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/articles/_search", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                if (!available.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                byte[] body = """
                        {"took":1,"timed_out":false,"_shards":{"total":1,"successful":1,"failed":0},
                         "hits":{"total":{"value":%d,"relation":"eq"},"hits":[]}}
                        """.formatted(count).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        return server;
    }

    @Test
    void searchesRecoveredNodeWhenLastEligibleNodeStops() throws Exception {
        var available = new AtomicBoolean(false);
        HttpServer first = searchServer(available, 7);
        HttpServer second = searchServer(new AtomicBoolean(true), 3);
        try {
            EgovSearchClient config = config(first.getAddress().getPort());
            ReflectionTestUtils.setField(config, "additionalHosts", "127.0.0.1:" + second.getAddress().getPort());
            OpenSearchClient client = config.openSearchClient();
            try (var transport = client._transport()) {
                SearchRequest request = SearchRequest.of(r -> r.index("articles").size(0));
                assertThat(client.search(request, Void.class).hits().total().value()).isEqualTo(3);
                available.set(true);
                second.stop(0);
                assertThat(client.search(request, Void.class).hits().total().value()).isEqualTo(7);
            }
        } finally {
            first.stop(0);
            second.stop(0);
        }
    }

    @Test
    void limitsNegotiationRecoveryToOneNewNodeSelection() throws IOException {
        var transport = mock(OpenSearchTransport.class);
        var request = SearchRequest.of(r -> r.index("articles"));
        var second = new ProtocolNegotiationException("second connection closed");
        when(transport.performRequest(same(request), any(), isNull()))
                .thenThrow(new ProtocolNegotiationException("Unexpected input"))
                .thenThrow(second).thenThrow(new AssertionError("unexpected third attempt"));

        assertThatThrownBy(() -> EgovSearchClient.clientFor(transport, 3).search(request, Void.class))
                .isSameAs(second);
    }

    @Test
    void doesNotReplayTrustFailuresTimeoutsScrollsOrSingleNodeSearches() throws IOException {
        var request = SearchRequest.of(r -> r.index("articles"));
        assertNoReplay(2, request, new SSLHandshakeException("untrusted certificate"));
        assertNoReplay(2, request, new SocketTimeoutException("handshake timed out"));
        assertNoReplay(1, request, new ProtocolNegotiationException("Unexpected input"));
        assertNoReplay(2, SearchRequest.of(r -> r.index("articles").scroll(s -> s.time("1m"))),
                new ProtocolNegotiationException("Unexpected input"));
    }

    private void assertNoReplay(int hosts, SearchRequest request, IOException failure) throws IOException {
        var transport = mock(OpenSearchTransport.class);
        when(transport.performRequest(same(request), any(), isNull()))
                .thenThrow(failure).thenThrow(new AssertionError("unexpected replay"));
        assertThatThrownBy(() -> EgovSearchClient.clientFor(transport, hosts).search(request, Void.class))
                .isSameAs(failure);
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
