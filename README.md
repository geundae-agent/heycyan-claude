<p align="center">
  <img src="android/CyanBridge/CyanBridge_parrot_logo.png" alt="CyanBridge" width="120">
</p>

## Claude (Hermes) 코드 캡처 모드 — 한국어 안내

이 포크(`claude-hermes` 브랜치)는 HeyCyan 안경(예: GUHUAVMI M02)으로 **모니터의 코드 화면을 주기적으로 촬영**하고,
사진을 **Hermes 게이트웨이의 OpenAI 호환 api_server**(`/v1/chat/completions`, 모델명 `hermes-agent`)를 통해 Claude에게 보내
코드 추출(OCR) + 누적 병합 + 한국어 개발 조언을 받습니다. 기존 앱 기능은 그대로이며, 앱을 켜면 코드 캡처 화면이 먼저 열립니다
("기존 앱 화면" 버튼 또는 뒤로가기로 원래 CyanBridge 화면).

### 1. 서버 URL / 키 설정
1. 앱 첫 화면 **서버 설정**에서 **Claude (Hermes) 프리셋**을 누르면 모델이 `hermes-agent`로 채워집니다.
2. **Base URL**: Hermes api_server 주소 + `/v1` (예: `https://<터널 주소>/v1`).
   - API 키를 보내므로 `http://`는 LAN/Tailscale(10.x, 192.168.x, 100.64–127.x, `.ts.net`, `.local`) 주소에서만 허용되고, 공인 주소는 반드시 `https://`여야 합니다.
3. **API 키**: Hermes의 `API_SERVER_KEY` 값(Bearer). 키는 앱의 암호화 저장소에만 저장되며 저장소(git)에는 들어가지 않습니다.
4. **저장** → **연결 확인**(`/v1/models` 확인). 저장 시 기존 "원격 서버(self-hosted)" 백엔드가 활성화되어, 기존 음성/사진 질문도 같은 서버로 갑니다.

### 2. 코드 캡처 사용
- 간격(초, 5~600, 권장 15~30) 입력 → **▶ 주기 캡처 시작** / **■ 중지**, 또는 **지금 1장**.
- 안경이 블루투스로 연결되어 있어야 하고, 기존 대시보드의 *AI 사진(AI hijack)* 옵션이 켜져 있어야 사진 완료 신호를 받습니다.
- 거의 같은 사진(64비트 dHash 해밍거리 ≤ 6)은 서버로 보내지 않고, Claude도 변화가 없으면 `===DUPLICATE===`로 응답해 건너뜁니다.
- 결과: 누적 코드(복사), 최근 조언, 세션 목록(탭=열기, 길게=삭제), **전체 공유**(마크다운), 조언 요약 한국어 TTS(옵션), 현재 코드에 대한 텍스트 질문.

### 3. 지연시간(정직한 한계)
안경 쪽 경로: BLE 촬영 명령(0x02 비전 모드 + 셔터) → 안경의 사진 완료 알림(앱은 최대 4초 대기) → 사진 전송.
- **고화질(기본)**: Wi-Fi Direct(P2P) 전송. 전송 모드 명령 타임아웃 10초, 사진 대기 상한 15초. 코드 판독에는 유리하지만 수 초~십수 초가 걸릴 수 있고, 일부 폰은 P2P 중 다른 Wi-Fi 연결이 불안정할 수 있습니다.
- **BLE 썸네일**(고화질 끄기): 패킷당 요청 방식이라 느리고 해상도가 낮아 작은 글씨 코드는 판독이 어려울 수 있습니다.
- 그 위에 Claude(Hermes) 응답 시간(이미지+누적 코드, 보통 수 초~수십 초)이 더해집니다. 이전 프레임 분석 중에는 다음 캡처를 건너뛰므로 실제 주기는 `max(간격, 촬영+전송+분석)`입니다.
- 위 수치는 코드의 타임아웃 값이며 **실제 안경으로 측정한 값이 아닙니다**. 상태줄에 프레임마다 `사진 xxxms + Claude yyyms`가 표시되니 실측해 보세요.

