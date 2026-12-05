# syntax=docker/dockerfile:1
#
# 백엔드 운영 이미지. 개발 PC 에서 빌드해 ECR 로 올리고, EC2(t3, x86)가 받아 deploy/ 의 compose 로 띄운다.
#   docker build -t plantly-backend .
# 테스트는 CI 가 돌리므로 여기서는 건너뛴다(-x test). 이 이미지는 prod 프로파일 전용이다 — 아래 ENTRYPOINT 참고.

# ===== 빌드 =====
FROM eclipse-temurin:17-jdk-noble AS build
WORKDIR /workspace

# 의존성 해석을 소스보다 먼저 둔다 — 소스만 바뀐 빌드는 이 층을 캐시에서 쓴다.
# gradlew 는 저장소에 실행 권한 없이(100644) 올라가 있어 chmod 가 필요하다.
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle \
    chmod +x gradlew && ./gradlew --no-daemon dependencies > /dev/null

COPY src src
# bootJar 만 돌리므로 -plain.jar 는 생기지 않지만, 혹시 생겨도 실행 jar 하나만 고른다.
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon bootJar -x test \
 && find build/libs -name '*.jar' ! -name '*-plain.jar' -exec cp {} app.jar \; \
 && test -f app.jar

# ===== 실행 =====
FROM eclipse-temurin:17-jre-noble

# 컬럼이 timestamp without time zone 이라 JVM 기본 시간대가 곧 저장되는 시각이다. UTC 면 9시간 어긋난다.
ENV TZ=Asia/Seoul
# 컨테이너 메모리 한도 기준으로 힙을 잡는다. compose 에서 JAVA_OPTS 를 통째로 바꿀 수 있다.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70"
# 업로드 파일은 로컬 디스크 저장소(S3 전환 전까지 임시). compose 가 이 경로에 named volume 을 붙인다.
ENV UPLOAD_DIR=/app/uploads

# root 로 돌리지 않는다. uid 를 고정해 두면 볼륨 소유권이 이미지를 다시 빌드해도 바뀌지 않는다.
# 업로드 디렉터리를 미리 만들어 소유자를 넘겨 둔다 — 빈 named volume 은 처음 붙을 때 이 소유권을 물려받는다.
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --no-create-home --shell /usr/sbin/nologin app \
 && mkdir -p /app/uploads \
 && chown -R app:app /app/uploads

WORKDIR /app
COPY --from=build /workspace/app.jar /app/app.jar

USER app
EXPOSE 8080

# prod 프로파일이 없으면 뜨지 않는다. 기본 설정의 spring.profiles.active=local 로 운영 이미지가 뜨면
# local 전용 빈(앱 안 감사 로그 정리 작업 등)이 돌고 운영 설정(ProdSettingsGuard·Flyway·Secure 쿠키)은 빠진 채 뜬다. 쉼표 목록 어디에든 prod 가 있으면 통과한다.
# exec 로 java 가 PID 1 을 넘겨받아야 docker stop 의 SIGTERM 이 JVM 에 닿아 graceful shutdown 이 된다.
# $JAVA_OPTS 는 일부러 따옴표 없이 둔다 — 옵션 여러 개를 공백으로 나눠 넘기기 위해서다.
ENTRYPOINT ["/bin/sh", "-c", "case \",$SPRING_PROFILES_ACTIVE,\" in *,prod,*) ;; *) echo \"SPRING_PROFILES_ACTIVE 에 prod 가 없어 기동하지 않습니다 (현재 값: '$SPRING_PROFILES_ACTIVE')\" >&2; exit 1 ;; esac; exec java $JAVA_OPTS -jar /app/app.jar"]
