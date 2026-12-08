# M88 Brain (Android) v0.1

통역 · 카메라 라이브 · 사진 번역(이어서 질문) · 설정

- 빌드: GitHub Actions의 **Build APK** 워크플로가 `android/` 폴더를 빌드해 `M88Brain-apk` 아티팩트로 올림
- 설치: 받은 zip 안의 `app-release.apk`를 폰으로 옮겨 실행 (출처를 알 수 없는 앱 설치 허용)
- 업데이트: 항상 같은 키(`app/m88-shared.keystore`, 개인용)로 서명하므로 지우지 않고 덮어 설치하면 됨
- API 키: 설정 탭에 각자 자기 키 입력. 폰 안(SharedPreferences)에만 저장되고 저장소에는 없음
- 최소 Android 8.0
