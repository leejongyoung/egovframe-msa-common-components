package egovframework.com.config;

import org.egovframe.boot.security.EgovSecurityConfiguration;
import org.egovframe.boot.security.EgovSecurityProperties;
import org.egovframe.boot.security.userdetails.jdbc.EgovJdbcUserDetailsManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyAuthoritiesMapper;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.password.PasswordEncoder;

/** 표준프레임워크 5.1의 JDBC 인가 및 필터 설정을 유지하고 Security 7의 생성 API를 사용한다. */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableConfigurationProperties(EgovSecurityProperties.class)
@ConditionalOnProperty(prefix = "Globals", name = "Auth", havingValue = "security")
public class EgovLoginSecurity extends EgovSecurityConfiguration {

    public EgovLoginSecurity(EgovSecurityProperties properties) {
        super(properties);
    }

    @Bean
    @Override
    public RoleHierarchy roleHierarchy(@Qualifier("hierarchyStrings") ObjectProvider<String> hierarchyStrings) {
        return RoleHierarchyImpl.fromHierarchy(hierarchyStrings.getObject());
    }

    @Bean
    @Override
    public AuthenticationManager authenticationManager(EgovJdbcUserDetailsManager jdbcUserService,
            @Qualifier("passwordEncoder") PasswordEncoder passwordEncoder,
            @Qualifier("roleHierarchy") RoleHierarchy roleHierarchy) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(jdbcUserService);
        provider.setPasswordEncoder(passwordEncoder);
        provider.setAuthoritiesMapper(new RoleHierarchyAuthoritiesMapper(roleHierarchy));
        return new ProviderManager(provider);
    }
}
