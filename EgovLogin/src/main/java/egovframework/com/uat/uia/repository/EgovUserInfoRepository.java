package egovframework.com.uat.uia.repository;

import egovframework.com.uat.uia.entity.UserInfo;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository("uiaEgovUserInfoRepository")
public interface EgovUserInfoRepository extends JpaRepository<UserInfo, String> {

    Optional<UserInfo> findByUserIdAndUserSe(String userId, String userSe);

    // 인증 도중 비밀번호 또는 승인 상태가 바뀐 계정은 덮어쓰지 않는다.
    @Transactional
    @Modifying
    @Query(value = "UPDATE MSATNUSERINFO SET PASSWORD = ?3 WHERE ESNTL_ID = ?1 " +
            "AND PASSWORD = ?2 AND USER_STTUS = 'P'", nativeQuery = true)
    int upgradePassword(String esntlId, String previousHash, String newHash);

}
