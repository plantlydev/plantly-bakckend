#!/usr/bin/env bash
# [개발 PC, Git Bash] 백엔드·프론트 운영 이미지를 빌드해 ECR 에 올린다.
#   bash deploy/scripts/build-push.sh            # 둘 다
#   bash deploy/scripts/build-push.sh backend    # 하나만(front 도 가능)
#
# - 각 저장소의 커밋된 HEAD 를 git archive 로 꺼내 빌드한다. 커밋하지 않은 변경·gitignore 대상(.env 등)은 들어가지 않는다.
# - 태그 = 그 저장소 HEAD 의 짧은 SHA(7자리). ECR 저장소는 태그 덮어쓰기 금지(immutable)라 이미 있는 태그는 건너뛴다.
# - 끝에 EC2 의 /opt/plantly/.env 에 넣을 BACKEND_TAG·FRONT_TAG 를 출력한다.
# - 필요: docker(BuildKit), git, aws CLI v2(ECR 푸시 권한 — README 'IAM'), 인터넷(npm·Maven·Google Fonts)
# - 저장소 위치: 백엔드 = 이 스크립트의 저장소, 프론트 = 같은 상위 폴더의 plantly-front (FRONT_DIR 로 바꿀 수 있다)
set -euo pipefail
set +x

REGION="${AWS_REGION:-ap-northeast-2}"
PLATFORM="linux/amd64"   # EC2 t3(x86-64)
BACKEND_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
FRONT_DIR="${FRONT_DIR:-$BACKEND_DIR/../plantly-front}"
TARGET="${1:-all}"

fail() { echo "build-push: 실패 — $*" >&2; exit 1; }

case "$TARGET" in all|backend|front) ;; *) fail "인자는 all|backend|front 중 하나입니다(받은 값: $TARGET)";; esac
command -v docker >/dev/null || fail "docker 가 없습니다"
command -v aws >/dev/null || fail "aws CLI 가 없습니다"
docker info >/dev/null 2>&1 || fail "Docker 데몬에 연결할 수 없습니다(Docker Desktop 실행 여부)"

if [ -z "${ECR_REGISTRY:-}" ]; then
    ACCOUNT="$(aws sts get-caller-identity --query Account --output text)" || fail "AWS 자격증명 확인 실패(aws configure / 프로필)"
    ECR_REGISTRY="$ACCOUNT.dkr.ecr.$REGION.amazonaws.com"
fi

echo "== ECR 로그인 ($ECR_REGISTRY)"
aws ecr get-login-password --region "$REGION" \
    | docker login --username AWS --password-stdin "$ECR_REGISTRY" >/dev/null \
    || fail "ECR 로그인 실패"

TAG_backend=""
TAG_front=""

# build_push <이름> <저장소 경로> → 태그를 TAG_<이름> 에 남긴다
build_push() {
    local name="$1" dir="$2" repo="plantly-$1"
    # .git 디렉터리 존재로 보지 않는다 — worktree 에서는 .git 이 파일이다.
    git -C "$dir" rev-parse --is-inside-work-tree >/dev/null 2>&1 || fail "$name 저장소가 없습니다: $dir"
    local tag; tag="$(git -C "$dir" rev-parse --short=7 HEAD)"
    local image="$ECR_REGISTRY/$repo:$tag"

    echo
    echo "== $name: $(git -C "$dir" log -1 --format='%h %s' HEAD)"
    if [ -n "$(git -C "$dir" status --porcelain --untracked-files=no)" ]; then
        echo "   주의: 커밋하지 않은 변경이 있습니다 — 이미지에는 들어가지 않습니다(HEAD 기준 빌드)"
    fi
    if [ -z "$(git -C "$dir" branch -r --contains HEAD 2>/dev/null)" ]; then
        echo "   주의: HEAD 가 원격 브랜치에 없습니다(push 전 커밋) — 운영 태그가 원격에서 추적되지 않을 수 있습니다"
    fi

    if aws ecr describe-images --region "$REGION" --repository-name "$repo" --image-ids imageTag="$tag" >/dev/null 2>&1; then
        echo "   $image 는 이미 ECR 에 있습니다 — 빌드·푸시를 건너뜁니다"
    else
        # core.autocrlf=false: 저장소에 들어 있는 그대로(LF) 꺼낸다. Windows 체크아웃의 CRLF 가 이미지에 섞이지 않는다.
        git -C "$dir" -c core.autocrlf=false archive --format=tar HEAD \
            | docker build --platform "$PLATFORM" -t "$image" - \
            || fail "$name 빌드 실패"
        docker push "$image" || fail "$name 푸시 실패"
    fi
    printf -v "TAG_$name" '%s' "$tag"
}

[ "$TARGET" = front ]   || build_push backend "$BACKEND_DIR"
[ "$TARGET" = backend ] || build_push front "$FRONT_DIR"

echo
echo "== EC2 /opt/plantly/.env 에 넣을 값"
[ "$TARGET" = front ]   || echo "BACKEND_TAG=$TAG_backend"
[ "$TARGET" = backend ] || echo "FRONT_TAG=$TAG_front"
echo "(ECR_REGISTRY=$ECR_REGISTRY)"
