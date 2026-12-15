# 타종각 (Tajonggak)

[![Android CI](https://github.com/mksdr/tajonggak/actions/workflows/ci.yml/badge.svg)](https://github.com/mksdr/tajonggak/actions/workflows/ci.yml)
[![License: MPL 2.0](https://img.shields.io/badge/License-MPL_2.0-brightgreen.svg)](LICENSE)

지정한 시각과 요일에 맞춰 5초 동안 종소리를 울려 주는 Android 앱입니다. 집에서도 학교 시간표나 수능 시간표에 맞춰 생활하고 연습할 수 있도록 돕는 것을 목표로 합니다.

## 주요 기능

- **종소리 등록 및 관리**: 이름, 24시간제 시각, 반복 요일을 설정해 종소리를 추가하고 스위치로 개별 활성/비활성화하거나 삭제할 수 있습니다.
- **1회 및 매주 반복 지원**: 요일을 선택하지 않으면 가장 가까운 해당 시각에 한 번만 울린 뒤 자동으로 꺼지며, 요일을 선택하면 지정한 요일마다 매주 반복됩니다.
- **Room 영속 저장 및 예약 정합성 관리**: 종소리 목록과 예약 상태(예약 시각, 리비전, 예약 실패 사유·대기 시각)를 Room 데이터베이스(`bells.db`)에 저장하고, 리비전 검증과 60초 재생 허용 창을 통해 조기 수신·지연 만료·중복 재생을 방지합니다.
- **Doze 대응 및 재부팅 복구**: `AlarmManager.setAlarmClock`을 사용해 Doze 모드에서도 정시에 종소리가 울리도록 예약하며, 기기 재부팅(`BOOT_COMPLETED`)·시각/시간대 변경·권한 상태 변경 시 `BellReconcileJobService` 계열의 영속 `JobScheduler` 작업(`BellBootJobService`·`BellTimeChangeJobService`·`BellExactAlarmPermissionJobService`)으로 활성 종소리를 복구합니다.
- **포그라운드 서비스 기반 하이브리드 5초 알람 재생**: 알람 수신 후 `BellReceiver`에서 인계 보호 토큰과 함께 `mediaPlayback` 포그라운드 서비스(`BellPlaybackService`)로 인계하고, `BellPlaybackController`·`BellAudioPlayer`(`prepareAsync()` 기반)가 기기의 기본 알람음(불가 시 기본 벨소리)을 `USAGE_ALARM` 스트림으로 5초간 재생한 뒤 모든 활성·대기·정리 작업이 끝나면 자동 종료합니다.
- **정확한 알람 권한 관리**: Android 8–11(권한 불필요), Android 12/12L(`SCHEDULE_EXACT_ALARM`), Android 13+(`USE_EXACT_ALARM`)의 버전별 동작을 구분해 처리합니다. 권한 부족으로 예약에 실패한 종소리와 사용자가 직접 비활성화한 종소리·권한 외 실패 종소리를 구분해 저장하고, 설정 복귀·화면 재개·`ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` 브로드캐스트 수신 시 유효한 권한 부족 종소리만 안전하게 복구합니다.

## 재생 정책 및 플랫폼 제약

### 보장하는 재생 동작

- **후속 예정 시각 선점(Preempt)**: 재생 중이거나 대기 중인 알람의 `triggerAtMillis`(Room 저장값 기준)보다 더 늦은 예정 시각의 유효한 알람이 도착하면, 기존 `MediaPlayer`의 중단·해제가 완료된 뒤 새 알람을 바로 재생합니다. 밀려난 더 이른 대기 알람과 뒤늦게 도착한 더 이른 알람은 새 알람 재생을 지연시키지 않고 백그라운드에서 소리 없이 회차만 소비·정리합니다(1회성은 비활성화, 반복은 다음 회차 예약).
- **동일 예정 시각 순차 재생**: 같은 `triggerAtMillis`에 예약된 여러 알람은 서로 선점하지 않고, 이미 재생 중인 알람을 유지한 채 미재생 대기열을 `bellId` 오름차순으로 순차 재생합니다.
- **실제 재생 시작 기준 60초 허용 창**: 정상 대기 경로, 음원 준비(`prepareAsync`) 지연, `START_REDELIVER_INTENT` 재시작 경로 모두 회차 소비 뒤 `MediaPlayer.start()` 호출 직전(기본 알람음 및 벨소리 폴백 경로 포함)에 현재 시각이 `triggerAtMillis + 60초` 미만(`59,999ms`까지 허용, `60,000ms`부터 만료)인지 다시 확인해 유효할 때만 재생을 시작하며, 만료된 항목은 소리 없이 회차만 정리합니다. 유효한 시각에 시작한 재생은 후속 시각에 선점되지 않는 한 설정된 5초 동안 재생을 마칩니다.
- **무효·조기·중복 전달 방어**: 삭제·비활성화·리비전 불일치·조기 도착·만료 알람은 현재 재생을 선점하거나 대기열에 영향을 주지 않으며(조기 도착은 동일 회차 재예약), 이미 처리·대기·재생 중인 동일 `(id, revision)` 중복 전달은 무시합니다. 대기 중 수정·비활성화·삭제된 종소리는 재생 직전 Room 재검증에서 건너뜁니다.
- **인계 보호 및 오디오 폴백**: `BellReceiver`의 인계 시작부터 `BellPlaybackService` 수락까지 메모리 인계 토큰(모노토닉 TTL 포함)으로 `reconcile()`·시각 변경 재계산·중복 수신과의 경합을 방지합니다. 기본 알람음과 기본 벨소리를 모두 불러올 수 없거나 재생에 실패해도 서비스가 비정상 종료하지 않고 해당 회차만 정리합니다.
- **예정 시각 순서 상태 초기화**: 이미 처리한 최근 예정 시각(메모리 워터마크)은 기기 시각·시간대 변경(`recalculateForTimeChange()`), 기기 시각 역행 감지, 서비스 재시작(`START_REDELIVER_INTENT` / `START_FLAG_RETRY`) 및 프로세스 재시작 시 초기화됩니다.

### Android 플랫폼 제약상 보장할 수 없는 동작

- **프로세스 강제 종료 시 대기 회차 복구 및 소비 후 미재생**: 동일 회차의 중복 울림을 막는 at-most-once 정책상, 회차를 Room에서 소비한 직후 실제 오디오 출력 직전에 프로세스가 강제 종료되면 해당 회차가 울리지 않을 수 있습니다. 또한 대기열과 인계 보호·워터마크 상태는 프로세스 메모리에 존재하며, Android의 `START_REDELIVER_INTENT`는 프로세스 종료 시점에 대기 중이던 모든 다중 알람의 복구를 보장하지 않습니다.
- **백그라운드 실행 및 제조사 절전 제한**: Android 버전별 백그라운드 포그라운드 서비스 시작 제한, 권한 회수, 제조사의 공격적인 배터리 최적화·작업 강제 종료 환경에서는 `AlarmManager` 전달이 60초 창을 넘어 지연되거나 포그라운드 서비스 시작이 거부될 수 있습니다(시작 거부 시 1회성 비활성화 또는 반복 다음 회차 예약으로 고착을 방지합니다).
- **기기 오디오 환경 의존성 및 출력 지연**: 기기에 기본 알람음과 기본 벨소리가 모두 비어 있거나 오디오 장치 오류가 발생한 경우 소리를 재생할 수 없으며, 이 경우 회차만 정상 정리됩니다. 또한 `MediaPlayer.start()` 직전의 60초 창 재검증과 실제 스피커 음향 출력은 OS 스레드 스케줄링·오디오 파이프라인 특성상 원자적이지 않으므로 수 밀리초 수준의 지연이 개입할 수 있습니다.

## 기술 스택 및 요구 사양

| 항목 | 구성 |
| --- | --- |
| 패키지명 | `com.mksdr.tajonggak` |
| Android SDK | `minSdk 26` (Android 8.0) / `compileSdk 37` / `targetSdk 37` |
| 언어 | Kotlin `2.2.10` (Java 11 바이트코드 호환) |
| UI / Lifecycle | Jetpack Compose (BOM `2026.02.01`), Material 3, AndroidX Lifecycle `2.11.1` |
| 데이터 저장 | Room `2.8.5`, KSP `2.3.15` (스키마 내보내기: `app/schemas/`) |
| 빌드 도구 | Android Gradle Plugin `9.5.3`, Gradle `9.6.0` (Daemon JVM: JDK 25) |

## 프로젝트 구조

```text
.
├── .github/
│   └── workflows/
│       ├── ci.yml                       # Android 빌드·테스트·Lint
│       └── commit-messages.yml          # PR 커밋 메시지 검사
├── app/
│   ├── build.gradle.kts                 # 앱 모듈 Gradle·Room·KSP 설정
│   ├── schemas/                         # Room 데이터베이스 스키마 스냅샷
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   └── java/com/mksdr/tajonggak/
│       │       ├── BellApplication.kt       # Room DB 및 BellRepository 초기화
│       │       ├── MainActivity.kt          # 진입점 및 정확한 알람 설정 화면 연동
│       │       ├── BellScreen.kt            # Jetpack Compose 메인 UI 및 종소리 추가 다이얼로그
│       │       ├── BellViewModel.kt         # 화면 상태·권한 복구 대기열 및 순차 상태 갱신
│       │       ├── BellItem.kt              # UI 도메인 모델
│       │       ├── BellEntity.kt            # Room 엔티티 및 요일 비트마스크 변환
│       │       ├── BellDao.kt               # Room DAO
│       │       ├── BellDatabase.kt          # Room 데이터베이스 정의
│       │       ├── BellRepository.kt        # 알람 예약·소비·실패 처리 및 상태 복구(reconcile)
│       │       ├── BellScheduler.kt         # AlarmManager.setAlarmClock 예약/취소 및 다음 시각 계산
│       │       ├── ExactAlarmAccess.kt      # Android 버전별 정확한 알람 권한 정책 및 설정 인텐트 생성
│       │       ├── BellReceiver.kt          # 알람 수신 및 인계 보호 기반 재생 서비스 인계
│       │       ├── BellBootReceiver.kt      # 재부팅(BOOT_COMPLETED) 브로드캐스트 수신
│       │       ├── BellBootJobService.kt    # 재부팅 후 알람 복구 영속 JobService
│       │       ├── BellDeliveryRecoveryJobService.kt # 무음 회차 정리 실패 시 60초 이후 영속 복구 JobService
│       │       ├── BellReconcileJobService.kt # 백그라운드 예약 복구·재계산 공통 JobService
│       │       ├── BellTimeChangeReceiver.kt # 시각·시간대 변경 브로드캐스트 수신
│       │       ├── BellTimeChangeJobService.kt # 시각·시간대 변경 시 활성 예약 재계산 JobService
│       │       ├── BellExactAlarmPermissionReceiver.kt # 정확한 알람 권한 변경 브로드캐스트 수신
│       │       ├── BellExactAlarmPermissionJobService.kt # 권한 변경 후 백그라운드 복구 JobService
│       │       ├── BellAudioPlayer.kt       # 취소 가능한 prepareAsync() 기반 알람 오디오 재생기
│       │       ├── BellPlaybackController.kt # 하이브리드 동시·선점 재생 및 서비스 종료 상태 머신
│       │       ├── BellPlaybackService.kt   # mediaPlayback 포그라운드 서비스 기반 5초 재생
│       │       └── ui/theme/                # Material 3 색상·타이포그래피·테마
│       ├── test/                            # JVM 단위 테스트 (BellTimeTest, BellRepositoryUnitTest, BellPlaybackControllerTest, BellAudioPlayerTest 등)
│       └── androidTest/                     # Android 계측 테스트 (Room·Scheduler·JobService·ViewModel 테스트)
├── gradle/
│   ├── gradle-daemon-jvm.properties     # Gradle Daemon JVM(JDK 25) 설정
│   └── libs.versions.toml               # 의존성 버전 카탈로그
├── LICENSE                              # Mozilla Public License 2.0
├── README.md
└── ROADMAP.md
```

## 개발 환경 및 빌드

### 사전 요구 사항

- Android Studio 및 Android SDK Platform 37
- JDK 25 (`gradle/gradle-daemon-jvm.properties`와 Foojay Toolchain Resolver를 통해 Gradle Daemon JVM으로 지정됨)
- 로컬 Android SDK 경로가 설정된 `local.properties` (Android Studio에서 프로젝트를 열면 자동 생성됩니다)

### 저장소 클론

```bash
git clone https://github.com/mksdr/tajonggak.git
cd tajonggak
```

### 주요 Gradle 명령어

Windows PowerShell 환경에서는 `./gradlew` 대신 `.\gradlew.bat`를 사용하세요.

```bash
# 단위 테스트 실행
./gradlew testDebugUnitTest

# Android Lint 검사
./gradlew lintDebug

# Debug APK 빌드
./gradlew assembleDebug

# Release APK 빌드 (R8 최적화 포함)
./gradlew assembleRelease

# 계측 테스트 실행 (연결된 Android 기기 또는 에뮬레이터 필요)
./gradlew connectedDebugAndroidTest
```

## CI 워크플로

[`.github/workflows/ci.yml`](.github/workflows/ci.yml)은 `master` 브랜치에 대한 `push`·`pull_request`와 모든 브랜치에서의 수동 실행(`workflow_dispatch`) 시 아래 항목을 자동으로 검증합니다.

1. 단위 테스트 (`testDebugUnitTest`)
2. Android Lint (`lintDebug`)
3. Debug / Release 빌드 (`assembleDebug`, `assembleRelease`)

### 커밋 메시지

[`.github/workflows/commit-messages.yml`](.github/workflows/commit-messages.yml)은 PR을 열거나 다시 열 때, 그리고 PR 브랜치에 새 커밋을 푸시할 때 `pull_request` 이벤트로 실행됩니다.

커밋 제목은 `type(scope)!: 설명` 형식으로 작성합니다. 범위 `(scope)`와 호환성이 깨지는 변경을 표시하는 `!`는 선택 사항입니다. 예를 들어 `fix(auth): 로그인 오류 수정`은 유효합니다.

허용 유형은 `feat`, `fix`, `docs`, `test`, `refactor`, `perf`, `style`, `build`, `ci`, `chore`, `revert`입니다.

GitHub Actions의 **Conventional Commits** 검사는 PR에 포함된 커밋을 모두 검사합니다. 실패하면 로그에 표시된 커밋의 메시지를 수정하고 다시 푸시합니다. 부모가 둘 이상이고 제목이 Git의 기본 병합 메시지 형식과 일치하는 커밋은 예외입니다.

## 로드맵

향후 마일스톤과 개발 계획은 [ROADMAP.md](ROADMAP.md)에서 관리합니다.

## 라이선스

이 프로젝트는 [Mozilla Public License Version 2.0 (MPL-2.0)](LICENSE) 하에 배포됩니다. 자세한 내용은 [LICENSE](LICENSE) 파일을 참고하세요.
