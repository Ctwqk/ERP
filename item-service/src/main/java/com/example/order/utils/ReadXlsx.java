package com.example.order.utils;

import com.example.order.dto.CreateOrderRequest;
import com.example.order.dto.OrderItemRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.internal.PackagePropertiesPart;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.util.XMLHelper;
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
 * unzipped size and the number of rows are checked before the workbook is
 * loaded, and only one workbook is held in memory at a time.
 */
public class ReadXlsx {

    /** Largest file that is read; also the upload limit for ORDER documents. */
    public static final int MAX_FILE_BYTES = 1024 * 1024;
    /** Rows in the whole workbook, not counting one header row. */
    static final int MAX_ROWS = 5_000;
    /** XML elements in the whole workbook; several times what MAX_ROWS fully populated order lines need. */
    static final int MAX_XML_ELEMENTS = 250_000;

    private static final String SPREADSHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final Object PARSE_LOCK = new Object();

    static {
        // JVM-wide POI settings; nothing else in this service uses POI.
        ZipSecureFile.setMaxEntrySize(8L * 1024 * 1024);
        ZipSecureFile.setMinInflateRatio(0.01);
        ZipSecureFile.setMaxFileCount(100);
    }

    public static CreateOrderRequest readOrder(InputStream in) throws Exception {
        byte[] file = readFile(in);
        synchronized (PARSE_LOCK) {
            try (Workbook wb = openWorkbook(file)) {
                Sheet sheet = wb.getSheetAt(0);
                if (sheet == null) {
                    throw new IllegalArgumentException("No sheet found");
                }
                // assume row 0 is header
                List<OrderItemRequest> items = new ArrayList<>();
                Set<UUID> documentIds = new HashSet<>();
                for (int r = 1; r <= sheet.getLastRowNum(); r++) {
                    Row row = sheet.getRow(r);
                    if (row == null)
                        continue;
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
                for (int r = 1; r <= sheet.getLastRowNum(); r++) {
                    Row row = sheet.getRow(r);
                    if (row == null)
                        continue;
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
        // Checked here as well as on upload: a presigned URL can be used again after the upload was verified.
        byte[] file = in.readNBytes(MAX_FILE_BYTES + 1);
        if (file.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("Spreadsheet is larger than " + MAX_FILE_BYTES + " bytes");
        }
        return file;
    }

    private static Workbook openWorkbook(byte[] file) throws IOException, InvalidFormatException {
        OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(file));
        try {
            checkContentSize(pkg);
            return new XSSFWorkbook(pkg);
        } catch (IOException | InvalidFormatException | RuntimeException e) {
            pkg.revert();
            throw e;
        }
    }

    /**
     * Streams through every part, whatever its declared type, because loading the workbook builds an object per
     * element.
     */
    private static void checkContentSize(OPCPackage pkg) throws IOException, InvalidFormatException {
        XMLInputFactory xml = XMLHelper.newXMLInputFactory();
        int rows = 0;
        int elements = 0;
        for (PackagePart part : pkg.getParts()) {
            if (part instanceof PackagePropertiesPart) {
                continue; // title, author etc.: already parsed by OPCPackage.open and not readable as a stream
            }
            try (InputStream in = part.getInputStream()) {
                XMLStreamReader reader = xml.createXMLStreamReader(in);
                while (reader.hasNext()) {
                    if (reader.next() != XMLStreamConstants.START_ELEMENT) {
                        continue;
                    }
                    if (++elements > MAX_XML_ELEMENTS) {
                        throw new IllegalArgumentException("Spreadsheet has too much content");
                    }
                    if ("row".equals(reader.getLocalName()) && SPREADSHEET_NS.equals(reader.getNamespaceURI())
                            && ++rows > MAX_ROWS + 1) {
                        throw new IllegalArgumentException("Spreadsheet has more than " + MAX_ROWS + " rows");
                    }
                }
            } catch (XMLStreamException e) {
                // Not XML (an image, for example), or malformed: then loading the workbook reports it if it matters.
            }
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
