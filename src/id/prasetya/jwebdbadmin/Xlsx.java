package id.prasetya.jwebdbadmin;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Minimal streaming .xlsx (Office Open XML) writer — no third-party library, only the
 * JDK's java.util.zip. Rows are written as they are read from the ResultSet, so memory
 * stays flat for large exports. Numbers stay numbers, dates become real Excel dates,
 * everything else is an inline string (no shared-strings table needed).
 */
final class Xlsx {

    private Xlsx() {}

    private static final int MAX_ROWS = 1048576;      // Excel sheet limit, header included
    private static final int MAX_CELL = 32767;        // Excel per-cell character limit
    private static final long EPOCH_1900_DAYS = 25569; // days from 1899-12-30 to 1970-01-01

    // style ids from styles.xml below
    private static final int S_HEADER = 1, S_DATETIME = 2, S_DATE = 3;

    /** Streams the FULL result of a single statement as an .xlsx workbook. */
    static void write(Connection c, String sql, OutputStream os) throws IOException {
        try {
            Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            try {
                try {
                    String url = c.getMetaData().getURL();
                    if (url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")))
                        st.setFetchSize(Integer.MIN_VALUE);
                } catch (Exception ignore) {}
                boolean hasRs = st.execute(sql);
                ZipOutputStream zip = new ZipOutputStream(os);
                putText(zip, "[Content_Types].xml", CONTENT_TYPES);
                putText(zip, "_rels/.rels", ROOT_RELS);
                putText(zip, "xl/workbook.xml", WORKBOOK);
                putText(zip, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS);
                putText(zip, "xl/styles.xml", STYLES);
                zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
                Writer w = new OutputStreamWriter(zip, "UTF-8");
                if (hasRs) sheetFromResultSet(w, st.getResultSet());
                else sheetUpdateCount(w, st.getUpdateCount());
                w.flush();
                zip.closeEntry();
                zip.finish();
                zip.flush(); // leave the underlying stream open — the HTTP layer owns it
            } finally {
                try { st.close(); } catch (Exception ignore) {}
            }
        } catch (SQLException e) {
            throw new IOException(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static void sheetUpdateCount(Writer w, int count) throws IOException {
        sheetStart(w, 1);
        w.write("<row r=\"1\">");
        textCell(w, "A1", "updateCount", S_HEADER);
        w.write("</row><row r=\"2\"><c r=\"A2\"><v>" + count + "</v></c></row>");
        sheetEnd(w);
    }

    private static void sheetFromResultSet(Writer w, ResultSet rs) throws SQLException, IOException {
        ResultSetMetaData md = rs.getMetaData();
        int nc = md.getColumnCount();
        sheetStart(w, nc);
        w.write("<row r=\"1\">");
        for (int i = 1; i <= nc; i++) textCell(w, ref(i, 1), md.getColumnLabel(i), S_HEADER);
        w.write("</row>");
        int r = 1;
        while (rs.next()) {
            if (++r > MAX_ROWS) break; // beyond what a worksheet can hold
            w.write("<row r=\"" + r + "\">");
            for (int i = 1; i <= nc; i++) cell(w, ref(i, r), rs, i);
            w.write("</row>");
        }
        rs.close();
        sheetEnd(w);
    }

    private static void cell(Writer w, String ref, ResultSet rs, int i) throws SQLException, IOException {
        Object v = rs.getObject(i);
        if (v == null) return; // empty cell
        if (v instanceof Boolean) {
            w.write("<c r=\"" + ref + "\" t=\"b\"><v>" + (((Boolean) v).booleanValue() ? 1 : 0) + "</v></c>");
        } else if (v instanceof Number) {
            String n = v instanceof java.math.BigDecimal ? ((java.math.BigDecimal) v).toPlainString() : v.toString();
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || n.length() > 15 && !(v instanceof Double)) {
                textCell(w, ref, n, 0); // keep long ids/decimals exact: Excel numbers hold ~15 digits
            } else {
                w.write("<c r=\"" + ref + "\"><v>" + n + "</v></c>");
            }
        } else if (v instanceof java.util.Date) {
            dateCell(w, ref, (java.util.Date) v, v instanceof java.sql.Date ? S_DATE : S_DATETIME);
        } else if (v instanceof byte[]) {
            byte[] b = (byte[]) v;
            StringBuilder sb = new StringBuilder("0x");
            for (int k = 0; k < b.length && k < 64; k++) sb.append(String.format("%02x", b[k]));
            if (b.length > 64) sb.append("… (").append(b.length).append(" bytes)");
            textCell(w, ref, sb.toString(), 0);
        } else if (v instanceof java.sql.Clob) {
            java.sql.Clob cl = (java.sql.Clob) v;
            textCell(w, ref, cl.getSubString(1, (int) Math.min(cl.length(), MAX_CELL)), 0);
        } else {
            textCell(w, ref, String.valueOf(v), 0);
        }
    }

    private static void dateCell(Writer w, String ref, java.util.Date d, int style) throws IOException {
        long local = d.getTime() + java.util.TimeZone.getDefault().getOffset(d.getTime());
        double serial = EPOCH_1900_DAYS + local / 86400000.0;
        if (serial < 1) { // before 1900-01-01 (or MySQL zero dates): Excel cannot show it as a date
            textCell(w, ref, d.toString(), 0);
            return;
        }
        w.write("<c r=\"" + ref + "\" s=\"" + style + "\"><v>" + new java.math.BigDecimal(serial).setScale(8,
                java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "</v></c>");
    }

    private static void textCell(Writer w, String ref, String s, int style) throws IOException {
        if (s.length() > MAX_CELL) s = s.substring(0, MAX_CELL);
        w.write("<c r=\"" + ref + "\" t=\"inlineStr\"" + (style > 0 ? " s=\"" + style + "\"" : "")
                + "><is><t xml:space=\"preserve\">");
        escape(w, s);
        w.write("</t></is></c>");
    }

    /** XML-escapes and drops characters that are illegal in XML 1.0. */
    private static void escape(Writer w, String s) throws IOException {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '&': w.write("&amp;"); break;
                case '<': w.write("&lt;"); break;
                case '>': w.write("&gt;"); break;
                case '\t': case '\n': case '\r': w.write(ch); break;
                default:
                    boolean ok = ch >= 0x20 && ch != 0xFFFE && ch != 0xFFFF
                            && (!Character.isSurrogate(ch)
                                || Character.isHighSurrogate(ch) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))
                                || Character.isLowSurrogate(ch) && i > 0 && Character.isHighSurrogate(s.charAt(i - 1)));
                    if (ok) w.write(ch);
            }
        }
    }

