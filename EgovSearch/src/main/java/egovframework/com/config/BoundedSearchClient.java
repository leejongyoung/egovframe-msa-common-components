package egovframework.com.config;

import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.core5.http.ConnectionClosedException;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.apache.hc.core5.http2.impl.nio.ProtocolNegotiationException;
import org.apache.hc.core5.util.Timeout;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5Options;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** 색인별로 검색 노드의 장애 이력을 분리하고 한 검색의 모든 시도에 같은 기한을 적용합니다. */
@Slf4j
final class BoundedSearchClient extends OpenSearchClient implements Closeable {
    private final OpenSearchAsyncClient defaultSearch;
    private final Map<String, OpenSearchAsyncClient> indexSearches;
    private final boolean multipleHosts;
    private final long budgetNanos;

    BoundedSearchClient(Supplier<OpenSearchTransport> transports, int hostCount, int responseTimeoutMs,
                        int deadlineMs, String... indexes) {
        super(transports.get());
        multipleHosts = hostCount > 1;
        budgetNanos = TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        // 요청별 설정은 SDK 기본값을 대체하므로 기존 TCP 연결 제한도 유지합니다.
        Timeout connect = Timeout.ofMilliseconds(ApacheHttpClient5TransportBuilder.DEFAULT_CONNECT_TIMEOUT_MILLIS);
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(connect)
                .setConnectionRequestTimeout(connect)
                .setResponseTimeout(Timeout.ofMilliseconds(Math.min(responseTimeoutMs, deadlineMs)))
                .build();
        var options = ((ApacheHttpClient5Options) _transport().options()).toBuilder().setRequestConfig(config).build();
        defaultSearch = new OpenSearchAsyncClient(_transport(), options);
        indexSearches = new HashMap<>();
        if (multipleHosts) {
            for (String index : indexes) {
                indexSearches.computeIfAbsent(index, key -> new OpenSearchAsyncClient(transports.get(), options));
            }
        }
    }

    @Override
    public void close() throws IOException {
        // 모든 전송 객체가 같은 HTTP 클라이언트를 사용합니다.
        _transport().close();
    }

    @Override
    public <T> SearchResponse<T> search(SearchRequest request, Class<T> type) throws IOException {
        long deadline = System.nanoTime() + budgetNanos;
        var searches = request.index().size() == 1
                ? indexSearches.getOrDefault(request.index().get(0), defaultSearch) : defaultSearch;
        try {
            return searchUntil(searches, request, type, deadline);
        } catch (ProtocolNegotiationException | ConnectException | ConnectionClosedException | NoHttpResponseException e) {
            if (!multipleHosts || request.scroll() != null || deadline - System.nanoTime() <= 0) {
                throw e;
            }
            // 마지막 후보가 끊기면 SDK가 다음 요청에서 복귀 노드를 다시 고릅니다.
            log.debug("OpenSearch 연결 중단으로 검색 노드 재선택", e);
            return searchUntil(searches, request, type, deadline);
        }
    }

    private <T> SearchResponse<T> searchUntil(OpenSearchAsyncClient searches, SearchRequest request, Class<T> type,
                                              long deadline) throws IOException {
        var result = searches.search(request, type);
        try {
            return result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            result.cancel(false);
            throw new SocketTimeoutException("OpenSearch search deadline exceeded");
        } catch (InterruptedException e) {
            result.cancel(false);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("OpenSearch search interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException failure) {
                throw failure;
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IOException(e.getCause());
        }
    }
}
