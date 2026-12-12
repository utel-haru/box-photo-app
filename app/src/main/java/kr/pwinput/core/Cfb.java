package kr.pwinput.core;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 아주 작은 복합 문서(OLE/CFB, 512바이트 섹터) 쓰기·읽기.
 * 암호 걸린 엑셀 파일(EncryptionInfo, EncryptedPackage 스트림이 든 통)에 필요한 만큼만 한다.
 */
public final class Cfb {
    private Cfb() {}

    static final int SECT = 512, MINI = 64, CUTOFF = 4096;
    static final int FREESECT = 0xFFFFFFFF, ENDOFCHAIN = 0xFFFFFFFE, FATSECT = 0xFFFFFFFD, NOSTREAM = 0xFFFFFFFF;
    static final byte[] SIG = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1};

    public static boolean isCfb(byte[] b) {
        if (b == null || b.length < 512) return false;
        for (int i = 0; i < 8; i++) if (b[i] != SIG[i]) return false;
        return true;
    }

    /** 통 안의 항목. storage면 kids, stream이면 data. */
    public static final class Node {
        final String name;
        final boolean storage;
        final byte[] data;
        final List<Node> kids = new ArrayList<>();
        int id, left = NOSTREAM, right = NOSTREAM, child = NOSTREAM, start = ENDOFCHAIN;

        private Node(String name, boolean storage, byte[] data) {
            this.name = name; this.storage = storage; this.data = data;
        }
        public static Node storage(String name) { return new Node(name, true, null); }
        public static Node stream(String name, byte[] data) { return new Node(name, false, data); }
        public Node add(Node n) { kids.add(n); return this; }
    }

    // ---------------- 쓰기 ----------------

    public static byte[] write(List<Node> top) {
        Node root = new Node("Root Entry", true, null);
        root.kids.addAll(top);
        List<Node> all = new ArrayList<>();
        number(root, all);
        for (Node n : all) if (n.storage) n.child = tree(sorted(n.kids));

        // 작은 스트림은 미니 스트림에, 큰 스트림은 일반 섹터에
        ByteArrayOutputStream mini = new ByteArrayOutputStream();
        List<Integer> miniFat = new ArrayList<>();
        List<Node> big = new ArrayList<>();
        for (Node n : all) {
            if (n.storage) continue;
            if (n.data.length == 0) { n.start = ENDOFCHAIN; continue; }
            if (n.data.length < CUTOFF) {
                int first = miniFat.size(), cnt = (n.data.length + MINI - 1) / MINI;
                n.start = first;
                for (int i = 0; i < cnt; i++) miniFat.add(i == cnt - 1 ? ENDOFCHAIN : first + i + 1);
                mini.write(n.data, 0, n.data.length);
                int pad = cnt * MINI - n.data.length;
                mini.write(new byte[pad], 0, pad);
            } else big.add(n);
        }
        byte[] miniBytes = mini.toByteArray();
        int miniFatSectors = miniFat.isEmpty() ? 0 : (miniFat.size() * 4 + SECT - 1) / SECT;
        int dirSectors = (all.size() * 128 + SECT - 1) / SECT;
        int miniStreamSectors = (miniBytes.length + SECT - 1) / SECT;
        int bigSectors = 0;
        for (Node n : big) bigSectors += (n.data.length + SECT - 1) / SECT;
        int content = miniFatSectors + dirSectors + miniStreamSectors + bigSectors;
        int fatSectors = 1;
        while (fatSectors * (SECT / 4) < content + fatSectors) fatSectors++;
        if (fatSectors > 109) throw new IllegalArgumentException("파일이 너무 큼");

        int[] fat = new int[fatSectors * (SECT / 4)];
        java.util.Arrays.fill(fat, FREESECT);
        int s = 0;
        for (int i = 0; i < fatSectors; i++) fat[s++] = FATSECT;
        int miniFatStart = miniFatSectors > 0 ? s : ENDOFCHAIN;
        s = chain(fat, s, miniFatSectors);
        int dirStart = s;
        s = chain(fat, s, dirSectors);
        int miniStreamStart = miniStreamSectors > 0 ? s : ENDOFCHAIN;
        s = chain(fat, s, miniStreamSectors);
        for (Node n : big) {
            n.start = s;
            s = chain(fat, s, (n.data.length + SECT - 1) / SECT);
        }
        root.start = miniStreamStart;

        ByteBuffer out = ByteBuffer.allocate(SECT * (1 + fatSectors + content)).order(ByteOrder.LITTLE_ENDIAN);
        // 머리
        out.put(SIG);
        out.put(new byte[16]);
        out.putShort((short) 0x3E).putShort((short) 3).putShort((short) 0xFFFE).putShort((short) 9).putShort((short) 6);
        out.put(new byte[6]);
        out.putInt(0).putInt(fatSectors).putInt(dirStart).putInt(0).putInt(CUTOFF)
                .putInt(miniFatStart).putInt(miniFatSectors).putInt(ENDOFCHAIN).putInt(0);
        for (int i = 0; i < 109; i++) out.putInt(i < fatSectors ? i : FREESECT);
        // FAT
        for (int v : fat) out.putInt(v);
        // 미니 FAT
        if (miniFatSectors > 0) {
            int pos = out.position();
            for (int v : miniFat) out.putInt(v);
            while (out.position() < pos + miniFatSectors * SECT) out.putInt(FREESECT);
        }
        // 디렉터리
        int dirPos = out.position();
        for (Node n : all) putDir(out, n, n == root ? miniBytes.length : n.storage ? 0 : n.data.length, n == root);
        while (out.position() < dirPos + dirSectors * SECT) putEmptyDir(out);
        // 미니 스트림
        out.put(miniBytes);
        out.position(out.position() + (miniStreamSectors * SECT - miniBytes.length));
        // 큰 스트림
        for (Node n : big) {
            out.put(n.data);
            int pad = ((n.data.length + SECT - 1) / SECT) * SECT - n.data.length;
            out.position(out.position() + pad);
        }
        return out.array();
    }

    private static int chain(int[] fat, int s, int count) {
        for (int i = 0; i < count; i++) fat[s + i] = i == count - 1 ? ENDOFCHAIN : s + i + 1;
        return s + count;
    }

    private static void number(Node n, List<Node> all) {
        n.id = all.size();
        all.add(n);
        for (Node k : n.kids) number(k, all);
    }

    private static List<Node> sorted(List<Node> kids) {
        List<Node> l = new ArrayList<>(kids);
        l.sort(Cfb::cmp);
        return l;
    }

    static int cmp(Node a, Node b) {
        if (a.name.length() != b.name.length()) return a.name.length() - b.name.length();
        String x = a.name.toUpperCase(java.util.Locale.ROOT), y = b.name.toUpperCase(java.util.Locale.ROOT);
        for (int i = 0; i < x.length(); i++) if (x.charAt(i) != y.charAt(i)) return x.charAt(i) - y.charAt(i);
        return 0;
    }

    /** 정렬된 형제들로 균형 잡힌 이진 나무를 만들고 꼭대기 id를 돌려준다. */
    private static int tree(List<Node> l) {
        if (l.isEmpty()) return NOSTREAM;
        int m = l.size() / 2;
        Node n = l.get(m);
        n.left = tree(l.subList(0, m));
        n.right = tree(l.subList(m + 1, l.size()));
        return n.id;
    }

    private static void putDir(ByteBuffer out, Node n, long size, boolean root) {
        byte[] nm = n.name.getBytes(StandardCharsets.UTF_16LE);
        if (nm.length > 62) throw new IllegalArgumentException("이름이 너무 김");
        out.put(nm);
        out.put(new byte[64 - nm.length]);
        out.putShort((short) (nm.length + 2));
        out.put((byte) (root ? 5 : n.storage ? 1 : 2));
        out.put((byte) 1); // 검정
        out.putInt(n.left).putInt(n.right).putInt(n.child);
        out.put(new byte[16]); // clsid
        out.putInt(0);
        out.putLong(0).putLong(0);
        out.putInt(n.storage && !root ? 0 : n.start);
        out.putLong(size);
    }

    private static void putEmptyDir(ByteBuffer out) {
        out.put(new byte[66]);
        out.put((byte) 0).put((byte) 0);
        out.putInt(NOSTREAM).putInt(NOSTREAM).putInt(NOSTREAM);
        out.put(new byte[16]);
        out.putInt(0).putLong(0).putLong(0).putInt(0).putLong(0);
    }

    // ---------------- 읽기 ----------------

    /** 통 안의 모든 스트림을 이름 → 내용으로. (같은 이름이 여럿이면 처음 것) */
    public static Map<String, byte[]> readStreams(byte[] f) {
        if (!isCfb(f)) throw new IllegalArgumentException("복합 문서가 아님");
        ByteBuffer b = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN);
        int shift = b.getShort(30) & 0xFFFF;
        int ss = 1 << shift;
        int miniShift = b.getShort(32) & 0xFFFF;
        int ms = 1 << miniShift;
        int numFat = b.getInt(44), dirStart = b.getInt(48), cutoff = b.getInt(56);
        int miniFatStart = b.getInt(60), difatStart = b.getInt(68), numDifat = b.getInt(72);
        int hdr = Math.max(512, ss);

        List<Integer> fatSecs = new ArrayList<>();
        for (int i = 0; i < 109 && fatSecs.size() < numFat; i++) fatSecs.add(b.getInt(76 + i * 4));
        int d = difatStart;
        for (int k = 0; k < numDifat && d != ENDOFCHAIN && d != FREESECT; k++) {
            int off = hdr + d * ss;
            for (int i = 0; i < ss / 4 - 1 && fatSecs.size() < numFat; i++) fatSecs.add(b.getInt(off + i * 4));
            d = b.getInt(off + ss - 4);
        }
        int per = ss / 4;
        int[] fat = new int[fatSecs.size() * per];
        for (int i = 0; i < fatSecs.size(); i++) {
            int off = hdr + fatSecs.get(i) * ss;
            for (int j = 0; j < per; j++) fat[i * per + j] = b.getInt(off + j * 4);
        }
        byte[] dir = readChain(f, fat, dirStart, ss, hdr, -1);
        byte[] miniFatB = miniFatStart == ENDOFCHAIN ? new byte[0] : readChain(f, fat, miniFatStart, ss, hdr, -1);
        int[] miniFat = new int[miniFatB.length / 4];
        ByteBuffer mf = ByteBuffer.wrap(miniFatB).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < miniFat.length; i++) miniFat[i] = mf.getInt(i * 4);

        ByteBuffer db = ByteBuffer.wrap(dir).order(ByteOrder.LITTLE_ENDIAN);
        int n = dir.length / 128;
        byte[] ministream = new byte[0];
        Map<String, byte[]> res = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int o = i * 128;
            int type = dir[o + 66];
            if (type == 5) {
                long size = db.getLong(o + 120);
                ministream = readChain(f, fat, db.getInt(o + 116), ss, hdr, size);
            }
        }
        for (int i = 0; i < n; i++) {
            int o = i * 128;
            int type = dir[o + 66];
            if (type != 2) continue;
            int nl = db.getShort(o + 64) & 0xFFFF;
            String name = new String(dir, o, Math.max(0, nl - 2), StandardCharsets.UTF_16LE);
            int start = db.getInt(o + 116);
            long size = db.getLong(o + 120);
            if (ss == 512) size &= 0xFFFFFFFFL;
            byte[] data = size < cutoff ? readMini(ministream, miniFat, start, ms, size) : readChain(f, fat, start, ss, hdr, size);
            res.putIfAbsent(name, data);
        }
        return res;
    }

    private static byte[] readChain(byte[] f, int[] fat, int start, int ss, int hdr, long size) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int s = start, guard = 0;
        while (s != ENDOFCHAIN && s != FREESECT && s >= 0 && guard++ < fat.length + 1) {
            int off = hdr + s * ss;
            int len = Math.min(ss, f.length - off);
            if (len <= 0) break;
            o.write(f, off, len);
            if (s >= fat.length) break;
            s = fat[s];
        }
        byte[] r = o.toByteArray();
        if (size >= 0 && size < r.length) r = java.util.Arrays.copyOf(r, (int) size);
        return r;
    }

    private static byte[] readMini(byte[] ms, int[] miniFat, int start, int mss, long size) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int s = start, guard = 0;
        while (s != ENDOFCHAIN && s != FREESECT && s >= 0 && guard++ < miniFat.length + 1) {
            int off = s * mss;
            if (off >= ms.length) break;
            o.write(ms, off, Math.min(mss, ms.length - off));
            if (s >= miniFat.length) break;
            s = miniFat[s];
        }
        byte[] r = o.toByteArray();
        if (size < r.length) r = java.util.Arrays.copyOf(r, (int) size);
        return r;
    }
}
