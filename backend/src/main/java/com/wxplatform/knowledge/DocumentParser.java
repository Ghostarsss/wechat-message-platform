package com.wxplatform.knowledge;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** 把文件拆成带位置的片段。只读取内容，不计算公式、不打开外部链接、不执行宏。 */
final class DocumentParser {

    static final Set<String> SUPPORTED = Set.of("xlsx", "xls", "csv", "docx", "pptx", "pdf", "md", "txt");
    static final Pattern KEY_HEADER = Pattern.compile("(?i).*(编号|编码|代码|单号|code|\\bid\\b|\\bno\\.?$).*");

    private static final int MAX_CELLS = 200_000;
    private static final int MAX_BLOCKS = 20_000;
    private static final int MAX_COLUMNS = 100;
    private static final int TEXT_BLOCK = 600;
    private static final int MAX_BODY = 8_000;

    static {
        ZipSecureFile.setMinInflateRatio(0.005);
        ZipSecureFile.setMaxEntrySize(300L * 1024 * 1024);
    }

    /** 表格中的一个单元格。formula 仅用于比较，不会执行。 */
    record Column(String name, String address, String value, String formula) {
    }

    record Block(String heading, String location, String businessKey, String body, List<Column> columns) {
    }

    /** @param note 只解析了一部分时的说明 */
    record Result(List<Block> blocks, String note) {
    }

    private final List<Block> blocks = new ArrayList<>();
    private String note;

    private DocumentParser() {
    }

    static Result parse(Path file, String extension) throws IOException {
        DocumentParser parser = new DocumentParser();
        switch (extension) {
            case "xlsx", "xls" -> parser.workbook(file);
            case "csv" -> parser.csv(file);
            case "docx" -> parser.word(file);
            case "pptx" -> parser.slides(file);
            case "pdf" -> parser.pdf(file);
            case "md", "txt" -> parser.text(decode(Files.readAllBytes(file)));
            default -> throw new IOException("不支持的文件类型：" + extension);
        }
        return new Result(parser.blocks, parser.note);
    }

    private boolean add(Block block) {
        if (blocks.size() >= MAX_BLOCKS) {
            note = "内容过多，只解析了前 " + MAX_BLOCKS + " 段，建议拆分文件";
            return false;
        }
        if (!block.body().isBlank()) {
            blocks.add(block.body().length() <= MAX_BODY ? block : new Block(block.heading(), block.location(),
                    block.businessKey(), block.body().substring(0, MAX_BODY), block.columns()));
        }
        return true;
    }

    // ---- 表格 ----

    private void workbook(Path file) throws IOException {
        DataFormatter format = new DataFormatter();
        format.setUseCachedValuesForFormulaCells(true);
        int cells = 0;
        try (Workbook book = WorkbookFactory.create(file.toFile(), null, true)) {
            for (Sheet sheet : book) {
                Map<Integer, List<CellRangeAddress>> merged = new HashMap<>();
                for (CellRangeAddress range : sheet.getMergedRegions()) {
                    for (int r = range.getFirstRow(); r <= Math.min(range.getLastRow(), range.getFirstRow() + 5000); r++) {
                        merged.computeIfAbsent(r, key -> new ArrayList<>()).add(range);
                    }
                }
                List<String> headers = null;
                int headerRow = -1;
                for (Row row : sheet) {
                    Map<Integer, Column> values = new java.util.TreeMap<>();
                    for (int c = Math.max(0, row.getFirstCellNum()); c < Math.min(row.getLastCellNum(), MAX_COLUMNS); c++) {
                        Cell cell = source(sheet, row, c, merged.get(row.getRowNum()));
                        String value = cell == null ? "" : format.formatCellValue(cell).trim();
                        String formula = cell != null && cell.getCellType() == CellType.FORMULA ? cell.getCellFormula() : null;
                        if (!value.isEmpty() || formula != null) {
                            values.put(c, new Column(null, new CellReference(row.getRowNum(), c).formatAsString()
                                    .replace("$", ""), value, formula));
                        }
                    }
                    cells += values.size();
                    if (cells > MAX_CELLS) {
                        note = "单元格过多，只解析到“" + sheet.getSheetName() + "”第 " + row.getRowNum() + " 行，建议拆分文件";
                        return;
                    }
                    if (values.isEmpty()) {
                        continue;
                    }
                    if (headers == null && row.getRowNum() < 30 && isHeader(values)) {
                        headers = new ArrayList<>();
                        for (int c = 0; c < row.getLastCellNum() && c < MAX_COLUMNS; c++) {
                            headers.add(values.containsKey(c) ? values.get(c).value().replaceAll("\\s+", "") : "");
                        }
                        headerRow = row.getRowNum();
                        continue;
                    }
                    if (!row(sheet.getSheetName(), row.getRowNum() + 1, headers, values)) {
                        return;
                    }
                }
                if (headers != null && headerRow >= 0 && sheet.getPhysicalNumberOfRows() == 1) {
                    add(new Block(sheet.getSheetName(), sheet.getSheetName() + " 第 " + (headerRow + 1) + " 行", null,
                            String.join("；", headers), null));
                }
            }
        }
    }

