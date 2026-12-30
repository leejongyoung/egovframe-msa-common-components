package egovframework.com.config;

import com.sun.net.httpserver.HttpServer;
import org.apache.hc.core5.http2.impl.nio.ProtocolNegotiationException;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5Options;
import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
        ReflectionTestUtils.setField(config, "textIndex", "articles");
        ReflectionTestUtils.setField(config, "vectorIndex", "embeddings");
        ReflectionTestUtils.setField(config, "responseTimeoutMs", 1000);
        ReflectionTestUtils.setField(config, "searchDeadlineMs", 5000);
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

    private HttpServer searchServer(String index, AtomicBoolean available, long count) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                if (!available.get() || !exchange.getRequestURI().getPath().equals("/" + index + "/_search")) {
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
        HttpServer first = searchServer("articles", available, 7);
        HttpServer second = searchServer("articles", new AtomicBoolean(true), 3);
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
    void aFailedSearchDoesNotExcludeTheOnlyServingNodeForAnotherIndex() throws Exception {
        HttpServer vector = searchServer("embeddings", new AtomicBoolean(true), 3);
        HttpServer text = searchServer("articles", new AtomicBoolean(true), 7);
        try {
            var config = config(vector.getAddress().getPort());
            ReflectionTestUtils.setField(config, "additionalHosts", "127.0.0.1:" + text.getAddress().getPort());
            OpenSearchClient client = config.openSearchClient();
            try (var transport = client._transport()) {
                for (int i = 0; i < 3; i++) {
                    assertThat(client.search(r -> r.index("articles").size(0), Void.class).hits().total().value())
                            .isEqualTo(7);
                    assertThat(client.search(r -> r.index("embeddings").size(0), Void.class).hits().total().value())
                            .isEqualTo(3);
                }
            }
        } finally {
            vector.stop(0);
            text.stop(0);
        }
    }

    @Test
    void switchesToAnotherNodeWhenAnEstablishedConnectionGoesSilent() throws Exception {
        var release = new CountDownLatch(1);
        var received = new AtomicBoolean();
        var silent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        silent.createContext("/articles/_search", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                received.set(true);
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        silent.start();
        HttpServer healthy = searchServer("articles", new AtomicBoolean(true), 7);
        try {
            EgovSearchClient config = config(silent.getAddress().getPort());
            ReflectionTestUtils.setField(config, "additionalHosts", "127.0.0.1:" + healthy.getAddress().getPort());
            OpenSearchClient client = config.openSearchClient();
            try (var transport = client._transport()) {
                var result = client.search(r -> r.index("articles").size(0), Void.class);
                assertThat(received).isTrue();
                assertThat(result.hits().total().value()).isEqualTo(7);
            }
        } finally {
            release.countDown();
            silent.stop(0);
            healthy.stop(0);
        }
    }

    private OpenSearchTransport transport() {
        var transport = mock(OpenSearchTransport.class);
        when(transport.options()).thenReturn(ApacheHttpClient5Options.DEFAULT);
        return transport;
    }

    @Test
    void boundsTheWaitEvenWhenTheTransportNeverCompletes() throws IOException {
        var transport = transport();
        var pending = new CompletableFuture<>().orTimeout(3, TimeUnit.SECONDS);
        when(transport.performRequestAsync(any(), any(), any())).thenReturn(pending);
        var client = new BoundedSearchClient(() -> transport, 3, 3000, 100);
        assertThatThrownBy(() -> client.search(r -> r.index("articles"), Void.class))
                .isInstanceOf(SocketTimeoutException.class);
        assertThat(pending.isCancelled()).isTrue();
    }

    @Test
    void rejectsUnboundedSearchTimeouts() {
        for (String field : new String[] {"responseTimeoutMs", "searchDeadlineMs"}) {
            var config = config(9200);
            ReflectionTestUtils.setField(config, field, 0);
            assertThatIllegalArgumentException().isThrownBy(config::openSearchClient);
        }
    }

    @Test
    void limitsNegotiationRecoveryToOneNewNodeSelection() throws IOException {
        var transport = transport();
        var request = SearchRequest.of(r -> r.index("articles"));
        var second = new ProtocolNegotiationException("second connection closed");
        when(transport.performRequestAsync(same(request), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new ProtocolNegotiationException("Unexpected input")))
                .thenReturn(CompletableFuture.failedFuture(second)).thenThrow(new AssertionError("unexpected third attempt"));

        assertThatThrownBy(() -> new BoundedSearchClient(() -> transport, 3, 1000, 5000).search(request, Void.class))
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
        var transport = transport();
        when(transport.performRequestAsync(same(request), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(failure)).thenThrow(new AssertionError("unexpected replay"));
        assertThatThrownBy(() -> new BoundedSearchClient(() -> transport, hosts, 1000, 5000).search(request, Void.class))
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
