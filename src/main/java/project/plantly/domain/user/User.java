package project.plantly.domain.user;

import jakarta.persistence.*;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.domain.user.enums.UserStatus;

import java.time.LocalDateTime;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "users")
public class User {

    public static final String WITHDRAWN_NAME = "탈퇴회원";
    private static final String WITHDRAWN_PASSWORD = "WITHDRAWN";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotNull
    @Column(unique = true, nullable = false)
    private String email;

    @NotNull
    @Column(nullable = false, length = 60)
    private String password;

    @NotNull
    private String name;

    // 소셜 가입자는 null 이다(네이버는 휴대폰을 수집하지 않고, 구글은 주지 않는다).
    // 자체 회원가입은 요청 검증(SignUpRequest)에서 필수로 받는다.
    // 로컬 DB 는 ddl-auto=update 가 NOT NULL 을 풀지 않으므로 수동으로 실행한다:
    //   ALTER TABLE users ALTER COLUMN phone DROP NOT NULL;
    private String phone;

    private String nickname;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private UserStatus userStatus;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private UserRole userRole;

    @CreationTimestamp
    private LocalDateTime createdAt;

    @UpdateTimestamp
    private LocalDateTime updatedAt;

    private LocalDateTime deletedAt;

    @Builder
    public User(String email, String password, String name, String phone, String nickname, UserStatus userStatus, UserRole userRole, LocalDateTime createdAt, LocalDateTime updatedAt, LocalDateTime deletedAt) {
        this.email = email;
        this.password = password;
        this.name = name;
        this.phone = phone;
        this.nickname = nickname;
        this.userStatus = (userStatus != null) ? userStatus : UserStatus.ACTIVE;
        this.userRole = (userRole != null) ? userRole : UserRole.MEMBER;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.deletedAt = deletedAt;
    }

    public static User create (String email, String encodedPassword, String name, String phone){

        return User.builder()
                .email(email)
                .password(encodedPassword)
                .name(name)
                .phone(phone)
                .build();
    }

    // 소셜 가입. 비밀번호는 아무도 모르는 랜덤 값의 해시다 — 컬럼이 NOT NULL 이라 채우지만 쓰이지 않는다
    // (소셜 회원은 비밀번호로 로그인하지 않는다). 휴대폰은 받지 않는다.
    public static User createSocial(String email, String unusableEncodedPassword, String name) {
        return User.builder()
                .email(email)
                .password(unusableEncodedPassword)
                .name(name)
                .build();
    }

    // 회원 탈퇴: 행은 남기고(회사 registeredBy 등 이력 참조 유지) 개인정보를 지운다.
    //  - email: 유니크·NOT NULL 이라 비울 수 없어 id 기반의 존재할 수 없는 주소로 바꾼다(.invalid 는 예약 도메인).
    //    원래 이메일이 풀리므로 같은 이메일로 다른 가입 수단을 쓰는 데도 걸리지 않는다.
    //  - password: 해시도 지운다. BCrypt 형식이 아니라 어떤 입력과도 일치하지 않는다(자체 로그인을 다시 열어도 로그인 불가).
    //  - 상태 WITHDRAWN + 탈퇴 시각. 역할은 그대로 둔다(탈퇴는 MEMBER 만 가능하다).
    public void withdraw(LocalDateTime now) {
        this.email = "withdrawn-" + id + "@withdrawn.invalid";
        this.password = WITHDRAWN_PASSWORD;
        this.name = WITHDRAWN_NAME;
        this.phone = null;
        this.nickname = null;
        this.userStatus = UserStatus.WITHDRAWN;
        this.deletedAt = now;
    }

    // 프로필 부분 수정. null = 미변경. 선택 필드(닉네임·전화)는 blank 면 비운다(null) — Company.update 와 같은 규약.
    // 이름은 필수라 blank 를 요청 검증(UpdateProfileRequest)에서 막으므로 여기선 null 여부만 본다.
    public void update (String name, String nickname, String phone){
        if (name != null) {this.name = name;}
        if (nickname != null) {this.nickname = blankToNull(nickname);}
        if (phone != null) {this.phone = blankToNull(phone);}
    }

    private static String blankToNull(String value) {
        return value.isBlank() ? null : value;
    }
}
