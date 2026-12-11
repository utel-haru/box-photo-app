// 박스 사진 업로드용 앱스 스크립트
// 폰 앱이 찍은 사진을 받아 드라이브 "박스 사진" 폴더에 저장하고,
// 매일 새벽 30일 지난 사진을 휴지통으로 보냄.

const FOLDER_ID = '1n1Z0M-uxNG1UH4IpYVYJC1LjGUXUy5Rk'; // 내 드라이브 > 박스 사진
const TOKEN = '';   // 비워 두면 확인 안 함. 웹 앱 주소(/exec)는 남에게 알려주지 마세요.
const KEEP_DAYS = 30;

function doPost(e) {
  try {
    const body = JSON.parse(e.postData.contents);
    if (TOKEN && body.token !== TOKEN) return out_({ ok: false, error: '토큰 불일치' });
    const name = body.name ||
      ('box_' + Utilities.formatDate(new Date(), 'Asia/Seoul', 'yyyyMMdd_HHmmss') + '.jpg');
    const blob = Utilities.newBlob(Utilities.base64Decode(body.data), 'image/jpeg', name);
    const file = DriveApp.getFolderById(FOLDER_ID).createFile(blob);
    return out_({ ok: true, id: file.getId() });
  } catch (err) {
    return out_({ ok: false, error: String(err) });
  }
}

function doGet() {
  return out_({ ok: true, msg: '박스 사진 업로드 서버가 동작 중이에요' });
}

// 30일 지난 사진을 휴지통으로 (휴지통에서 30일 더 되살릴 수 있음)
function cleanOld() {
  const limit = new Date(Date.now() - KEEP_DAYS * 24 * 3600 * 1000);
  const files = DriveApp.getFolderById(FOLDER_ID).getFiles();
  while (files.hasNext()) {
    const f = files.next();
    if (f.getDateCreated() < limit) f.setTrashed(true);
  }
}

// 처음 한 번만 실행: 매일 새벽 4시 정리 예약
function setup() {
  ScriptApp.getProjectTriggers().forEach(t => ScriptApp.deleteTrigger(t));
  ScriptApp.newTrigger('cleanOld').timeBased().atHour(4).everyDays(1)
    .inTimezone('Asia/Seoul').create();
  DriveApp.getFolderById(FOLDER_ID).getName(); // 드라이브 권한 확인용
}

function out_(o) {
  return ContentService.createTextOutput(JSON.stringify(o))
    .setMimeType(ContentService.MimeType.JSON);
}
