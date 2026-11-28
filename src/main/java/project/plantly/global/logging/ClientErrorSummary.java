package project.plantly.global.logging;

import com.fasterxml.jackson.databind.JsonMappingException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

// 거절된 요청(4xx) 로그에 남길 한 줄 요약. 예외 메시지는 쓰지 않는다.
//
// 왜: 4xx 예외 메시지도 요청 값을 그대로 싣는다. 검증 실패(MethodArgumentNotValidException)는 필드 오류마다
// "rejected value [010-1234-5678]" 을, 깨진 JSON 은 'from String "…"' 으로 변환 못 한 값을 담는다. 등록·수정·관리자
// 화면에서 들어오는 값은 담당자 연락처·대표자명처럼 요청자 본인이 아닌 사람의 정보이기도 하다.
//
// 대신 "어디가 틀렸는지"만 남긴다 — 4xx 는 대개 클라이언트 구현 오류라 위치가 있어야 고칠 수 있다.
// 필드 경로·제약 코드·JSON 경로·파라미터 이름은 스키마 식별자라 값이 섞이지 않는다. 그 밖의 예외는
// 클래스 이름만(RedactedThrowable.summaryOf) 남는다.
public final class ClientErrorSummary {

    private ClientErrorSummary() {
    }

    public static String of(Throwable e) {
        String detail = detail(e);
        String summary = RedactedThrowable.summaryOf(e);
        return detail == null ? summary : summary + " " + detail;
    }

    private static String detail(Throwable e) {
        // MethodArgumentNotValidException 은 BindException 의 하위다.
        if (e instanceof BindException bind) {
            return "fields=" + bindingErrors(bind.getBindingResult().getAllErrors(), "");
        }
        if (e instanceof HandlerMethodValidationException validation) {
            return "parameters=" + parameterErrors(validation.getParameterValidationResults());
        }
        if (e instanceof HttpMessageNotReadableException) {
            JsonMappingException mapping = find(e, JsonMappingException.class);
            return mapping == null ? null : "jsonPath=" + jsonPath(mapping);
        }
        if (e instanceof TypeMismatchException mismatch) {
            Class<?> required = mismatch.getRequiredType();
            return "parameter=" + mismatch.getPropertyName()
                    + (required == null ? "" : " requiredType=" + required.getSimpleName());
        }
        if (e instanceof MissingServletRequestParameterException missing) {
            return "parameter=" + missing.getParameterName();
        }
        if (e instanceof MissingServletRequestPartException missing) {
            return "part=" + missing.getRequestPartName();
        }
        return null;
    }

    // "필드:제약" — 제약 코드는 검증 애너테이션 이름(NotBlank, Pattern …)이다. 값(rejected value)은 넣지 않는다.
    private static String bindingErrors(List<? extends ObjectError> errors, String prefix) {
        StringJoiner joiner = new StringJoiner(", ", "[", "]");
        for (ObjectError error : errors) {
            String location = (error instanceof FieldError field) ? field.getField() : error.getObjectName();
            joiner.add(prefix + location + ":" + error.getCode());
        }
        return joiner.toString();
    }

    private static String parameterErrors(List<ParameterValidationResult> results) {
        List<String> entries = new ArrayList<>();
        for (ParameterValidationResult result : results) {
            String name = result.getMethodParameter().getParameterName();
            String parameter = (name != null ? name : "arg" + result.getMethodParameter().getParameterIndex())
                    + (result.getContainerIndex() != null ? "[" + result.getContainerIndex() + "]" : "");
            if (result instanceof ParameterErrors errors) {
                String fields = bindingErrors(errors.getFieldErrors(), parameter + ".");
                entries.add(fields.substring(1, fields.length() - 1));
            } else {
                result.getResolvableErrors().forEach(error -> entries.add(parameter + ":" + constraintCode(error)));
            }
        }
        return entries.toString();
    }

    // 코드 목록은 구체적인 것부터 나오고 마지막이 애너테이션 이름 자체다(NotNull.dto.field, …, NotNull).
    private static String constraintCode(MessageSourceResolvable error) {
        String[] codes = error.getCodes();
        return (codes == null || codes.length == 0) ? "?" : codes[codes.length - 1];
    }

    // Jackson 이 기록한 경로를 "contacts[0].phone" 모양으로. 필드 이름·인덱스만 쓴다.
    private static String jsonPath(JsonMappingException mapping) {
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference reference : mapping.getPath()) {
            if (reference.getFieldName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(reference.getFieldName());
            } else if (reference.getIndex() >= 0) {
                path.append('[').append(reference.getIndex()).append(']');
            }
        }
        return path.isEmpty() ? "(root)" : path.toString();
    }

    private static <T extends Throwable> T find(Throwable e, Class<T> type) {
        int depth = 0;
        for (Throwable current = e; current != null && depth < 16; current = current.getCause(), depth++) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
        }
        return null;
    }
}
