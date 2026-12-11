# PC에서 빌드하는 순서 (jiy-pc)

1. 구글 드라이브 "박스 사진 앱" 폴더의 typebox-photo-app.zip 을 받아
   D:\claude\박스 사진 앱\ 에 풀기
2. 안드로이드 SDK가 있어야 함 (안드로이드 스튜디오가 깔려 있으면 보통 있음).
   폴더 안에 local.properties 를 만들고 한 줄 넣기:
   sdk.dir=C\:\\Users\\<사용자>\\AppData\\Local\\Android\\Sdk
3. 그 폴더에서: gradlew.bat :app:assembleRelease
4. 결과: app\build\outputs\apk\release\app-release.apk
5. APK를 드라이브 "박스 사진 앱" 폴더에 올리고 링크를 Gmail로 받기

참고
- 아직 한 번도 컴파일해 보지 않은 코드라, 첫 빌드에서 오류가 나면 고쳐야 함.
- 서명 키(keystore\boxphoto.jks)와 secret.properties(KS_PASS=비밀번호 한 줄)는 깃에 없음. 드라이브로 따로 받은 것을 프로젝트 폴더에 넣고 빌드. 업데이트할 때도 같은 키를 써야 덮어 설치됨.
- 앱스 스크립트 설정은 설정순서.md 참고.
