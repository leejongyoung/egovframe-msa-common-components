package egovframework.com.uat.uia.service.impl;

import egovframework.com.uat.uia.entity.Emplyrscrtyestbs;
import egovframework.com.uat.uia.entity.LoginPolicy;
import egovframework.com.uat.uia.entity.UserInfo;
import egovframework.com.uat.uia.repository.EgovLoginPolicyRepository;
import egovframework.com.uat.uia.repository.EgovUserInfoRepository;
import egovframework.com.uat.uia.service.*;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.egovframe.rte.fdl.cmmn.EgovAbstractServiceImpl;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.ObjectUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;

@Service("egovLoginManageService")
@RequiredArgsConstructor
@Slf4j
public class EgovLoginManageServiceImpl extends EgovAbstractServiceImpl implements EgovLoginManageService {

    // 계정 미존재 시에도 BCrypt 비교를 수행해 응답 시간으로 계정 존재 여부가 드러나지 않게 한다
    private static final String DUMMY_HASH = "$2a$10$Lp7.tAhHOaiMIOstQFEQCu0uQZrbJ.i45W2lK7kxL4OJBVLmVG/ve";

    // 로그인 가능한 사용자 상태 (MSATNUSERINFO.USER_STTUS) : P = 승인
    private static final String USER_STTUS_APPROVED = "P";

    private static final String LOGIN_FAIL_KEY = "loginFail:";

    private final EgovUserInfoRepository userInfoRepository; // 사용자정보 (MSATNUSERINFO)
    private final EgovLoginPolicyRepository loginPolicyRepository; // 로그인정책관리
    private final EntityManager entityManager;
    private final RedisTemplate<String, String> tokenRedisTemplate;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @Value("${egov.login.lockMinutes:30}")
    private long lockMinutes;

    @Override
    public LoginDTO actionLogin(LoginVO loginVO) {
        String userId = loginVO.getUserId();
        String userSe = loginVO.getUserSe();
        log.debug("userId = {}, userSe = {}", userId, userSe);

        UserInfo user = userInfoRepository.findByUserIdAndUserSe(userId, userSe).orElse(null);
        if (user == null || !USER_STTUS_APPROVED.equals(user.getUserSttus())) {
            passwordEncoder.matches(loginVO.getUserPw(), DUMMY_HASH);
            return null;
        }
        String verifiedHash = verifyAndUpgradePassword(user, loginVO.getUserPw());
        if (verifiedHash == null) {
            return null;
        }

        Emplyrscrtyestbs es = entityManager.find(Emplyrscrtyestbs.class, user.getEsntlId());
        String authorCode = es != null && es.getAuthorCode() != null ? es.getAuthorCode() : "";

        return new LoginDTO(
                user.getUserId(),
                user.getUserNm(),
                verifiedHash,
                "",
                user.getUserEmail(),
                user.getUserSe(),
                "USR".equals(user.getUserSe()) ? user.getOrgnztId() : "",
                user.getEsntlId(),
                "",
                authorCode
        );
    }

    @Override
    public LoginPolicyVO loginPolicy(LoginPolicyVO loginPolicyVO) {
        LoginPolicy loginPolicy = loginPolicyRepository.findById(loginPolicyVO.getEmployerId()).orElse(null);
        if (!ObjectUtils.isEmpty(loginPolicy)) {
            loginPolicyVO.setEmployerId(loginPolicy.getEmployerId());
            loginPolicyVO.setLmttAt(loginPolicy.getLmttAt());
            loginPolicyVO.setIpInfo(loginPolicy.getIpInfo());
        }
        return loginPolicyVO;
    }

    // 로그인 실패 횟수는 Redis 에 보관한다 (MSATNUSERINFO 에 잠금 컬럼 없음, 잠금 시간 경과 시 자동 해제)
    @Override
    public boolean isLocked(LoginVO loginVO, int lockCount) {
        String count = tokenRedisTemplate.opsForValue().get(loginFailKey(loginVO));
        return count != null && Integer.parseInt(count) >= lockCount;
    }

    @Override
    public boolean recordLoginFailure(LoginVO loginVO, int lockCount) {
        String key = loginFailKey(loginVO);
        Long count = tokenRedisTemplate.opsForValue().increment(key);
        tokenRedisTemplate.expire(key, Duration.ofMinutes(lockMinutes));
        return count != null && count >= lockCount;
    }

    @Override
    public void clearLoginFailure(LoginVO loginVO) {
        tokenRedisTemplate.delete(loginFailKey(loginVO));
    }

    private String loginFailKey(LoginVO loginVO) {
        return LOGIN_FAIL_KEY + loginVO.getUserSe() + ":" + loginVO.getUserId();
    }

    // Spring Security 권한 조회 시 DB와 같은 해시를 전달해야 한다.
    private String verifyAndUpgradePassword(UserInfo user, String rawPassword) {
        String storedHash = user.getPassword();
        if (storedHash.length() != 44) { // 이전 SHA-256 해시는 Base64 44자
            return passwordEncoder.matches(rawPassword, storedHash) ? storedHash : null;
        }

        byte[] password = rawPassword.getBytes(StandardCharsets.UTF_8);
        // BCrypt가 72바이트 이후를 잘라서 서로 다른 비밀번호가 같아지는 것을 방지한다.
        if (password.length > 72 || !matchesLegacyPassword(user, password)) {
            passwordEncoder.matches(rawPassword, DUMMY_HASH);
            return null;
        }
        String upgraded = passwordEncoder.encode(rawPassword);
        return userInfoRepository.upgradePassword(user.getEsntlId(), storedHash, upgraded) == 1 ? upgraded : null;
    }

    private boolean matchesLegacyPassword(UserInfo user, byte[] password) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(user.getUserId().getBytes(StandardCharsets.UTF_8));
            byte[] actual = Base64.getEncoder().encode(digest.digest(password));
            return MessageDigest.isEqual(actual, user.getPassword().getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

}