    /** 合并单元格取左上角的值。 */
    private static Cell source(Sheet sheet, Row row, int column, List<CellRangeAddress> merged) {
        if (merged != null) {
            for (CellRangeAddress range : merged) {
                if (range.isInRange(row.getRowNum(), column)) {
                    Row first = sheet.getRow(range.getFirstRow());
                    return first == null ? null : first.getCell(range.getFirstColumn());
                }
            }
        }
        return row.getCell(column);
    }

    /** 表头：至少两列、内容各不相同、没有公式和纯数字。 */
    private static boolean isHeader(Map<Integer, Column> values) {
        return values.size() >= 2
                && values.values().stream().map(Column::value).distinct().count() == values.size()
                && values.values().stream().allMatch(v -> v.formula() == null && !v.value().matches("[-+0-9.,%/: ]*"));
    }

    private boolean row(String sheet, int number, List<String> headers, Map<Integer, Column> values) {
        List<Column> columns = new ArrayList<>();
        StringJoiner body = new StringJoiner("；");
        String key = null;
        for (Map.Entry<Integer, Column> entry : values.entrySet()) {
            String name = headers != null && entry.getKey() < headers.size() ? headers.get(entry.getKey()) : "";
            Column value = entry.getValue();
            columns.add(new Column(name.isEmpty() ? value.address().replaceAll("[0-9]", "") + " 列" : name,
                    value.address(), value.value(), value.formula()));
            body.add(name.isEmpty() ? value.value() : name + "：" + value.value());
            if (key == null && KEY_HEADER.matcher(name).matches() && !value.value().isEmpty()) {
                key = value.value();
            }
        }
        return add(new Block(sheet, sheet + " 第 " + number + " 行", key == null || key.length() > 191 ? null : key,
                body.toString(), columns));
    }

    private void csv(Path file) throws IOException {
        String text = decode(Files.readAllBytes(file));
        String first = text.lines().findFirst().orElse("");
        char delimiter = first.indexOf('\t') >= 0 ? '\t' : first.indexOf(',') < 0 && first.indexOf(';') >= 0 ? ';' : ',';
        CSVFormat format = CSVFormat.DEFAULT.builder().setDelimiter(delimiter).setIgnoreEmptyLines(false).get();
        List<String> headers = null;
        int cells = 0;
        try (CSVParser parser = CSVParser.parse(new StringReader(text), format)) {
            for (CSVRecord record : parser) {
                int number = (int) record.getRecordNumber();
                Map<Integer, Column> values = new LinkedHashMap<>();
                for (int c = 0; c < Math.min(record.size(), MAX_COLUMNS); c++) {
                    if (!record.get(c).isBlank()) {
                        values.put(c, new Column(null, CellReference.convertNumToColString(c) + number,
                                record.get(c).trim(), null));
                    }
                }
                cells += values.size();
                if (cells > MAX_CELLS) {
                    note = "单元格过多，只解析到第 " + number + " 行，建议拆分文件";
                    return;
                }
                if (headers == null && isHeader(values)) {
                    headers = record.stream().map(v -> v.replaceAll("\\s+", "")).toList();
                } else if (!values.isEmpty() && !row("CSV", number, headers, values)) {
                    return;
                }
            }
        } catch (java.io.UncheckedIOException | IllegalStateException e) {
            throw new IOException("CSV 格式不正确", e);
        }
    }

    /** UTF-8 解码失败时按 GB18030（兼容 GBK）处理。 */
    static String decode(byte[] bytes) throws IOException {
        for (Charset charset : List.of(StandardCharsets.UTF_8, Charset.forName("GB18030"))) {
            try {
                String text = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                return text.startsWith("\uFEFF") ? text.substring(1) : text;
            } catch (CharacterCodingException e) {
                // 尝试下一种编码。
            }
        }
        throw new IOException("无法识别文字编码，请另存为 UTF-8");
    }

    // ---- 文档 ----

