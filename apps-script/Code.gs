// 현장 메모(비번 입력 앱) 자동 백업용 앱스 스크립트
// 폰 앱이 바뀔 때마다 보내는 암호 파일을 드라이브 "현장 메모 백업" 폴더에 날짜 붙여 따로 저장하고,
// 매일 새벽 30일 지난 백업을 휴지통으로 보냄(가장 최근 3개는 오래돼도 남김).
// 파일 안 내용은 폰의 마스터 비밀번호로 암호화돼 있어 여기서는 읽을 수 없음.

const FOLDER_NAME = '현장 메모 백업';
const KEEP_DAYS = 30;
const KEEP_MIN = 3;

function folder_() {
  const props = PropertiesService.getScriptProperties();
  let id = props.getProperty('FOLDER_ID');
  if (id) {
    try { const f = DriveApp.getFolderById(id); if (!f.isTrashed()) return f; } catch (e) {}
  }
  const f = DriveApp.createFolder(FOLDER_NAME);
  props.setProperty('FOLDER_ID', f.getId());
  return f;
}

// 파일 이름의 날짜(현장메모_20261212_110300.bak)를 백업 시각으로 본다. 없으면 만든 시각.
function time_(f) {
  const m = /(\d{8})_(\d{6})/.exec(f.getName());
  if (m) {
    const s = m[1] + m[2];
    const d = new Date(+s.slice(0, 4), +s.slice(4, 6) - 1, +s.slice(6, 8), +s.slice(8, 10), +s.slice(10, 12), +s.slice(12, 14));
    // 스크립트 시간대(Asia/Seoul) 기준
    if (!isNaN(d.getTime())) return d.getTime();
  }
  return f.getDateCreated().getTime();
}

function inside_(f, dir) {
  const parents = f.getParents();
  while (parents.hasNext()) if (parents.next().getId() === dir.getId()) return true;
  return false;
}

function doPost(e) {
  try {
    const body = JSON.parse(e.postData.contents);
    const dir = folder_();
    if (body.action === 'save') {
      const name = String(body.name || ('현장메모_' + Utilities.formatDate(new Date(), 'Asia/Seoul', 'yyyyMMdd_HHmmss') + '.bak'))
        .replace(/[\\/]/g, '_');
      const blob = Utilities.newBlob(Utilities.base64Decode(body.data), 'application/octet-stream', name);
      const file = dir.createFile(blob);
      return out_({ ok: true, id: file.getId() });
    }
    if (body.action === 'list') {
      const list = [];
      const it = dir.getFiles();
      while (it.hasNext()) {
        const f = it.next();
        list.push({ id: f.getId(), name: f.getName(), size: f.getSize(), time: time_(f) });
      }
      list.sort((a, b) => b.time - a.time);
      return out_({ ok: true, files: list.slice(0, 300) });
    }
    if (body.action === 'get') {
      const f = DriveApp.getFileById(String(body.id));
      if (!inside_(f, dir)) return out_({ ok: false, error: '백업 폴더의 파일이 아님' });
      return out_({ ok: true, name: f.getName(), data: Utilities.base64Encode(f.getBlob().getBytes()) });
    }
    if (body.action === 'replace') {
      // 마스터 비밀번호를 바꿨을 때: 같은 이름으로 새로 만들고 예전 파일은 휴지통으로
      const old = DriveApp.getFileById(String(body.id));
      if (!inside_(old, dir)) return out_({ ok: false, error: '백업 폴더의 파일이 아님' });
      const blob = Utilities.newBlob(Utilities.base64Decode(body.data), 'application/octet-stream', old.getName());
      const file = dir.createFile(blob);
      old.setTrashed(true);
      return out_({ ok: true, id: file.getId() });
    }
    return out_({ ok: false, error: '모르는 요청' });
  } catch (err) {
    return out_({ ok: false, error: String(err) });
  }
}

function doGet() {
  return out_({ ok: true, msg: '현장 메모 백업 서버가 동작 중이에요' });
}

// 30일 지난 백업을 휴지통으로 (휴지통에서 30일 더 되살릴 수 있음). 가장 최근 3개는 남김.
function cleanOld() {
  const limit = Date.now() - KEEP_DAYS * 24 * 3600 * 1000;
  const files = [];
  const it = folder_().getFiles();
  while (it.hasNext()) files.push(it.next());
  files.sort((a, b) => time_(b) - time_(a));
  files.slice(KEEP_MIN).forEach(f => { if (time_(f) < limit) f.setTrashed(true); });
}

// 처음 한 번만 실행: 백업 폴더 만들고 매일 새벽 4시 정리 예약
function setup() {
  ScriptApp.getProjectTriggers().forEach(t => ScriptApp.deleteTrigger(t));
  ScriptApp.newTrigger('cleanOld').timeBased().atHour(4).everyDays(1).inTimezone('Asia/Seoul').create();
  Logger.log('백업 폴더: ' + folder_().getName());
}

function out_(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}
