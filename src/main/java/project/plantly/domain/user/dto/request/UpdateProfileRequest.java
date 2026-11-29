package project.plantly.domain.user.dto.request;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

// 부분 수정. null = 미변경, "" = 비우기(선택 필드만). 이름은 필수라 "" 는 @Size(min) 에 걸려 400 이다.
// 화면은 바꾼 필드만 보낸다 — 소셜 가입 이름은 제공자 값 그대로라 아래 규칙에 안 맞을 수 있어, 그대로 다시 보내면 400 이 난다.
public record UpdateProfileRequest(
        @Size(min = 2, max = 30, message = "이름은 최소 2자 최대 30자입니다.")
        @Pattern(regexp = "^[a-zA-Z가-힣]+$", message = "이름은 한글 또는 영문만 입력 가능합니다.")
        String name,

        // 선택 필드라 "" 로 비울 수 있다(null = 미변경). 그래서 @Size(min) 대신 "빈 값 또는 2~15자" 패턴으로 건다.
        @Pattern(regexp = "^$|^.{2,15}$", message = "닉네임은 2자 이상 15자 이하입니다.")
        String nickname,

        // 선택 필드(소셜 가입자는 처음에 비어 있다)라 "" 로 비울 수 있다. 값이 오면 숫자 10~11자리.
        @Pattern(regexp = "^$|^[0-9]{10,11}$", message = "휴대폰 번호는 숫자 10자리 또는 11자리입니다.")
        String phone

) {
}
