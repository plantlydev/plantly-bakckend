#!/usr/bin/env bash
# [EC2] 운영 배포. /opt/plantly 에서 실행한다.
#   sudo bash scripts/deploy.sh
#
# 순서: 사전 점검 → 비밀값 갱신(fetch-env.sh) → ECR 로그인 → 이미지 pull → up -d --wait(상한 있음) → 기록
# 어느 단계든 실패하면 그 자리에서 멈추고 0 이 아닌 코드로 끝난다(뒤 단계는 실행하지 않는다).
#   pull 까지 실패: 실행 중인 컨테이너는 그대로다(아무것도 바꾸지 않았다).
#   up 이후 실패: 새 이미지로 바뀌는 중이거나 바뀐 상태다 — 출력되는 상태·로그를 보고 README 의 롤백 절차를 따른다.
#
# 배포할 버전은 같은 폴더 .env 의 BACKEND_TAG·FRONT_TAG 다(개발 PC 의 build-push.sh 가 알려 준 값).
set -euo pipefail
set +x

cd "$(dirname "$0")/.."
DIR="$(pwd)"
COMPOSE=(docker compose -f "$DIR/compose.prod.yml")
REGION="${AWS_REGION:-ap-northeast-2}"
WAIT_TIMEOUT="${DEPLOY_WAIT_TIMEOUT:-300}"     # 헬스체크 대기 상한(초). backend start_period 90s + 여유
HISTORY="$DIR/deploy-history.log"
MIN_COMPOSE="2.30.0"                           # env_file format: raw

fail() { echo "deploy: 실패 — $*" >&2; exit 1; }
step() { echo; echo "== $*"; }

record() { # 결과 상태
    printf '%s backend=%s front=%s result=%s\n' "$(date '+%F %T %z')" "${BACKEND_TAG:-?}" "${FRONT_TAG:-?}" "$1" >> "$HISTORY"
}

diagnose() {
    echo >&2
    echo "---- 컨테이너 상태 ----" >&2
    "${COMPOSE[@]}" ps -a >&2 || true
    for s in backend front proxy; do
        echo "---- $s 최근 로그(50줄) ----" >&2
        "${COMPOSE[@]}" logs --no-color --tail=50 "$s" >&2 || true
    done
    cat >&2 <<EOF

더 볼 때:
  docker compose -f $DIR/compose.prod.yml ps -a
  docker compose -f $DIR/compose.prod.yml logs --tail=200 backend
  docker inspect --format '{{json .State.Health}}' plantly-backend-1
되돌릴 때: README 의 '롤백' (이전 태그는 $HISTORY)
EOF
}

# ---- 사전 점검 ----
step "사전 점검"
[ "$(id -u)" = 0 ] || fail "root 로 실행하세요(sudo) — /etc/plantly/backend.env 를 만들어야 합니다"
command -v docker >/dev/null || fail "docker 가 없습니다"
command -v aws >/dev/null || fail "aws CLI 가 없습니다"

ver="$(docker compose version --short 2>/dev/null)" || fail "docker compose 플러그인이 없습니다"
ver="${ver#v}"
[ "$(printf '%s\n%s\n' "$MIN_COMPOSE" "$ver" | sort -V | head -1)" = "$MIN_COMPOSE" ] \
    || fail "Docker Compose $MIN_COMPOSE 이상이 필요합니다(현재 $ver) — env_file 의 format: raw"

[ -f "$DIR/.env" ] || fail "$DIR/.env 가 없습니다(README 의 최초 셋업)"
# .env 는 비밀값이 아니므로 읽어도 된다. 필요한 값만 꺼낸다.
envval() { grep -E "^$1=" "$DIR/.env" | tail -1 | cut -d= -f2- | tr -d '\r'; }
ECR_REGISTRY="$(envval ECR_REGISTRY)"; BACKEND_TAG="$(envval BACKEND_TAG)"; FRONT_TAG="$(envval FRONT_TAG)"
for k in ECR_REGISTRY BACKEND_TAG FRONT_TAG ACME_EMAIL; do
    [ -n "$(envval "$k")" ] || fail ".env 에 $k 가 없거나 비었습니다"
done
echo "compose $ver / backend=$BACKEND_TAG front=$FRONT_TAG"

# ---- 비밀값 ----
step "비밀값 갱신(SSM → /etc/plantly/backend.env)"
bash "$DIR/scripts/fetch-env.sh" || fail "비밀값 갱신 실패 — 위 메시지 참고. 컨테이너는 바꾸지 않았습니다"

# ---- 설정 검사 ----
step "compose 설정 검사"
"${COMPOSE[@]}" config --quiet || fail "compose 설정 오류. 컨테이너는 바꾸지 않았습니다"

# ---- ECR ----
step "ECR 로그인"
# 비밀번호는 파이프로만 넘긴다(명령줄·화면에 남지 않는다).
aws ecr get-login-password --region "$REGION" \
    | docker login --username AWS --password-stdin "$ECR_REGISTRY" >/dev/null \
    || fail "ECR 로그인 실패 — EC2 역할의 ECR 권한을 확인하세요. 컨테이너는 바꾸지 않았습니다"

step "이미지 pull"
"${COMPOSE[@]}" pull || fail "이미지 pull 실패 — 태그가 ECR 에 있는지 확인하세요. 컨테이너는 바꾸지 않았습니다"

# ---- 기동 ----
step "기동(헬스체크 대기 상한 ${WAIT_TIMEOUT}s)"
if ! "${COMPOSE[@]}" up -d --wait --wait-timeout "$WAIT_TIMEOUT"; then
    record "FAILED"
    diagnose
    fail "기동 또는 헬스체크 실패(상한 ${WAIT_TIMEOUT}s). unhealthy 컨테이너는 자동으로 재시작되지 않습니다"
fi

record "OK"
step "완료"
"${COMPOSE[@]}" ps
echo "배포 기록: $HISTORY"
