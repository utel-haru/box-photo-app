package kr.pwinput.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * 엑셀 "열기 암호"(Office 2010 이후 방식, ECMA-376 Agile, AES-256 + SHA-512) 걸기·풀기.
 * 엑셀이 그대로 열 수 있는 파일을 만들고, 엑셀이 저장한 암호 파일을 푼다.
 */
public final class OfficeCrypto {
    private OfficeCrypto() {}

    public static final class WrongPassword extends Exception {
        public WrongPassword() { super("암호가 맞지 않음"); }
    }

    public static final class Unsupported extends Exception {
        public Unsupported(String m) { super(m); }
    }

    static final byte[] BK_VERIFIER_INPUT = hex("fea7d2763b4b9e79");
    static final byte[] BK_VERIFIER_VALUE = hex("d7aa0f6d3061344e");
    static final byte[] BK_KEY = hex("146e0be7abacd0d6");
    static final byte[] BK_HMAC_KEY = hex("5fb2ad010cb9e1f6");
    static final byte[] BK_HMAC_VALUE = hex("a0677f02b22c8433");
    static final int SPIN = 100000;
    static final int SEG = 4096;

    // ---------------- 걸기 ----------------

    public static byte[] encrypt(byte[] plain, String password) throws Exception {
        SecureRandom rnd = new SecureRandom();
        String hash = "SHA-512";
        int keyBytes = 32, block = 16, hashSize = 64;
        byte[] pwSalt = rand(rnd, 16), dataSalt = rand(rnd, 16);
        byte[] secret = rand(rnd, keyBytes);

        byte[] h = iterHash(hash, pwSalt, password, SPIN);
        byte[] verifierInput = rand(rnd, 16);
        byte[] encVerifierInput = aes(true, deriveKey(hash, h, BK_VERIFIER_INPUT, keyBytes), pwSalt, verifierInput);
        byte[] verifierHash = padTo(md(hash).digest(verifierInput), roundUp(hashSize, block), (byte) 0);
        byte[] encVerifierValue = aes(true, deriveKey(hash, h, BK_VERIFIER_VALUE, keyBytes), pwSalt, verifierHash);
        byte[] encKey = aes(true, deriveKey(hash, h, BK_KEY, keyBytes), pwSalt, secret);

        // 내용
        ByteArrayOutputStream pkg = new ByteArrayOutputStream();
        ByteBuffer sz = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(plain.length);
        pkg.write(sz.array());
        for (int i = 0, seg = 0; i < plain.length; i += SEG, seg++) {
            byte[] part = Arrays.copyOfRange(plain, i, Math.min(plain.length, i + SEG));
            part = padTo(part, roundUp(part.length, block), (byte) 0);
            pkg.write(aes(true, secret, segIv(hash, dataSalt, seg, block), part));
        }
        byte[] pkgBytes = pkg.toByteArray();

        // 무결성
        byte[] hmacKey = rand(rnd, hashSize);
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(hmacKey, "HmacSHA512"));
        byte[] hmacValue = mac.doFinal(pkgBytes);
        byte[] encHmacKey = aes(true, secret, blockIv(hash, dataSalt, BK_HMAC_KEY, block), hmacKey);
        byte[] encHmacValue = aes(true, secret, blockIv(hash, dataSalt, BK_HMAC_VALUE, block), hmacValue);

        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\r\n"
                + "<encryption xmlns=\"http://schemas.microsoft.com/office/2006/encryption\" xmlns:p=\"http://schemas.microsoft.com/office/2006/keyEncryptor/password\" xmlns:c=\"http://schemas.microsoft.com/office/2006/keyEncryptor/certificate\">"
                + "<keyData saltSize=\"16\" blockSize=\"16\" keyBits=\"256\" hashSize=\"64\" cipherAlgorithm=\"AES\" cipherChaining=\"ChainingModeCBC\" hashAlgorithm=\"SHA512\" saltValue=\"" + b64(dataSalt) + "\"/>"
                + "<dataIntegrity encryptedHmacKey=\"" + b64(encHmacKey) + "\" encryptedHmacValue=\"" + b64(encHmacValue) + "\"/>"
                + "<keyEncryptors><keyEncryptor uri=\"http://schemas.microsoft.com/office/2006/keyEncryptor/password\">"
                + "<p:encryptedKey spinCount=\"" + SPIN + "\" saltSize=\"16\" blockSize=\"16\" keyBits=\"256\" hashSize=\"64\" cipherAlgorithm=\"AES\" cipherChaining=\"ChainingModeCBC\" hashAlgorithm=\"SHA512\""
                + " saltValue=\"" + b64(pwSalt) + "\" encryptedVerifierHashInput=\"" + b64(encVerifierInput) + "\""
                + " encryptedVerifierHashValue=\"" + b64(encVerifierValue) + "\" encryptedKeyValue=\"" + b64(encKey) + "\"/>"
                + "</keyEncryptor></keyEncryptors></encryption>";
        ByteArrayOutputStream info = new ByteArrayOutputStream();
        info.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 4).putShort((short) 4).putInt(0x40).array());
        info.write(xml.getBytes(StandardCharsets.UTF_8));

        List<Cfb.Node> top = new ArrayList<>();
        top.add(Cfb.Node.storage("\u0006DataSpaces")
                .add(Cfb.Node.stream("Version", versionStream()))
                .add(Cfb.Node.stream("DataSpaceMap", dataSpaceMap()))
                .add(Cfb.Node.storage("DataSpaceInfo")
                        .add(Cfb.Node.stream("StrongEncryptionDataSpace", dataSpaceDef())))
                .add(Cfb.Node.storage("TransformInfo")
                        .add(Cfb.Node.storage("StrongEncryptionTransform")
                                .add(Cfb.Node.stream("\u0006Primary", primary())))));
        top.add(Cfb.Node.stream("EncryptionInfo", info.toByteArray()));
        top.add(Cfb.Node.stream("EncryptedPackage", pkgBytes));
        return Cfb.write(top);
    }

    // ---------------- 풀기 ----------------

    public static byte[] decrypt(byte[] file, String password) throws Exception {
        Map<String, byte[]> s = Cfb.readStreams(file);
        byte[] info = s.get("EncryptionInfo"), pkg = s.get("EncryptedPackage");
        if (info == null || pkg == null) throw new Unsupported("암호 걸린 오피스 파일이 아님");
        ByteBuffer ib = ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN);
        int major = ib.getShort(0), minor = ib.getShort(2);
        if (!(major == 4 && minor == 4))
            throw new Unsupported("오래된 방식(엑셀 2007)의 암호라 못 엶. 엑셀에서 다시 저장해 주세요.");
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Exception ignored) {}
        Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(info, 8, info.length - 8));
        Element kd = first(doc, "keyData");
        Element ek = null;
        NodeList all = doc.getElementsByTagNameNS("*", "encryptedKey");
        if (all.getLength() > 0) ek = (Element) all.item(0);
        if (kd == null || ek == null) throw new Unsupported("암호 정보가 없음(인증서 방식은 안 됨)");
        if (!"AES".equalsIgnoreCase(ek.getAttribute("cipherAlgorithm")) || !"AES".equalsIgnoreCase(kd.getAttribute("cipherAlgorithm")))
            throw new Unsupported("AES가 아닌 암호");

        String pHash = javaHash(ek.getAttribute("hashAlgorithm"));
        int pKey = Integer.parseInt(ek.getAttribute("keyBits")) / 8;
        int pSaltSize = Integer.parseInt(ek.getAttribute("saltSize"));
        int pHashSize = Integer.parseInt(ek.getAttribute("hashSize"));
        int spin = Integer.parseInt(ek.getAttribute("spinCount"));
        byte[] pSalt = unb64(ek.getAttribute("saltValue"));
        byte[] h = iterHash(pHash, pSalt, password, spin);
        byte[] vIn = aes(false, deriveKey(pHash, h, BK_VERIFIER_INPUT, pKey), pSalt, unb64(ek.getAttribute("encryptedVerifierHashInput")));
        byte[] vVal = aes(false, deriveKey(pHash, h, BK_VERIFIER_VALUE, pKey), pSalt, unb64(ek.getAttribute("encryptedVerifierHashValue")));
        byte[] want = md(pHash).digest(Arrays.copyOf(vIn, pSaltSize));
        if (!MessageDigest.isEqual(want, Arrays.copyOf(vVal, pHashSize))) throw new WrongPassword();
        byte[] secret = Arrays.copyOf(aes(false, deriveKey(pHash, h, BK_KEY, pKey), pSalt, unb64(ek.getAttribute("encryptedKeyValue"))), pKey);

        String dHash = javaHash(kd.getAttribute("hashAlgorithm"));
        int dBlock = Integer.parseInt(kd.getAttribute("blockSize"));
        int dHashSize = Integer.parseInt(kd.getAttribute("hashSize"));
        byte[] dSalt = unb64(kd.getAttribute("saltValue"));

        // 무결성 확인(있을 때)
        Element di = first(doc, "dataIntegrity");
        if (di != null && !di.getAttribute("encryptedHmacKey").isEmpty()) {
            byte[] hk = Arrays.copyOf(aes(false, secret, blockIv(dHash, dSalt, BK_HMAC_KEY, dBlock), unb64(di.getAttribute("encryptedHmacKey"))), dHashSize);
            byte[] hv = Arrays.copyOf(aes(false, secret, blockIv(dHash, dSalt, BK_HMAC_VALUE, dBlock), unb64(di.getAttribute("encryptedHmacValue"))), dHashSize);
            String macName = "Hmac" + dHash.replace("-", "");
            Mac mac = Mac.getInstance(macName);
            mac.init(new SecretKeySpec(hk, macName));
            if (!MessageDigest.isEqual(hv, mac.doFinal(pkg))) throw new Unsupported("파일이 손상됨(무결성 확인 실패)");
        }

        long total = ByteBuffer.wrap(pkg, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        if (total < 0 || total > pkg.length) throw new Unsupported("파일 크기가 이상함");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int seg = 0;
        for (int i = 8; i < pkg.length && out.size() < total; i += SEG, seg++) {
            int len = Math.min(SEG, pkg.length - i);
            len -= len % dBlock;
            if (len <= 0) break;
            out.write(aes(false, secret, segIv(dHash, dSalt, seg, dBlock), Arrays.copyOfRange(pkg, i, i + len)));
        }
        return Arrays.copyOf(out.toByteArray(), (int) total);
    }

    // ---------------- 도우미 ----------------

    static byte[] iterHash(String hash, byte[] salt, String password, int spin) throws Exception {
        MessageDigest m = md(hash);
        m.update(salt);
        byte[] h = m.digest(password.getBytes(StandardCharsets.UTF_16LE));
        byte[] it = new byte[4];
        for (int i = 0; i < spin; i++) {
            it[0] = (byte) i; it[1] = (byte) (i >>> 8); it[2] = (byte) (i >>> 16); it[3] = (byte) (i >>> 24);
            m.update(it);
            h = m.digest(h);
        }
        return h;
    }

    static byte[] deriveKey(String hash, byte[] h, byte[] blockKey, int keyBytes) throws Exception {
        MessageDigest m = md(hash);
        m.update(h);
        return padTo(m.digest(blockKey), keyBytes, (byte) 0x36);
    }

    static byte[] segIv(String hash, byte[] salt, int seg, int block) throws Exception {
        byte[] i = {(byte) seg, (byte) (seg >>> 8), (byte) (seg >>> 16), (byte) (seg >>> 24)};
        return blockIv(hash, salt, i, block);
    }

    static byte[] blockIv(String hash, byte[] salt, byte[] blockKey, int block) throws Exception {
        MessageDigest m = md(hash);
        m.update(salt);
        return padTo(m.digest(blockKey), block, (byte) 0x36);
    }

    static byte[] aes(boolean enc, byte[] key, byte[] iv, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(enc ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(padTo(iv, 16, (byte) 0x36)));
        return c.doFinal(data);
    }

    static MessageDigest md(String n) throws Exception { return MessageDigest.getInstance(n); }

    static String javaHash(String a) throws Unsupported {
        switch (a.toUpperCase()) {
            case "SHA512": return "SHA-512";
            case "SHA384": return "SHA-384";
            case "SHA256": return "SHA-256";
            case "SHA1": return "SHA-1";
            default: throw new Unsupported("모르는 해시: " + a);
        }
    }

    static byte[] padTo(byte[] b, int n, byte fill) {
        if (b.length == n) return b;
        byte[] r = Arrays.copyOf(b, n);
        for (int i = b.length; i < n; i++) r[i] = fill;
        return r;
    }

    static int roundUp(int n, int b) { return (n + b - 1) / b * b; }

    static byte[] rand(SecureRandom r, int n) { byte[] b = new byte[n]; r.nextBytes(b); return b; }

    static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }

    static byte[] unb64(String s) { return Base64.getMimeDecoder().decode(s); }

    static Element first(Document d, String local) {
        NodeList l = d.getElementsByTagNameNS("*", local);
        for (int i = 0; i < l.getLength(); i++) if (l.item(i).getNodeType() == Node.ELEMENT_NODE) return (Element) l.item(i);
        return null;
    }

    static byte[] hex(String s) {
        byte[] r = new byte[s.length() / 2];
        for (int i = 0; i < r.length; i++) r[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return r;
    }

    // DataSpaces 스트림들 (MS-OFFCRYPTO 2.1)
    static byte[] lpp4(String s) {
        byte[] u = s.getBytes(StandardCharsets.UTF_16LE);
        int pad = (4 - u.length % 4) % 4;
        ByteBuffer b = ByteBuffer.allocate(4 + u.length + pad).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(u.length).put(u);
        return b.array();
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    static byte[] ints(int... v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int x : v) b.putInt(x);
        return b.array();
    }

    static byte[] versionStream() {
        return cat(lpp4("Microsoft.Container.DataSpaces"), ints(1, 1, 1)); // 각 버전 1.0 (주 1, 부 0)
    }

    static byte[] dataSpaceMap() {
        byte[] entry = cat(ints(1, 0), lpp4("EncryptedPackage"), lpp4("StrongEncryptionDataSpace"));
        return cat(ints(8, 1, entry.length + 4), entry);
    }

    static byte[] dataSpaceDef() {
        return cat(ints(8, 1), lpp4("StrongEncryptionTransform"));
    }

    static byte[] primary() {
        byte[] id = lpp4("{FF9A3F03-56EF-4613-BDD5-5A41C1D07246}");
        byte[] head = cat(ints(8 + id.length, 1), id);
        return cat(head, lpp4("Microsoft.Container.EncryptionTransform"), ints(1, 1, 1), ints(0, 0, 0, 4));
    }
}
