package project.plantly.domain.user;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import project.plantly.domain.audit.AuditAction;
import project.plantly.domain.audit.AuditDetail;
import project.plantly.domain.audit.AuditRecorder;
import project.plantly.domain.audit.AuditTarget;
import project.plantly.domain.auth.social.SocialAccount;
import project.plantly.domain.auth.social.repository.SocialAccountRepository;
import project.plantly.domain.user.enums.SignupMethod;
import project.plantly.domain.user.enums.UserStatus;
import project.plantly.domain.user.dto.request.SignUpRequest;
import project.plantly.domain.user.dto.request.UpdateProfileRequest;
import project.plantly.domain.user.dto.response.AdminUserListResponse;
import project.plantly.domain.user.dto.response.UserDetailResponse;
import project.plantly.domain.user.dto.response.ProfileResponse;
import project.plantly.domain.user.exception.UserErrorCode;
import project.plantly.domain.user.repository.QUserRepository;
import project.plantly.domain.user.repository.UserRepository;
import project.plantly.global.PageResponse;
import project.plantly.global.exception.BusinessException;

import java.util.Comparator;

@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final QUserRepository qUserRepository;
    private final ActiveUserGuard activeUserGuard;
    private final AuditRecorder auditRecorder;
    private final SocialAccountRepository socialAccountRepository;

    //회원가입
    public void createUser (SignUpRequest request){

        if(userRepository.existsByEmail(request.email())){
            throw new BusinessException(UserErrorCode.DUPLICATE_EMAIL);
        }

        if(!request.password().equals(request.reWritePassword())){
            throw new BusinessException(UserErrorCode.INVALID_PASSWORD);
        }

        User user = User.create(
                request.email(),
                passwordEncoder.encode(request.password()),
                request.name(),
                request.phone());

        try {
            userRepository.save(user);
        }catch (DataIntegrityViolationException e){
            throw new BusinessException(UserErrorCode.DUPLICATE_EMAIL);
        }

    }

    // 회원 자신의 프로필 조회
    public ProfileResponse getMyProfile (Long userId){

        User user = userRepository.findById(userId).orElseThrow(
                () -> new BusinessException(UserErrorCode.USER_NOT_FOUND)
        );

        return ProfileResponse.from(user);
    }

    // 회원 프로필 수정
    @Transactional
    public ProfileResponse updateUserProfile (Long userId, UpdateProfileRequest request){

        // 탈퇴와 겹치면 탈퇴가 끝난 뒤 401 로 멈춘다. 잠그지 않으면 읽어 둔 옛 행으로 익명화를 덮어쓴다(ActiveUserGuard).
        activeUserGuard.lock(userId);
        User user = userRepository.findById(userId).orElseThrow(
                () -> new BusinessException(UserErrorCode.USER_NOT_FOUND)
        );

        user.update(request.name(), request.nickname(), request.phone());

        return ProfileResponse.from(user);

    }

    // 관리자의 회원 조회 2개는 개인정보 조회라 감사 로그를 같은 트랜잭션에 남긴다. 기록이 실패하면 조회도 실패한다.
    // readOnly 가 아닌 쓰기 트랜잭션으로 연다 — Postgres 는 readOnly 트랜잭션의 INSERT 를 거부한다(H2 는 통과시킨다).

    //회원 상세 조회 - 관리자용
    @Transactional
    public UserDetailResponse getUserDetailForAdmin (Long userId){

        User user = userRepository.findById(userId).orElseThrow(
                () -> new BusinessException(UserErrorCode.USER_NOT_FOUND)
        );

        UserDetailResponse response = UserDetailResponse.from(user, signupMethodOf(user));
        auditRecorder.record(AuditAction.ADMIN_USER_VIEW, AuditTarget.user(userId));
        return response;
    }

    // 가입 경로 도출. 같은 이메일의 다른 경로 가입은 거절되고 계정 연결 기능도 없어 연결은 0개 아니면 1개다.
    // 여럿이면(정상 흐름엔 없다) 탈퇴 재인증과 같은 규칙으로 열거 순서상 첫 제공자를 고른다(WithdrawalService).
    // 탈퇴 회원은 탈퇴 때 연결 행이 지워져 "연결 없음 = 자체 가입"이 성립하지 않으므로 null 이다.
    private SignupMethod signupMethodOf(User user) {
        if (user.getUserStatus() == UserStatus.WITHDRAWN) {
            return null;
        }
        return socialAccountRepository.findByUserId(user.getId()).stream()
                .map(SocialAccount::getProvider)
                .min(Comparator.naturalOrder())
                .map(SignupMethod::of)
                .orElse(SignupMethod.EMAIL);
    }

    //회원 목록 조회 - 관리자용
    // 이번 페이지에 실린 정보주체 id 를 응답 순서대로 detail 에 남긴다(빈 페이지면 "ids=").
    // 페이지 크기는 spring.data.web.pageable.max-page-size=100 이 상한이라 AuditDetail 길이 상한 안에 든다.
    // 검색어(keyword)는 감사 로그에 남기지 않는다 — 이메일·이름 자체라 감사 로그에 두지 않기로 한 정보다. 결과 id 만 남긴다.
    @Transactional
    public PageResponse<AdminUserListResponse> getUserListForAdmin (String keyword, Pageable pageable){

        Page<AdminUserListResponse> users = qUserRepository.getAdminUsers(keyword, pageable);

        PageResponse<AdminUserListResponse> response =
                PageResponse.of(users.getContent(), users.getTotalElements(), pageable);
        auditRecorder.record(AuditAction.ADMIN_USER_LIST_VIEW, AuditTarget.none(),
                AuditDetail.subjectIds(users.getContent().stream().map(AdminUserListResponse::id).toList()));
        return response;
    }

}