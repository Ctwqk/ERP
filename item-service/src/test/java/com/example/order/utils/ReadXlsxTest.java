package com.example.order.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mockStatic;

import com.example.order.dto.CreateOrderRequest;
import com.example.order.dto.OrderItemRequest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

class ReadXlsxTest {

    @Test
    void readsOrderLinesBySku() throws Exception {
        byte[] file = XlsxFixtures.orderBySku(new Object[] {"BOLT-M8", 100, 25}, new Object[] {"NUT-M8", 50, 10});

        CreateOrderRequest request = ReadXlsx.readOrder(new ByteArrayInputStream(file));

        assertThat(request.items()).hasSize(2);
        OrderItemRequest first = request.items().get(0);
        assertThat(first.sku()).isEqualTo("BOLT-M8");
        assertThat(first.itemId()).isNull();
        assertThat(first.quantity()).isEqualTo(100);
        assertThat(first.unitPriceCents()).isEqualTo(25L);
        assertThat(request.items().get(1).sku()).isEqualTo("NUT-M8");
        assertThat(request.documentIds()).isEmpty();
    }

    @Test
    void supportsItemIdsDocumentIdsAndMetaColumns() throws Exception {
        UUID itemId = UUID.randomUUID();
        UUID doc1 = UUID.randomUUID();
        UUID doc2 = UUID.randomUUID();
        byte[] file;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("header");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue(itemId.toString());
            row.createCell(2).setCellValue(3);
            row.createCell(3).setCellValue(1999);
            row.createCell(4).setCellValue(doc1 + ", " + doc2);
            row.createCell(5).setCellValue("Widget");
            row.createCell(6).setCellValue("FG");
            row.createCell(7).setCellValue("EA");
            wb.write(out);
            file = out.toByteArray();
        }

