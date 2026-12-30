package egovframework.com.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ConnectionClosedException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.apache.hc.core5.http.nio.ssl.TlsStrategy;
import org.apache.hc.core5.http2.impl.nio.ProtocolNegotiationException;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.apache.hc.core5.util.Timeout;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.util.LinkedHashSet;

/**
 * OpenSearch 클라이언트 설정
 */
@Configuration
@Slf4j
public class EgovSearchClient {

        @Value("${opensearch.protocol}")
        private String protocol;

        @Value("${opensearch.url}")
        private String url;

        @Value("${opensearch.port}")
        private int port;

        @Value("${opensearch.additional-hosts:}")
        private String additionalHosts;

        @Value("${opensearch.username}")
        private String username;

        @Value("${opensearch.password}")
        private String password;

        @Value("${opensearch.tls.handshake-timeout-ms}")
        private long handshakeTimeoutMs;

        @Value("${opensearch.keystore.path:}")
        private String keystorePath;

        @Value("${opensearch.keystore.password:changeit}")
        private String keystorePassword;

        private HttpHost[] hosts() {
                HttpHost primary = new HttpHost(protocol, url, port);
                if (additionalHosts == null || additionalHosts.isBlank()) {
                        return new HttpHost[] { primary };
                }

                var hosts = new LinkedHashSet<HttpHost>();
                hosts.add(primary);
                for (String address : additionalHosts.split(",", -1)) {
                        URI endpoint = URI.create("//" + address.strip());
                        if (endpoint.getHost() == null || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                                        || endpoint.getUserInfo() != null || !endpoint.getPath().isEmpty()
                                        || endpoint.getQuery() != null || endpoint.getFragment() != null) {
                                throw new IllegalArgumentException("opensearch.additional-hosts requires host:port entries");
                        }
                        hosts.add(new HttpHost(protocol, endpoint.getHost(), endpoint.getPort()));
                }
                return hosts.toArray(HttpHost[]::new);
        }

        static OpenSearchClient clientFor(OpenSearchTransport transport, int hostCount) {
                if (hostCount == 1) {
                        return new OpenSearchClient(transport);
                }

                return new OpenSearchClient(transport) {
                        @Override
                        public <T> SearchResponse<T> search(SearchRequest request, Class<T> type) throws IOException {
                                try {
                                        return super.search(request, type);
                                } catch (ProtocolNegotiationException | ConnectException
                                                | ConnectionClosedException | NoHttpResponseException failure) {
                                        if (request.scroll() != null) {
                                                throw failure;
                                        }
                                        // 순차 재시작 중 마지막 후보가 끊기면 SDK가 다음 요청에서 복귀 노드를 다시 고릅니다.
                                        log.debug("OpenSearch 연결 중단으로 검색 노드 재선택", failure);
                                        return super.search(request, type);
                                }
                        }
                };
        }

        @Bean
        @Lazy
        OpenSearchClient openSearchClient() throws Exception {
                log.info("=== OpenSearch Client Bean 초기화 시작 ===");

                final HttpHost[] hosts = hosts();
                log.info("OpenSearch 연결 대상: {}개", hosts.length);

                // 2. ObjectMapper 설정
                ObjectMapper objectMapper = new ObjectMapper();
                objectMapper.registerModule(new JavaTimeModule());
                objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
                JacksonJsonpMapper jacksonJsonpMapper = new JacksonJsonpMapper(objectMapper);

                // OpenSearch 전송 계층에서 gzip 응답을 해제하므로 HttpClient의 중복 해제를 끕니다.
                // 3. HTTP 프로토콜인 경우 간단하게 생성
                if ("http".equalsIgnoreCase(protocol)) {
                        log.info("HTTP 프로토콜 사용 - 간단한 클라이언트 생성");
                        final OpenSearchTransport transport = ApacheHttpClient5TransportBuilder
                                        .builder(hosts)
                                        .setHttpClientConfigCallback(HttpAsyncClientBuilder::disableContentCompression)
                                        .setMapper(jacksonJsonpMapper)
                                        .build();
                        log.info("=== OpenSearch Client Bean 초기화 완료 (HTTP) ===");
                        return clientFor(transport, hosts.length);
                }

                // 4. HTTPS 프로토콜인 경우 인증 및 SSL 설정 (공식 문서 방식)
                log.info("HTTPS 프로토콜 사용 - SSL 및 인증 설정");

                if (handshakeTimeoutMs <= 0) {
                        throw new IllegalArgumentException("opensearch.tls.handshake-timeout-ms must be positive");
                }

                // 4-1. Credentials 설정
                final BasicCredentialsProvider credentialsProvider = new BasicCredentialsProvider();
                final var credentials = new UsernamePasswordCredentials(username, password.toCharArray());
                for (HttpHost host : hosts) {
                        credentialsProvider.setCredentials(new AuthScope(host), credentials);
                }

                // 4-2. SSLContext 생성 (키스토어 기반 인증서 검증)
                SSLContextBuilder sslContextBuilder = SSLContextBuilder.create();
                if (keystorePath != null && !keystorePath.isBlank()) {
                        sslContextBuilder.loadTrustMaterial(
                                new java.io.File(keystorePath),
                                keystorePassword.toCharArray());
                        log.info("SSLContext 생성 완료 (키스토어: {})", keystorePath);
                } else {
                        log.info("SSLContext 생성 완료 (JVM 기본 TrustStore 사용)");
                }
                final SSLContext sslContext = sslContextBuilder.build();

                // 4-3. Transport 빌드 (공식 문서 방식)
                final ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder.builder(hosts);

                builder.setHttpClientConfigCallback(httpClientBuilder -> {
                        // TLS 전략 설정 (호스트명 검증 활성화)
                        final TlsStrategy tlsStrategy = ClientTlsStrategyBuilder.create()
                                        .setSslContext(sslContext)
                                        .build();

                        // 연결 매니저 설정
                        final PoolingAsyncClientConnectionManager connectionManager = PoolingAsyncClientConnectionManagerBuilder
                                        .create()
                                        .setTlsStrategy(tlsStrategy)
                                        .setDefaultTlsConfig(TlsConfig.custom()
                                                        .setHandshakeTimeout(Timeout.ofMilliseconds(handshakeTimeoutMs))
                                                        .build())
                                        .build();

                        return httpClientBuilder
                                        .disableContentCompression()
                                        .setDefaultCredentialsProvider(credentialsProvider)
                                        .setConnectionManager(connectionManager);
                });

                // 4-4. Transport 빌드
                final OpenSearchTransport transport = builder.setMapper(jacksonJsonpMapper).build();
                log.info("=== OpenSearch Client Bean 초기화 완료 (HTTPS with TLS verification) ===");

                return clientFor(transport, hosts.length);
        }
}
