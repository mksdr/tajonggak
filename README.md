# 타종각 (Tajonggak)

[![Android CI](https://github.com/mksdr/tajonggak/actions/workflows/ci.yml/badge.svg)](https://github.com/mksdr/tajonggak/actions/workflows/ci.yml)
[![License: MPL 2.0](https://img.shields.io/badge/License-MPL_2.0-brightgreen.svg)](LICENSE)

지정한 시각과 요일에 맞춰 5초 동안 종소리를 울려 주는 경량 Android 앱입니다.

## 주요 기능

- **종소리 등록 및 관리**: 이름, 24시간제 시각, 반복 요일을 설정해 종소리를 추가하고 스위치로 개별 활성/비활성화하거나 삭제할 수 있습니다.
- **1회 및 매주 반복 지원**: 요일을 선택하지 않으면 가장 가까운 해당 시각에 한 번만 울린 뒤 자동으로 꺼지며, 요일을 선택하면 지정한 요일마다 매주 반복됩니다.
- **5초 알람 재생**: 예약된 시각에 기기의 기본 알람음(알람음을 불러올 수 없는 경우 기본 벨소리)을 알람 오디오 스트림(`USAGE_ALARM`)으로 5초간 재생한 뒤 자동 종료합니다.
- **정확한 알람 권한 안내**: Android 12(API 31) 이상에서 `SCHEDULE_EXACT_ALARM` 권한이 비활성화되어 있으면 설정 화면 이동을 안내하고, 권한 허용 후 대기 중인 종소리 예약을 이어갑니다.

## 기술 스택 및 요구 사양

| 항목 | 구성 |
| --- | --- |
| 패키지명 | `com.mksdr.tajonggak` |
| Android SDK | `minSdk 26` (Android 8.0) / `compileSdk 37` / `targetSdk 37` |
| 언어 | Kotlin `2.2.10` (Java 11 바이트코드 호환) |
| UI | Jetpack Compose (BOM `2026.02.01`), Material 3 |
| 빌드 도구 | Android Gradle Plugin `9.5.3`, Gradle `9.6.0` (Daemon JVM: JDK 25) |

## 프로젝트 구조

```text
.
├── .github/
│   └── workflows/
│       └── ci.yml                 # GitHub Actions CI 워크플로
├── app/
│   ├── build.gradle.kts           # 앱 모듈 Gradle 설정
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   └── java/com/mksdr/tajonggak/
│       │       ├── MainActivity.kt    # 진입점 및 정확한 알람 설정 화면 연동
│       │       ├── BellScreen.kt      # Jetpack Compose 메인 UI 및 종소리 추가 다이얼로그
│       │       ├── BellViewModel.kt   # 화면 상태 및 종소리 추가/토글/삭제 제어
│       │       ├── BellItem.kt        # 종소리 데이터 모델 및 저장소
│       │       ├── BellScheduler.kt   # AlarmManager 기반 예약/취소 및 다음 시각 계산
│       │       ├── BellReceiver.kt    # 알람 수신 및 5초 종소리 재생
│       │       └── ui/theme/          # Material 3 색상·타이포그래피·테마
│       ├── test/                      # JVM 단위 테스트
│       └── androidTest/               # Android 계측 테스트
├── gradle/
│   ├── gradle-daemon-jvm.properties   # Gradle Daemon JVM(JDK 25) 설정
│   └── libs.versions.toml             # 의존성 버전 카탈로그
├── LICENSE                            # Mozilla Public License 2.0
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
```

## CI 워크플로

[`.github/workflows/ci.yml`](.github/workflows/ci.yml)은 `master` 브랜치에 대한 `push`, `pull_request` 및 수동 실행(`workflow_dispatch`) 시 아래 항목을 자동으로 검증합니다.

1. 단위 테스트 (`testDebugUnitTest`)
2. Android Lint (`lintDebug`)
3. Debug / Release 빌드 (`assembleDebug`, `assembleRelease`)

## 로드맵

향후 마일스톤과 개발 계획은 [ROADMAP.md](ROADMAP.md)에서 관리합니다.

## 라이선스

이 프로젝트는 [Mozilla Public License Version 2.0 (MPL-2.0)](LICENSE) 하에 배포됩니다. 자세한 내용은 [LICENSE](LICENSE) 파일을 참고하세요.
