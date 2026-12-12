package kr.pwinput.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** 글자만 든 시트 하나짜리 엑셀(.xlsx) 쓰기·읽기. */
public final class Xlsx {
    private Xlsx() {}

    static final String NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    static final String RNS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    public static boolean isZip(byte[] b) {
        return b != null && b.length > 4 && b[0] == 'P' && b[1] == 'K';
    }

    /** rows[0] 은 머리줄(굵게). 모든 칸은 글자 형식(0으로 시작하는 비번이 숫자로 바뀌지 않게). */
    public static byte[] write(List<String[]> rows, String sheetName, int[] widths) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bo)) {
            put(z, "[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                    + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
                    + "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
                    + "</Types>");
            put(z, "_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                    + "</Relationships>");
            put(z, "xl/workbook.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<workbook xmlns=\"" + NS + "\" xmlns:r=\"" + RNS + "\">"
                    + "<sheets><sheet name=\"" + esc(sheetName) + "\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            put(z, "xl/_rels/workbook.xml.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
                    + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
                    + "</Relationships>");
            put(z, "xl/styles.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<styleSheet xmlns=\"" + NS + "\">"
                    + "<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"맑은 고딕\"/></font><font><b/><sz val=\"11\"/><name val=\"맑은 고딕\"/></font></fonts>"
                    + "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill></fills>"
                    + "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>"
                    + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
                    + "<cellXfs count=\"3\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
                    + "<xf numFmtId=\"49\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>"
                    + "<xf numFmtId=\"49\" fontId=\"1\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\" applyFont=\"1\"/></cellXfs>"
                    + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
                    + "</styleSheet>");
            StringBuilder s = new StringBuilder();
            s.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
                    .append("<worksheet xmlns=\"").append(NS).append("\" xmlns:r=\"").append(RNS).append("\">")
                    .append("<sheetViews><sheetView workbookViewId=\"0\"><pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews>")
                    .append("<sheetFormatPr defaultRowHeight=\"16.5\"/><cols>");
            for (int i = 0; i < widths.length; i++)
                s.append("<col min=\"").append(i + 1).append("\" max=\"").append(i + 1).append("\" width=\"").append(widths[i]).append("\" style=\"1\" customWidth=\"1\"/>");
            s.append("</cols><sheetData>");
            for (int r = 0; r < rows.size(); r++) {
                String[] row = rows.get(r);
                s.append("<row r=\"").append(r + 1).append("\">");
                for (int c = 0; c < row.length; c++) {
                    String v = row[c] == null ? "" : row[c];
                    s.append("<c r=\"").append(col(c)).append(r + 1).append("\" s=\"").append(r == 0 ? 2 : 1).append("\"");
                    if (v.isEmpty()) { s.append("/>"); continue; }
                    s.append(" t=\"inlineStr\"><is><t xml:space=\"preserve\">").append(esc(v)).append("</t></is></c>");
                }
                s.append("</row>");
            }
            s.append("</sheetData></worksheet>");
            put(z, "xl/worksheets/sheet1.xml", s.toString());
        }
        return bo.toByteArray();
    }

    /** 첫 시트를 줄 목록으로. 빈 칸은 "". */
    public static List<String[]> read(byte[] xlsx) throws Exception {
        Map<String, byte[]> parts = new HashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            ZipEntry e;
            long total = 0;
            while ((e = z.getNextEntry()) != null) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = z.read(buf)) > 0) {
                    o.write(buf, 0, n);
                    total += n;
                    if (total > 50_000_000) throw new IllegalArgumentException("파일이 너무 큼");
                }
                parts.put(e.getName().replace('\\', '/').replaceFirst("^/", ""), o.toByteArray());
            }
        }
        Document wb = parse(parts.get("xl/workbook.xml"));
        if (wb == null) throw new IllegalArgumentException("엑셀 파일이 아님");
        Element sheet = firstEl(wb, "sheet");
        String rid = sheet == null ? null : sheet.getAttributeNS(RNS, "id");
        String target = "worksheets/sheet1.xml";
        Document rels = parse(parts.get("xl/_rels/workbook.xml.rels"));
        if (rels != null && rid != null) {
            NodeList rl = rels.getElementsByTagNameNS("*", "Relationship");
            for (int i = 0; i < rl.getLength(); i++) {
                Element r = (Element) rl.item(i);
                if (rid.equals(r.getAttribute("Id"))) target = r.getAttribute("Target");
            }
        }
        String path = target.startsWith("/") ? target.substring(1) : "xl/" + target;
        Document sh = parse(parts.get(path));
        if (sh == null) throw new IllegalArgumentException("시트를 못 찾음");

        List<String> shared = new ArrayList<>();
        Document ss = parse(parts.get("xl/sharedStrings.xml"));
        if (ss != null) {
            NodeList sis = ss.getElementsByTagNameNS("*", "si");
            for (int i = 0; i < sis.getLength(); i++) shared.add(text((Element) sis.item(i)));
        }

        List<String[]> out = new ArrayList<>();
        NodeList rows = sh.getElementsByTagNameNS("*", "row");
        int lastRow = 0;
        for (int i = 0; i < rows.getLength(); i++) {
            Element row = (Element) rows.item(i);
            int rn = row.hasAttribute("r") ? Integer.parseInt(row.getAttribute("r")) : lastRow + 1;
            while (lastRow + 1 < rn) { out.add(new String[0]); lastRow++; }
            lastRow = rn;
            List<String> cells = new ArrayList<>();
            NodeList cs = row.getElementsByTagNameNS("*", "c");
            int next = 0;
            for (int j = 0; j < cs.getLength(); j++) {
                Element c = (Element) cs.item(j);
                int ci = c.hasAttribute("r") ? colIndex(c.getAttribute("r")) : next;
                next = ci + 1;
                while (cells.size() < ci) cells.add("");
                String t = c.getAttribute("t");
                String v;
                if ("inlineStr".equals(t)) {
                    Element is = child(c, "is");
                    v = is == null ? "" : text(is);
                } else {
                    Element ve = child(c, "v");
                    String raw = ve == null ? "" : ve.getTextContent();
                    if ("s".equals(t)) {
                        int k = raw.isEmpty() ? -1 : Integer.parseInt(raw.trim());
                        v = k >= 0 && k < shared.size() ? shared.get(k) : "";
                    } else if ("b".equals(t)) v = "1".equals(raw) ? "TRUE" : "FALSE";
                    else if (t.isEmpty() || "n".equals(t)) v = number(raw);
                    else v = raw;
                }
                cells.add(v);
            }
            out.add(cells.toArray(new String[0]));
        }
        return out;
    }

    static String number(String raw) {
        try {
            java.math.BigDecimal d = new java.math.BigDecimal(raw.trim());
            return d.stripTrailingZeros().toPlainString();
        } catch (Exception e) {
            return raw;
        }
    }

    // 셀 글자: <t> 들을 이어 붙임 (윗첨자 발음 표시 rPh 는 뺌)
    static String text(Element e) {
        StringBuilder b = new StringBuilder();
        collect(e, b);
        return b.toString();
    }

    private static void collect(Node n, StringBuilder b) {
        for (Node k = n.getFirstChild(); k != null; k = k.getNextSibling()) {
            if (k.getNodeType() != Node.ELEMENT_NODE) continue;
            String ln = k.getLocalName();
            if ("rPh".equals(ln) || "phoneticPr".equals(ln)) continue;
            if ("t".equals(ln)) b.append(k.getTextContent());
            else collect(k, b);
        }
    }

    static Element child(Element e, String local) {
        for (Node k = e.getFirstChild(); k != null; k = k.getNextSibling())
            if (k.getNodeType() == Node.ELEMENT_NODE && local.equals(k.getLocalName())) return (Element) k;
        return null;
    }

    static Element firstEl(Document d, String local) {
        NodeList l = d.getElementsByTagNameNS("*", local);
        return l.getLength() == 0 ? null : (Element) l.item(0);
    }

    static Document parse(byte[] b) throws Exception {
        if (b == null) return null;
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Exception ignored) {}
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(b));
    }

    static int colIndex(String ref) {
        int c = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') c = c * 26 + (ch - 'A' + 1);
            else if (ch >= 'a' && ch <= 'z') c = c * 26 + (ch - 'a' + 1);
            else break;
        }
        return c - 1;
    }

    static String col(int i) {
        StringBuilder b = new StringBuilder();
        i++;
        while (i > 0) { int r = (i - 1) % 26; b.insert(0, (char) ('A' + r)); i = (i - 1) / 26; }
        return b.toString();
    }

    static void put(ZipOutputStream z, String name, String body) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(body.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                default:
                    if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') break; // XML에 못 넣는 제어문자는 뺌
                    b.append(c);
            }
        }
        return b.toString();
    }
}
