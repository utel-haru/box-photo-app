# 듀 버튼 (Claude 듀엣용 떠 있는 마이크 버튼)

- 빌드: GitHub utel-haru/box-photo-app 저장소의 du-button 브랜치에 올리면 Actions가 서명 안 된 APK를 du-button-apk 브랜치에 올림.
- 서명: 저장소 밖에서 apksig(v2 서명)로 함. 서명 키는 저장소에 넣지 않음.
- 글꼴: Song Myung (SIL OFL 1.1), "듀" 한 글자만 잘라 res/font 에 넣음. 라이선스는 app/src/main/assets/SongMyung-OFL.txt.
- 서명 키: keystore/dubutton.p12 (비밀번호 keystore/pass.txt, 별칭 dubutton). 이 폴더(프로젝트 공유 폴더)에만 있고 깃에는 안 올라감. 업데이트 때 같은 키로 서명해야 덮어 설치됨.
- 서명 방법: tools/Sign.java + apksig 2.3.0(Maven Central). java --add-exports java.base/sun.security.x509=ALL-UNNAMED --add-exports java.base/sun.security.pkcs=ALL-UNNAMED -cp apksig.jar:. Sign 키 비번 dubutton 입력.apk 출력.apk
