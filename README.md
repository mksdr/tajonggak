# 타종각 (Tajonggak)

[![Android CI](https://github.com/mksdr/tajonggak/actions/workflows/ci.yml/badge.svg)](https://github.com/mksdr/tajonggak/actions/workflows/ci.yml)
[![License: MPL 2.0](https://img.shields.io/badge/License-MPL_2.0-brightgreen.svg)](LICENSE)

지정한 시각과 요일에 맞춰 종소리를 울려 주는 Android 앱입니다. 기본 알람음(5초)뿐만 아니라 기기의 오디오 파일을 가져와 원하는 구간(최대 5분)만 설정하고 종소리별 음량까지 지정해 집에서도 학교 시간표나 시험 시간표에 맞춰 생활하고 연습할 수 있도록 돕습니다.

## 주요 기능

- **종소리 등록 및 관리**: 이름, 24시간제 시각, 반복 요일, 음원, 개별 음량(0~100%)을 설정해 종소리를 추가·편집하고 스위치로 개별 활성/비활성화하거나 삭제할 수 있습니다.
- **종소리 폴더**는 홈의 `폴더` 버튼에서 열 수 있습니다. 폴더를 만들거나 이름을 변경하고 삭제할 수 있으며, 폴더별 종소리와 `미분류`를 볼 수 있습니다. 종소리 카드의 `폴더로 이동`에서 목적지를 선택하세요. 폴더 수와 폴더당 종소리 수에는 앱에서 정한 제한이 없습니다.
- **1회 및 매주 반복 지원**: 요일을 선택하지 않으면 가장 가까운 해당 시각에 한 번만 울린 뒤 자동으로 꺼지며, 요일을 선택하면 지정한 요일마다 매주 반복됩니다.
- **사용자 지정 음원 가져오기(SAF) 및 0.1초 단위 구간 편집**:
  - 별도의 외부 저장소 권한 없이 Android Storage Access Framework(`ActivityResultContracts.OpenDocument`, `audio/*`)로 기기의 오디오 파일을 앱 내부 저장소로 가져옵니다.
  - 파일 복사 및 메타데이터 검증이 끝나면 즉시 음원 편집 화면이 열리며, 기존 음원도 음원 라이브러리에서 언제든 이름과 재생 구간을 재편집할 수 있습니다.
  - **재생 시작 위치**(기본 `0.0초`)와 **재생 지속 시간**(기본 `min(5.0초, 남은 길이)`, **최대 5분 / `300.0초`** 또는 남은 길이 중 작은 값)을 **0.1초(`100ms`) 단위** 슬라이더, `-0.1` / `+0.1` 미세 조정 버튼, 또는 직접 입력(`초` 또는 `분:초`, 예: `12.3`, `01:30.5`)으로 설정할 수 있습니다.
  - 저장 전 설정 구간을 **미리 듣기/중지**로 확인할 수 있으며, 가져오기 직후 편집을 취소하면 복사된 임시 파일이 즉시 정리됩니다.
- **음원 라이브러리 및 종소리별 음원·개별 음량 설정**:
  - 상단 바의 `음원 관리`에서 등록된 음원의 목록, 재생 길이·구간, 파일 유실 상태를 확인하고 추가·편집·미리 듣기·삭제할 수 있습니다.
  - 여러 종소리가 하나의 음원을 공유할 수 있으며, 사용 중인 음원을 삭제할 때는 영향을 받는 종소리 목록을 먼저 안내하고 확인 후 삭제합니다. 삭제가 확정되면 해당 종소리들은 시스템 기본 알람음으로 전환되며 개별 음량과 예약 상태는 유지됩니다.
  - 종소리 추가/편집 다이얼로그에서 `시스템 기본 알람음 · 5초` 또는 저장된 사용자 지정 음원을 선택하거나 새 음원을 바로 가져올 수 있습니다.
  - 종소리마다 **0~100% 개별 음량**(기본 100%)을 설정할 수 있습니다. 개별 음량은 시스템 기본 알람음과 사용자 지정 음원 모두에 동일하게 적용되며, 지각 곡선(`gain = (volume / 100)²`)으로 변환해 `MediaPlayer.setVolume()`에 반영합니다. **0% 무음** 설정도 허용되며 예약 시각에 소리 없이 회차가 정상 진행됩니다.
- **Room 데이터베이스**(`bells.db`, v4)에 종소리 목록과 예약 상태(예약 시각, 리비전, 예약 실패 사유·대기 시각, 연결 음원 ID, 개별 음량), 음원 메타데이터, 폴더를 저장합니다. 리비전 검증과 60초 재생 허용 창을 통해 조기 수신·지연 만료·중복 재생을 방지합니다.
- **Doze 대응 및 재부팅 복구**: `AlarmManager.setAlarmClock`을 사용해 Doze 모드에서도 정시에 종소리가 울리도록 예약하며, 기기 재부팅(`BOOT_COMPLETED`)·시각/시간대 변경·권한 상태 변경 시 `BellReconcileJobService` 계열의 영속 `JobScheduler` 작업(`BellBootJobService`·`BellTimeChangeJobService`·`BellExactAlarmPermissionJobService`)으로 활성 종소리를 복구합니다.
- **포그라운드 서비스 기반 하이브리드 알람 재생**: 알람 수신 후 `BellReceiver`에서 인계 보호 토큰과 함께 `mediaPlayback` 포그라운드 서비스(`BellPlaybackService`)로 인계하고, `BellPlaybackController`·`BellAudioPlayer`(`prepareAsync()` 기반)가 `USAGE_ALARM` 스트림으로 설정된 음원과 음량을 재생한 뒤 모든 활성·대기·정리 작업이 끝나면 자동 종료합니다.
- **정확한 알람 권한 관리**: Android 8–11(권한 불필요), Android 12/12L(`SCHEDULE_EXACT_ALARM`), Android 13+(`USE_EXACT_ALARM`)의 버전별 동작을 구분해 처리합니다. 권한 부족으로 예약에 실패한 종소리와 사용자가 직접 비활성화한 종소리·권한 외 실패 종소리를 구분해 저장하고, 설정 복귀·화면 재개·`ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` 브로드캐스트 수신 시 유효한 권한 부족 종소리만 안전하게 복구합니다.

## 종소리 폴더와 데이터 업그레이드

- 홈에는 전체 종소리가 표시되며, 새 종소리와 이전 버전에서 가져온 종소리는 `미분류`에서도 볼 수 있습니다. 종소리 하나를 폴더 하나에 넣을 수 있으며, `폴더로 이동`에서 `미분류`를 선택하면 폴더에서 꺼낼 수 있습니다.
- 폴더 이름은 앞뒤 공백을 제거해 저장하며 각 폴더에 다른 이름을 사용합니다. `미분류`는 기본 항목의 이름입니다.
- 폴더를 삭제하면 소속 종소리는 `미분류`로 이동합니다. 폴더 생성·이름 변경·이동·삭제 전후로 종소리의 예약 시각, 활성화 상태, 리비전, 음원과 재생 동작은 유지됩니다.
- v3→v4 비파괴 마이그레이션은 기존 종소리와 음원 데이터를 보존하고 폴더 및 소속 테이블을 추가합니다.

## 오디오 저장, 재생 및 폴백 정책

### 오디오 파일 내부 저장 및 백업 정책

- **내부 전용 복사본 저장**: SAF로 선택한 파일은 외부 파일명·확장자에 의존하지 않는 안전한 UUID 기반 내부 키(`files/audio_assets/asset_<uuid>.audio`)로 스트리밍 복사되며, 복사 및 검증(`MediaMetadataRetriever`·`MediaExtractor`·`MediaPlayer`·`MediaCodecList`)을 통과한 파일만 최종 저장됩니다. 원본 외부 파일이 이동·삭제되거나 문서 권한이 만료되어도 내부 복사본으로 재생을 유지합니다.
- **불완전 파일 정리**: 가져오기 중 취소·오류 또는 편집 취소 시 임시 파일(`.tmp`)을 즉시 삭제하며, 비정상 종료 등으로 남은 임시·고아 파일은 메인 화면이 열릴 때(`BellViewModel` 초기화 시) `AudioAssetRepository.cleanupOrphanFiles()`가 활성 가져오기 세션과 경합하지 않도록 정리합니다.
- **백업 정책 (`backup_rules.xml`, `data_extraction_rules.xml`)**:
  - **클라우드 백업(Auto Backup)**: 25MB 클라우드 백업 한도로 인해 `bells.db` 백업까지 실패하지 않도록 `files/audio_assets/` 디렉터리는 클라우드 백업에서 제외합니다. 클라우드 백업에서 복원한 직후에는 음원 목록 메타데이터는 남되 실제 오디오 파일이 비어 있을 수 있으며, 이 경우 UI에 파일 유실 상태를 표시하고 예약 재생 시 시스템 기본 알람음으로 자동 대체합니다.
  - **기기 간 전송(Device-to-Device Transfer)**: `audio_assets/`를 포함해 전송하도록 구성해 두었습니다(실제 전송 동작은 Android 기기 이전 도구 및 기기 환경에 따라 달라질 수 있습니다).

### 재생 구간·실패 폴백·미리 듣기 우선순위 정책

- **구간 재생 처리**: 사용자 지정 음원은 `prepareAsync()` 완료 후 `startOffsetMillis > 0`이면 `MediaPlayer.seekTo(startOffsetMillis, MediaPlayer.SEEK_CLOSEST)` 완료 콜백(`OnSeekCompleteListener`)을 기다린 뒤 `start()`를 호출합니다. 준비·탐색에 걸린 시간은 설정된 재생 지속 시간(`playbackDurationMillis`, 최대 5분)에서 차감하지 않으며, 사용자 지정 음원은 반복(`isLooping = false`)하지 않으므로 설정 시간 만료 또는 오디오 끝(EOF) 도달 시 자연 종료합니다.
- **예약 재생 실패 시 폴백**:
  - 예약된 종소리가 사용자 지정 음원을 **재생 시작 전**에 열지 못하거나(파일 유실·읽기 불가·코덱 미지원·준비/탐색/시작 오류) 재생을 시작할 수 없으면, 해당 종소리에 설정된 개별 음량을 유지한 채 **시스템 기본 알람음(5초, 불가 시 기본 벨소리 5초)**으로 폴백합니다.
  - 이미 사용자 지정 음원 재생이 **시작된 이후** 중간에 디코딩/장치 오류가 발생하면, 동일 회차가 두 번 울리는 것을 막기 위해 폴백으로 재시작하지 않고 해당 회차를 그대로 종료·정리합니다.
- **미리 듣기 오류 및 우선순위 정책**:
  - 미리 듣기(`AudioPreviewPlayer`)는 설정한 음원 파일과 구간을 그대로 검증하는 용도이므로, 파일 유실·손상·재생 실패 시 시스템 기본 알람음으로 대체하지 않고 명확한 한국어 오류 메시지를 표시합니다.
  - 미리 듣기는 한 번에 하나만 재생되며, 화면 이탈(`ON_STOP` / 컴포저블 해제 / 뒤로 가기) 시 즉시 중지·해제됩니다.
  - `PlaybackCoordinator`를 통해 예약된 종소리가 항상 미리 듣기보다 우선합니다. 미리 듣기 중 예약 종소리가 도래하면 미리 듣기를 중단·해제한 뒤 예약 종소리를 재생하며, 예약 종소리가 재생 중일 때는 미리 듣기 시작이 차단되고 안내 메시지가 표시됩니다.

### 보장하는 예약·동시 재생 동작

- **후속 예정 시각 선점(Preempt)**: 재생 중이거나 대기 중인 알람의 `triggerAtMillis`(Room 저장값 기준)보다 더 늦은 예정 시각의 유효한 알람이 도착하면, 기존 `MediaPlayer`의 중단·해제가 완료된 뒤 새 알람을 바로 재생합니다. 밀려난 더 이른 대기 알람과 뒤늦게 도착한 더 이른 알람은 새 알람 재생을 지연시키지 않고 백그라운드에서 소리 없이 회차만 소비·정리합니다(1회성은 비활성화, 반복은 다음 회차 예약).
- **동일 예정 시각 순차 재생**: 같은 `triggerAtMillis`에 예약된 여러 알람은 서로 선점하지 않고, 이미 재생 중인 알람을 유지한 채 미재생 대기열을 `bellId` 오름차순으로 순차 재생합니다.
- **실제 재생 시작 기준 60초 허용 창**: 정상 대기 경로, 음원 준비(`prepareAsync`)·탐색(`seekTo`) 지연, `START_REDELIVER_INTENT` 재시작 경로 모두 회차 소비 뒤 `MediaPlayer.start()` 호출 직전(사용자 지정 음원 및 기본 알람음/벨소리 폴백 경로 포함)에 현재 시각이 `triggerAtMillis + 60초` 미만(`59,999ms`까지 허용, `60,000ms`부터 만료)인지 다시 확인해 유효할 때만 재생을 시작하며, 만료된 항목은 소리 없이 회차만 정리합니다.
- **무효·조기·중복 전달 방어**: 삭제·비활성화·리비전 불일치·조기 도착·만료 알람은 현재 재생을 선점하거나 대기열에 영향을 주지 않으며(조기 도착은 동일 회차 재예약), 이미 처리·대기·재생 중인 동일 `(id, revision)` 중복 전달은 무시합니다. 대기 중 수정·비활성화·삭제된 종소리는 재생 직전 Room 재검증에서 건너뜁니다.
- **인계 보호 및 예정 시각 순서 상태 초기화**: `BellReceiver`의 인계 시작부터 `BellPlaybackService` 수락까지 메모리 인계 토큰(모노토닉 TTL 포함)으로 `reconcile()`·시각 변경 재계산·중복 수신과의 경합을 방지합니다. 이미 처리한 최근 예정 시각(메모리 워터마크)은 기기 시각·시간대 변경(`recalculateForTimeChange()`), 기기 시각 역행 감지, 서비스 재시작(`START_REDELIVER_INTENT` / `START_FLAG_RETRY`) 및 프로세스 재시작 시 초기화됩니다.

### 지원 범위 및 Android 플랫폼 제약

- **기기 오디오 코덱 및 컨테이너 의존성**: 앱은 별도 소프트웨어 디코더(FFmpeg 등)를 내장하지 않고 Android 플랫폼의 `MediaPlayer`·`MediaExtractor`·`MediaMetadataRetriever`를 사용합니다. 일반적으로 Android 표준 코덱(MP3, WAV, M4A/AAC, OGG, FLAC 등)을 지원하지만, 실제 재생 가능 여부는 기기 제조사와 Android 버전에 탑재된 코덱 구현에 의존합니다.
- **VBR 오디오 탐색(Seek) 정밀도 편차**: 구간 시작 위치 이동에 `MediaPlayer.SEEK_CLOSEST`를 사용하지만, 가변 비트레이트(VBR) MP3나 인덱스 테이블이 불완전한 일부 컨테이너에서는 기기 디코더 특성에 따라 0.1초 단위로 지정한 시작 지점과 실제 음향 출력 위치 사이에 미세한 오차가 발생할 수 있습니다.
- **개별 음량과 시스템 알람 볼륨의 관계**: 종소리 개별 음량(0~100%)은 기기의 시스템 **알람 볼륨**에 대한 상대 배율(`MediaPlayer.setVolume`)로 적용됩니다. 기기의 시스템 알람 볼륨 자체가 0이거나 방해 금지 정책에 의해 차단된 상태에서는 개별 음량을 100%로 설정해도 소리가 들리지 않을 수 있습니다.
- **프로세스 강제 종료 시 대기 회차 복구 및 소비 후 미재생**: 동일 회차의 중복 울림을 막는 at-most-once 정책상, 회차를 Room에서 소비한 직후 실제 오디오 출력 직전에 프로세스가 강제 종료되면 해당 회차가 울리지 않을 수 있습니다. 또한 대기열과 인계 보호·워터마크 상태는 프로세스 메모리에 존재하며, Android의 `START_REDELIVER_INTENT`는 프로세스 종료 시점에 대기 중이던 모든 다중 알람의 복구를 보장하지 않습니다.
- **백그라운드 실행 및 제조사 절전 제한**: Android 버전별 백그라운드 포그라운드 서비스 시작 제한, 권한 회수, 제조사의 공격적인 배터리 최적화·작업 강제 종료 환경에서는 `AlarmManager` 전달이 60초 창을 넘어 지연되거나 포그라운드 서비스 시작이 거부될 수 있습니다(시작 거부 시 1회성 비활성화 또는 반복 다음 회차 예약으로 고착을 방지합니다).
- **기기 오디오 장치 오류 및 출력 지연**: 기기에 사용자 지정 음원·기본 알람음·기본 벨소리가 모두 사용 불가능하거나 오디오 장치 오류가 발생한 경우 소리를 재생할 수 없으며, 이 경우 회차만 정상 정리됩니다. 또한 `MediaPlayer.start()` 직전의 60초 창 재검증과 실제 스피커 음향 출력은 OS 스레드 스케줄링·오디오 파이프라인 특성상 원자적이지 않으므로 수 밀리초 수준의 지연이 개입할 수 있습니다.

## 기술 스택 및 요구 사양

| 항목 | 구성 |
| --- | --- |
| 패키지명 | `com.mksdr.tajonggak` |
| Android SDK | `minSdk 26` (Android 8.0) / `compileSdk 37` / `targetSdk 37` |
| 언어 | Kotlin `2.2.10` (Java 11 바이트코드 호환) |
| UI / Lifecycle | Jetpack Compose (BOM `2026.02.01`), Material 3, AndroidX Lifecycle `2.11.1` |
| 데이터 저장 | Room `2.8.5`, KSP `2.3.15` (스키마 내보내기: `app/schemas/`), 앱 내부 파일 저장소(`files/audio_assets/`) |
| 빌드 도구 | Android Gradle Plugin `9.5.3`, Gradle `9.6.0` (Daemon JVM: JDK 25) |

## 프로젝트 구조

```text
.
├── .github/
│   └── workflows/
│       ├── ci.yml                                # Android 빌드·테스트·Lint
│       └── commit-messages.yml                   # PR 커밋 메시지 검사
├── app/
│   ├── build.gradle.kts                          # 앱 모듈 Gradle·Room·KSP 설정
│   ├── schemas/                                  # Room 데이터베이스 스키마 스냅샷 (v1~v4)
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── res/xml/
│       │   │   ├── backup_rules.xml              # Android 11 이하 클라우드 백업 제외 규칙(audio_assets/)
│       │   │   └── data_extraction_rules.xml     # Android 12+ 클라우드 백업 제외·기기 간 전송 포함 규칙
│       │   └── java/com/mksdr/tajonggak/
│       │       ├── BellApplication.kt            # Room DB, Repository, PlaybackCoordinator, BellAudio Looper 초기화
│       │       ├── MainActivity.kt               # 진입점, 정확한 알람 설정·SAF 선택기 연동 및 ON_STOP 미리 듣기 중지
│       │       ├── BellScreen.kt                 # Jetpack Compose 종소리 목록·추가/편집 다이얼로그 및 상태 저장(Saver)
│       │       ├── BellFolderScreens.kt          # 폴더 탐색·관리 및 종소리 이동 UI
│       │       ├── AudioScreens.kt               # 음원 라이브러리/선택·0.1초 구간 편집·가져오기 로딩·삭제 확인 UI
│       │       ├── AudioUiSupport.kt             # 음원 UI 상태, 입력 검증, 시간/요약 포매터, 오류 메시지 매핑
│       │       ├── BellViewModel.kt              # 종소리·음원 라이브러리·스테이징 가져오기·미리 듣기·권한 복구 상태 관리
│       │       ├── BellItem.kt                   # 종소리 UI 도메인 모델 (audioAssetId, volume 포함)
│       │       ├── BellEntity.kt                 # Room bells 엔티티, 요일 비트마스크 및 audio_assets 외래 키(SET NULL)
│       │       ├── BellDao.kt                    # 종소리 Room DAO
│       │       ├── AudioAssetDomain.kt           # 음원 도메인 모델, 0.1초 구간·최대 5분 상한·음량 검증/파싱
│       │       ├── AudioAssetEntity.kt           # Room audio_assets 엔티티
│       │       ├── AudioAssetDao.kt              # 사용자 지정 음원 Room DAO
│       │       ├── AudioFileStore.kt             # 내부 파일 저장소(files/audio_assets/) 스트리밍 복사·승격·롤백·정리
│       │       ├── AudioMetadataProbe.kt         # MediaMetadataRetriever·MediaExtractor·MediaPlayer 오디오 검증기
│       │       ├── AudioAssetRepository.kt       # 음원 가져오기(즉시/스테이징)·편집·트랜잭션 삭제·가용성 검사
│       │       ├── BellDatabase.kt               # Room 데이터베이스(v4) 및 마이그레이션(1→2, 2→3, 3→4)
│       │       ├── BellFolder.kt                 # 폴더·소속 엔티티 및 목록 모델
│       │       ├── BellFolderDao.kt              # 폴더·소속 Room 쿼리 및 이동 트랜잭션
│       │       ├── BellFolderRepository.kt       # 폴더 이름 검증 및 소속 조회
│       │       ├── BellRepository.kt             # 알람 예약·소비·실패 처리 및 상태 복구(reconcile)
│       │       ├── BellScheduler.kt              # AlarmManager.setAlarmClock 예약/취소 및 다음 시각 계산
│       │       ├── ExactAlarmAccess.kt           # Android 버전별 정확한 알람 권한 정책 및 설정 인텐트 생성
│       │       ├── BellReceiver.kt               # 알람 수신 및 인계 보호 기반 재생 서비스 인계
│       │       ├── BellBootReceiver.kt           # 재부팅(BOOT_COMPLETED) 브로드캐스트 수신
│       │       ├── BellBootJobService.kt         # 재부팅 후 알람 복구 영속 JobService
│       │       ├── BellDeliveryRecoveryJobService.kt # 무음 회차 정리 실패 시 60초 이후 영속 복구 JobService
│       │       ├── BellReconcileJobService.kt    # 백그라운드 예약 복구·재계산 공통 JobService
│       │       ├── BellTimeChangeReceiver.kt     # 시각·시간대 변경 브로드캐스트 수신
│       │       ├── BellTimeChangeJobService.kt   # 시각·시간대 변경 시 활성 예약 재계산 JobService
│       │       ├── BellExactAlarmPermissionReceiver.kt # 정확한 알람 권한 변경 브로드캐스트 수신
│       │       ├── BellExactAlarmPermissionJobService.kt # 권한 변경 후 백그라운드 복구 JobService
│       │       ├── BellAudioPlayer.kt            # prepareAsync()·SEEK_CLOSEST 기반 구간 재생·지각 곡선 음량·폴백 재생기
│       │       ├── AudioPreviewPlayer.kt         # 폴백 없는 미리 듣기 재생기
│       │       ├── PlaybackCoordinator.kt        # 예약 종소리 우선권 및 미리 듣기 중단/차단 코디네이터
│       │       ├── BellPlaybackController.kt     # 하이브리드 동시·선점 재생 및 서비스 종료 상태 머신
│       │       ├── BellPlaybackService.kt        # mediaPlayback 포그라운드 서비스 기반 예약 종소리 재생
│       │       └── ui/theme/                     # Material 3 색상·타이포그래피·테마
│       ├── test/                                 # JVM 단위 테스트 (AudioAssetDomain, AudioAssetRepository, AudioUiSupport, BellAudioPlayer, AudioPreviewPlayer, BellPlaybackController 등)
│       └── androidTest/                          # Android 계측 테스트 (Room·저장소·Scheduler·JobService·ViewModel·Compose UI 테스트)
├── gradle/
│   ├── gradle-daemon-jvm.properties              # Gradle Daemon JVM(JDK 25) 설정
│   └── libs.versions.toml                        # 의존성 버전 카탈로그
├── LICENSE                                       # Mozilla Public License 2.0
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
./gradlew lintDebug lintRelease

# Debug APK 빌드
./gradlew assembleDebug

# 무서명 Release APK 빌드 (R8 최적화 포함)
./gradlew assembleRelease

# 계측 테스트 실행 (연결된 Android 기기 또는 에뮬레이터 필요)
./gradlew connectedDebugAndroidTest
```

## 수동 테스트 체크리스트 (실기기 검증 항목)

자동화 단위·계측 테스트로 완전히 대체하기 어려운 실기기 음향 출력, 제조사 정책, 외부 파일·백업 시나리오는 배포 전 아래 항목을 실기기에서 직접 확인합니다.

- [ ] **실기기 스피커 출력 및 알람 스트림 라우팅**: 미디어 볼륨을 0으로 낮추고 시스템 알람 볼륨만 올린 상태에서 예약된 기본 알람음과 사용자 지정 음원이 스피커로 정상 출력되는지 확인
- [ ] **지각 곡선 음량 체감 및 0% 무음 동작**: 같은 음원을 100%, 50%, 20%, 0%로 각각 설정했을 때 50%에서 체감 음량이 자연스럽게 줄어드는지, 0%에서는 소리 없이 1회성 비활성화/반복 다음 회차 예약만 정상 진행되는지 확인 (시스템 기본 알람음 포함)
- [ ] **백그라운드·잠금화면·Doze 상태 사용자 지정 음원 재생**: 화면을 끄고 잠금 상태·배터리 절전(Doze) 진입 후 예약 시각에 사용자 지정 음원이 설정한 시작 지점·길이·음량대로 울리고 자동 종료되는지 확인
- [ ] **제조사별 절전 정책 점검**: 삼성(One UI), 픽셀 등 대상 실기기에서 배터리 최적화 기본 상태 및 제한 해제 상태에서 알람 전달 지연·포그라운드 서비스 시작 제한 여부를 확인
- [ ] **기기별 오디오 코덱 호환성**: MP3, WAV, M4A(AAC), OGG, FLAC 파일을 각각 SAF로 가져와 길이 인식·미리 듣기·예약 재생을 확인하고, 비오디오 파일(확장자만 `.mp3`로 바꾼 텍스트 등)·손상 파일이 거부되며 임시 파일이 남지 않는지 확인
- [ ] **VBR MP3 탐색(Seek) 오차 체감 확인**: VBR MP3 파일에서 0.1초 단위로 중간 구간(예: `12.3초`부터 `5.0초`)을 설정해 미리 듣기와 예약 재생의 실제 시작 시점 오차가 허용 가능한 수준인지 확인
- [ ] **최대 5분 상한 및 긴 재생 종료**: 5분 이상 원본 오디오에서 `300.0초`(5분) 구간을 저장·재생했을 때 5분 후 자동 종료되고, 그보다 짧은 구간이나 파일 끝(EOF) 도달 시 반복 없이 종료되는지 확인
- [ ] **미리 듣기 우선순위 및 화면 이탈 정리**: 미리 듣기 재생 중 홈 버튼 이동·화면 회전·뒤로 가기 시 즉시 소리가 멈추는지, 미리 듣기 중 예약 종소리가 도래하면 미리 듣기가 끊기고 예약 종소리가 재생되는지 확인
- [ ] **원본 외부 파일 삭제 후 독립 재생**: SAF로 음원을 가져온 뒤 기기 파일 관리자에서 원본 오디오 파일을 삭제해도 미리 듣기와 예약 재생이 정상 동작하는지 확인
- [ ] **클라우드 백업 복원 후 파일 유실 폴백 vs 기기 간 전송 복원**:
  - 클라우드 백업(Auto Backup) 복원 후(또는 `files/audio_assets/` 파일 제거 시) 음원 라이브러리와 종소리 카드에 파일 유실 안내가 표시되고, 미리 듣기는 오류를 안내하며, 예약 재생 시 시스템 기본 알람음(5초, 저장 음량 유지)으로 폴백하는지 확인
  - Android 기기 간 전송(Device-to-Device Transfer) 복원 시 `bells.db`와 `files/audio_assets/`가 함께 복원되어 사용자 지정 음원이 계속 재생되는지 확인
- [ ] **접근성 및 화면 구성 변경**: 다크 모드, 소형 화면, 큰 글꼴(시스템 글꼴 크기 확대), 긴 음원 이름, 화면 회전 중 편집 상태 유지, TalkBack 초점·안내 문구를 확인

## CI 워크플로

[`.github/workflows/ci.yml`](.github/workflows/ci.yml)은 `master` 브랜치에 대한 `push`·`pull_request`와 모든 브랜치에서의 수동 실행(`workflow_dispatch`) 시 아래 항목을 자동으로 검증합니다.

1. 단위 테스트 (`testDebugUnitTest`)
2. Android Lint (`lintDebug`, `lintRelease`)
3. Debug / Release 빌드 (`assembleDebug`, `assembleRelease`)

### 커밋 메시지

[`.github/workflows/commit-messages.yml`](.github/workflows/commit-messages.yml)은 PR을 열거나 다시 열 때, 그리고 PR 브랜치에 새 커밋을 푸시할 때 `pull_request` 이벤트로 실행됩니다.

커밋 제목은 `type(scope)!: 설명` 형식으로 작성합니다. 범위 `(scope)`와 호환성이 깨지는 변경을 표시하는 `!`는 선택 사항입니다. 예를 들어 `fix(auth): 로그인 오류 수정`은 유효합니다.

허용 유형은 `feat`, `fix`, `docs`, `test`, `refactor`, `perf`, `style`, `build`, `ci`, `chore`, `revert`입니다.

GitHub Actions의 **Conventional Commits** 검사는 PR에 포함된 커밋을 모두 검사합니다. 실패하면 로그에 표시된 커밋의 메시지를 수정하고 다시 푸시합니다. 부모가 둘 이상이고 제목이 Git의 기본 병합 메시지 형식과 일치하는 커밋은 예외입니다.

## 버전과 배포

앱 버전은 SemVer를 사용하며 첫 정식 버전은 `0.1.0`입니다. 첫 정식 릴리스가 공개되면 GitHub Releases에서 서명된 `tajonggak-v0.1.0.apk`와 체크섬 `tajonggak-v0.1.0.apk.sha256`을 다운로드할 수 있습니다. 배포 승인, GitHub App과 서명 키 설정, 장애 복구, 업데이트 시 데이터 보존 확인은 [릴리스 운영 문서](docs/RELEASE.md)를 따릅니다. 배포별 변경 사항은 [CHANGELOG.md](CHANGELOG.md)에서 확인할 수 있습니다.

## 로드맵

향후 마일스톤과 개발 계획은 [ROADMAP.md](ROADMAP.md)에서 관리합니다.

## 라이선스

이 프로젝트는 [Mozilla Public License Version 2.0 (MPL-2.0)](LICENSE) 하에 배포됩니다. 자세한 내용은 [LICENSE](LICENSE) 파일을 참고하세요.
