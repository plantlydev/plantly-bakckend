package project.plantly.domain.user.dto.response;

import lombok.Builder;
import project.plantly.domain.user.User;
import project.plantly.domain.user.enums.SignupMethod;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.domain.user.enums.UserStatus;

import java.time.LocalDateTime;

@Builder
public record UserDetailResponse(Long id,
                                 String email,
                                 String name,
                                 String nickname,
                                 String phone,
                                 UserStatus userStatus,
                                 UserRole userRole,
                                 // 가입 경로(EMAIL·NAVER·GOOGLE). 탈퇴 회원은 알 수 없어 null — SignupMethod 참고.
                                 SignupMethod signupMethod,
                                 LocalDateTime createdAt,
                                 LocalDateTime updatedAt,
                                 LocalDateTime deletedAt) {

    public static UserDetailResponse from (User user, SignupMethod signupMethod){
        return UserDetailResponse.builder()
                .id(user.getId())
                .email(user.getEmail())
                .name(user.getName())
                .nickname(user.getNickname())
                .phone(user.getPhone())
                .userStatus(user.getUserStatus())
                .userRole(user.getUserRole())
                .signupMethod(signupMethod)
                .createdAt(user.getCreatedAt())
                .updatedAt(user.getUpdatedAt())
                .deletedAt(user.getDeletedAt())
                .build();
    }
}
