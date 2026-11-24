package project.plantly.domain.audit;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import project.plantly.domain.user.User;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.global.security.UserPrincipal;

import java.util.Objects;

// 감사 로그의 행위자: 기록 시점의 역할과 회원 id. 로그인 전이면 ANONYMOUS, id 는 null.
public record AuditActor(AuditActorType type, Long userId) {

    private static final AuditActor ANONYMOUS = new AuditActor(AuditActorType.ANONYMOUS, null);

    public AuditActor {
        Objects.requireNonNull(type, "actor type");
        if (type == AuditActorType.ANONYMOUS ? userId != null : userId == null) {
            throw new IllegalArgumentException("익명 행위자만 회원 id 가 없다: type=" + type);
        }
    }

    public static AuditActor anonymous() {
        return ANONYMOUS;
    }

    // 현재 요청의 SecurityContext 에서 행위자를 읽는다.
    public static AuditActor current() {
        return from(SecurityContextHolder.getContext().getAuthentication());
    }

    // 로그인 성공 핸들러처럼 SecurityContext 가 아직 채워지지 않은 곳은 받은 Authentication 을 직접 넘긴다.
    public static AuditActor from(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal principal)) {
            return ANONYMOUS;
        }
        User user = principal.getUser();
        AuditActorType type = user.getUserRole() == UserRole.ADMIN ? AuditActorType.ADMIN : AuditActorType.USER;
        return new AuditActor(type, user.getId());
    }
}
