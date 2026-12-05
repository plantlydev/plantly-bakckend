#!/usr/bin/env bash
# [EC2] SSM Parameter Store(/plantly/prod/*)에서 백엔드 비밀값을 읽어 /etc/plantly/backend.env 를 만든다.
#   sudo bash scripts/fetch-env.sh        (보통은 deploy.sh 가 부른다)
#
# - 필요: aws CLI v2, python3(Amazon Linux 2023 기본 포함), root(파일 소유자·권한 때문)
# - 파라미터 이름의 마지막 부분이 변수 이름이다: /plantly/prod/DB_URL → DB_URL
# - 아래 REQUIRED 에 있는 키만 쓴다. 하나라도 없거나 비었거나 줄바꿈·NUL 이 들어 있으면 파일을 바꾸지 않고 실패한다.
#   목록에 없는 키는 이름만 알리고 건너뛴다(새 환경변수를 추가하면 여기 목록도 늘린다).
# - 값은 어디에도 출력하지 않는다. 오류 메시지에는 키 이름만 나온다. set -x 로 실행하지 않는다.
# - 결과 파일은 root:root 600. 임시 파일에 쓴 뒤 한 번에 바꿔치기하므로 실패해도 이전 파일이 남는다.
set -euo pipefail
set +x

REGION="${AWS_REGION:-ap-northeast-2}"
SSM_PATH="${PLANTLY_SSM_PATH:-/plantly/prod/}"
OUT="${PLANTLY_ENV_FILE:-/etc/plantly/backend.env}"
REQUIRED=(DB_URL DB_USERNAME DB_PASSWORD APP_BASE_URL NAVER_CLIENT_ID NAVER_CLIENT_SECRET
          GOOGLE_CLIENT_ID GOOGLE_CLIENT_SECRET NTS_SERVICE_KEY REJOIN_TRACE_KEY)

fail() { echo "fetch-env: $*" >&2; exit 1; }

command -v aws >/dev/null || fail "aws CLI 가 없습니다"
command -v python3 >/dev/null || fail "python3 가 없습니다"
[ "$(id -u)" = 0 ] || [ -n "${PLANTLY_ALLOW_NON_ROOT:-}" ] || fail "root 로 실행하세요(sudo). 결과 파일을 root 600 으로 만들어야 합니다"

umask 077
mkdir -p "$(dirname "$OUT")"
TMP_JSON="$(mktemp)"
trap 'rm -f "$TMP_JSON"' EXIT

# 응답(값 포함)은 화면이 아니라 600 임시 파일로만 받는다. aws 오류 메시지에는 값이 들어가지 않는다.
if ! aws ssm get-parameters-by-path --region "$REGION" --path "$SSM_PATH" --with-decryption \
        --query 'Parameters[].{n:Name,v:Value}' --output json > "$TMP_JSON"; then
    fail "SSM 조회 실패(경로 $SSM_PATH, 리전 $REGION). EC2 역할 권한과 경로를 확인하세요"
fi

# 검증과 쓰기는 python 이 한다 — 셸 변수에 값을 담지 않는다(트레이스·오류 메시지로 새는 길을 없앤다).
python3 - "$TMP_JSON" "$OUT" "$SSM_PATH" "${REQUIRED[@]}" <<'PY'
import json, os, re, sys, tempfile

src, out, path, required = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4:]

def fail(msg):
    print("fetch-env: " + msg, file=sys.stderr)
    sys.exit(1)

try:
    with open(src, encoding="utf-8") as f:
        items = json.load(f)
except Exception:
    fail("SSM 응답을 읽지 못했습니다")

values, unknown = {}, []
for item in items or []:
    name = item.get("n", "")
    key = name[len(path):] if name.startswith(path) else name.rsplit("/", 1)[-1]
    if key in required:
        values[key] = item.get("v")
    else:
        unknown.append(key)

missing = [k for k in required if k not in values]
empty = [k for k in required if k in values and (values[k] is None or values[k].strip() == "")]
# env 파일은 한 줄에 KEY=값 하나다. 줄바꿈이 들어가면 다음 줄이 다른 변수로 읽힌다.
broken = [k for k in required if k in values and values[k] and re.search(r"[\r\n\x00]", values[k])]

problems = []
if missing: problems.append("없음: " + ", ".join(missing))
if empty:   problems.append("빈 값: " + ", ".join(empty))
if broken:  problems.append("줄바꿈/NUL 포함(거절): " + ", ".join(broken))
if problems:
    fail("비밀값 검증 실패 — " + " / ".join(problems) + f" (경로 {path}). 파일은 바꾸지 않았습니다")

if unknown:
    print("fetch-env: 목록에 없어 건너뛴 키: " + ", ".join(sorted(unknown)), file=sys.stderr)

directory = os.path.dirname(out) or "."
fd, tmp = tempfile.mkstemp(prefix=".backend.env.", dir=directory)
try:
    with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as f:
        f.write("# scripts/fetch-env.sh 가 SSM " + path + " 에서 만든 파일. 직접 고치지 않는다(다음 배포에 덮인다).\n")
        for k in required:
            f.write(f"{k}={values[k]}\n")
    os.chmod(tmp, 0o600)
    os.replace(tmp, out)
except Exception:
    try: os.unlink(tmp)
    except OSError: pass
    fail("파일을 쓰지 못했습니다: " + out)

print(f"fetch-env: {out} 갱신(키 {len(required)}개)")
PY