        ReadXlsx.ExcelOrderData data = ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(file));

        assertThat(data.orderRequest().items()).singleElement().satisfies(i -> {
            assertThat(i.itemId()).isEqualTo(itemId);
            assertThat(i.quantity()).isEqualTo(3);
            assertThat(i.unitPriceCents()).isEqualTo(1999L);
        });
        assertThat(data.orderRequest().documentIds()).containsExactlyInAnyOrder(doc1, doc2);
        assertThat(data.rows()).singleElement().satisfies(r -> {
            assertThat(r.name()).isEqualTo("Widget");
            assertThat(r.itemType()).isEqualTo("FG");
            assertThat(r.baseUomCode()).isEqualTo("EA");
        });
    }

    @Test
    void skipsOnlyEmptyRowsAndPreservesFollowingItems() throws Exception {
        byte[] file;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("header");
            sheet.createRow(1); // physical empty row
            // row 2 is absent
            Row whitespace = sheet.createRow(3);
            whitespace.createCell(1).setCellValue("  ");
            whitespace.createCell(2).setCellValue(" ");
            whitespace.createCell(3).setCellValue("\t");
            sheet.createRow(4).createCell(0).setBlank();
            Row good = sheet.createRow(5);
            good.createCell(1).setCellValue("OK");
            good.createCell(2).setCellValue(2);
            good.createCell(3).setCellValue(7);
            wb.write(out);
            file = out.toByteArray();
        }

        CreateOrderRequest request = ReadXlsx.readOrder(new ByteArrayInputStream(file));
        ReadXlsx.ExcelOrderData data = ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(file));

        assertThat(request.items()).containsExactly(new OrderItemRequest(null, "OK", 2, 7L));
        assertThat(data.orderRequest().items()).containsExactly(new OrderItemRequest(null, "OK", 2, 7L));
        assertThat(data.rows()).singleElement().satisfies(row ->
                assertThat(row.itemRequest()).isEqualTo(new OrderItemRequest(null, "OK", 2, 7L)));
    }

    @ParameterizedTest
    @CsvSource({
            "1.5, 25",
            "2147483648, 25",
            "1.0E30, 25",
            "2, 25.5",
            "2, 9.223372036854776E18",
            "2, 1.0E30"
    })
    void rejectsFractionalAndOverflowingNumericCells(double quantity, double unitPriceCents) {
        byte[] file = XlsxFixtures.orderBySku(new Object[] {"A", quantity, unitPriceCents});

        assertRejectedByBothReaders(file);
    }

    @ParameterizedTest
    @ValueSource(longs = {9007199254740991L, 9223372036854774784L})
    void preservesValidNumericIntegerBoundaries(long unitPriceCents) throws Exception {
        byte[] file = XlsxFixtures.orderBySku(new Object[] {"LIMIT", 2147483647, unitPriceCents});

        OrderItemRequest item = ReadXlsx.readOrder(new ByteArrayInputStream(file)).items().get(0);
        OrderItemRequest itemWithMeta = ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(file))
                .orderRequest().items().get(0);

        assertThat(item).isEqualTo(new OrderItemRequest(null, "LIMIT", 2147483647, unitPriceCents));
        assertThat(itemWithMeta).isEqualTo(new OrderItemRequest(null, "LIMIT", 2147483647, unitPriceCents));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void rejectsIncompleteRowsInsteadOfImportingOnlyCompleteRows(int missingColumn) throws Exception {
        byte[] file = workbook(sheet -> {
            Row good = sheet.createRow(1);
            good.createCell(1).setCellValue("OK");
            good.createCell(2).setCellValue(2);
            good.createCell(3).setCellValue(7);
            Row incomplete = sheet.createRow(2);
            incomplete.createCell(1).setCellValue("MISSING");
            incomplete.createCell(2).setCellValue(3);
            incomplete.createCell(3).setCellValue(8);
            incomplete.removeCell(incomplete.getCell(missingColumn));
        });

        assertRejectedByBothReaders(file);
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5, 6, 7, 8})
    void rejectsRowsContainingOnlyOptionalFields(int column) throws Exception {
        byte[] file = workbook(sheet -> sheet.createRow(1).createCell(column)
                .setCellValue("bb962c36-28b5-4467-8908-804cd19b742a"));

        assertRejectedByBothReaders(file);
    }

    @ParameterizedTest
    @EnumSource(value = CellType.class, names = {"BOOLEAN", "FORMULA", "ERROR"})
    void rejectsUnsupportedCellTypesInsteadOfTreatingTheRowAsEmpty(CellType type) throws Exception {
        byte[] file = workbook(sheet -> {
            Cell cell = sheet.createRow(1).createCell(5);
            switch (type) {
                case BOOLEAN -> cell.setCellValue(true);
                case FORMULA -> cell.setCellFormula("1+1");
                case ERROR -> cell.setCellErrorValue(FormulaError.DIV0.getCode());
                default -> throw new IllegalArgumentException("Unsupported test cell type");
            }
        });

        assertRejectedByBothReaders(file);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-uuid", "1-1-1-1-1"})
    void rejectsInvalidExplicitItemIdsEvenWhenSkuIsPresent(String itemId) throws Exception {
        byte[] file = workbook(sheet -> {
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue(itemId);
            row.createCell(1).setCellValue("VALID-SKU");
            row.createCell(2).setCellValue(1);
            row.createCell(3).setCellValue(25);
        });

        assertRejectedByBothReaders(file);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-uuid", "1-1-1-1-1"})
    void rejectsInvalidExplicitDocumentIds(String documentId) throws Exception {
        byte[] file = workbook(sheet -> {
            Row row = sheet.createRow(1);
            row.createCell(1).setCellValue("VALID-SKU");
            row.createCell(2).setCellValue(1);
            row.createCell(3).setCellValue(25);
            row.createCell(4).setCellValue("bb962c36-28b5-4467-8908-804cd19b742a, " + documentId);
        });

        assertRejectedByBothReaders(file);
    }

    @ParameterizedTest
    @CsvSource({"0, BOOLEAN", "0, FORMULA", "0, ERROR", "4, BOOLEAN", "4, FORMULA", "4, ERROR"})
    void rejectsUnsupportedIdCellsOnOtherwiseValidRows(int column, CellType type) throws Exception {
        byte[] file = workbook(sheet -> {
            Row row = sheet.createRow(1);
            row.createCell(1).setCellValue("VALID-SKU");
            row.createCell(2).setCellValue(1);
            row.createCell(3).setCellValue(25);
            Cell cell = row.createCell(column);
            switch (type) {
                case BOOLEAN -> cell.setCellValue(true);
                case FORMULA -> cell.setCellFormula("1+1");
                case ERROR -> cell.setCellErrorValue(FormulaError.DIV0.getCode());
                default -> throw new IllegalArgumentException("Unsupported test cell type");
            }
        });

        assertRejectedByBothReaders(file);
    }

    @ParameterizedTest
    @ValueSource(doubles = {123.5, 9.223372036854776E18, 1.0E30})
    void rejectsNumericSkusThatWouldBeTruncatedOrSaturated(double sku) throws Exception {
        byte[] file = workbook(sheet -> {
            Row row = sheet.createRow(1);
            row.createCell(1).setCellValue(sku);
            row.createCell(2).setCellValue(1);
            row.createCell(3).setCellValue(25);
        });

        assertRejectedByBothReaders(file);
    }

    @Test
    void preservesIntegralNumericSkus() throws Exception {
        byte[] file = workbook(sheet -> {
            Row row = sheet.createRow(1);
            row.createCell(1).setCellValue(123);
            row.createCell(2).setCellValue(1);
            row.createCell(3).setCellValue(25);
        });

        OrderItemRequest expected = new OrderItemRequest(null, "123", 1, 25L);
        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(file)).items()).containsExactly(expected);
        assertThat(ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(file)).orderRequest().items())
                .containsExactly(expected);
    }

    @Test
    void textCellsWithNumbersAreAccepted() throws Exception {
        byte[] file;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("header");
            Row row = sheet.createRow(1);
            row.createCell(1).setCellValue("TXT");
            row.createCell(2).setCellValue(" 4 ");
            row.createCell(3).setCellValue("250");
            wb.write(out);
            file = out.toByteArray();
        }

        OrderItemRequest item = ReadXlsx.readOrder(new ByteArrayInputStream(file)).items().get(0);

        assertThat(item.quantity()).isEqualTo(4);
        assertThat(item.unitPriceCents()).isEqualTo(250L);
    }

    @Test
    void nonSpreadsheetInputIsRejected() {
        assertThatThrownBy(() -> ReadXlsx.readOrder(new ByteArrayInputStream("plain text".getBytes())))
                .isInstanceOf(Exception.class);
    }

    @Test
    void readsAsManyRowsAsAllowedAndRejectsOneMore() throws Exception {
        byte[] largest = XlsxFixtures.withOrderLines(ReadXlsx.MAX_DATA_ROWS);

        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(largest)).items()).hasSize(ReadXlsx.MAX_DATA_ROWS)
                .allMatch(new OrderItemRequest(null, "BOLT", 1, 25L)::equals);
        assertRejectedBeforeLoading(XlsxFixtures.withOrderLines(ReadXlsx.MAX_DATA_ROWS + 1), "more than 5000 rows");
    }

    @Test
    void rejectsSmallFileWith200kRows() {
        assertRejectedBeforeLoading(XlsxFixtures.withSheetData(numbered("<row r=\"%d\"/>", 200_000)), "more than 5000 rows");
    }

    @Test
    void rejectsHugeNumberOfCellsInOneRow() {
        assertRejectedBeforeLoading(XlsxFixtures.withSheetData("<row>" + numbered("<c s=\"%d\"/>", 300_000) + "</row>"),
                "too much content");
    }

    @Test
    void countsRowsOfAWorksheetThatIsDeclaredAsAnImage() {
        byte[] file = XlsxFixtures.withSheetData(numbered("<row r=\"%d\"/>", 200_000));
        byte[] disguised = XlsxFixtures.replacePart(file, "[Content_Types].xml", """
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="image/png"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                </Types>""");

        assertRejectedBeforeLoading(disguised, "more than 5000 rows");
    }

    @Test
    void withoutExcelRow1EveryRowIsADataRow() throws Exception {
        byte[] largest = XlsxFixtures.withOrderLinesButNoHeader(ReadXlsx.MAX_DATA_ROWS); // Excel rows 2 to 5001
        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(largest)).items()).hasSize(5_000);
        assertThat(ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(largest)).rows()).hasSize(5_000);

        assertRejectedBeforeLoading(XlsxFixtures.withOrderLinesButNoHeader(ReadXlsx.MAX_DATA_ROWS + 1),
                "more than 5000 rows");
    }

    @Test
    void aHeaderInAnotherSheetOrARepeatedHeaderDoesNotMakeRoomForMoreRows() {
        byte[] tooMany = XlsxFixtures.withOrderLinesButNoHeader(ReadXlsx.MAX_DATA_ROWS + 1);
        String headerOnly = "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetData><row r=\"1\"/></sheetData></worksheet>";
        assertRejectedBeforeLoading(XlsxFixtures.addParts(tooMany, Map.of("xl/worksheets/sheet2.xml", headerOnly)),
                "more than 5000 rows");
        assertRejectedBeforeLoading(XlsxFixtures.withSheetData(numbered("<row r=\"1\" ht=\"%d\"/>", 5_002)), "more than 5000 rows");
    }

    /** The limit both readers apply to the loaded sheet, independently of the check before loading. */
    @Test
    void readersCountDataRowsThemselves() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet();
            for (int r = 1; r <= ReadXlsx.MAX_DATA_ROWS; r++) {
                sheet.createRow(r);
            }
            assertThat(ReadXlsx.dataRows(sheet)).hasSize(ReadXlsx.MAX_DATA_ROWS);
            sheet.createRow(0); // a header does not count
            assertThat(ReadXlsx.dataRows(sheet)).hasSize(ReadXlsx.MAX_DATA_ROWS);

            sheet.createRow(ReadXlsx.MAX_DATA_ROWS + 1);
            assertThatThrownBy(() -> ReadXlsx.dataRows(sheet))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("more than 5000 rows");
        }
    }

    /** OPCPackage.open turns all of these into objects, so they have to be counted before it is called. */
    @ParameterizedTest
    @ValueSource(strings = {"[Content_Types].xml", "_rels/.rels", "docProps/core.xml", "docProps/app.xml",
            "xl/_rels/workbook.xml.rels"})
    void countsElementsOfPackageLevelXml(String part) {
        byte[] file = XlsxFixtures.replacePart(XlsxFixtures.orderBySku(), part,
                "<root>" + numbered("<x%d/>", ReadXlsx.MAX_XML_ELEMENTS) + "</root>");

        assertRejectedBeforeLoading(file, "too much content");
    }

    @Test
    void addsUpTheElementsOfAllParts() {
        String half = "<root>" + numbered("<x%d/>", ReadXlsx.MAX_XML_ELEMENTS / 2) + "</root>";
        byte[] file = XlsxFixtures.addParts(XlsxFixtures.orderBySku(), Map.of("custom/a.xml", half, "custom/b.xml", half));

        assertRejectedBeforeLoading(file, "too much content");
    }

    @Test
    void acceptsAsManyZipEntriesAsAllowedAndRejectsOneMore() throws Exception {
        byte[] file = XlsxFixtures.orderBySku(new Object[] {"BOLT", 1, 25});

        byte[] largest = withEntries(file, ReadXlsx.MAX_ZIP_ENTRIES);
        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(largest)).items()).hasSize(1);
        assertThat(ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(largest)).rows()).hasSize(1);

        assertRejectedBeforeLoading(withEntries(file, ReadXlsx.MAX_ZIP_ENTRIES + 1), "more than 100 zip entries");
    }

    @Test
    void limitsTheUnzippedSizeOfAllEntriesTogether() {
        String compressible = "<x>" + numbered("%d" + "a".repeat(80), 75_000) + "</x>";
        assertThat(compressible.length()).isBetween(6_000_000, ReadXlsx.MAX_ENTRY_BYTES);
        byte[] file = XlsxFixtures.addParts(XlsxFixtures.orderBySku(),
                Map.of("custom/a.xml", compressible, "custom/b.xml", compressible, "custom/c.xml", compressible));

        assertRejectedBeforeLoading(file, "too much content");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<!DOCTYPE x [<!ENTITY e \"<a/><a/>\">]><x>&e;</x>",
            "<!DOCTYPE x SYSTEM \"file:///etc/passwd\"><x/>",
            "<x><unclosed></x>"})
    void rejectsDoctypesAndMalformedXmlBeforeLoading(String content) {
        for (String part : new String[] {"[Content_Types].xml", "docProps/core.xml"}) {
            assertRejectedBeforeLoading(XlsxFixtures.replacePart(XlsxFixtures.orderBySku(), part, content),
                    content.startsWith("<!") ? "document type declaration" : "malformed XML");
        }
    }

    /** POI repairs unclosed br tags in VML, so such a part must neither be refused nor escape the limit. */
    @Test
    void countsAlmostXmlPartsWithoutRefusingThem() throws Exception {
        byte[] file = withVml("<xml><br></xml>");
        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(file)).items()).hasSize(1);

        assertRejectedBeforeLoading(withVml("<xml><br>" + numbered("<x%d/>", ReadXlsx.MAX_XML_ELEMENTS) + "</br></xml>"
                + "</xml>"), "too much content");
    }

    private static byte[] withVml(String content) {
        return XlsxFixtures.addParts(orderWithOtherParts(), Map.of("xl/drawings/vmlDrawing1.vml", content));
    }

    /** One order line in a package that may also contain .vml and .png parts. */
    private static byte[] orderWithOtherParts() {
        byte[] file = XlsxFixtures.orderBySku(new Object[] {"BOLT", 1, 25});
        String types = """
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Default Extension="png" ContentType="image/png"/>
                <Default Extension="vml" ContentType="application/vnd.openxmlformats-officedocument.vmlDrawing"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                <Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>
                </Types>""";
        return XlsxFixtures.replacePart(file, "[Content_Types].xml", types);
    }

    private static byte[] withEntries(byte[] file, int count) throws IOException {
        int present = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
            while (zip.getNextEntry() != null) {
                present++;
            }
        }
        return XlsxFixtures.addParts(file, IntStream.range(present, count).boxed()
                .collect(Collectors.toMap("custom/part%d.xml"::formatted, i -> "<x/>")));
    }

    @Test
    void rejectsZipBombs() {
        assertRejectedBeforeLoading(XlsxFixtures.withSheetData(" ".repeat(50 * 1024 * 1024)), "too much content");
        assertRejectedBeforeLoading(XlsxFixtures.withSheetData(" ".repeat(1024 * 1024)), "compressed too much");

        assertThat(ZipSecureFile.getMaxEntrySize()).isEqualTo(8L * 1024 * 1024);
        assertThat(ZipSecureFile.getMinInflateRatio()).isEqualTo(0.01);
    }

    /** 92 KiB of worksheet that compress to a few hundred bytes: small, but far below 1 %. */
    @Test
    void limitsTheCompressionOfSmallEntriesToo() throws Exception {
        byte[] file = XlsxFixtures.withSheetData("<row r=\"1\"/>" + " ".repeat(92 * 1024));
        assertThat(sizesOf(file, "xl/worksheets/sheet1.xml")).satisfies(size -> {
            assertThat(size.unzipped()).isBetween(92 * 1024L, 100 * 1024L);
            assertThat(size.compressed()).isLessThan(500);
        });

        assertRejectedBeforeLoading(file, "compressed too much: xl/worksheets/sheet1.xml");
    }

    @ParameterizedTest
    @CsvSource({"100, false", "100, true", "5000, false", "5000, true"}) // 5000: entries of more than 100 KiB
    void acceptsEntriesCompressedToExactlyOnePercentAndRejectsLess(int noise, boolean image) throws Exception {
        String name = image ? "xl/media/image1.png" : "custom/a.xml";
        String limit = compressedToOnePercent(noise);
        byte[] order = orderWithOtherParts();

        byte[] accepted = XlsxFixtures.addParts(order, Map.of(name, limit));
        ZipEntrySize size = sizesOf(accepted, name);
        assertThat(size.compressed() * 100).isEqualTo(size.unzipped());
        assertThat(size.unzipped() > 100 * 1024).isEqualTo(noise == 5000);
        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(accepted)).items()).hasSize(1);
        assertThat(ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(accepted)).rows()).hasSize(1);

        byte[] rejected = XlsxFixtures.addParts(order, Map.of(name, limit + " "));
        size = sizesOf(rejected, name);
        assertThat(size.compressed() * 100).isLessThan(size.unzipped());
        assertRejectedBeforeLoading(rejected, "compressed too much: " + name);
    }

    @Test
    void emptyEntriesHaveNoCompressionRatio() throws Exception {
        byte[] file = XlsxFixtures.addParts(orderWithOtherParts(), Map.of("xl/media/empty.png", ""));

        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(file)).items()).hasSize(1);
    }

    /** Not compressed at all, with the sizes only after the data, as some streaming writers produce it. */
    @Test
    void acceptsStoredEntriesWithADataDescriptor() throws Exception {
        byte[] name = "custom/stored.xml".getBytes(StandardCharsets.UTF_8);
        byte[] content = "<x>stored</x>".getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(content);
        byte[] order = XlsxFixtures.orderBySku(new Object[] {"BOLT", 1, 25});
        byte[] file = ByteBuffer.allocate(30 + name.length + content.length + 16 + order.length)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x04034b50).putShort((short) 20).putShort((short) 8).putShort((short) 0) // descriptor, stored
                .putInt(0).putInt(0).putInt(0).putInt(0).putShort((short) name.length).putShort((short) 0)
                .put(name).put(content)
                .putInt(0x08074b50).putInt((int) crc.getValue()).putInt(content.length).putInt(content.length)
                .put(order).array();

        assertThat(ReadXlsx.readOrder(new ByteArrayInputStream(file)).items()).hasSize(1);
        assertThat(ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(file)).rows()).hasSize(1);
    }

    /** An XML document of exactly 100 times its compressed size: incompressible digits, filled up with spaces. */
    private static String compressedToOnePercent(int noise) {
        Random random = new Random(1);
        String start = "<x>" + random.ints(noise, 0, 10).mapToObj(String::valueOf).collect(Collectors.joining()) + "</x>";
        int length = start.length();
        for (int i = 0; i < 100; i++) {
            String content = start + " ".repeat(length - start.length());
            int target = 100 * deflatedSize(content);
            if (target == length) {
                return content;
            }
            length = target;
        }
        throw new IllegalStateException("No fixed point");
    }

    private static int deflatedSize(String content) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true); // as in ZipOutputStream
        try {
            deflater.setInput(content.getBytes(StandardCharsets.UTF_8));
            deflater.finish();
            return deflater.deflate(new byte[content.length() + 100]);
        } finally {
            deflater.end();
        }
    }

    private record ZipEntrySize(long compressed, long unzipped) {
    }

    private static ZipEntrySize sizesOf(byte[] file, String name) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals(name)) {
                    zip.transferTo(OutputStream.nullOutputStream()); // the sizes follow the data
                    return new ZipEntrySize(entry.getCompressedSize(), entry.getSize());
                }
            }
        }
        throw new IllegalArgumentException("No entry " + name);
    }

    @Test
    void stopsReadingAFileThatIsTooLarge() {
        AtomicLong served = new AtomicLong();
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                served.incrementAndGet();
                return 'x';
            }
        };

        assertThatThrownBy(() -> ReadXlsx.readOrderWithMeta(endless))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("larger than 1048576 bytes");
        assertThat(served.get()).isEqualTo(ReadXlsx.MAX_FILE_BYTES + 1L);
    }

    private static String numbered(String element, int count) {
        return IntStream.rangeClosed(1, count).mapToObj(element::formatted).collect(Collectors.joining());
    }

    private static void assertRejectedBeforeLoading(byte[] file, String message) {
        assertThat(file.length).isLessThanOrEqualTo(ReadXlsx.MAX_FILE_BYTES);
        try (MockedStatic<OPCPackage> poi = mockStatic(OPCPackage.class)) {
            assertThatThrownBy(() -> ReadXlsx.readOrder(new ByteArrayInputStream(file)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
            assertThatThrownBy(() -> ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(file)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
            poi.verifyNoInteractions();
        }
    }

    private static void assertRejectedByBothReaders(byte[] file) {
        assertAll(
                () -> assertThatThrownBy(() -> ReadXlsx.readOrder(new ByteArrayInputStream(file)))
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> ReadXlsx.readOrderWithMeta(new ByteArrayInputStream(file)))
                        .isInstanceOf(IllegalArgumentException.class));
    }

    private static byte[] workbook(Consumer<Sheet> populate) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("header");
            populate.accept(sheet);
            wb.write(out);
            return out.toByteArray();
        }
    }
}
