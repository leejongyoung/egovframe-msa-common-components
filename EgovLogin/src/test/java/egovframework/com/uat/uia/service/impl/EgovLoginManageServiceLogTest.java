package egovframework.com.uat.uia.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import egovframework.com.uat.uia.entity.UserInfo;
import egovframework.com.uat.uia.repository.EgovUserInfoRepository;

import egovframework.com.uat.uia.service.LoginDTO;
import egovframework.com.uat.uia.service.LoginVO;
import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * egovframework.com.uat.uia.service.impl.EgovLoginManageServiceLogTest
 * <p>
 * Verifies that actionLogin does not expose the password or the stored or upgraded hash to the logs (CWE-532).
 * <p>
 * Logging either value means every login (when DEBUG is enabled) writes credential material
 * to the log file, enabling offline dictionary attacks against it. No log event may contain them.
 *
 * @author EricSeokgon
 * @version 1.0
 */
@ExtendWith(MockitoExtension.class)
class EgovLoginManageServiceLogTest {

    @Mock
    private EgovUserInfoRepository userInfoRepository;

    @Mock
    private EntityManager entityManager;

    @InjectMocks
    private EgovLoginManageServiceImpl service;

    private Logger logger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        logger = (Logger) LoggerFactory.getLogger(EgovLoginManageServiceImpl.class);
        originalLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        logger.setLevel(originalLevel);
        appender.stop();
    }

    private LoginVO loginVO(String userId, String userPw, String userSe) {
        LoginVO vo = new LoginVO();
        vo.setUserId(userId);
        vo.setUserPw(userPw);
        vo.setUserSe(userSe);
        return vo;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("actionLogin must not log the password or its hash (CWE-532)")
    void actionLogin_doesNotLogEncryptedPassword(boolean legacy) throws NoSuchAlgorithmException {
        // given
        String userId = "tester";
        String userPw = "S3cr3t!Passw0rd";
        String storedHash = legacy
                ? Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                        .digest((userId + userPw).getBytes(StandardCharsets.UTF_8)))
                : new BCryptPasswordEncoder().encode(userPw);
        UserInfo user = new UserInfo();
        user.setUserId(userId);
        user.setUserSe("GNR");
        user.setUserSttus("P");
        user.setPassword(storedHash);
        user.setEsntlId("USRCNFRM_00000000009");
        when(userInfoRepository.findByUserIdAndUserSe(userId, "GNR")).thenReturn(Optional.of(user));
        if (legacy) {
            when(userInfoRepository.upgradePassword(eq(user.getEsntlId()), eq(storedHash), anyString())).thenReturn(1);
        }

        LoginDTO result = service.actionLogin(loginVO(userId, userPw, "GNR"));
        assertThat(result).isNotNull();
        assertThat(new BCryptPasswordEncoder().matches(userPw, result.getPassword())).isTrue();

        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(msg -> msg.contains(userPw) || msg.contains(storedHash) || msg.contains(result.getPassword()));
    }
}
