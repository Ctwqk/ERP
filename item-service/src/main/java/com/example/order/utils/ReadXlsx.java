package com.example.order.utils;

import com.example.order.dto.CreateOrderRequest;
import com.example.order.dto.OrderItemRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/**
 * Simple Excel reader for creating an order from a sheet.
 * Expected header row (first row):
 * item_id | sku_code | quantity | unit_price_cents | document_ids (comma
 * separated)
 * name | item_type | base_uom_code | description (optional)
 * Only one of item_id / sku_code is required per row; quantity and
 * unit_price_cents are required.
 *
 * A small .xlsx can expand to gigabytes of objects, so the file size, the
 * unzipped size and the number of XML elements and rows are checked before POI
 * opens the file, and only one workbook is held in memory at a time.
 */
public class ReadXlsx {

    /** Largest file that is read; also the upload limit for ORDER documents. */
    public static final int MAX_FILE_BYTES = 1024 * 1024;
    /** Rows in the whole workbook, not counting one header row (Excel row 1). */
    static final int MAX_DATA_ROWS = 5_000;
    /** XML elements in the whole file; several times what MAX_DATA_ROWS fully populated order lines need. */
    static final int MAX_XML_ELEMENTS = 250_000;
    static final int MAX_ZIP_ENTRIES = 100;
    static final int MAX_ENTRY_BYTES = 8 * 1024 * 1024;
    static final int MAX_UNZIPPED_BYTES = 16 * 1024 * 1024;
    /** No zip entry may unzip to more than this many times its compressed size, however small it is. */
    static final int MAX_INFLATION = 100;

    private static final String SPREADSHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final Object PARSE_LOCK = new Object();

    static {
        // JVM-wide POI settings; nothing else in this service uses POI.
        ZipSecureFile.setMaxEntrySize(MAX_ENTRY_BYTES);
        ZipSecureFile.setMinInflateRatio(1.0 / MAX_INFLATION);
        ZipSecureFile.setMaxFileCount(MAX_ZIP_ENTRIES);
    }

    public static CreateOrderRequest readOrder(InputStream in) throws Exception {
        byte[] file = readFile(in);
        synchronized (PARSE_LOCK) {
            try (Workbook wb = openWorkbook(file)) {
                Sheet sheet = wb.getSheetAt(0);
                if (sheet == null) {
                    throw new IllegalArgumentException("No sheet found");
                }
                List<OrderItemRequest> items = new ArrayList<>();
                Set<UUID> documentIds = new HashSet<>();
                for (Row row : dataRows(sheet)) {
                    OrderItemRequest item = toItem(row);
                    if (item != null) {
                        items.add(item);
                        collectDocIds(row, documentIds);
                    }
                }
                return new CreateOrderRequest(items, new ArrayList<>(documentIds));
            }
        }
    }

    /**
     * Extended read: returns both CreateOrderRequest and per-row meta (name,
     * item_type, base_uom_code, description).
     */
    public static ExcelOrderData readOrderWithMeta(InputStream in) throws Exception {
        byte[] file = readFile(in);
        synchronized (PARSE_LOCK) {
            try (Workbook wb = openWorkbook(file)) {
                Sheet sheet = wb.getSheetAt(0);
                if (sheet == null) {
                    throw new IllegalArgumentException("No sheet found");
                }
                List<OrderItemRequest> items = new ArrayList<>();
                Set<UUID> documentIds = new HashSet<>();
                List<ExcelOrderRow> rows = new ArrayList<>();
                for (Row row : dataRows(sheet)) {
                    ExcelOrderRow parsed = toItemWithMeta(row);
                    if (parsed != null) {
                        items.add(parsed.itemRequest());
                        rows.add(parsed);
                        collectDocIds(row, documentIds);
                    }
                }
                return new ExcelOrderData(new CreateOrderRequest(items, new ArrayList<>(documentIds)), rows);
            }
        }
    }

    private static byte[] readFile(InputStream in) throws IOException {
        // Checked here as well as on upload: administrators can register objects that were not uploaded through us.
        byte[] file = in.readNBytes(MAX_FILE_BYTES + 1);
        if (file.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("Spreadsheet is larger than " + MAX_FILE_BYTES + " bytes");
        }
        return file;
    }

