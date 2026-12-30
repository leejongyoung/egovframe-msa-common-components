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

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 같은 전송 계층을 사용하되 검색에만 노드별 응답 제한과 전체 기한을 적용합니다. */
@Slf4j
final class BoundedSearchClient extends OpenSearchClient {
    private final OpenSearchAsyncClient searches;
    private final boolean multipleHosts;
    private final long budgetNanos;

    BoundedSearchClient(OpenSearchTransport transport, int hostCount, int responseTimeoutMs, int deadlineMs) {
        super(transport);
        multipleHosts = hostCount > 1;
        budgetNanos = TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        // 요청별 설정은 SDK 기본값을 대체하므로 기존 TCP 연결 제한도 유지합니다.
        Timeout connect = Timeout.ofMilliseconds(ApacheHttpClient5TransportBuilder.DEFAULT_CONNECT_TIMEOUT_MILLIS);
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(connect)
                .setConnectionRequestTimeout(connect)
                .setResponseTimeout(Timeout.ofMilliseconds(Math.min(responseTimeoutMs, deadlineMs)))
                .build();
        var options = (ApacheHttpClient5Options) transport.options();
        searches = new OpenSearchAsyncClient(transport, options.toBuilder().setRequestConfig(config).build());
    }

    @Override
    public <T> SearchResponse<T> search(SearchRequest request, Class<T> type) throws IOException {
        long deadline = System.nanoTime() + budgetNanos;
        try {
            return searchUntil(request, type, deadline);
        } catch (ProtocolNegotiationException | ConnectException | ConnectionClosedException | NoHttpResponseException e) {
            if (!multipleHosts || request.scroll() != null || deadline - System.nanoTime() <= 0) {
                throw e;
            }
            // 마지막 후보가 끊기면 SDK가 다음 요청에서 복귀 노드를 다시 고릅니다.
            log.debug("OpenSearch 연결 중단으로 검색 노드 재선택", e);
            return searchUntil(request, type, deadline);
        }
    }

    private <T> SearchResponse<T> searchUntil(SearchRequest request, Class<T> type, long deadline) throws IOException {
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