### 4. 휴대폰에서 Hermes에 접근하는 방법(제안)
Hermes api_server는 컨테이너 안 `127.0.0.1:8642`에서만 열려 있습니다. 공개 노출 전 반드시 `API_SERVER_KEY` 인증을 유지하세요.
- 권장: Tailscale 등 사설망(`http://100.x.y.z:<포트>/v1` 허용됨) 또는 인증이 있는 터널.
- 임시: `cloudflared tunnel --url http://127.0.0.1:8642` (HTTPS 무작위 주소, Bearer 키 필수). 키가 없는 상태로는 절대 열지 마세요.

---

# CyanBridge: Local AI for Smart Glasses

CyanBridge is a companion and device-integration project for AI smart glasses, on Android and, in public beta, on iOS.

It started as a working Android alternative for HeyCyan-compatible glasses and has grown into a bridge between smart glasses and the AI stack you want to use: local models on your phone, Gemini Live, self-hosted servers, and optional hosted models.

Local inference does not require a CyanBridge subscription.

[![Android CI](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/actions/workflows/android-self-hosted.yml/badge.svg?branch=main)](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/actions/workflows/android-self-hosted.yml)
[![Latest release](https://img.shields.io/github/v/release/FerSaiyan/Alternative-HeyCyan-App-and-SDK)](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases/latest)
[![GitHub stars](https://img.shields.io/github/stars/FerSaiyan/Alternative-HeyCyan-App-and-SDK?style=flat)](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/stargazers)

[Website](https://cyanbridgelabs.com/) ·
[Google Play](https://play.google.com/store/apps/details?id=com.fersaiyan.cyanbridge) ·
[iOS beta (TestFlight)](https://testflight.apple.com/join/q2U3kqeP) ·
[Latest release](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases/latest) ·
[Meta Ray-Ban beta](https://cyanbridgelabs.com/beta) ·
[Compatibility matrix](https://cyanbridgelabs.com/smart-glasses/compatibility)

> **Own Ray-Ban Meta glasses?** Meta support is moving quickly through Meta's Device Access Toolkit early-access program. Join the [CyanBridge Meta Ray-Ban beta](https://cyanbridgelabs.com/beta) with the email attached to your Meta account so we can send you a DAT invite when a tester slot is available.

## What you can do

- Run LLMs locally on Android and iOS with **LiteRT-LM** and **llama.cpp**.
- Download curated Gemma and Qwen models or import your own `.gguf`, `.litertlm`, and `.task` models.
- Use **Gemini Live** with real-time voice and supported glasses-camera context.
- Connect CyanBridge to an **OpenAI-compatible server** you control.
- Ask questions about photos captured from supported glasses.
- Sync photos, videos, and recordings from HeyCyan-compatible devices.
- Use hands-free tools for translation, captions, meetings, visual notes, accessibility, and phone automation.
- Build against the device integrations and shared Android modules in this repository.

The Android app in [`android/CyanBridge/`](android/CyanBridge/) is the main product and development target.

## Local AI on your phone

CyanBridge can run inference directly on Android and iOS.

| Runtime | Model format | Use |
| --- | --- | --- |
| LiteRT-LM | `.litertlm`, `.task` | Gemma and multimodal on-device models |
| llama.cpp | `.gguf` | Qwen and other compatible GGUF language models |
| OpenAI-compatible endpoint | HTTP API | Ollama, llama.cpp server, Model Studio, or another server you control |

Local models support configurable context size, sampling settings, CPU, GPU, and experimental NPU execution, GPU layer offload, model-specific prompt templates, and streaming generation. CyanBridge can fall back to CPU when a requested GPU configuration cannot start.

See [Local Models](android/CyanBridge/docs/local-models.md) for formats, model setup, runtime options, and import instructions.

## Free Gemini Live

Free CyanBridge accounts get **25 minutes of Gemini Live per UTC day**. The app starts a fresh session about every five minutes, so a short conversation only uses the time it takes.

Gemini Live supports real-time voice conversations and can receive fresh visual context from compatible glasses integrations. CyanBridge also has Economy and Private Live modes for paid accounts.

Local models remain available without a subscription, so Gemini Live is an option rather than a requirement.

## Smart glasses support

CyanBridge keeps device-specific protocols separate. Hardware, firmware, permissions, and vendor APIs determine which features each pair of glasses can expose.

| Glasses / platform | Status | CyanBridge work |
| --- | --- | --- |
| **HeyCyan-compatible glasses** | Supported workflow | BLE connection, device controls, media transfer, image questions, and glasses-aware AI workflows |
| **EyeVue** | Supported workflow | BLE connection and device status, photo and video capture, AI photo questions, onboard audio recording, live preview, and media sync over Wi-Fi |
| **Mentra Live** | Supported workflow | Photo and video capture, AI photo questions, gallery sync over the glasses hotspot, live preview and streaming, microphone and speaker audio, firmware updates |
| **Even Realities G1 / G2** | Supported workflow | Display glasses through the Mentra Bluetooth SDK: assistant answers, text and notifications on the display, microphone audio, head-up input (G1) and touch input (G2) |
| **NIMO** | Supported workflow | Display glasses through the Mentra Bluetooth SDK: assistant answers, text and notifications, microphone audio, tap and head-up input |
| **Xingyi AR99** | Supported workflow | Display glasses through the Mentra Bluetooth SDK: assistant answers, text and notifications, microphone audio |
| **TuneBuds** | Supported workflow | Bluetooth connection, live video preview, and media sync over Wi-Fi Direct |
| **Ray-Ban Meta / Meta Ray-Ban** | Experimental | Meta DAT registration, device sessions, camera streams, photo capture, capability checks, and active hardware testing |
| **Meizu MYVU / Star Air** | Experimental | Native BLE/RFCOMM/display integration based on hardware-tested protocol work |
| **MoYoung / W620** | Experimental | Device-specific Android integration |
| **Mentra Display** | Research | Display glasses through the Mentra Bluetooth SDK; its button and head events do not reach the app yet |
| **MemoMind / XGIMI** | Research | Transport, device state, cards, notifications, and display-oriented protocol research |

Check the [live compatibility matrix](https://cyanbridgelabs.com/smart-glasses/compatibility) for the public device-by-device status.

### Ray-Ban Meta

The Android integration uses Meta's Device Access Toolkit.

Current code covers DAT registration state, device discovery and metadata, device sessions, camera streams, photo capture, display-capability detection, and camera access for features such as Visual Diary and Walking Aid.

Meta controls access to third-party wearable integrations while DAT remains in preview. CyanBridge's Meta setup screen offers two ways in, with the same app:

- **I use Developer Mode:** turn on Developer Mode in the Meta AI app (Settings → App info → tap the app version 5 times), then tap Register in CyanBridge. If Developer Mode is turned off later, CyanBridge says so and offers Register again.
- **Request access with my Meta email:** submit the email connected to your Meta account and glasses at **https://cyanbridgelabs.com/beta**. After you accept Meta's invite, turn Developer Mode **off** in Meta AI, then tap Register. With Developer Mode on, Meta AI connects CyanBridge without release features such as "Hey Meta, open …".

Technical notes are in [`meta_rayban_mvp.md`](android/CyanBridge/meta_rayban_mvp.md).

## HeyCyan media sync

CyanBridge transfers media from compatible HeyCyan glasses over the local device connection.

```text
Glasses
   │
   ├── BLE ──────────────► connection + transfer commands
   │
   └── Wi-Fi Direct ─────► photos / video / audio
                              │
                              ▼
                         Android MediaStore
```

The Android path uses BLE to enter transfer mode and obtain the glasses network information. Wi-Fi Direct carries the files from the glasses media server into Android storage.

Protocol details and implementation notes live in [`android/AGENTS.md`](android/AGENTS.md).

## Built-in tools

CyanBridge includes smart-glasses and phone workflows such as:

- **Local Agent** for supervised phone automation
- **Walking Aid** for vision-assisted environmental context
- **Meeting Spark Notes**
- **Live Caption Relay**
- **Hands-Free Translator**
- **Errand Brain**
- **Auto Diary**
- **Auto Audio**
- **Visual Diary**

Camera, microphone, media, and display capabilities depend on the selected glasses integration.

## Install CyanBridge

### Google Play

For normal Android installation and automatic updates:

[**Get CyanBridge on Google Play**](https://play.google.com/store/apps/details?id=com.fersaiyan.cyanbridge)

### APK

Signed APKs and SHA-256 checksums are also published with GitHub releases:

[**Download the latest CyanBridge release**](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases/latest)

### iOS (TestFlight beta)

The iOS app is in public beta. Install Apple's TestFlight app, then open:

[**Join the CyanBridge iOS beta on TestFlight**](https://testflight.apple.com/join/q2U3kqeP)

## Build from source

The Android project requires Java 17 or newer.

```bash
git clone https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK.git
cd Alternative-HeyCyan-App-and-SDK/android/CyanBridge

JAVA_HOME=/path/to/jdk17 ./gradlew assembleDebug
```

The current Android build resolves Meta DAT packages through GitHub Packages, so builds that include Meta support need GitHub package credentials.

Run the Android unit tests with:

```bash
JAVA_HOME=/path/to/jdk17 ./gradlew testDebugUnitTest
```

The repository also contains Android emulator, hardware-in-the-loop, and iOS KMP CI workflows.

## Repository layout

| Path | What is there |
| --- | --- |
| [`android/CyanBridge/`](android/CyanBridge/) | Main CyanBridge Android app |
| [`heycyan-core/`](heycyan-core/) | Shared HeyCyan Android modules and API boundaries |
| [`android/AGENTS.md`](android/AGENTS.md) | HeyCyan protocol and media-transfer notes |
| [`android/CyanBridge/docs/local-models.md`](android/CyanBridge/docs/local-models.md) | LiteRT-LM and llama.cpp local inference |
| [`android/CyanBridge/meta_rayban_mvp.md`](android/CyanBridge/meta_rayban_mvp.md) | Meta DAT implementation and integration notes |
| [`ios/`](ios/) | iOS app (KMP host, TestFlight beta) and vendor integration work |
| [`examples/`](examples/) | Integration examples |
| [`tools/`](tools/) | Development, testing, and hardware tooling |

## Star history

If CyanBridge is useful to you, a star helps other smart-glasses developers find the project.

[![Star History Chart](https://api.star-history.com/svg?repos=FerSaiyan/Alternative-HeyCyan-App-and-SDK&type=Date)](https://star-history.com/#FerSaiyan/Alternative-HeyCyan-App-and-SDK&Date)

## Contributing

Device testing is especially useful.

If you own HeyCyan, Mentra, Even Realities, NIMO, EyeVue, TuneBuds, MoYoung, MYVU, Ray-Ban Meta, MemoMind, or another pair of AI glasses, reports with the exact model, firmware version, Android or iOS version, logs, and reproducible steps can help turn experimental integrations into reliable ones.

Code contributions around device protocols, local inference, Android/iOS integration, tests, accessibility, and documentation are welcome.

Use [GitHub Issues](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/issues) for bugs, hardware reports, and feature requests.

## Related projects

CyanBridge has learned from and interoperated with work from independent open-source projects:

- [Meizu MYVU Client](https://github.com/Panny777/Meizu-Myvu-Client) by Panny777
- [OpenVision](https://github.com/rayl15/OpenVision) by rayl15
- [private-agent](https://github.com/orailnoor/private-agent) by orailnoor

Check each upstream project for its license and attribution requirements.

## Licensing

CyanBridge is a mixed-license repository. Original CyanBridge code and
documentation are licensed under [Apache License 2.0](LICENSE) unless a more
specific notice applies.

Third-party code, vendor SDKs, binaries, and model artifacts keep their original
licenses or terms. The root Apache-2.0 license does not override those notices,
and a distributed app may have obligations from linked components such as the
GPL-3.0 MoYoung SDK.

See [LICENSING.md](LICENSING.md) for the repository rules and
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the main exceptions.
