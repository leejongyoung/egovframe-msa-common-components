package egovframework.com.config;

import egovframework.com.security.GatewayInternalAuthSupport;
import io.jsonwebtoken.*;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.egovframe.boot.crypto.service.impl.EgovEnvCryptoServiceImpl;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.util.ObjectUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;

@Configuration
@Getter
@Slf4j
public class GatewayJwtProvider {

    @Value("${token.accessSecret}")
    private String accessSecret;

    @Value("${token.refreshSecret}")
    private String refreshSecret;

    @Value("${token.accessExpiration}")
    private String accessExpiration;

    @Value("${token.refreshExpiration}")
    private String refreshExpiration;

    @Value("${gateway.internalSecret}")
    private String internalSecret;

    @Value("${token.cookieSecure:true}")
    private boolean cookieSecure;

    private final EgovEnvCryptoServiceImpl egovEnvCryptoService;

    public GatewayJwtProvider(@Qualifier("egovEnvCryptoService") EgovEnvCryptoServiceImpl egovEnvCryptoService) {
        this.egovEnvCryptoService = egovEnvCryptoService;
    }

    @jakarta.annotation.PostConstruct
    public void validateSecrets() {
        if (ObjectUtils.isEmpty(accessSecret) || ObjectUtils.isEmpty(refreshSecret) || ObjectUtils.isEmpty(internalSecret)) {
            throw new IllegalStateException("JWT secrets must be configured: token.accessSecret, token.refreshSecret, gateway.internalSecret (all required, no defaults)");
        }
        if (accessSecret.equals(refreshSecret)) {
            log.warn("token.accessSecret and token.refreshSecret are identical - strongly recommend using different keys");
        }
        if (accessSecret.equals(internalSecret)) {
            log.warn("token.accessSecret and gateway.internalSecret are identical - key separation is required for security");
        }
        // Check minimum entropy (base64 256bit = 44 chars minimum)
        if (accessSecret.length() < 44 || refreshSecret.length() < 44 || internalSecret.length() < 44) {
            log.warn("JWT secrets should be at least 256 bits (44+ base64 chars) for security");
        }
    }

    public SecretKey getSigningKey(String secret) {
        byte[] keyBytes = Decoders.BASE64.decode(secret);
        return Keys.hmacShaKeyFor(keyBytes);
    }

    public int accessValidateToken(String token) {
        try {
            accessExtractClaims(token);
            return 200;
        } catch (ExpiredJwtException e) {
            return 401;
        } catch (JwtException | IllegalArgumentException e) {
            // 서명 불일치(SignatureException) 포함 위·변조 토큰
            return 400;
        }
    }

    public int refreshValidateToken(String token) {
        try {
            refreshExtractClaims(token);
            return 200;
        } catch (ExpiredJwtException e) {
            return 401;
        } catch (JwtException | IllegalArgumentException e) {
            // 서명 불일치(SignatureException) 포함 위·변조 토큰
            return 400;
        }
    }

    public Claims accessExtractClaims(String token) {
        SecretKey key = getSigningKey(this.accessSecret);
        return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
    }

    public Claims refreshExtractClaims(String token) {
        SecretKey key = getSigningKey(this.refreshSecret);
        return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
    }

    public String getCookie(ServerHttpRequest request, String cookieName) {
        HttpCookie cookie = request.getCookies().getFirst(cookieName);
        return cookie == null ? "" : cookie.getValue();
    }

    public String extractUserId(String token) {
        return claimAsString(token, "userId");
    }

    public String extractUserNm(String token) {
        return claimAsString(token, "userNm");
    }

    public String extractUniqId(String token) {
        return claimAsString(token, "uniqId");
    }

    public String extractAuthLs(String token) {
        String authLs = claimAsString(token, "authLs");
        return authLs.isEmpty() ? "" : decrypt(authLs);
    }

    private String claimAsString(String token, String name) {
        Object value = accessExtractClaims(token).get(name);
        return ObjectUtils.isEmpty(value) ? "" : value.toString();
    }

    public ServerHttpRequest headerSetting(ServerWebExchange exchange, String accessToken) {
        String path = exchange.getRequest().getURI().getPath();
        String userId = extractUserId(accessToken);
        String userNm = extractUserNm(accessToken);
        String uniqId = extractUniqId(accessToken);
        String timestamp = Long.toString(System.currentTimeMillis());
        String signature;

        try {
            String payload = GatewayInternalAuthSupport.buildPayload(timestamp, userId, uniqId, path);
            signature = GatewayInternalAuthSupport.sign(internalSecret, payload);
        } catch (Exception e) {
            log.error("Failed to create gateway internal signature", e);
            throw new IllegalStateException("Gateway internal signature creation failed", e);
        }

        return exchange.getRequest().mutate()
                .headers(httpHeaders -> {
                    GatewayInternalAuthSupport.stripTrustHeaders(httpHeaders);
                    httpHeaders.set("X-USER-ID", userId);
                    httpHeaders.set("X-USER-NM", userNm);
                    httpHeaders.set("X-UNIQ-ID", uniqId);
                    httpHeaders.set(GatewayInternalAuthSupport.HEADER_TIMESTAMP, timestamp);
                    httpHeaders.set(GatewayInternalAuthSupport.HEADER_SIGNATURE, signature);
                })
                .build();
    }

    public String encrypt(String s) {
        return egovEnvCryptoService.encrypt(s);
    }

    public String decrypt(String s) {
        return egovEnvCryptoService.decrypt(s);
    }

    @Bean
    public KeyResolver ipKeyResolver() {
        return exchange -> Mono.just(exchange.getRequest().getRemoteAddress() != null
                ? exchange.getRequest().getRemoteAddress().getAddress().getHostAddress()
                : "unknown");
    }

}
