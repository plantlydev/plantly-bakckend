# 운영 배포 (beta.plantly.co.kr)

EC2 한 대에서 Docker Compose 로 세 컨테이너를 띄운다. DB 는 RDS 다.

```
브라우저 ─80/443─▶ proxy (Caddy: TLS·접근 로그)
                      └▶ front (Next standalone :3000, rewrites /api·/oauth2·/login/oauth2)
                              └▶ backend (Spring :8080) ─▶ RDS
```

| 파일 | 어디서 | 하는 일 |
|---|---|---|
| `compose.prod.yml` | EC2 | 운영 compose. 외부 포트는 proxy 80·443 뿐 |
| `Caddyfile` | EC2 | 인증서 자동 발급·갱신, front 로 프록시, 접근 로그(인가 코드·state 제외) |
| `scripts/build-push.sh` | 개발 PC(Git Bash) | 두 저장소 HEAD 를 빌드해 ECR 에 올리고 태그를 알려 준다 |
| `scripts/fetch-env.sh` | EC2 | SSM `/plantly/prod/*` → `/etc/plantly/backend.env`(root 600) |
| `scripts/deploy.sh` | EC2 | 사전 점검 → 비밀값 → ECR 로그인 → pull → 기동·헬스 대기(상한) → 기록 |

이미지 자체는 각 저장소의 `Dockerfile` 이 정한다(백엔드: 이 저장소, 프론트: plantly-front).

---

## 꼭 같이 바꿔야 하는 값

| 여기 | 저기 | 어긋나면 |
|---|---|---|
| `compose.prod.yml` 네트워크 서브넷 `172.30.0.0/24` | 백엔드 `application-prod.properties` 의 `server.tomcat.remoteip.internal-proxies` | 부팅은 되지만 감사 로그 IP 가 Next 컨테이너 주소가 된다 |
| 백엔드 `app.upload.max-file-size`(기본 10MB) | 프론트 `next.config.ts` 의 `proxyClientMaxBodySize`(= 파일 상한 + 1MB) | 상한 근처 업로드가 빈 500 으로 실패한다 |
| 백엔드가 새로 필요로 하는 환경변수 | `scripts/fetch-env.sh` 의 `REQUIRED` 목록 + SSM 파라미터 | 목록에 없는 키는 파일에 들어가지 않는다 |

---

## 요구 사항

**EC2** (Amazon Linux 2023, t3 — x86-64)
- Docker Engine, **Docker Compose 2.30.0 이상**(`env_file` 의 `format: raw`. deploy.sh 가 버전을 확인하고 낮으면 멈춘다)
- AWS CLI v2, python3 (AL2023 기본 포함)

**개발 PC**: Docker Desktop, Git Bash, AWS CLI v2(ECR 푸시 권한), 인터넷(npm·Maven·Google Fonts — 프론트 빌드가 폰트를 받는다)

---

## 최초 셋업 (한 번)

### AWS
1. **VPC**: CIDR 이 `172.30.0.0/24`(compose 네트워크)와 겹치지 않을 것. 기본 VPC(172.31.0.0/16)는 괜찮다.
2. **보안 그룹**: EC2 인바운드는 80·443 만(관리 접속은 별도로 정한다). RDS 인바운드는 EC2 보안 그룹에서 오는 5432 만.
3. **탄력적 IP** 를 EC2 에 붙이고, DNS 에 `beta` A 레코드 → 그 IP. **첫 기동 전에** 넣어야 한다 — Caddy 가 이 이름으로 인증서를 받는다.
4. **ECR 저장소** `plantly-backend`, `plantly-front` (리전 ap-northeast-2, **태그 변경 불가(immutable)**).
5. **SSM 파라미터**(SecureString, 기본 키 aws/ssm) — 이름은 `/plantly/prod/<변수>`:
   `DB_URL` `DB_USERNAME` `DB_PASSWORD` `APP_BASE_URL`(= `https://beta.plantly.co.kr`) `NAVER_CLIENT_ID` `NAVER_CLIENT_SECRET`
   `GOOGLE_CLIENT_ID` `GOOGLE_CLIENT_SECRET` `NTS_SERVICE_KEY` `REJOIN_TRACE_KEY`
   값에 줄바꿈이 있으면 fetch-env.sh 가 거절한다. `$`·`#`·따옴표·공백은 그대로 전달된다(실측).
6. **IAM** — 아래 'IAM' 절.