    /** Every row except the header, which is Excel row 1 if that row exists. */
    static List<Row> dataRows(Sheet sheet) {
        List<Row> rows = new ArrayList<>();
        for (Row row : sheet) {
            if (row.getRowNum() == 0) {
                continue;
            }
            if (rows.size() == MAX_DATA_ROWS) {
                throw tooManyRows();
            }
            rows.add(row);
        }
        return rows;
    }

    private static IllegalArgumentException tooManyRows() {
        return new IllegalArgumentException("Spreadsheet has more than " + MAX_DATA_ROWS + " rows");
    }

    private static Workbook openWorkbook(byte[] file) throws IOException, InvalidFormatException {
        new ContentCheck().run(file);
        OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(file));
        try {
            return new XSSFWorkbook(pkg);
        } catch (IOException | RuntimeException e) {
            pkg.revert();
            throw e;
        }
    }

    /**
     * Limits what POI is going to load. It runs before {@link OPCPackage#open}, which already builds objects for the
     * content types, relationships and document properties, and looks at every zip entry whatever its declared type.
     * The zip stream is set up like the one POI reads from, so both see the same entries.
     */
    private static final class ContentCheck {
        private final XMLInputFactory xml = XMLInputFactory.newFactory();
        private int unzippedBytes;
        private int elements;
        private int rows;
        private boolean headerSeen;

        ContentCheck() {
            xml.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            xml.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        }

        void run(byte[] file) throws IOException {
            try (ZipArchiveInputStream zip = new ZipArchiveInputStream(new ByteArrayInputStream(file), "UTF-8", false,
                    true)) {
                int entries = 0;
                for (ZipArchiveEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (++entries > MAX_ZIP_ENTRIES) {
                        throw new IllegalArgumentException(
                                "Spreadsheet file has more than " + MAX_ZIP_ENTRIES + " zip entries");
                    }
                    byte[] content = zip.readNBytes(MAX_ENTRY_BYTES + 1);
                    unzippedBytes += content.length;
                    if (content.length > MAX_ENTRY_BYTES || unzippedBytes > MAX_UNZIPPED_BYTES) {
                        throw tooMuchContent();
                    }
                    // The bytes the inflater really consumed, known now that the entry was read to its end. The sizes
                    // in the entry's header may be missing (they can follow the data) or wrong. Stored entries are not
                    // compressed, and their bytes are not always counted.
                    if (entry.getMethod() != ZipEntry.STORED
                            && zip.getCompressedCount() * MAX_INFLATION < content.length) {
                        throw new IllegalArgumentException("Spreadsheet is compressed too much: " + entry.getName());
                    }
                    checkEntry(entry.getName(), content);
                }
            }
        }

        private void checkEntry(String name, byte[] content) {
            int elementsBefore = elements;
            try {
                countElements(content);
            } catch (XMLStreamException e) {
                String lowerCaseName = name.toLowerCase(Locale.ROOT);
                if (lowerCaseName.endsWith(".xml") || lowerCaseName.endsWith(".rels")) {
                    throw new IllegalArgumentException("Spreadsheet contains malformed XML: " + name, e);
                }
                if (elements > elementsBefore) {
                    // Not an image but almost XML, such as the VML of cell comments, which POI repairs while reading.
                    // It cannot have more elements than '<' characters.
                    elements = elementsBefore;
                    for (byte b : content) {
                        if (b == '<') {
                            countElement();
                        }
                    }
                }
            }
        }

        private void countElements(byte[] content) throws XMLStreamException {
            XMLStreamReader reader = xml.createXMLStreamReader(new ByteArrayInputStream(content));
            boolean firstRow = true;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD) {
                    throw new IllegalArgumentException("Spreadsheet contains a document type declaration");
                }
                if (event != XMLStreamConstants.START_ELEMENT) {
                    continue;
                }
                countElement();
                if ("row".equals(reader.getLocalName()) && SPREADSHEET_NS.equals(reader.getNamespaceURI())) {
                    String number = reader.getAttributeValue(null, "r");
                    countRow(number != null ? number.trim().equals("1") : firstRow);
                    firstRow = false;
                }
            }
        }

        private void countElement() {
            if (++elements > MAX_XML_ELEMENTS) {
                throw tooMuchContent();
            }
        }

        /** Only one header is free, and only if it is there: without Excel row 1 every row is a data row. */
        private void countRow(boolean header) {
            if (header && !headerSeen) {
                headerSeen = true;
            } else if (++rows > MAX_DATA_ROWS) {
                throw tooManyRows();
            }
        }

        private static IllegalArgumentException tooMuchContent() {
            return new IllegalArgumentException("Spreadsheet has too much content");
        }
    }

    private static OrderItemRequest toItem(Row row) {
        if (isEmptyRow(row)) {
            return null;
        }
        String itemIdStr = readString(row.getCell(0));
        String skuCode = readString(row.getCell(1));
        Integer quantity = readInt(row.getCell(2));
        Long unitPriceCents = readLong(row.getCell(3));

        if ((isBlank(itemIdStr) && isBlank(skuCode)) || quantity == null || unitPriceCents == null) {
            throw new IllegalArgumentException("Row " + (row.getRowNum() + 1)
                    + " requires item_id or sku_code, quantity, and unit_price_cents");
        }
        UUID itemId = parseUuid(itemIdStr);
        return new OrderItemRequest(itemId, skuCode, quantity, unitPriceCents);
    }

    private static boolean isEmptyRow(Row row) {
        for (Cell cell : row) {
            boolean blank = switch (cell.getCellType()) {
                case BLANK -> true;
                case STRING -> isBlank(cell.getStringCellValue());
                default -> false;
            };
            if (!blank) {
                return false;
            }
        }
        return true;
    }

    private static ExcelOrderRow toItemWithMeta(Row row) {
        OrderItemRequest req = toItem(row);
        if (req == null) {
            return null;
        }
        String name = readString(row.getCell(5));
        String itemType = readString(row.getCell(6));
        String baseUomCode = readString(row.getCell(7));
        String description = readString(row.getCell(8));
        return new ExcelOrderRow(req, name, itemType, baseUomCode, description);
    }

    private static void collectDocIds(Row row, Set<UUID> docIds) {
        String docIdStr = readString(row.getCell(4));
        if (isBlank(docIdStr))
            return;
        String[] parts = docIdStr.split(",");
        for (String p : parts) {
            UUID id = parseUuid(p.trim());
            if (id != null) {
                docIds.add(id);
            }
        }
    }

    private static String readString(Cell cell) {
        if (cell == null)
            return null;
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue();
            case NUMERIC -> String.valueOf(readLong(cell));
            case BLANK -> null;
            default -> throw new IllegalArgumentException("Unsupported cell type at " + cell.getAddress());
        };
    }

    private static Integer readInt(Cell cell) {
        if (cell == null)
            return null;
        return switch (cell.getCellType()) {
            case NUMERIC -> {
                double value = cell.getNumericCellValue();
                if (!Double.isFinite(value) || value != Math.rint(value)
                        || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("Expected a 32-bit integer at " + cell.getAddress());
                }
                yield (int) value;
            }
            case STRING -> {
                String s = cell.getStringCellValue();
                if (isBlank(s))
                    yield null;
                yield Integer.parseInt(s.trim());
            }
            default -> null;
        };
    }

    private static Long readLong(Cell cell) {
        if (cell == null)
            return null;
        return switch (cell.getCellType()) {
            case NUMERIC -> {
                double value = cell.getNumericCellValue();
                // Long.MAX_VALUE rounds up to 2^63 when converted to double.
                if (!Double.isFinite(value) || value != Math.rint(value)
                        || value < Long.MIN_VALUE || value >= 0x1p63) {
                    throw new IllegalArgumentException("Expected a 64-bit integer at " + cell.getAddress());
                }
                yield (long) value;
            }
            case STRING -> {
                String s = cell.getStringCellValue();
                if (isBlank(s))
                    yield null;
                yield Long.parseLong(s.trim());
            }
            default -> null;
        };
    }

    private static UUID parseUuid(String s) {
        if (isBlank(s))
            return null;
        String value = s.trim();
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("Invalid UUID: " + value);
        }
        return id;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    public record ExcelOrderRow(
            OrderItemRequest itemRequest,
            String name,
            String itemType,
            String baseUomCode,
            String description) {
    }

    public record ExcelOrderData(
            CreateOrderRequest orderRequest,
            List<ExcelOrderRow> rows) {
    }
}