    /** 1-based column/row → "A1", "AB12". */
    private static String ref(int col, int row) {
        StringBuilder sb = new StringBuilder();
        for (int c = col; c > 0; c = (c - 1) / 26) sb.insert(0, (char) ('A' + (c - 1) % 26));
        return sb.append(row).toString();
    }

    private static void sheetStart(Writer w, int cols) throws IOException {
        w.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetViews><sheetView workbookViewId=\"0\"><pane ySplit=\"1\" topLeftCell=\"A2\" "
                + "activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews>"
                + "<sheetFormatPr defaultRowHeight=\"15\"/>"
                + "<cols><col min=\"1\" max=\"" + Math.max(cols, 1) + "\" width=\"18\" customWidth=\"1\"/></cols>"
                + "<sheetData>");
    }

    private static void sheetEnd(Writer w) throws IOException {
        w.write("</sheetData></worksheet>");
    }

    private static void putText(ZipOutputStream zip, String name, String body) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(body.getBytes("UTF-8"));
        zip.closeEntry();
    }

    private static final String XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";

    private static final String CONTENT_TYPES = XML
            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
            + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
            + "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
            + "</Types>";

    private static final String ROOT_RELS = XML
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
            + "</Relationships>";

    private static final String WORKBOOK = XML
            + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
            + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
            + "<sheets><sheet name=\"Result\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>";

    private static final String WORKBOOK_RELS = XML
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
            + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
            + "</Relationships>";

    // xf 0 default, 1 bold header, 2 date+time, 3 date
    private static final String STYLES = XML
            + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
            + "<numFmts count=\"2\"><numFmt numFmtId=\"164\" formatCode=\"yyyy\\-mm\\-dd\\ hh:mm:ss\"/>"
            + "<numFmt numFmtId=\"165\" formatCode=\"yyyy\\-mm\\-dd\"/></numFmts>"
            + "<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"Calibri\"/></font>"
            + "<font><b/><sz val=\"11\"/><name val=\"Calibri\"/></font></fonts>"
            + "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill>"
            + "<fill><patternFill patternType=\"gray125\"/></fill></fills>"
            + "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>"
            + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
            + "<cellXfs count=\"4\">"
            + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
            + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyFont=\"1\"/>"
            + "<xf numFmtId=\"164\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>"
            + "<xf numFmtId=\"165\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>"
            + "</cellXfs>"
            + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
            + "</styleSheet>";
}
