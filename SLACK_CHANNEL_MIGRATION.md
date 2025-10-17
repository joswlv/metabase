# Slack Channel Migration Guide

## 개요

이 문서는 Slack 채널 구독 데이터를 **채널명**에서 **JSON 형식 (채널명 + 채널 ID)**로 마이그레이션하는 방법을 설명합니다.

### 변경 내역

**이전 형식:**
```clojure
{:channel "#test-dataops-bot"}
```

**새 형식:**
```clojure
{:channel "{\"channel\":\"#test-dataops-bot\",\"channel_id\":\"C1234567890\"}"}
```

이렇게 하면:
- UI에서 채널명을 표시할 수 있음
- 백엔드에서 채널 ID로 API 호출 가능
- 기존 채널명만 있는 데이터와 호환성 유지

## 마이그레이션 필요성

- Frontend가 이제 채널 **ID**를 저장하도록 변경됨
- 기존 데이터는 채널 **명**으로 저장되어 있어 전송 실패 발생
- 모든 기존 Slack subscription을 새 형식으로 변환 필요

## 사전 요구사항

1. **Slack 설정 완료**: Admin Settings에서 Slack App Token이 설정되어 있어야 함
2. **DB 백업**: 마이그레이션 전 반드시 데이터베이스 백업 수행
3. **서비스 중단**: 마이그레이션 중 Slack 구독 전송 중단 권장

## 마이그레이션 실행

### 1. Metabase REPL 접속

```bash
clojure -M:dev:ee:ee-dev
```

### 2. Migration Namespace 로드

```clojure
(require '[metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids :as migration])
```

### 3. 마이그레이션 실행

```clojure
(migration/migrate-all-slack-channels!)
```

### 4. 결과 확인

성공적으로 실행되면 다음과 같은 결과가 반환됩니다:

```clojure
{:total 10
 :migrated 8
 :skipped 2    ; 이미 채널 ID 형식인 경우
 :failed 0
 :failures []}
```

## 실행 로그 예시

```
INFO  metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids - Starting Slack channel name → ID migration...
INFO  metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids - Found 10 Slack pulse channels to process
INFO  metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids - Converting channel name '#test-dataops-bot' to ID...
INFO  metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids - ✅ Converted '#test-dataops-bot' → 'C1234567890'
INFO  metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids - ✅ Migrated pulse_channel 42: '#test-dataops-bot' → 'C1234567890'
INFO  metabase.app-db.custom-migrations.migrate-slack-channel-names-to-ids - Migration complete: 10 total, 8 migrated, 2 skipped, 0 failed
```

## 문제 해결

### 오류: "Slack is not configured"

**원인**: Slack App Token이 설정되지 않음

**해결**:
1. Admin Settings → Slack 이동
2. Slack App Token 입력 및 저장

### 오류: "Channel not found"

**원인**: 채널이 Slack workspace에 존재하지 않거나 archived 상태

**해결**:
1. Slack에서 해당 채널이 존재하는지 확인
2. Archived 채널은 unarchive 필요
3. 삭제된 채널은 subscription 수동 삭제 필요

### 실패한 마이그레이션 재실행

```clojure
;; 실패한 채널만 확인
(def result (migration/migrate-all-slack-channels!))
(:failures result)

;; 특정 pulse_channel 수동 수정
(require '[toucan2.core :as t2])
(t2/update! :model/PulseChannel 42
            {:details {:channel "C1234567890"}})
```

## 롤백

**중요**: 이 마이그레이션은 원본 채널명을 저장하지 않으므로 **자동 롤백 불가능**

롤백이 필요한 경우:
1. 마이그레이션 전 백업한 데이터베이스에서 `pulse_channel` 테이블 복원
2. 또는 각 subscription을 수동으로 재설정

```clojure
;; 롤백 시도 시 에러 발생
(migration/rollback-slack-channels!)
;; => ExceptionInfo: Rollback not supported. Please restore from database backup.
```

## 검증

마이그레이션 후 모든 채널 값이 ID 형식인지 확인:

```clojure
(require '[toucan2.core :as t2])

;; 채널명 형식 남아있는지 확인 (빈 결과가 정상)
(t2/select :model/PulseChannel
           :channel_type "slack"
           [:raw "details::json->>'channel' LIKE '#%'"])
```

## 성능

- **예상 시간**: 채널 100개당 약 30초~1분
- **API 호출**: 페이지당 1000개 채널 조회 (Slack API rate limit 고려)
- **DB 업데이트**: 각 채널마다 1회 UPDATE 쿼리

## 주의사항

1. **서비스 중단 권장**: 마이그레이션 중 새로운 subscription 생성/수정 방지
2. **백업 필수**: 롤백이 불가능하므로 반드시 DB 백업 수행
3. **Slack API Rate Limit**: 매우 큰 workspace (수만 개 채널)의 경우 시간이 오래 걸릴 수 있음
4. **Private Channel**: Private 채널은 Slack App에 적절한 권한(`groups:read`)이 필요

## 문의

문제 발생 시:
1. 로그 파일 확인
2. `:failures` 결과 확인
3. GitHub Issue 생성 또는 팀에 문의