### EC2
```bash
# Docker
sudo dnf install -y docker
sudo systemctl enable --now docker          # 재부팅 후 자동 시작 → 컨테이너는 restart: unless-stopped 로 다시 뜬다

# Compose 플러그인(AL2023 저장소에 없다). 2.30.0 이상 버전을 받는다
sudo mkdir -p /usr/local/lib/docker/cli-plugins
sudo curl -fsSL -o /usr/local/lib/docker/cli-plugins/docker-compose \
  https://github.com/docker/compose/releases/download/<버전>/docker-compose-linux-x86_64
sudo chmod +x /usr/local/lib/docker/cli-plugins/docker-compose
docker compose version

sudo mkdir -p /opt/plantly
```

### 배포 파일 올리기 (개발 PC → EC2, scp)
```bash
ssh <user>@<EC2> 'mkdir -p /tmp/plantly-deploy'
scp -r deploy/compose.prod.yml deploy/Caddyfile deploy/scripts <user>@<EC2>:/tmp/plantly-deploy/
# EC2 에서
sudo cp -r /tmp/plantly-deploy/* /opt/plantly/
```
`deploy/` 가 바뀔 때마다 같은 방법으로 다시 올린다. `.env` 와 `deploy-history.log` 는 EC2 에만 있다(덮어쓰지 않는다).

### `/opt/plantly/.env` (비밀값 아님)
```
ECR_REGISTRY=<계정ID>.dkr.ecr.ap-northeast-2.amazonaws.com
BACKEND_TAG=<build-push.sh 가 알려 준 값>
FRONT_TAG=<build-push.sh 가 알려 준 값>
ACME_EMAIL=<회사 관리 메일>
# 메모리 — 없으면 t3.medium 기본값
# BACKEND_MEM=2g
# FRONT_MEM=512m
# PROXY_MEM=256m
```

| 인스턴스 | BACKEND_MEM | FRONT_MEM | PROXY_MEM | OS·Docker 여유 |
|---|---|---|---|---|
| t3.medium (4GiB) — 기본값 | 2g | 512m | 256m | 약 1.2GiB |
| t3.small (2GiB) | 1g | 384m | 128m | 약 0.5GiB |

백엔드 힙은 이 한도의 70%다(이미지 `JAVA_OPTS=-XX:MaxRAMPercentage=70`). 2g 에서 최대 힙 1.4GiB 실측.

---

## 배포

```bash
# 1) 개발 PC — 두 저장소에서 배포할 커밋을 체크아웃한 상태로(백엔드 저장소 루트에서)
bash deploy/scripts/build-push.sh            # 또는 backend / front 하나만
#    → 마지막에 BACKEND_TAG=… FRONT_TAG=… 출력

# 2) EC2 — 태그를 바꾸고 배포
sudo vi /opt/plantly/.env                     # BACKEND_TAG / FRONT_TAG
cd /opt/plantly && sudo bash scripts/deploy.sh
```

- build-push.sh 는 **커밋된 HEAD 만** 빌드한다(`git archive`). 작업 중 변경·`.env*`·`application-local.properties` 는 이미지에 들어가지 않는다. 태그 = 짧은 SHA 7자리. ECR 에 이미 있는 태그는 건너뛴다.
- deploy.sh 는 매번 SSM 에서 비밀값을 다시 받는다. 비밀값만 바꿨을 때도 deploy.sh 를 돌리면 된다(바뀐 컨테이너만 다시 만든다).
- 결과는 `/opt/plantly/deploy-history.log` 에 한 줄씩 남는다: `시각 backend=<태그> front=<태그> result=OK|FAILED`.
- 백엔드를 교체하는 몇 초 동안 `/api` 는 500 이 난다(무중단 배포는 범위 밖). 화면(front)은 그대로 뜬다.

### 실패했을 때
deploy.sh 는 실패한 단계에서 멈추고 **종료 코드 1** 을 낸다. 뒤 단계는 실행하지 않는다.

| 멈춘 단계 | 컨테이너 | 볼 것 |
|---|---|---|
| 사전 점검 / 비밀값 / 설정 검사 / ECR 로그인 / pull | **바뀌지 않았다** | 출력된 메시지(어느 키가 없는지, 권한, 태그) |
| 기동·헬스 대기(`up --wait`, 상한 `DEPLOY_WAIT_TIMEOUT` 기본 300초) | 새 이미지로 바뀌었거나 바뀌는 중 | deploy.sh 가 자동 출력하는 컨테이너 상태와 서비스별 최근 로그 50줄 |

