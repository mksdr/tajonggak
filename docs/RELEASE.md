# 타종각 릴리스 운영

## 버전과 변경 이력

- 정식 버전은 [SemVer 2.0.0](https://semver.org/lang/ko/spec/v2.0.0.html)의 `MAJOR.MINOR.PATCH` 형식을 사용합니다. `versionName`은 Release Please가 갱신하는 [매니페스트](../.release-please-manifest.json)의 `.` 값입니다. 첫 Release PR 전의 빈 매니페스트에 한해 [Release Please 설정](../release-please-config.json)의 `initial-version`을 읽습니다. Release PR이 버전과 [CHANGELOG](../CHANGELOG.md)를 함께 갱신합니다.
- `versionCode = MAJOR × 1,000,000 + MINOR × 1,000 + PATCH`입니다. `MINOR`와 `PATCH`는 `0–999`, 계산 결과는 `1–2,100,000,000`입니다. 선행 0과 버전 접미사는 허용하지 않습니다. `0.1.0` → `1000`, `0.1.1` → `1001`, `0.1.999` → `1999`, `0.2.0` → `2000`입니다. 각 자릿수의 최대 증가 폭이 상위 자릿수의 한 단계보다 작아, 지원 범위에서는 버전 순서와 코드 순서가 같습니다. [Android 버전 관리](https://developer.android.com/studio/publish/versioning)
- 배포 채널이나 스토어를 도입할 때 기존 서명 인증서와 이미 배포한 최대 `versionCode`를 먼저 확인합니다. 같은 앱 ID의 업데이트라면 새 채널의 코드도 그 최댓값 이후에서 증가해야 합니다. 버전 접미사나 ABI별 APK 코드가 필요하면 사용 가능한 범위에서 새 매핑을 설계하고 채널 간 업데이트를 검증합니다.
- 일반 PR은 Conventional Commits 제목을 사용해 `master`에 squash merge합니다. squash 커밋 제목에도 `feat`, `fix`, `perf` 등의 의미를 유지합니다. `0.x`에서 `feat`와 `BREAKING CHANGE`는 minor, `fix`와 `perf`는 patch 후보입니다. `1.0.0` 전환은 호환성을 검토한 뒤 배포 정책을 별도 PR에서 갱신해야 합니다. `Release-As:`는 평상시 커밋에서 사용하지 않습니다.

## GitHub 최초 설정

설정을 준비하는 동안 `RELEASE_ENABLED` 변수는 비워 둡니다. Release 워크플로는 저장소의 `master`에서 이 변수가 `true`인 경우에만 작동합니다.

1. 계정의 **Settings → Developer settings → GitHub Apps**에서 웹훅을 비활성화한 비공개 GitHub App을 만들고, 이 저장소에만 설치합니다. 저장소 권한은 `Contents: Read and write`(봇 브랜치, 태그, Releases), `Pull requests: Read and write`(Release PR과 해당 PR의 라벨·댓글), `Workflows: Read and write`(승인 커밋의 Draft·태그 생성)입니다. `Metadata: Read`는 GitHub가 기본으로 부여합니다. 복구 중 `master`가 앞서가면 GitHub가 과거 커밋에 대한 릴리스 또는 참조 생성에 `Workflows: Write`를 요구할 수 있습니다. 이 권한은 승인 후 Draft 생성 및 태그·발행 토큰에만 요청합니다. 최종 발행 토큰은 `Contents: Write`와 `Workflows: Write`로 한정합니다. 예전 워크플로용으로 부여한 `Issues` 권한은 해당 토큰 설정 변경이 `master`에 반영된 뒤 App에서 제거할 수 있습니다. [GitHub App 인증](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/making-authenticated-api-requests-with-a-github-app-in-a-github-actions-workflow) · [댓글 API 권한](https://docs.github.com/en/rest/issues/comments#create-an-issue-comment) · [라벨 API 권한](https://docs.github.com/en/rest/issues/labels#add-labels-to-an-issue) · [릴리스 API 권한](https://docs.github.com/en/rest/releases/releases#create-a-release) · [Git 참조 API 권한](https://docs.github.com/en/rest/git/refs#create-a-reference)
2. **Settings → Secrets and variables → Actions**의 저장소 변수 `RELEASE_APP_CLIENT_ID`에 App의 Client ID를 입력합니다. 일반 Actions 토큰의 기본 권한은 읽기로 둡니다. App 설치 토큰이 Release PR을 열고 업데이트하면 두 `pull_request` 검사가 실행됩니다. [워크플로 이벤트와 토큰](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow#triggering-a-workflow-from-a-workflow)
3. **Settings → Rules → Rulesets → New branch ruleset**에서 `master`를 대상으로 활성화합니다. PR 필수, 강제 푸시 차단, 브랜치 삭제 제한과 필수 상태 검사 `Build, Test & Lint`, `Conventional Commits`를 설정합니다. 체크 출처를 지정할 수 있으면 GitHub Actions를 선택합니다. 체크가 검색되지 않으면 먼저 일반 PR에서 두 검사를 실행합니다. 1인 운영에서는 필수 타인 리뷰 수를 `0`으로 두고 개발자가 직접 병합합니다. 브랜치가 최신 상태여야 병합할 수 있게 설정하고, Release App을 `master` 우회 목록에 추가하지 않습니다. Release App의 `release-please--branches--master` 브랜치는 갱신할 수 있어야 합니다.
4. **New tag ruleset**에서 패턴 `v*`에 `Restrict creations`를 설정하고 Release App만 `Always allow` 우회 목록에 추가합니다. 같은 패턴에 별도의 활성 태그 ruleset을 만들어 `Restrict updates`와 `Restrict deletions`를 적용하고 우회 목록은 비워 둡니다. 두 규칙으로 App의 생성 권한과 배포 후 태그의 변경·삭제 보호를 독립적으로 적용합니다. GitHub의 **Settings → General → Releases**에서 불변 릴리스를 활성화하면 공개된 APK와 체크섬도 보호할 수 있습니다. [Ruleset 설정](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/creating-rulesets-for-a-repository) · [불변 릴리스 설정](https://docs.github.com/en/repositories/releasing-projects-on-github/enabling-immutable-releases-in-a-repository)
5. **Settings → Environments**에서 `android-release`를 만들고 배포 허용 브랜치를 `master`로 제한합니다. App이 발급한 PEM 전문은 환경 시크릿 `RELEASE_APP_PRIVATE_KEY`에 등록합니다. 아래 서명 정보도 같은 환경에 등록합니다. 배포 승인 시점은 Release PR 병합입니다. Ruleset과 환경 설정의 제공 범위는 저장소 공개 여부와 GitHub 플랜에 따라 달라집니다. [GitHub Actions 환경](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments)
6. **Issues → Labels** 또는 **Pull requests → Labels**에 `autorelease: pending`과 `autorelease: tagged`가 없으면 생성합니다. Release Please는 이 라벨로 병합 대기 및 처리된 PR을 구분합니다. [Release Please 라벨 문제 해결](https://github.com/googleapis/release-please-action/issues/1074)

### APK 서명 정보

기존 배포 이력이 있다면 보급된 APK의 인증서부터 확인합니다. 업데이트와 데이터를 보존해야 하는 설치본의 인증서가 확인되면 해당 키를 계속 사용할 수 있는지 검토합니다. 새 전용 키의 생성·등록이나 기존 설치본과의 호환성 단절은 개발자가 승인한 뒤 진행합니다. 전용 키와 암호는 접근이 제한된 위치에 보관하고 오프라인 백업의 복구 가능성을 점검합니다. GitHub App의 PEM과 APK 서명 키는 서로 다른 자격 증명입니다. [Android 앱 서명](https://developer.android.com/studio/publish/app-signing)

| `android-release` 설정 | 종류 | 값 |
| --- | --- | --- |
| `ANDROID_RELEASE_KEYSTORE_BASE64` | Secret | 승인된 전용 키 저장소 파일의 Base64 한 줄 |
| `ANDROID_RELEASE_STORE_PASSWORD` | Secret | 키 저장소 암호 |
| `ANDROID_RELEASE_KEY_ALIAS` | Secret | 서명 키 별칭 |
| `ANDROID_RELEASE_KEY_PASSWORD` | Secret | 서명 키 암호 |
| `ANDROID_RELEASE_SIGNER_SHA256` | Variable | 서명 인증서의 SHA-256 지문 64자리, 콜론 제거 |

기존 APK의 지문은 `apksigner verify --print-certs <APK>`로 확인합니다. 키 저장소의 SHA-256 지문은 `keytool -list -keystore <경로> -alias <별칭>`으로 확인할 수 있습니다. 암호는 프롬프트에서 입력합니다. 키 파일·Base64·암호는 보호된 환경 시크릿에 등록하고 저장소, Actions 로그, 아티팩트에 남기지 않습니다. [apksigner](https://developer.android.com/tools/apksigner) · [keytool](https://docs.oracle.com/en/java/javase/25/docs/specs/man/keytool.html#list)

## 첫 배포와 반복 절차

1. 초기 저장소에는 릴리스 태그가 없고 매니페스트는 `{}`입니다. `initial-version: 0.1.0`은 Release Please가 이전 릴리스를 찾지 못했을 때 제안할 버전입니다. `bootstrap-sha`는 생략했으므로 첫 PR은 `master`의 초기 이력부터 Release Please가 인식하는 변경 사항을 모읍니다. 현재 기능 커밋인 #4–#11이 첫 변경 이력에 반영되는지 확인합니다. 도구는 기본 공개 섹션에 포함되는 커밋과 호환성 변경을 기재하므로 예전 비표준 제목, `ci` 및 `chore`처럼 숨겨진 섹션의 커밋은 빠질 수 있습니다. [Release Please 초기화](https://github.com/googleapis/release-please/blob/v17.12.0/docs/manifest-releaser.md#bootstrapping)
2. 설정을 마치면 저장소 변수 `RELEASE_ENABLED=true`를 등록하고 **Actions → Android Release → Run workflow**에서 `master`와 빈 `retry_tag`로 실행합니다. 이후에는 `master` 푸시가 실행을 시작합니다. Release Please의 `simple` 전략은 앱 매니페스트와 `CHANGELOG.md`를 갱신합니다. 선택 사항인 `version.txt`는 이 저장소에서 사용하지 않습니다.
3. [첫 배포 점검 항목](../ROADMAP.md#첫-배포-범위)을 완료한 뒤 `chore(master): release 0.1.0` PR을 검토합니다. 자동 생성 커밋도 같은 Conventional Commits 형식입니다. 버전과 변경 이력, 두 필수 CI 체크, 아래 유지보수 항목을 확인한 뒤 PR 제목과 본문을 유지하고 직접 squash merge합니다. **이 병합이 배포 승인입니다.**
4. [Android Release](../.github/workflows/release.yml)가 Release Please로 해당 병합 커밋과 버전을 가리키는 Draft를 만듭니다. 같은 실행에서 그 커밋의 테스트와 Debug·Release Lint, R8 빌드를 다시 수행합니다. 배포 작업은 `zipalign`과 `apksigner verify`를 실행하고 서명 인증서, 앱 ID와 APK 버전을 확인합니다.
5. GitHub가 반환한 두 첨부 파일의 SHA-256이 로컬 파일과 일치하면 Release Please가 지정한 `v0.1.0` 태그를 병합 커밋에 생성하고 Draft를 공개합니다. 배포 파일은 `tajonggak-v0.1.0.apk` 및 `tajonggak-v0.1.0.apk.sha256`입니다. 파일을 받은 뒤 같은 디렉터리에서 `sha256sum -c tajonggak-v0.1.0.apk.sha256`으로 검사합니다. Windows에서는 `Get-FileHash .\tajonggak-v0.1.0.apk -Algorithm SHA256`의 결과를 `.sha256` 첫 필드와 비교합니다.

## 장애 복구

- **Release PR의 검사가 실행되지 않음**. App 설치 범위와 토큰 권한, `master` 대상, 두 `pull_request` 트리거를 확인합니다. PR의 봇 작성자 및 `Build, Test & Lint`, `Conventional Commits`의 실제 실행을 확인한 뒤 병합합니다.
- **Draft 생성 전 실패**. 권한과 실행 로그를 확인한 뒤 `master`에서 `retry_tag`를 비워 재실행합니다. Release Please가 병합된 PR을 찾을 수 있도록 제목·본문과 `autorelease: pending` 라벨을 확인합니다. Draft 생성 성공 후 라벨 처리 실패로 실행이 중단됐으면 Draft 복구 절차를 사용하고 PR의 라벨 상태도 점검합니다.
- **Draft가 남음**. 실패한 실행 로그와 Draft의 태그, 대상 SHA를 먼저 확인합니다. 시크릿 누락·일시적 오류를 해결한 뒤 `master`에서 `retry_tag`에 `v0.1.0`과 같은 정확한 태그를 넣어 워크플로를 실행합니다. 같은 병합 커밋을 다시 검증·빌드하고, 기존 APK와 체크섬이 있으면 그 두 파일만 교체합니다. 공개 직전 실패로 같은 SHA의 태그가 이미 생겼다면 재사용합니다. 상이한 태그·예상 밖 첨부 파일·이미 공개된 릴리스는 실행을 중단하므로 관리 화면에서 원인을 확인합니다. 미완료 Draft가 있는 동안에는 다음 Release PR이 생성되지 않습니다.
- **승인 커밋 수정이 필요함**. `RELEASE_ENABLED`를 내려 자동 실행을 멈춥니다. 태그가 없는 단계에서는 개발자가 Draft를 확인하고 제거한 뒤 별도 PR로 원인을 수정하고, 매니페스트와 CHANGELOG의 미배포 항목을 마지막 공개 상태(첫 릴리스 전이라면 매니페스트 `{}`)로 복원할 수 있습니다. 이전 Release PR에 `autorelease: pending`이 남았으면 제거합니다. 다시 활성화한 뒤 새 Release PR과 두 필수 검사를 확인합니다. 태그가 이미 존재하면 해당 SHA와 Draft를 보존하고, 중단한 버전의 상태와 후속 버전 승인 절차를 검토합니다.
- **공개 후 결함**. 수정 또는 되돌리기 PR로 더 높은 패치 버전을 배포합니다. 기존 태그, 서명 키와 배포 파일의 바이트를 보존합니다. DB 스키마가 올라갔다면 이전 APK 덮어쓰기가 아니라 현재 스키마를 읽을 수 있는 수정 버전으로 복구합니다.

## 업데이트 및 데이터 보존 점검

기존 로컬 설치본의 `versionName=1.0`, `versionCode=1`에서 `0.1.0`·`1000`으로 바뀌어도 Android가 비교하는 `versionCode`는 증가합니다. 앱 ID `com.mksdr.tajonggak`와 서명 인증서가 같으면 버전 변경만으로 재설치할 필요가 없습니다. Android Studio의 Debug APK와 다른 전용 인증서로 서명한 정식 APK 간에는 덮어쓰기가 거부됩니다. 무서명 APK는 설치할 수 없습니다. 다른 인증서로 전환할 때는 기존 설치의 데이터 보존 방안을 먼저 확인하고, 재설치가 승인된 경우에만 기존 앱을 제거합니다. 제거하면 앱 내부 DB·설정·파일이 삭제될 수 있습니다. 클라우드 백업은 `audio_assets/`를 제외합니다. [Android 업데이트 조건](https://developer.android.com/google/play/app-updates) · [타종각 백업 정책](../README.md#오디오-파일-내부-저장-및-백업-정책)

- [ ] 이전 서명 APK와 후보 APK에 `apksigner verify --print-certs`를 실행해 지문을 비교합니다. 대표 테스트 기기에 이전 APK와 테스트 데이터를 준비하고 `adb install -r <후보 APK>`로 인플레이스 업데이트합니다. 최초 전용 키를 사용하는 경우에는 별도 기기나 테스트 프로필에서 신규 설치도 점검합니다.
- [ ] 기존 Room v1·v2 데이터의 v3 이전을 계측 테스트로 검증합니다. SDK가 준비된 Android 기기 또는 에뮬레이터에서 `./gradlew connectedDebugAndroidTest`를 실행합니다. `BellRepositoryTest`에는 v1→v2와 v2→v3의 데이터 보존 테스트가 있습니다. 대표 v1 DB로 최신 앱을 열어 v1→v3 연속 경로도 확인합니다. 스키마 변경 시 `app/schemas/`에 새 버전 JSON을 커밋하고, 기존 스키마 파일과 명시적 비파괴 마이그레이션 경로를 보존합니다.
- [ ] 업데이트 뒤 종소리 이름·시각·요일, 활성 상태·음원 연결·음량, 앱 설정, `audio_assets/`의 실제 파일을 확인합니다. 앱 재실행·기기 재부팅 뒤 예약 복구와 정확한 알람 권한 상태를 확인합니다. 삭제 후 복원 또는 기기 이전이 필요한 경우, [실기기 체크리스트](../README.md#수동-테스트-체크리스트-실기기-검증-항목)의 폴백 및 백업 항목도 확인합니다.
- [ ] Gradle·AGP·SDK·외부 Actions를 갱신할 때 무서명 `assembleRelease`, Release Lint, R8 `optimization`·`keepRules` 적용, 서명 검증을 다시 확인합니다. 외부 액션은 검토한 릴리스의 전체 커밋 SHA로 고정합니다.
