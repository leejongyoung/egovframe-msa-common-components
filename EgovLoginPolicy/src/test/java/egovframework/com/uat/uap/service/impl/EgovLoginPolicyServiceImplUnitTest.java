package egovframework.com.uat.uap.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.querydsl.jpa.impl.JPAQueryFactory;

import egovframework.com.uat.uap.entity.LoginPolicy;
import egovframework.com.uat.uap.repository.EgovLoginPolicyRepository;
import egovframework.com.uat.uap.service.LoginPolicyVO;

class EgovLoginPolicyServiceImplUnitTest {

    private final EgovLoginPolicyRepository repository = mock(EgovLoginPolicyRepository.class);
    private final EgovLoginPolicyServiceImpl service = new EgovLoginPolicyServiceImpl(repository, mock(JPAQueryFactory.class));
    private final Map<String, String> admin = Map.of("userId", "ADMIN", "uniqId", "admin-uniq");
    private final LoginPolicyVO request = new LoginPolicyVO();
    private final LoginPolicy existing = new LoginPolicy();

    @BeforeEach
    void setUp() {
        request.setEmployerId("USER1");
        existing.setEmployerId("USER1");
        existing.setFrstRegisterId(admin.get("uniqId"));
        existing.setIpInfo("192.168.1.1");
        when(repository.findById("USER1")).thenReturn(Optional.of(existing));
    }

    @Test
    void detail_allowsAdminToViewOtherUserPolicy() {
        existing.setFrstRegisterId("other-admin");
        LoginPolicyVO result = service.detail(request, admin);
        assertThat(result.getEmployerId()).isEqualTo("USER1");
        assertThat(result.getIpInfo()).isEqualTo("192.168.1.1");
    }

    @Test
    void save_allowsRegistrantToUpdateOtherUserPolicy() {
        request.setIpInfo("192.168.1.100");
        request.setLmttAt("Y");
        when(repository.save(existing)).thenReturn(existing);

        LoginPolicyVO result = service.save(request, admin);

        assertThat(result.getIpInfo()).isEqualTo("192.168.1.100");
        assertThat(result.getLmttAt()).isEqualTo("Y");
        assertThat(result.getLastUpdusrId()).isEqualTo(admin.get("uniqId"));
    }

    @Test
    void delete_allowsRegistrantToDeleteOtherUserPolicy() {
        service.delete(request, admin);
        verify(repository).delete(existing);
    }
}