```bash
cd /opt/plantly
docker compose -f compose.prod.yml ps -a
docker compose -f compose.prod.yml logs --tail=200 backend     # front / proxy
docker inspect --format '{{json .State.Health}}' plantly-backend-1
```

**unhealthy 는 자동 재시작이 아니다.** `restart: unless-stopped` 는 프로세스가 끝났을 때만 다시 띄운다. 헬스체크가 실패해도
프로세스가 살아 있으면 Docker 는 그대로 둔다(실측: DB 응답이 없어 헬스체크가 통과하지 못하는 동안 재시작 0회).
deploy.sh 실패 후에는 사람이 보고 판단한다 — 원인을 고쳐 다시 배포하거나 아래 롤백.

---

## 롤백 (수동)

```bash
cd /opt/plantly
tail -n 20 deploy-history.log            # 마지막 result=OK 의 태그 확인
sudo vi .env                             # BACKEND_TAG / FRONT_TAG 를 그 값으로
sudo bash scripts/deploy.sh
```

**Flyway 마이그레이션이 들어 있던 배포는 이미지만 되돌려서는 복구되지 않는다.**
- 백엔드는 시작할 때 마이그레이션을 적용한다. 이미지를 되돌려도 DB 스키마는 새 버전 그대로다.
- 이전 이미지는 자기가 모르는 마이그레이션이 적용된 DB 를 만나면 Flyway 검증·Hibernate validate 에서 **기동이 실패할 수 있다.**
- 자동 DB 롤백은 없다. 그런 배포는 배포 전에 RDS 스냅샷을 찍어 두고, 되돌릴 때는 스냅샷 복구 또는 수동 SQL 을 계획한다.
- 마이그레이션이 없는 배포(`src/main/resources/db/migration` 변경 없음)는 위 절차로 되돌아간다(실측).

---

## 운영 메모

- **비밀값**: `/etc/plantly/backend.env` 는 root 600, 직접 고치지 않는다(다음 배포에 SSM 값으로 덮인다). 스크립트는 값을 출력하지 않는다 — 디버깅할 때도 `bash -x` 로 돌리지 않는다.
- **Caddyfile 을 바꿨으면**: 올린 뒤 `docker compose -f compose.prod.yml restart proxy`. HSTS 정책은 아래 'HSTS' 절.
- **인증서**: `caddy_data` 볼륨에 있다. 볼륨을 지우면 재발급을 받는데 Let's Encrypt 발급 횟수 한도에 걸릴 수 있다.
- **업로드 파일**: `uploads` 볼륨(EBS). S3 전환 전까지 백업은 EBS 스냅샷뿐이다. 컨테이너를 다시 만들거나 재부팅해도 남는다(실측).
- **로그**: 컨테이너마다 json-file 10MB × 5개로 회전. 접근 로그에서 인가 코드·state(요청 주소·Referer·응답 Location)는 지운다. Cookie·Set-Cookie 는 Caddy 가 REDACTED 로 가린다.
- **클라이언트 IP 위조 방어**는 네 가지가 함께 성립해야 한다: Caddy 가 외부 X-Forwarded-* 를 다시 씀(`trusted_proxies` 를 두지 않음) · Next 가 헤더를 그대로 전달 · 백엔드 internal-proxies = compose 서브넷 · **front·backend 에 ports 를 열지 않음**. 같은 서브넷 안(호스트 셸 포함)에서 백엔드로 직접 보낸 헤더는 믿는다.

---

## HSTS

**현재 정책 (2026-12-05 결정, 초기 운영 단계)**: `Strict-Transport-Security: max-age=86400`
— 1일, `includeSubDomains` 없음, `preload` 없음.

**어디서**: TLS 를 끝내는 Caddy(`Caddyfile` 의 `header` 블록) 한 곳. 백엔드는 Spring Security 의 HSTS 생성만 끄고
(`SecurityConfig`), 다른 보안 헤더(X-Content-Type-Options·X-Frame-Options 등)는 Spring 기본값 그대로다.
페이지(front)와 API(backend) 응답 모두 Caddy 를 거치므로 같은 헤더 하나가 붙는다(실측: 중복 없음).

**왜 보수적으로 시작하나**
- HSTS 는 브라우저가 `max-age` 동안 기억해 되돌릴 수 없다. 운영 초기에 인증서·도메인 설정을 바꿀 일이 생기면
  긴 값은 그 기간 내내 접속을 막는다. 1일이면 하루 안에 풀린다.