    /** 按标题分段，每段约 600 字，不跨章节。 */
    private final class Sections {
        private final String[] path = new String[9];
        private final StringBuilder text = new StringBuilder();
        private int part;

        void heading(int level, String title) {
            flush();
            path[level] = title;
            for (int i = level + 1; i < path.length; i++) {
                path[i] = null;
            }
            part = 0;
        }

        void text(String value) {
            if (!value.isBlank()) {
                if (text.length() > 0 && text.length() + value.length() > TEXT_BLOCK) {
                    flush();
                }
                text.append(value.strip()).append('\n');
            }
        }

        void flush() {
            if (text.isEmpty()) {
                return;
            }
            StringJoiner title = new StringJoiner(" / ");
            for (String level : path) {
                if (level != null) {
                    title.add(level);
                }
            }
            String name = title.length() == 0 ? "正文" : title.toString();
            name = name.length() > 230 ? name.substring(name.length() - 230) : name;
            add(new Block(name, name + " 第 " + ++part + " 段", null, text.toString().strip(), null));
            text.setLength(0);
        }
    }

    private void word(Path file) throws IOException {
        Sections sections = new Sections();
        try (InputStream in = Files.newInputStream(file); XWPFDocument document = new XWPFDocument(in)) {
            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    int level = level(document, paragraph);
                    if (level > 0 && !paragraph.getText().isBlank()) {
                        sections.heading(level, paragraph.getText().strip());
                    } else {
                        sections.text(paragraph.getText());
                    }
                } else if (element instanceof XWPFTable table) {
                    for (XWPFTableRow row : table.getRows()) {
                        StringJoiner line = new StringJoiner(" | ");
                        row.getTableCells().forEach(cell -> line.add(cell.getText().strip()));
                        sections.text(line.toString());
                    }
                }
            }
            sections.flush();
        }
    }

    private static int level(XWPFDocument document, XWPFParagraph paragraph) {
        String id = paragraph.getStyle();
        if (id == null) {
            return 0;
        }
        String name = document.getStyles() == null || document.getStyles().getStyle(id) == null ? id
                : document.getStyles().getStyle(id).getName();
        var match = Pattern.compile("(?i)^(?:heading|标题)\\s*([1-8])$").matcher(name == null ? id : name);
        return match.matches() ? Integer.parseInt(match.group(1)) : 0;
    }

    private void slides(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file); XMLSlideShow show = new XMLSlideShow(in)) {
            for (XSLFSlide slide : show.getSlides()) {
                StringBuilder text = new StringBuilder();
                for (XSLFShape shape : slide.getShapes()) {
                    if (shape instanceof XSLFTextShape box) {
                        text.append(box.getText()).append('\n');
                    } else if (shape instanceof XSLFTable table) {
                        for (XSLFTableRow row : table.getRows()) {
                            StringJoiner line = new StringJoiner(" | ");
                            row.getCells().forEach(cell -> line.add(cell.getText()));
                            text.append(line).append('\n');
                        }
                    }
                }
                String title = slide.getTitle() == null ? "" : slide.getTitle().strip();
                add(new Block(title, "第 " + slide.getSlideNumber() + " 张幻灯片", null, text.toString().strip(), null));
            }
        }
    }

    private void pdf(Path file) throws IOException {
        try (PDDocument document = Loader.loadPDF(file.toFile())) {
            PDFTextStripper stripper = new PDFTextStripper();
            int blank = 0;
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(document).strip();
                if (text.isEmpty()) {
                    blank++;
                    continue;
                }
                for (String part : split(text)) {
                    if (!add(new Block(null, "第 " + page + " 页", null, part, null))) {
                        return;
                    }
                }
            }
            if (blank > 0) {
                note = blank + " 页没有可读取的文字，可能是扫描件或图片";
            }
        }
    }

    private static List<String> split(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        for (String line : text.split("\\R")) {
            if (part.length() > 0 && part.length() + line.length() > TEXT_BLOCK) {
                parts.add(part.toString().strip());
                part.setLength(0);
            }
            part.append(line).append('\n');
        }
        parts.add(part.toString().strip());
        return parts;
    }

    private void text(String content) {
        Sections sections = new Sections();
        boolean code = false;
        for (String line : content.split("\\R")) {
            code ^= line.startsWith("```");
            var heading = Pattern.compile("^(#{1,6})\\s+(.+)$").matcher(line);
            if (!code && heading.matches()) {
                sections.heading(heading.group(1).length(), heading.group(2).strip());
            } else {
                sections.text(line);
            }
        }
        sections.flush();
    }
}
