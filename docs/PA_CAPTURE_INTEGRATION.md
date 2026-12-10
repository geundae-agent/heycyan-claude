# HeyCyan 캡처 → 개인비서(PA) `pv` 프로젝트 연동 사양 (v0.3-claude-hermes)

## PA 쪽 현재 동작 (personal-assistant 소스 확인, 변경 없음)
- `pv`: PA 채팅의 **프로젝트 대화** 이름(코드 붙여넣기·개발 질문용, Mac의 Claude Code CLI가 답함). 프로젝트 기록은 `ProjectStore`에 쌓인다.
- 기기 창구 `/api/chat-device` (web/pa_web/chat.py):
  - 인증: `Authorization: Bearer <기기 토큰>`(32자 이상). 서버에는 SHA-256 hex만 설정(쉼표로 여러 개). 설정 없으면 404.
  - `GET /config` → `owner`, `public_key`(RSA-3072 SPKI DER base64), `online`, `protocol=pa-request-v3`, `max_upload_chunk_chars`(18000), `id_version=8`.
  - `POST /api/chat-device` 본문 `{id, key, iv, ciphertext}`. id는 **UUID v8**. 64바이트 키를 RSA-OAEP(SHA-256/MGF1-SHA-256)로 감쌈: 앞 32 = 요청 AES-256-GCM 키, 뒤 32 = 답장 키. AAD = `["pa-chat-v1",owner,id,"request"|"reply"]`(compact JSON).
  - 큰 요청: ciphertext base64를 18000자 조각으로 `/chunks`(`index`,`count` 추가) → `/commit`.
  - `GET /{id}` → `state`(queued/running/done) + `reply{iv,ciphertext}`; 읽은 뒤 `DELETE /{id}`.
  - 제한: 동시에 1건, 제출 간 15초, 최근 작업 10건, Mac worker 오프라인이면 503.
- 평문: `{"protocol":"pa-request-v3","mode":"project","project":"pv","message":"..."}` — **텍스트만**. 이미지 필드 없음.
- Worker 범위 제한: 기기(v8) 요청은 `PA_CHAT_DEVICE_PROJECTS` 또는 `~/.config/personal-assistant/chat-devices.json {"projects":[...]}`에 있는 프로젝트의 `mode=project`만 허용, 아니면 `device_scope` 거절.

## 앱이 보내는 것
- `message` 첫 줄: `#capture/<code|docs|memo> [HeyCyan 안경 캡처 · 목적: … (직접 선택|자동 추천)]`, 세션 이름, 파일/자료 추정, 목적별 처리 지침, 그 다음 **OCR 변경 줄만**(전체 리뷰 때만 누적 전체).
- 이미지는 PA로 보내지 않음. OCR 신뢰도가 낮은 프레임은 Hermes가 설정돼 있으면 Hermes로 이미지 폴백, 추출된 코드는 다음 PA 텍스트 전송에 포함. Hermes가 없으면 그 프레임은 건너뜀.
- 15초 간격·1건 제한을 앱이 지킴(대기 중 변경분은 누적했다가 다음 전송에 합침). 실패하면 변경분을 다음에 다시 보냄.

## PA 쪽에 필요한 변경
필수(설정만, 코드 변경 없음):
1. 기기 토큰 발급 → SHA-256 hex를 웹 배포의 기기 토큰 해시 설정에 추가.
2. Mac worker에 `pv` 허용: `PA_CHAT_DEVICE_PROJECTS=pv` 또는 `chat-devices.json {"projects":["pv"]}` 후 worker 재시작.

선택(별도 파이프라인 판단):
3. 목적 태그 활용: 지금은 `#capture/...`가 메시지 본문 텍스트일 뿐임. `capture_purpose` 같은 필드를 정식 지원하거나, 태그별로 다른 프로젝트(예: 문서는 `pv-docs`)로 보내려면 그 프로젝트도 기기 허용 목록에 넣어야 함.
4. 이미지 첨부: 프로토콜에 이미지가 없음. 안경 사진을 PA로 직접 보내려면 `pa-request-v3`에 첨부 필드와 worker 처리가 필요함.
5. 자동 기록(ingest): 캡처 전송마다 모델이 답하므로 비용이 듦. 캡처는 쌓기만 하고 답하지 않는 `ingest_only` 같은 모드가 있으면 더 싸짐(worker에 큰 소스 ingest 경로는 있지만 기기에서 명시적으로 고를 수는 없음).
6. 15초/1건 제한 때문에 빠른 캡처 주기에서는 전송이 묶여서 감. 문제가 되면 기기 전용 제한 완화가 필요함.
