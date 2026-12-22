package com.example.order.utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** Builds order spreadsheets in the layout read by {@link ReadXlsx}. */
public final class XlsxFixtures {

    private XlsxFixtures() {
    }

    /** Each row: {sku, quantity, unitPriceCents}. */
    public static byte[] orderBySku(Object[]... rows) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("order");
            Row header = sheet.createRow(0);
            String[] titles = {"item_id", "sku_code", "quantity", "unit_price_cents", "document_ids"};
            for (int i = 0; i < titles.length; i++) {
                header.createCell(i).setCellValue(titles[i]);
            }
            int r = 1;
            for (Object[] row : rows) {
                Row line = sheet.createRow(r++);
                line.createCell(1).setCellValue((String) row[0]);
                line.createCell(2).setCellValue(((Number) row[1]).doubleValue());
                line.createCell(3).setCellValue(((Number) row[2]).doubleValue());
            }
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A valid .xlsx whose only sheet contains the given raw {@code <sheetData>} content. */
    public static byte[] withSheetData(String sheetData) {
        return replacePart(orderBySku(), "xl/worksheets/sheet1.xml",
                "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>"
                        + sheetData + "</sheetData></worksheet>");
    }

    /** {@code count} order lines below a header row, each {sku, 1, 25}. */
    public static byte[] withOrderLines(int count) {
        return withSheetData("<row r=\"1\"/>" + orderLines(count));
    }

    /** {@code count} order lines from Excel row 2 on; row 1 does not exist in the file. */
    public static byte[] withOrderLinesButNoHeader(int count) {
        return withSheetData(orderLines(count));
    }

    private static String orderLines(int count) {
        StringBuilder rows = new StringBuilder();
        for (int r = 2; r <= count + 1; r++) {
            rows.append("<row r=\"").append(r).append("\"><c r=\"B").append(r)
                    .append("\" t=\"inlineStr\"><is><t>BOLT</t></is></c><c r=\"C").append(r)
                    .append("\"><v>1</v></c><c r=\"D").append(r).append("\"><v>25</v></c></row>");
        }
        return rows.toString();
    }

    /** Copies the file with one zip entry replaced. */
    public static byte[] replacePart(byte[] xlsx, String name, String content) {
        return copy(xlsx, name, content, Map.of());
    }

    /** Copies the file and appends zip entries. */
    public static byte[] addParts(byte[] xlsx, Map<String, String> parts) {
        return copy(xlsx, null, null, parts);
    }

    private static byte[] copy(byte[] xlsx, String name, String content, Map<String, String> added) {
        try (ZipInputStream in = new ZipInputStream(new java.io.ByteArrayInputStream(xlsx));
                ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            try (ZipOutputStream out = new ZipOutputStream(bytes)) {
                boolean replaced = name == null;
                for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                    out.putNextEntry(new ZipEntry(entry.getName()));
                    if (entry.getName().equals(name)) {
                        out.write(content.getBytes(StandardCharsets.UTF_8));
                        replaced = true;
                    } else {
                        in.transferTo(out);
                    }
                    out.closeEntry();
                }
                for (Map.Entry<String, String> part : added.entrySet()) {
                    out.putNextEntry(new ZipEntry(part.getKey()));
                    out.write(part.getValue().getBytes(StandardCharsets.UTF_8));
                    out.closeEntry();
                }
                if (!replaced) {
                    throw new IllegalArgumentException("No entry " + name);
                }
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
