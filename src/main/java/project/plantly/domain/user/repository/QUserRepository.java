package project.plantly.domain.user.repository;

import com.querydsl.core.types.Projections;
import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.jpa.impl.JPAQuery;
import com.querydsl.jpa.impl.JPAQueryFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.stereotype.Repository;
import project.plantly.domain.user.QUser;
import org.springframework.data.domain.Page;
import project.plantly.domain.user.dto.response.AdminUserListResponse;

import java.util.List;

@Repository
@RequiredArgsConstructor
public class QUserRepository {

    private final JPAQueryFactory jpaQueryFactory;
    private final QUser qUser = QUser.user;

    // 관리자 회원 목록. keyword 가 있으면 이메일 또는 이름에 부분일치(대소문자 무시)하는 회원만 담는다.
    // 같은 조건을 목록과 개수 쿼리 양쪽에 건다 — 한쪽에만 걸면 전체 건수가 검색 결과와 어긋난다.
    public Page<AdminUserListResponse> getAdminUsers (String keyword, Pageable pageable){
        BooleanExpression condition = keywordMatches(keyword);

        List<AdminUserListResponse> content = jpaQueryFactory
                .select(Projections.constructor(AdminUserListResponse.class,
                        qUser.id,
                        qUser.email,
                        qUser.name,
                        qUser.phone,
                        qUser.createdAt,
                        qUser.userRole,
                        qUser.userStatus))
                .from(qUser)
                .where(condition)
                .offset(pageable.getOffset())
                .limit(pageable.getPageSize())
                .orderBy(qUser.id.desc())
                .fetch();

        JPAQuery<Long> countQuery = jpaQueryFactory
                .select(qUser.count())
                .from(qUser)
                .where(condition);

        return PageableExecutionUtils.getPage(content, pageable, countQuery::fetchOne);
    }

    // 빈 값이면 조건 없음(null 은 where 에서 무시된다). containsIgnoreCase 는 % _ 를 이스케이프해 글자 그대로 찾는다.
    // 탈퇴 회원은 이메일·이름이 익명화돼 있어 원래 값으로는 걸리지 않는다(User.withdraw).
    private BooleanExpression keywordMatches(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        String trimmed = keyword.strip();
        return qUser.email.containsIgnoreCase(trimmed).or(qUser.name.containsIgnoreCase(trimmed));
    }
}