- `includeSubDomains` 는 12/21 루트 도메인(plantly.co.kr) 전환 뒤 **모든 서브도메인**에 HTTPS 를 강제한다.
  아직 HTTPS 가 없는 서브도메인이 있는지 확인되지 않았다.
- Spring 이 원래 붙이던 기본값(1년 + includeSubDomains)은 이 결정 없이 들어온 값이라 끈다
  (전달 헤더 처리 이후 요청이 https 로 보이면서 생겼다).

**재검토 (정식 출시 후 운영이 안정되면)**
- `max-age` 를 늘린다(예: 1주 → 1개월 → 1년 단계적으로).
- `includeSubDomains`: plantly.co.kr 의 모든 서브도메인(메일·기타 서비스 포함)이 HTTPS 로만 쓰이는지 확인한 뒤.
- `preload`: 1년 + includeSubDomains 가 전제이고, 등록 후 빼기 어렵다 — 필요할 때만.
- 바꿀 곳은 `Caddyfile` 한 곳뿐이다. 올린 뒤 `docker compose -f compose.prod.yml restart proxy`.

---

## IAM

**EC2 인스턴스 역할** — 비밀값 읽기와 이미지 받기만.
```json
{
  "Version": "2012-10-17",
  "Statement": [
    { "Sid": "ReadPlantlyProdParams", "Effect": "Allow",
      "Action": "ssm:GetParametersByPath",
      "Resource": [
        "arn:aws:ssm:ap-northeast-2:<계정ID>:parameter/plantly/prod",
        "arn:aws:ssm:ap-northeast-2:<계정ID>:parameter/plantly/prod/*"
      ] },
    { "Sid": "EcrAuth", "Effect": "Allow", "Action": "ecr:GetAuthorizationToken", "Resource": "*" },
    { "Sid": "EcrPull", "Effect": "Allow",
      "Action": ["ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer", "ecr:BatchCheckLayerAvailability"],
      "Resource": [
        "arn:aws:ecr:ap-northeast-2:<계정ID>:repository/plantly-backend",
        "arn:aws:ecr:ap-northeast-2:<계정ID>:repository/plantly-front"
      ] }
  ]
}
```
- SecureString 이 기본 키(aws/ssm)면 IAM 에 `kms:Decrypt` 를 따로 두지 않아도 된다(관리형 키의 키 정책이 SSM 경유 복호화를 허용). 고객 관리형 키로 바꾸면 그 키에 대한 `kms:Decrypt` 를 추가한다. — **EC2 에서 실측 대상**
- `ecr:GetAuthorizationToken` 은 리소스를 지정할 수 없는 API 라 `*` 다.

**개발 PC 배포 사용자** — ECR 푸시만.
```json
{
  "Version": "2012-10-17",
  "Statement": [
    { "Effect": "Allow", "Action": "ecr:GetAuthorizationToken", "Resource": "*" },
    { "Effect": "Allow",
      "Action": ["ecr:BatchCheckLayerAvailability", "ecr:InitiateLayerUpload", "ecr:UploadLayerPart",
                 "ecr:CompleteLayerUpload", "ecr:PutImage", "ecr:BatchGetImage", "ecr:DescribeImages"],
      "Resource": [
        "arn:aws:ecr:ap-northeast-2:<계정ID>:repository/plantly-backend",
        "arn:aws:ecr:ap-northeast-2:<계정ID>:repository/plantly-front"
      ] }
  ]
}
```
(`sts:GetCallerIdentity` 는 권한 없이 호출된다 — build-push.sh 가 계정 ID 를 알아낼 때 쓴다.)

---

## EC2 에서 확인할 것 (로컬 모사로는 확인할 수 없는 항목)

- [ ] 위 IAM 만으로 SSM 조회·ECR pull 이 되는지(특히 `GetParametersByPath` 리소스 표기, aws/ssm 키 복호화)
- [ ] DNS → Caddy 인증서 발급(Let's Encrypt), http → https 리다이렉트
- [ ] 네이버·구글 실제 로그인(콜백 = beta)
- [ ] 로그인 상태에서 업로드 경계값: 10MiB 이하 201, 초과 400 `FILE_TOO_LARGE`
- [ ] 감사 로그에 실제 공인 IP 가 남는지(Docker 의 포트 공개가 접속 IP 를 보존하는지)
- [ ] RDS 연결·Flyway, `created_at` KST
- [ ] EC2 재부팅 후 전부 자동 기동, 태그를 바꾼 롤백
- [ ] 실제 인스턴스에서 메모리 여유(`free -m`, `docker stats`)
