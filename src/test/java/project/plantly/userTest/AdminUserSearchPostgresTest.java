package project.plantly.userTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;
import project.plantly.companyTest.support.PostgresContainerTest;
import project.plantly.domain.user.User;
import project.plantly.domain.user.dto.response.AdminUserListResponse;
import project.plantly.domain.user.repository.QUserRepository;
import project.plantly.domain.user.repository.UserRepository;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 관리자 회원 목록 검색(keyword) — 운영 DB 와 같은 Postgres 에서 확인한다(대소문자 무시·LIKE 이스케이프는 DB 방언에 달렸다).
 * 컨테이너 DB 는 다른 테스트와 같이 쓰므로, 각 테스트는 고유 토큰을 이메일·이름에 넣어 자기 행만 걸리게 한다.
 * 데이터는 @Transactional 롤백으로 정리한다.
 */
@Transactional
class AdminUserSearchPostgresTest extends PostgresContainerTest {

    @Autowired QUserRepository qUserRepository;
    @Autowired UserRepository userRepository;

    @Test
    @DisplayName("이메일 부분일치 — 대소문자를 무시한다")
    void matchesEmail_ignoringCase() {
        String token = token();
        User target = save("Member." + token.toUpperCase() + "@example.com", "홍길동");
        save("other-" + UUID.randomUUID() + "@example.com", "홍길동");

        Page<AdminUserListResponse> page = qUserRepository.getAdminUsers(token, PageRequest.of(0, 30));

        assertThat(page.getContent()).extracting(AdminUserListResponse::id).containsExactly(target.getId());
        assertThat(page.getTotalElements()).isEqualTo(1);
    }

    @Test
    @DisplayName("이름 부분일치 — 이메일에 없어도 이름에 있으면 걸린다")
    void matchesName() {
        String token = token();
        User target = save("plain-" + UUID.randomUUID() + "@example.com", "Kim" + token + "Lee");

        Page<AdminUserListResponse> page = qUserRepository.getAdminUsers(token.toUpperCase(), PageRequest.of(0, 30));

        assertThat(page.getContent()).extracting(AdminUserListResponse::id).containsExactly(target.getId());
    }

    @Test
    @DisplayName("앞뒤 공백은 잘라 내고 찾는다")
    void stripsKeyword() {
        String token = token();
        User target = save(token + "@example.com", "홍길동");

        Page<AdminUserListResponse> page = qUserRepository.getAdminUsers("  " + token + "  ", PageRequest.of(0, 30));

        assertThat(page.getContent()).extracting(AdminUserListResponse::id).containsExactly(target.getId());
    }

    @Test
    @DisplayName("% _ 는 와일드카드가 아니라 글자 그대로 찾는다")
    void escapesLikeWildcards() {
        String token = token();
        User underscore = save(token + "_1@example.com", "홍길동");
        save(token + "x1@example.com", "홍길동");   // 이스케이프가 없으면 _ 가 x 에 걸린다
        User percent = save(token + "%2@example.com", "홍길동");
        save(token + "abc2@example.com", "홍길동"); // 이스케이프가 없으면 % 가 abc 에 걸린다

        assertThat(qUserRepository.getAdminUsers(token + "_1", PageRequest.of(0, 30)).getContent())
                .extracting(AdminUserListResponse::id).containsExactly(underscore.getId());
        assertThat(qUserRepository.getAdminUsers(token + "%2", PageRequest.of(0, 30)).getContent())
                .extracting(AdminUserListResponse::id).containsExactly(percent.getId());
    }

    @Test
    @DisplayName("전체 건수는 검색 결과 기준이고, 목록은 id 역순으로 페이지에 나뉜다")
    void totalCountsMatchesOnly() {
        String token = token();
        User first = save(token + "-a@example.com", "홍길동");
        User second = save(token + "-b@example.com", "홍길동");
        User third = save(token + "-c@example.com", "홍길동");

        Page<AdminUserListResponse> page = qUserRepository.getAdminUsers(token, PageRequest.of(0, 2));

        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(page.getTotalPages()).isEqualTo(2);
        assertThat(page.getContent()).extracting(AdminUserListResponse::id)
                .containsExactly(third.getId(), second.getId());
        assertThat(qUserRepository.getAdminUsers(token, PageRequest.of(1, 2)).getContent())
                .extracting(AdminUserListResponse::id).containsExactly(first.getId());
    }

    @Test
    @DisplayName("걸리는 회원이 없으면 빈 목록, 전체 0건")
    void noMatch() {
        save(token() + "@example.com", "홍길동");

        Page<AdminUserListResponse> page = qUserRepository.getAdminUsers(token(), PageRequest.of(0, 30));

        assertThat(page.getContent()).isEmpty();
        assertThat(page.getTotalElements()).isZero();
    }

    @Test
    @DisplayName("빈 검색어(null·공백)는 조건 없이 전체 회원")
    void blankKeyword_listsAll() {
        save(token() + "@example.com", "홍길동");
        long all = userRepository.count();

        assertThat(qUserRepository.getAdminUsers(null, PageRequest.of(0, 30)).getTotalElements()).isEqualTo(all);
        assertThat(qUserRepository.getAdminUsers("   ", PageRequest.of(0, 30)).getTotalElements()).isEqualTo(all);
    }

    @Test
    @DisplayName("탈퇴 회원은 원래 이메일·이름으로 걸리지 않는다(익명화)")
    void withdrawnUser_notFoundByOriginalValues() {
        String token = token();
        User user = save(token + "@example.com", "Name" + token);
        user.withdraw(LocalDateTime.now());
        userRepository.flush();

        assertThat(qUserRepository.getAdminUsers(token, PageRequest.of(0, 30)).getContent()).isEmpty();
    }

    // 다른 테스트의 행과 겹치지 않는 영문 소문자 토큰. 이메일·이름 어디에 넣어도 된다.
    private static String token() {
        return "srch" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).replaceAll("[0-9]", "q");
    }

    private User save(String email, String name) {
        return userRepository.saveAndFlush(User.create(email, "encodedPw!", name, null));
    }
}
