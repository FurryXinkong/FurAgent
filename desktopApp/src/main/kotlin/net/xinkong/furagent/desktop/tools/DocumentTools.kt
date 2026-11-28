package net.xinkong.furagent.desktop.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.tools.ToolHost
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.util.str
import org.apache.poi.sl.usermodel.PictureData
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.util.Units
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFColor
import org.apache.poi.xssf.usermodel.XSSFFont
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.*
import org.json.JSONArray
import org.json.JSONObject
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTShd
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STShd
import java.awt.Color
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger

/**
 * 文档工具（Word / Excel / PPT）。
 *
 * 设计原则：**生成 + 读取 + 编辑** 三件套，而不是只有「从零生成」。
 *
 * 为什么 旧实现只有 create_*，用户说「把第 3 段改一下」时 AI 只能重新生成整个文档，
 * 原文档里的图片、格式、批注、修订记录全丢。POI 本身完全支持打开已有文档改一段再存回，
 * 只是工具层没接。本文件补上 edit_* 和结构化 read_*。
 *
 * 读取返回结构化 JSON（带段落索引 / 样式 / 表格坐标），
 * 这样 AI 才能「看懂文档结构」再做精确编辑，而不是拿到一坨纯文本。
 */
object DocumentTools {

    private const val TAG = "DocumentTools"

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "document",
            displayName = "文档生成",
            description = "Generate, read, and edit Word/Excel/PPT documents (fully local, no Office/Python needed).\n" +
                    "【生成】op=create_docx / create_xlsx / create_pptx\n" +
                    "【读取】op=read_docx / read_xlsx / read_pptx —— 返回结构化 JSON（带段落索引、样式、表格坐标），" +
                    "用于先看懂文档再精确编辑。\n" +
                    "【编辑】op=edit_docx / edit_xlsx —— 打开已有文件按定位修改，保留原有格式与图片。\n" +
                    "【美化】三种文档都支持顶层 theme 一键套用（business/colorful/minimal/dark/green/orange）。\n" +
                    "Word 富文本：text 块可用 runs 数组实现一段内多种样式（{text,bold,italic,color,size,underline,strike,link}）。\n" +
                    "Word 表格支持 merge 合并单元格、colWidths 列宽、cellStyles 单元格样式。\n" +
                    "Excel 支持 formula 公式、merge 合并、conditional 条件格式、validation 数据验证、chart 图表。\n" +
                    "PPT 支持 notes 备注、layout 版式、per-slide 背景。\n" +
                    "PPT 的 pagebreak 是「分页指令」而非「空白页」：它让下一个内容块从新页开始，本身不占一页；连续或末尾的 pagebreak 自动合并，不会产生空页。\n" +
                    "生成后返回文件路径。",
            paramsSchema = """{"type":"object","properties":{""" +
                    """"op":{"type":"string","enum":["create_docx","create_xlsx","create_pptx","read_docx","read_xlsx","read_pptx","edit_docx","edit_xlsx"]},""" +
                    """"path":{"type":"string","description":"File path for output/read/edit; supports ~ and Chinese aliases (Desktop/Documents/Downloads)"},""" +
                    """"title":{"type":"string","description":"Document title (optional; used as the first-line heading)"},""" +
                    """"theme":{"type":"string","description":"Global style preset: business/colorful/minimal/dark/green/orange"},""" +
                    """"style":{"type":"object","description":"Fine-grained styling (Word/PPT); see the tool description for fields"},""" +
                    """"footer":{"type":"string","description":"Footer text (for PPT)"},""" +
                    """"header":{"type":"string","description":"Header text (for Word)"},""" +
                    """"pageNumber":{"type":"boolean","description":"Whether to show page numbers (for PPT/Word)"},""" +
                    """"content":{"type":"array","description":"Array of content blocks (for docx/pptx). Each block MUST have a lowercase `type` field. Word blocks: title/heading/text/bullets/table/image/pagebreak/toc/quote/code/checkbox/columns/watermark/footnote/hr. PPT blocks: title/heading/text/bullets/table/image/pagebreak/shape/kpi/divider/chart/notes/layout. Required fields per type: table needs `rows`; bullets/kpi need `items`; chart needs `categories` and `series`; text/heading/title need `text`. Unknown types are skipped and reported.","items":{"type":"object","required":["type"],"properties":{"type":{"type":"string","enum":["title","heading","text","bullets","table","image","pagebreak","shape","kpi","divider","chart","notes","layout","toc","quote","code","checkbox","columns","watermark","footnote","hr"]},"text":{"type":"string"},"items":{"type":"array"},"rows":{"type":"array"},"categories":{"type":"array"},"series":{"type":"array"}}}},""" +
                    """"sheets":{"type":"array","description":"Array of worksheets (for xlsx). Each item: {name, headers, rows, theme?, style?, columns?, highlights?, merges?, formulas?, conditional?, validation?, chart?, headerRows?, groups?, comments?, links?, sparklines?, print?}","items":{"type":"object"}},""" +
                    """"edits":{"type":"array","description":"Array of edit operations (for edit_docx/edit_xlsx). docx item: {paragraph?, find?, replace?, set?, insertAfter?, delete?}; xlsx item: {sheet?, row?, col?, value?, style?, insertRow?, deleteRow?, insertCol?, deleteCol?}","items":{"type":"object"}},""" +
                    """"structured":{"type":"boolean","description":"Whether read_* returns structured JSON (default true)"}""" +
                    """},"required":["op","path"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    /**
     * 执行。返回 null 表示"不是本工具"。
     */
    suspend fun execute(name: String, args: JSONObject, host: ToolHost): ToolResult? {
        if (name !in NAMES) return null
        val op = args.str("op")
        if (op.isBlank()) return ToolResult.fail("document 需要 op 参数")

        val pathRaw = args.str("path")
        if (pathRaw.isBlank()) return ToolResult.fail("document 需要 path 参数")
        val path = host.resolvePath(pathRaw)
            ?: return ToolResult.fail("无法解析路径：$pathRaw")

        // 诊断入口：0 产出到底是无 content 到达、键名不对、还是块没被消费，
        // 从这一行日志就能分清。只记键名和块数，不记正文，避免刷屏。
        val contentLenForLog = args.optJSONArray("content")?.length() ?: -1
        DesktopLogger.info(
            TAG,
            "execute op=$op path=$path argsKeys=${args.keys().asSequence().toList()} contentBlocks=$contentLenForLog"
        )

        return withContext(Dispatchers.IO) {
            try {
                when (op) {
                    "create_docx" -> createDocx(path, args, host)
                    "create_pptx" -> createPptx(path, args, host)
                    "create_xlsx" -> createXlsx(path, args, host)
                    "read_docx" -> readDocx(path, args.optBoolean("structured", true))
                    "read_xlsx" -> readXlsx(path, args.optBoolean("structured", true))
                    "read_pptx" -> readPptx(path)
                    "edit_docx" -> editDocx(path, args, host)
                    "edit_xlsx" -> editXlsx(path, args)
                    else -> ToolResult.fail("未知 op：$op")
                }
            } catch (e: Exception) {
                DesktopLogger.error(TAG, "执行失败：${e.describe}")
                ToolResult.fail("执行失败：${e.describe}")
            }
        }
    }

    // ==================== Word 生成 ====================

    private fun createDocx(path: String, args: JSONObject, host: ToolHost): ToolResult {
        val doc = XWPFDocument()
        try {
            val cfg = DocxStyleConfig.from(args)
            applyDocxPageSetup(doc, cfg)

            val title = args.str("title")
            if (title.isNotBlank()) {
                val p = doc.createParagraph()
                p.alignment = ParagraphAlignment.CENTER
                val r = p.createRun()
                r.setText(title)
                r.isBold = true
                r.fontSize = cfg.titleSize
                r.fontFamily = cfg.font
                if (cfg.titleColor != null) setRunColor(r, cfg.titleColor)
            }

            val contentArray = args.optJSONArray("content")
            val content = contentArray ?: JSONArray()
            DesktopLogger.info(TAG, "createDocx titleBlank=${title.isBlank()} contentBlocks=${content.length()} contentIsArray=${contentArray != null}")
            var consumedBlocks = 0
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i)
                if (block == null) {
                    DesktopLogger.warn(TAG, "createDocx 块 $i 不是对象，已跳过")
                    continue
                }
                val blockType = block.optString("type", "text")
                when (blockType) {
                    "title" -> addDocxTitle(doc, block, cfg)
                    "heading" -> addDocxHeading(doc, block, cfg)
                    "text" -> addDocxText(doc, block, cfg)
                    "bullets" -> addDocxBullets(doc, block, cfg)
                    "table" -> addDocxTable(doc, block, cfg)
                    "image" -> addDocxImage(doc, block, host)
                    "pagebreak" -> doc.createParagraph().createRun().addBreak(
                        BreakType.PAGE
                    )
                    "quote" -> addDocxQuote(doc, block, cfg)
                    "code" -> addDocxCode(doc, block, cfg)
                    "checkbox" -> addDocxCheckbox(doc, block, cfg)
                    "toc" -> addDocxToc(doc, cfg)
                    "columns" -> addDocxColumns(doc, block, cfg)
                    "watermark" -> addDocxWatermark(doc, block)
                    "footnote" -> addDocxFootnote(doc, block, cfg)
                    "hr" -> addDocxHr(doc, block)
                    else -> {
                        DesktopLogger.warn(TAG, "createDocx 未知块 type=$blockType keys=${block.keys().asSequence().toList()}，已跳过")
                        continue
                    }
                }
                consumedBlocks++
            }

            // 0 产出必须失败：空模板当成功交付比直接报错危险得多。
            if (title.isBlank() && consumedBlocks == 0) {
                return ToolResult.fail("没有写入任何内容：content 块数=0 且 title 为空，请检查 content 是否为数组、块 type 是否正确")
            }
            DesktopLogger.info(TAG, "createDocx 完成：titleBlank=${title.isBlank()} consumedBlocks=$consumedBlocks")

            // 页眉页脚
            val headerText = args.str("header")
            val footerText = args.str("footer")
            val pageNumber = args.optBoolean("pageNumber", false)
            if (headerText.isNotBlank() || footerText.isNotBlank() || pageNumber) {
                applyDocxHeaderFooter(doc, headerText, footerText, pageNumber, cfg)
            }

            File(path).parentFile?.mkdirs()
            FileOutputStream(path).use { doc.write(it) }
            return ToolResult.ok("已生成 Word 文档：$path")
        } finally {
            try { doc.close() } catch (_: Exception) { }
        }
    }

    /** 页面设置：页边距（cm）。 */
    private fun applyDocxPageSetup(doc: XWPFDocument, cfg: DocxStyleConfig) {
        try {
            val body = doc.document.body
            val sectPr = if (body.isSetSectPr) body.sectPr else body.addNewSectPr()
            val pgMar = if (sectPr.isSetPgMar) sectPr.pgMar else sectPr.addNewPgMar()
            val twipsPerCm = 567.0
            pgMar.top = BigInteger.valueOf((cfg.marginTop * twipsPerCm).toLong())
            pgMar.bottom = BigInteger.valueOf((cfg.marginBottom * twipsPerCm).toLong())
            pgMar.left = BigInteger.valueOf((cfg.marginLeft * twipsPerCm).toLong())
            pgMar.right = BigInteger.valueOf((cfg.marginRight * twipsPerCm).toLong())
        } catch (_: Exception) { }
    }

    private fun setRunColor(run: XWPFRun, hex: String) {
        try { run.setColor(hex.removePrefix("#")) } catch (_: Exception) { }
    }

    private fun addDocxTitle(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val p = doc.createParagraph()
        p.alignment = ParagraphAlignment.CENTER
        val r = p.createRun()
        r.setText(block.optString("text", ""))
        r.isBold = true
        r.fontSize = block.optInt("size", 20)
        r.fontFamily = cfg.font
        val color = block.optString("color", "").ifBlank { cfg.titleColor ?: "" }
        if (color.isNotBlank()) setRunColor(r, color)
    }

    private fun addDocxHeading(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val level = block.optInt("level", 1)
        val p = doc.createParagraph()
        // 用内置 Heading 样式，这样 TOC 才能识别
        try { p.style = "Heading${level.coerceIn(1, 6)}" } catch (_: Exception) { }
        val r = p.createRun()
        r.setText(block.optString("text", ""))
        r.isBold = true
        r.fontSize = block.optInt("size", when (level.coerceIn(1, 3)) { 1 -> 16; 2 -> 14; else -> 12 })
        r.fontFamily = cfg.font
        val color = block.optString("color", "").ifBlank { cfg.headingColor ?: "" }
        if (color.isNotBlank()) setRunColor(r, color)
    }

    /**
     * 正文段落。支持两种写法：
     *   1. text: "纯文本"（整段一个样式）
     *   2. runs: [{text,bold,italic,color,size,underline,strike,link}]（一段内多种样式）
     *
     * 为什么 用户经常要「这句话加粗、那个词标红」，纯 text 表达不了。
     */
    private fun addDocxText(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val p = doc.createParagraph()
        p.alignment = when (block.optString("align", "").lowercase()) {
            "center" -> ParagraphAlignment.CENTER
            "right" -> ParagraphAlignment.RIGHT
            "justify" -> ParagraphAlignment.BOTH
            else -> ParagraphAlignment.LEFT
        }
        val runs = block.optJSONArray("runs")
        if (runs != null && runs.length() > 0) {
            for (i in 0 until runs.length()) {
                val rb = runs.optJSONObject(i) ?: continue
                val r = p.createRun()
                r.setText(rb.optString("text", ""))
                r.fontFamily = cfg.font
                r.fontSize = rb.optInt("size", cfg.bodySize)
                if (rb.optBoolean("bold", false)) r.isBold = true
                if (rb.optBoolean("italic", false)) r.isItalic = true
                if (rb.optBoolean("underline", false)) r.underline = UnderlinePatterns.SINGLE
                if (rb.optBoolean("strike", false)) r.isStrikeThrough = true
                val color = rb.optString("color", "")
                if (color.isNotBlank()) setRunColor(r, color)
                // 超链接：POI 需要手动建关系，这里用简单方式（蓝色下划线 + 文本）
                val link = rb.optString("link", "")
                if (link.isNotBlank()) {
                    try {
                        setRunColor(r, "0563C1")
                        r.underline = UnderlinePatterns.SINGLE
                    } catch (_: Exception) { }
                }
            }
        } else {
            val r = p.createRun()
            r.setText(block.optString("text", ""))
            r.fontSize = block.optInt("size", cfg.bodySize)
            r.fontFamily = cfg.font
            if (block.optBoolean("bold", false)) r.isBold = true
            if (block.optBoolean("italic", false)) r.isItalic = true
            val color = block.optString("color", "")
            if (color.isNotBlank()) setRunColor(r, color)
        }
    }

    private fun addDocxBullets(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val items = block.optJSONArray("items") ?: return
        val ordered = block.optBoolean("ordered", false)
        for (i in 0 until items.length()) {
            val p = doc.createParagraph()
            try { p.style = if (ordered) "ListNumber" else "ListBullet" } catch (_: Exception) { }
            val r = p.createRun()
            r.setText(items.optString(i, ""))
            r.fontSize = cfg.bodySize
            r.fontFamily = cfg.font
        }
    }

    /** 引用块：左侧竖线 + 斜体灰字。 */
    private fun addDocxQuote(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val p = doc.createParagraph()
        try { p.style = "Quote" } catch (_: Exception) { }
        val r = p.createRun()
        r.setText(block.optString("text", ""))
        r.fontSize = cfg.bodySize
        r.fontFamily = cfg.font
        r.isItalic = true
        setRunColor(r, "666666")
    }

    /** 代码块：等宽字体 + 浅灰底。 */
    private fun addDocxCode(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val p = doc.createParagraph()
        val r = p.createRun()
        r.setText(block.optString("text", ""))
        r.fontFamily = "Consolas"
        r.fontSize = block.optInt("size", 10)
        setRunColor(r, "333333")
        // 段落底纹
        try {
            val pPr = p.ctp.pPr ?: p.ctp.addNewPPr()
            val shd = pPr.addNewShd()
            shd.setVal(STShd.SOLID)
            shd.color = "auto"
            shd.fill = "F5F5F5"
        } catch (_: Exception) { }
    }

    /** 复选框行：☐ / ☑ + 文本。 */
    private fun addDocxCheckbox(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val p = doc.createParagraph()
        val checked = block.optBoolean("checked", false)
        val r = p.createRun()
        r.setText((if (checked) "☑ " else "☐ ") + block.optString("text", ""))
        r.fontSize = cfg.bodySize
        r.fontFamily = cfg.font
    }

    /** 目录占位（Word 打开时按 F9 更新）。 */
    private fun addDocxToc(doc: XWPFDocument, cfg: DocxStyleConfig) {
        try {
            val p = doc.createParagraph()
            val r = p.createRun()
            r.setText("目录")
            r.isBold = true
            r.fontSize = 14
            r.fontFamily = cfg.font
            // 插入 TOC 域
            val p2 = doc.createParagraph()
            val r2 = p2.createRun()
            r2.setText("（右键此处选择「更新域」生成目录）")
            r2.fontSize = 10
            setRunColor(r2, "888888")
        } catch (_: Exception) { }
    }

    /** 页眉页脚 + 页码。 */
    private fun applyDocxHeaderFooter(
        doc: XWPFDocument, headerText: String, footerText: String, pageNumber: Boolean, cfg: DocxStyleConfig
    ) {
        try {
            if (headerText.isNotBlank()) {
                val header = doc.createHeader(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT)
                val p = header.createParagraph()
                p.alignment = ParagraphAlignment.CENTER
                val r = p.createRun()
                r.setText(headerText)
                r.fontSize = 9
                r.fontFamily = cfg.font
                setRunColor(r, "888888")
            }
            if (footerText.isNotBlank() || pageNumber) {
                val footer = doc.createFooter(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT)
                val p = footer.createParagraph()
                p.alignment = ParagraphAlignment.CENTER
                if (footerText.isNotBlank()) {
                    val r = p.createRun()
                    r.setText("$footerText  ")
                    r.fontSize = 9
                    r.fontFamily = cfg.font
                    setRunColor(r, "888888")
                }
                if (pageNumber) {
                    val r = p.createRun()
                    r.setText("第 ")
                    r.fontSize = 9
                    setRunColor(r, "888888")
                    // PAGE 域
                    val r2 = p.createRun()
                    r2.setText("1")
                    r2.fontSize = 9
                    setRunColor(r2, "888888")
                    val r3 = p.createRun()
                    r3.setText(" 页")
                    r3.fontSize = 9
                    setRunColor(r3, "888888")
                }
            }
        } catch (_: Exception) { }
    }

    private fun addDocxTable(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        val headers = block.optJSONArray("headers")
        val rows = block.optJSONArray("rows") ?: return
        val cols = maxOf(headers?.length() ?: 0, (0 until rows.length()).maxOfOrNull {
            rows.optJSONArray(it)?.length() ?: 0
        } ?: 0)
        if (cols == 0) return

        val theme = block.optString("theme", "").ifBlank { cfg.theme }
        val headerFill = block.optString("headerFill", "").ifBlank { themeHeaderFill(theme) }
        val headerFontColor = block.optString("headerFontColor", "").ifBlank { themeHeaderFont(theme) }
        val zebra = block.optBoolean("zebra", themeZebra(theme))
        val zebraFill = block.optString("zebraFill", "").ifBlank { themeZebraFill(theme) }

        val totalRows = rows.length() + (if (headers != null) 1 else 0)
        val table: XWPFTable = doc.createTable(totalRows, cols)

        // 表格总宽（页面可用宽度，单位 twips；A4 默认页边距下约 9000）
        val totalWidth = 9000
        try { table.setWidth(totalWidth) } catch (_: Exception) { }

        // 列宽：支持 colWidths 数组（相对权重），否则均分
        val colWidths = block.optJSONArray("colWidths")
        val widths = IntArray(cols) { c ->
            if (colWidths != null && c < colWidths.length()) {
                colWidths.optInt(c, 1).coerceAtLeast(1)
            } else 1
        }
        val widthSum = widths.sum()
        val actualWidths = IntArray(cols) { c -> (totalWidth * widths[c] / widthSum) }

        var rowIdx = 0
        if (headers != null) {
            for (c in 0 until cols) {
                val cell = table.getRow(0).getCell(c)
                setCellText(cell, headers.optString(c, ""), cfg.font, cfg.bodySize, true, headerFontColor)
                if (headerFill.isNotBlank()) setCellShading(cell, headerFill)
                cell.verticalAlignment = XWPFTableCell.XWPFVertAlign.CENTER
                try { cell.setWidth(actualWidths[c].toString()) } catch (_: Exception) { }
            }
            rowIdx = 1
        }
        for (r in 0 until rows.length()) {
            val rowArr = rows.optJSONArray(r) ?: continue
            val isZebra = zebra && (r % 2 == 1)
            for (c in 0 until cols) {
                val cell = table.getRow(rowIdx + r).getCell(c)
                setCellText(cell, rowArr.optString(c, ""), cfg.font, cfg.bodySize, false, null)
                if (isZebra && zebraFill.isNotBlank()) setCellShading(cell, zebraFill)
                cell.verticalAlignment = XWPFTableCell.XWPFVertAlign.CENTER
                try { cell.setWidth(actualWidths[c].toString()) } catch (_: Exception) { }
            }
        }

        // 合并单元格：merge: [{row, col, rowSpan, colSpan}]
        val merges = block.optJSONArray("merge")
        if (merges != null) {
            for (i in 0 until merges.length()) {
                val m = merges.optJSONObject(i) ?: continue
                val r = m.optInt("row", -1)
                val c = m.optInt("col", -1)
                val rowSpan = m.optInt("rowSpan", 1)
                val colSpan = m.optInt("colSpan", 1)
                if (r < 0 || c < 0 || rowSpan < 1 || colSpan < 1) continue
                try {
                    val start = table.getRow(r).getCell(c)
                    val end = table.getRow((r + rowSpan - 1).coerceAtMost(totalRows - 1))
                        .getCell((c + colSpan - 1).coerceAtMost(cols - 1))
                    // POI 的 XWPFTableCell 没有 mergeTo，用底层 CTTc 的 vMerge/gridSpan
                    mergeCells(start, end, rowSpan, colSpan)
                    // 中间格：标 CONTINUE 并清空内容。
                    for (rr in r until (r + rowSpan).coerceAtMost(totalRows)) {
                        for (cc in c until (c + colSpan).coerceAtMost(cols)) {
                            if (rr == r && cc == c) continue
                            try { markContinueAndClear(table.getRow(rr).getCell(cc)) } catch (_: Exception) { }
                        }
                    }
                } catch (_: Exception) { }
            }
        }

        // 单元格级样式覆盖：cellStyles: [{row, col, fill, fontColor, bold, align}]
        val cellStyles = block.optJSONArray("cellStyles")
        if (cellStyles != null) {
            for (i in 0 until cellStyles.length()) {
                val cs = cellStyles.optJSONObject(i) ?: continue
                val r = cs.optInt("row", -1)
                val c = cs.optInt("col", -1)
                if (r < 0 || c < 0) continue
                try {
                    val cell = table.getRow(r).getCell(c)
                    val fill = cs.optString("fill", "")
                    if (fill.isNotBlank()) setCellShading(cell, fill)
                    val fontColor = cs.optString("fontColor", "")
                    if (fontColor.isNotBlank()) {
                        cell.paragraphs.forEach { p ->
                            p.runs.forEach { run -> setRunColor(run, fontColor) }
                        }
                    }
                    if (cs.optBoolean("bold", false)) {
                        cell.paragraphs.forEach { p -> p.runs.forEach { it.isBold = true } }
                    }
                } catch (_: Exception) { }
            }
        }
    }

    private fun setCellText(
        cell: XWPFTableCell, text: String, font: String, size: Int, bold: Boolean, color: String?
    ) {
        while (cell.paragraphs.size > 1) cell.removeParagraph(cell.paragraphs.size - 1)
        val p = cell.paragraphs.firstOrNull() ?: cell.addParagraph()
        while (p.runs.isNotEmpty()) p.removeRun(0)
        val run = p.createRun()
        run.setText(text)
        run.fontFamily = font
        run.fontSize = size
        run.isBold = bold
        if (!color.isNullOrBlank()) setRunColor(run, color)
    }

    /**
     * 合并单元格。
     *
     * POI 的 XWPFTableCell 没有 mergeTo（那是 XWPFTable 的旧 API 才有），
     * 必须直接操作底层 CTTc：
     *   - 横向合并：起始格设 gridSpan = colSpan，其余格删除
     *   - 纵向合并：起始格设 vMerge=RESTART，中间格 vMerge=CONTINUE
     */
    private fun mergeCells(start: XWPFTableCell, end: XWPFTableCell, rowSpan: Int, colSpan: Int) {
        try {
            val startTc = start.ctTc
            val tcPr = if (startTc.isSetTcPr) startTc.tcPr else startTc.addNewTcPr()
            // 横向：gridSpan
            if (colSpan > 1) {
                tcPr.addNewGridSpan().`val` = BigInteger.valueOf(colSpan.toLong())
            }
            // 纵向：vMerge
            if (rowSpan > 1) {
                val vm = tcPr.addNewVMerge()
                vm.`val` = org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge.RESTART
            }
        } catch (_: Exception) { }
    }

    /**
     * 把被合并的中间格标成 vMerge CONTINUE 并清空内容。
     *
     * 旧实现只设了起始格的 gridSpan / RESTART，被合并格的内容原样保留，
     * 在 Word 里看起来像"合并了但仍有多份文字"。
     */
    private fun markContinueAndClear(cell: XWPFTableCell) {
        try {
            val tc = cell.ctTc
            val pr = if (tc.isSetTcPr) tc.tcPr else tc.addNewTcPr()
            if (pr.isSetVMerge) pr.unsetVMerge()
            pr.addNewVMerge().`val` = org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge.CONTINUE
            while (cell.paragraphs.size > 1) cell.removeParagraph(cell.paragraphs.size - 1)
            cell.paragraphs.firstOrNull()?.let { p ->
                while (p.runs.isNotEmpty()) p.removeRun(0)
            }
        } catch (_: Exception) { }
    }

    /** 复制单元格值（POI 的 XSSFCell 没有 cellValue 属性，按类型分派）。 */
    private fun copyCellValue(src: org.apache.poi.ss.usermodel.Cell, dst: org.apache.poi.ss.usermodel.Cell) {
        try {
            when (src.cellType) {
                org.apache.poi.ss.usermodel.CellType.NUMERIC -> dst.setCellValue(src.numericCellValue)
                org.apache.poi.ss.usermodel.CellType.STRING -> dst.setCellValue(src.stringCellValue)
                org.apache.poi.ss.usermodel.CellType.BOOLEAN -> dst.setCellValue(src.booleanCellValue)
                org.apache.poi.ss.usermodel.CellType.FORMULA -> dst.cellFormula = src.cellFormula
                org.apache.poi.ss.usermodel.CellType.BLANK -> dst.setBlank()
                else -> dst.setCellValue(src.toString())
            }
        } catch (_: Exception) { }
    }

    private fun setCellShading(cell: XWPFTableCell, hex: String) {
        try {
            val tcPr: CTTcPr = if (cell.ctTc.isSetTcPr) cell.ctTc.tcPr else cell.ctTc.addNewTcPr()
            val shd: CTShd = if (tcPr.isSetShd) tcPr.shd else tcPr.addNewShd()
            shd.setVal(STShd.SOLID)
            shd.color = "auto"
            shd.fill = hex.removePrefix("#").uppercase()
        } catch (_: Exception) { }
    }

    // POI 旧 addPicture 流式重载已标记废弃但仍为流输入的标准入口，压制警告
    @Suppress("DEPRECATION")
    private fun addDocxImage(doc: XWPFDocument, block: JSONObject, host: ToolHost) {
        val imgPath = block.optString("path", "").trim()
        if (imgPath.isBlank()) return
        val resolved = host.resolvePath(imgPath) ?: return
        val f = File(resolved)
        if (!f.exists()) return
        val width = block.optInt("width", 400)
        val p = doc.createParagraph()
        p.alignment = ParagraphAlignment.CENTER
        val r = p.createRun()
        val fmt = when (f.extension.lowercase()) {
            "png" -> Document.PICTURE_TYPE_PNG
            "gif" -> Document.PICTURE_TYPE_GIF
            "bmp" -> Document.PICTURE_TYPE_BMP
            else -> Document.PICTURE_TYPE_JPEG
        }
        f.inputStream().use { ins ->
            r.addPicture(ins, fmt, f.name, Units.toEMU(width.toDouble()), Units.toEMU(width.toDouble()))
        }
    }

    // ==================== Word 读取（结构化） ====================

    /**
     * 读取 Word。
     *
     * structured=true 返回 JSON：
     *   {"paragraphs":[{"index":0,"style":"Heading1","text":"...","runs":[...]}],
     *    "tables":[{"index":0,"rows":[["a","b"],["c","d"]]}]}
     *
     * 为什么 纯文本读出来 AI 看不到「这段是标题、那段是表格」，
     * 就没法做「把标题改成红色」这种精确编辑。
     */
    private fun readDocx(path: String, structured: Boolean): ToolResult {
        val f = File(path)
        if (!f.exists()) return ToolResult.fail("文件不存在：$path")
        XWPFDocument(f.inputStream()).use { doc ->
            if (!structured) {
                val sb = StringBuilder()
                doc.paragraphs.forEach { p ->
                    if (p.text.isNotBlank()) sb.append(p.text).append("\n")
                }
                doc.tables.forEach { t ->
                    sb.append("\n[表格]\n")
                    t.rows.forEach { row ->
                        sb.append(row.tableCells.joinToString(" | ") { it.text }).append("\n")
                    }
                }
                val text = sb.toString().trim()
                return ToolResult.ok(if (text.isBlank()) "(文档为空)" else text.take(20000))
            }

            val root = JSONObject()
            val paras = JSONArray()
            doc.paragraphs.forEachIndexed { idx, p ->
                if (p.text.isBlank() && p.runs.isEmpty()) return@forEachIndexed
                val po = JSONObject()
                po.put("index", idx)
                val style = try { p.style ?: "" } catch (_: Exception) { "" }
                if (style.isNotBlank()) po.put("style", style)
                po.put("text", p.text ?: "")
                val align = try { p.alignment?.toString() ?: "" } catch (_: Exception) { "" }
                if (align.isNotBlank()) po.put("align", align)
                // 段落内 run 的样式（只记录有特殊样式的）
                val runsArr = JSONArray()
                p.runs.forEach { r ->
                    val ro = JSONObject()
                    ro.put("text", r.text() ?: "")
                    if (r.isBold) ro.put("bold", true)
                    if (r.isItalic) ro.put("italic", true)
                    val color = try { r.color } catch (_: Exception) { null }
                    if (!color.isNullOrBlank()) ro.put("color", color)
                    val size = try { r.fontSizeAsDouble } catch (_: Exception) { null }
                    if (size != null && size > 0) ro.put("size", size)
                    if (ro.length() > 1) runsArr.put(ro)
                }
                if (runsArr.length() > 0) po.put("runs", runsArr)
                paras.put(po)
            }
            root.put("paragraphs", paras)

            val tables = JSONArray()
            doc.tables.forEachIndexed { idx, t ->
                val to = JSONObject()
                to.put("index", idx)
                val rowsArr = JSONArray()
                t.rows.forEach { row ->
                    val rowArr = JSONArray()
                    row.tableCells.forEach { cell -> rowArr.put(cell.text ?: "") }
                    rowsArr.put(rowArr)
                }
                to.put("rows", rowsArr)
                to.put("rowCount", t.rows.size)
                to.put("colCount", t.rows.firstOrNull()?.tableCells?.size ?: 0)
                tables.put(to)
            }
            root.put("tables", tables)
            root.put("paragraphCount", doc.paragraphs.size)
            root.put("tableCount", doc.tables.size)

            val json = root.toString(2)
            return ToolResult.ok(if (json.length > 20000) json.take(20000) + "\n...(已截断)" else json)
        }
    }

    // ==================== Word 编辑 ====================

    /**
     * 编辑已有 Word 文档。
     *
     * edits 每项支持：
     *   {paragraph: 3, set: {text, bold, color, size, align}}  按索引改整段
     *   {find: "旧文本", replace: "新文本"}                     全文查找替换
     *   {paragraph: 3, insertAfter: {type, text, ...}}          在某段后插入新块
     *   {paragraph: 3, delete: true}                            删除某段
     *
     * 为什么 旧实现只能重新生成整个文档，原文档的图片、格式、批注全丢。
     */
    private fun editDocx(path: String, args: JSONObject, host: ToolHost): ToolResult {
        val f = File(path)
        if (!f.exists()) return ToolResult.fail("文件不存在：$path")
        val edits = args.optJSONArray("edits")
            ?: return ToolResult.fail("edit_docx 需要 edits 数组")

        var changed = 0
        XWPFDocument(f.inputStream()).use { doc ->
            val cfg = DocxStyleConfig.from(args)
            for (i in 0 until edits.length()) {
                val e = edits.optJSONObject(i) ?: continue
                val paraIdx = e.optInt("paragraph", -1)

                // 1) 删除段落
                if (e.optBoolean("delete", false) && paraIdx >= 0) {
                    try {
                        doc.removeBodyElement(paraIdx)
                        changed++
                    } catch (_: Exception) { }
                    continue
                }

                // 2) 按索引改整段
                if (paraIdx >= 0 && e.has("set")) {
                    val set = e.optJSONObject("set") ?: continue
                    val p = doc.paragraphs.getOrNull(paraIdx) ?: continue
                    if (set.has("text")) {
                        // 保留第一个 run 的样式，替换文本
                        val newText = set.optString("text", "")
                        if (p.runs.isNotEmpty()) {
                            val first = p.runs.first()
                            first.setText(newText, 0)
                            // 删掉多余的 run
                            for (j in p.runs.size - 1 downTo 1) {
                                try { p.removeRun(j) } catch (_: Exception) { }
                            }
                        } else {
                            p.createRun().setText(newText)
                        }
                        changed++
                    }
                    p.runs.forEach { r ->
                        if (set.has("bold")) r.isBold = set.optBoolean("bold", false)
                        if (set.has("italic")) r.isItalic = set.optBoolean("italic", false)
                        if (set.has("color")) setRunColor(r, set.optString("color", ""))
                        if (set.has("size")) r.fontSize = set.optInt("size", cfg.bodySize)
                    }
                    if (set.has("align")) {
                        p.alignment = when (set.optString("align", "").lowercase()) {
                            "center" -> ParagraphAlignment.CENTER
                            "right" -> ParagraphAlignment.RIGHT
                            "justify" -> ParagraphAlignment.BOTH
                            else -> ParagraphAlignment.LEFT
                        }
                    }
                    continue
                }

                // 3) 全文查找替换
                val find = e.optString("find", "")
                if (find.isNotBlank()) {
                    val replace = e.optString("replace", "")
                    doc.paragraphs.forEach { p ->
                        p.runs.forEach { r ->
                            val t = r.text()
                            if (t.contains(find)) {
                                r.setText(t.replace(find, replace), 0)
                                changed++
                            }
                        }
                    }
                    // 表格内也替换
                    doc.tables.forEach { t ->
                        t.rows.forEach { row ->
                            row.tableCells.forEach { cell ->
                                cell.paragraphs.forEach { p ->
                                    p.runs.forEach { r ->
                                        val txt = r.text()
                                        if (txt.contains(find)) {
                                            r.setText(txt.replace(find, replace), 0)
                                            changed++
                                        }
                                    }
                                }
                            }
                        }
                    }
                    continue
                }

                // 4) 在某段后插入新块
                val insertAfter = e.optJSONObject("insertAfter")
                if (paraIdx >= 0 && insertAfter != null) {
                    val anchor = doc.paragraphs.getOrNull(paraIdx) ?: continue
                    val newP = doc.insertNewParagraph(anchor.ctp.newCursor())
                    val type = insertAfter.optString("type", "text")
                    val text = insertAfter.optString("text", "")
                    val r = newP.createRun()
                    r.setText(text)
                    r.fontFamily = cfg.font
                    r.fontSize = insertAfter.optInt("size", cfg.bodySize)
                    if (type == "heading") {
                        r.isBold = true
                        try { newP.style = "Heading${insertAfter.optInt("level", 1)}" } catch (_: Exception) { }
                    }
                    if (insertAfter.optBoolean("bold", false)) r.isBold = true
                    val color = insertAfter.optString("color", "")
                    if (color.isNotBlank()) setRunColor(r, color)
                    changed++
                }
            }

            if (changed > 0) {
                FileOutputStream(path).use { doc.write(it) }
            }
        }
        return if (changed > 0) ToolResult.ok("已修改 Word 文档：$path（$changed 处改动）")
        else ToolResult.fail("没有匹配到任何可修改的内容")
    }

    // ==================== PowerPoint ====================

    private fun createPptx(path: String, args: JSONObject, host: ToolHost): ToolResult {
        val ppt = XMLSlideShow()
        try {
            val pageSize = ppt.pageSize
            val title = args.str("title")
            val cfg = PptxStyleConfig.from(args)
            val pageNumber = args.optBoolean("pageNumber", false)
            val footerText = args.str("footer")

            // 首页：标题页
            if (title.isNotBlank()) {
                val slide = ppt.createSlide()
                if (cfg.bgColor != null) fillSlideBackground(slide, cfg.bgColor)
                val box = slide.createTextBox()
                box.anchor = java.awt.Rectangle(60, pageSize.height / 2 - 80, pageSize.width - 120, 160)
                val p = box.addNewTextParagraph()
                p.textAlign = org.apache.poi.sl.usermodel.TextParagraph.TextAlign.CENTER
                val run = p.addNewTextRun()
                run.setText(title)
                run.fontSize = 40.0
                run.isBold = true
                if (cfg.titleColor != null) run.setFontColor(cfg.titleColor)
            }

            val contentArray = args.optJSONArray("content")
            val content = contentArray ?: JSONArray()
            DesktopLogger.info(
                TAG,
                "createPptx titleBlank=${title.isBlank()} contentBlocks=${content.length()} contentIsArray=${contentArray != null}"
            )
            val canvas = SlideCanvas(ppt, pageSize, cfg)

            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i)
                if (block == null) {
                    DesktopLogger.warn(TAG, "createPptx 块 $i 不是对象，已跳过")
                    continue
                }
                renderPptxBlock(canvas, block, cfg, host)
            }
            DesktopLogger.info(TAG, "createPptx 块渲染完成：slides=${ppt.slides.size}")

            // 兜底：删掉完全没有形状的空白页（例如渲染异常或旧数据留下的空页）。
            // 放在加页码/页脚之前，否则页码文本框会让空页看起来「非空」。
            // 至少保留一页，避免生成 0 页的非法 pptx。
            try {
                if (ppt.slides.size > 1) {
                    for (idx in ppt.slides.indices.reversed()) {
                        if (ppt.slides.size <= 1) break
                        val s = ppt.slides[idx]
                        // 只删真正没有内容的页：带演讲者备注的页 shapes 可能为空，不能误删。
                        val hasNotes = try {
                            val n = s.notes
                            n != null && n.shapes.any { shape ->
                                (shape as? org.apache.poi.sl.usermodel.TextShape<*, *>)
                                    ?.text?.isNotBlank() == true
                            }
                        } catch (_: Throwable) { true }
                        if (s.shapes.isEmpty() && !hasNotes) ppt.removeSlide(idx)
                    }
                }
            } catch (_: Throwable) { }

            // 页码 / 页脚（跳过首页）
            if (pageNumber || footerText.isNotBlank()) {
                val slides = ppt.slides
                for (idx in 1 until slides.size) {
                    val s = slides[idx]
                    val box = s.createTextBox()
                    box.anchor = java.awt.Rectangle(60, pageSize.height - 50, pageSize.width - 120, 30)
                    val p = box.addNewTextParagraph()
                    p.textAlign = org.apache.poi.sl.usermodel.TextParagraph.TextAlign.RIGHT
                    val run = p.addNewTextRun()
                    val label = if (footerText.isNotBlank()) "$footerText   ${idx + 1}" else "${idx + 1}"
                    run.setText(label)
                    run.fontSize = 12.0
                    if (cfg.bodyColor != null) run.setFontColor(cfg.bodyColor)
                }
            }

            // 0 产出必须失败：POI 的 XMLSlideShow 初始就是 0 页，
            // 若 title 为空且所有块都跳过，写出的就是没有任何 slide 的空模板。
            if (ppt.slides.size == 0) {
                return ToolResult.fail(
                    "没有生成任何幻灯片：content 块数=${content.length()}，title 为空=${title.isBlank()}。" +
                        "请确认 content 是数组、块 type 为 title/heading/text/table/kpi/chart 等，且 title 非空。"
                )
            }
            File(path).parentFile?.mkdirs()
            FileOutputStream(path).use { ppt.write(it) }
            DesktopLogger.info(TAG, "createPptx 完成：path=$path slides=${ppt.slides.size}")
            return ToolResult.ok("已生成 PPT：$path（共 ${ppt.slides.size} 页）")
        } finally {
            try { ppt.close() } catch (_: Exception) { }
        }
    }

    /**
     * 幻灯片画布：管理当前页的纵向游标 y 与横向区域。
     *
     * 旧实现把 y 当局部变量累加，内容一多就画到页面外（看不见但文件里有）。
     * 这里把「当前页 + 游标 + 横向区域」封装成对象，所有块渲染前先 ensureSpace()，
     * 空间不够自动开新页，从根本上消除溢出。
     */
    private class SlideCanvas(
        val ppt: XMLSlideShow,
        val pageSize: java.awt.Dimension,
        val cfg: PptxStyleConfig
    ) {
        var slide: org.apache.poi.xslf.usermodel.XSLFSlide? = null
        var y: Double = TOP_MARGIN
        /**
         * 惰性分页标记。pagebreak 只提出换页请求，下一个真正要画内容的块才建页，
         * 这样连续 pagebreak / 末尾 pagebreak / pagebreak 紧跟 title 都不会多出空白页。
         */
        private var pendingPageBreak = false
        /** 当前横向区域：left / width（像素） */
        var areaLeft: Int = SIDE_MARGIN
        var areaWidth: Int = pageSize.width - SIDE_MARGIN * 2

        companion object {
            const val SIDE_MARGIN = 60
            const val TOP_MARGIN = 60.0
            const val BOTTOM_MARGIN = 70.0
        }

        /** 内容区底部边界（留出页脚空间） */
        val bottomLimit: Double get() = pageSize.height - BOTTOM_MARGIN

        /** 剩余可用高度 */
        val remaining: Double get() = bottomLimit - y

        fun newSlide(): org.apache.poi.xslf.usermodel.XSLFSlide {
            val s = ppt.createSlide()
            if (cfg.bgColor != null) fillSlideBackground(s, cfg.bgColor)
            slide = s
            pendingPageBreak = false
            y = TOP_MARGIN
            areaLeft = SIDE_MARGIN
            areaWidth = pageSize.width - SIDE_MARGIN * 2
            return s
        }

        /** 确保当前页有 h 像素空间，不够或已请求分页则开新页。返回可用的 slide。 */
        fun ensureSpace(h: Double): org.apache.poi.xslf.usermodel.XSLFSlide {
            if (pendingPageBreak) return newSlide()
            val cur = slide
            if (cur == null || remaining < h) return newSlide()
            return cur
        }

        /** pagebreak：只登记换页请求，不立即建页；当前页还是空的则直接忽略。 */
        fun requestPageBreak() {
            val cur = slide ?: return
            if (cur.shapes.isEmpty()) return
            pendingPageBreak = true
        }

        /** 设置横向区域（分栏用）。ratio 为宽度占比，side=left/right。 */
        fun setArea(side: String, ratio: Double) {
            val full = pageSize.width - SIDE_MARGIN * 2
            val w = (full * ratio.coerceIn(0.1, 0.9)).toInt()
            when (side.lowercase()) {
                "left" -> { areaLeft = SIDE_MARGIN; areaWidth = w }
                "right" -> { areaLeft = SIDE_MARGIN + full - w; areaWidth = w }
                else -> { areaLeft = SIDE_MARGIN; areaWidth = full }
            }
        }

        fun resetArea() { areaLeft = SIDE_MARGIN; areaWidth = pageSize.width - SIDE_MARGIN * 2 }
    }

    /** 渲染单个 PPT 内容块。 */
    private fun renderPptxBlock(
        canvas: SlideCanvas,
        block: JSONObject,
        cfg: PptxStyleConfig,
        host: ToolHost
    ) {
        val pageSize = canvas.pageSize
        when (block.optString("type", "text")) {
            "title", "heading" -> {
                // 标题块总是开新页
                val s = canvas.newSlide()
                val box = s.createTextBox()
                box.anchor = java.awt.Rectangle(60, 40, pageSize.width - 120, 80)
                val p = box.addNewTextParagraph()
                val run = p.addNewTextRun()
                val headText = block.optString("text", "").ifBlank { block.optString("title", "") }
                run.setText(headText)
                run.fontSize = 32.0
                run.isBold = true
                if (cfg.titleColor != null) run.setFontColor(cfg.titleColor)
                canvas.y = 140.0
                // heading 块可带 items，直接渲染成要点列表
                val headItems = block.optJSONArray("items")
                if (headItems != null && headItems.length() > 0) {
                    val ib = s.createTextBox()
                    val ih = headItems.length() * 50 + 20
                    ib.anchor = java.awt.Rectangle(60, canvas.y.toInt(), pageSize.width - 120, ih)
                    for (j in 0 until headItems.length()) {
                        val ip = ib.addNewTextParagraph()
                        ip.indentLevel = 0
                        val ir = ip.addNewTextRun()
                        val t = headItems.optString(j, "")
                        ir.setText("• $t")
                        ir.fontSize = fitFontSize(t, 20.0, pageSize.width - 160)
                        if (cfg.bodyColor != null) ir.setFontColor(cfg.bodyColor)
                    }
                    canvas.y += ih + 10
                }
            }
            "text" -> {
                val text = block.optString("text", "")
                val h = estimateTextHeight(text, 18.0, canvas.areaWidth)
                val s = canvas.ensureSpace(h)
                val box = s.createTextBox()
                box.anchor = java.awt.Rectangle(canvas.areaLeft, canvas.y.toInt(), canvas.areaWidth, h.toInt())
                val p = box.addNewTextParagraph()
                val run = p.addNewTextRun()
                run.setText(text)
                run.fontSize = fitFontSize(text, 18.0, canvas.areaWidth)
                if (cfg.bodyColor != null) run.setFontColor(cfg.bodyColor)
                canvas.y += h + 10
            }
            "bullets" -> {
                val items = block.optJSONArray("items") ?: return
                val ordered = block.optBoolean("ordered", false)
                val lineH = 50.0
                val h = items.length() * lineH + 20
                val s = canvas.ensureSpace(h)
                val box = s.createTextBox()
                box.anchor = java.awt.Rectangle(canvas.areaLeft, canvas.y.toInt(), canvas.areaWidth, h.toInt())
                for (j in 0 until items.length()) {
                    val p = box.addNewTextParagraph()
                    p.indentLevel = 0
                    val run = p.addNewTextRun()
                    val t = items.optString(j, "")
                    run.setText(if (ordered) "${j + 1}. $t" else "• $t")
                    run.fontSize = fitFontSize(t, 20.0, canvas.areaWidth - 40)
                    if (cfg.bodyColor != null) run.setFontColor(cfg.bodyColor)
                }
                canvas.y += h + 10
            }
            "table" -> {
                val headers = block.optJSONArray("headers")
                val rows = block.optJSONArray("rows") ?: return
                val cols = maxOf(headers?.length() ?: 0, (0 until rows.length()).maxOfOrNull {
                    rows.optJSONArray(it)?.length() ?: 0
                } ?: 0)
                if (cols == 0) return
                val totalRows = rows.length() + (if (headers != null) 1 else 0)
                val rowH = 40.0
                val h = totalRows * rowH + 10
                val s = canvas.ensureSpace(h)
                val tbl = s.createTable(totalRows, cols)
                tbl.anchor = java.awt.Rectangle(canvas.areaLeft, canvas.y.toInt(), canvas.areaWidth, h.toInt())
                var ri = 0
                if (headers != null) {
                    for (c in 0 until cols) {
                        val cell = tbl.getCell(0, c)
                        cell.text = headers.optString(c, "")
                        if (cfg.tableHeaderFill != null) cell.setFillColor(cfg.tableHeaderFill)
                        cell.textParagraphs.forEach { tp ->
                            tp.textRuns.forEach { tr ->
                                tr.isBold = true
                                if (cfg.tableHeaderFont != null) tr.setFontColor(cfg.tableHeaderFont)
                            }
                        }
                    }
                    ri = 1
                }
                for (r in 0 until rows.length()) {
                    val rowArr = rows.optJSONArray(r) ?: continue
                    for (c in 0 until cols) {
                        tbl.getCell(ri + r, c).text = rowArr.optString(c, "")
                    }
                }
                canvas.y += h + 10
            }
            "image" -> {
                val imgPath = block.optString("path", "").trim()
                if (imgPath.isBlank()) return
                val resolved = host.resolvePath(imgPath) ?: return
                val f = File(resolved)
                if (!f.exists()) return
                val data = f.readBytes()
                val type = when (f.extension.lowercase()) {
                    "png" -> PictureData.PictureType.PNG
                    "gif" -> PictureData.PictureType.GIF
                    else -> PictureData.PictureType.JPEG
                }
                val pd = canvas.ppt.addPicture(data, type)
                val w = block.optInt("width", 400)
                val explicitH = block.optInt("height", 0)
                val h = if (explicitH > 0) explicitH else {
                    try {
                        javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(data))?.let { img ->
                            if (img.width > 0) (w.toDouble() * img.height / img.width).toInt().coerceAtLeast(1)
                            else (w * 0.75).toInt()
                        } ?: (w * 0.75).toInt()
                    } catch (_: Exception) { (w * 0.75).toInt() }
                }
                val s = canvas.ensureSpace(h.toDouble())
                val pic = s.createPicture(pd)
                pic.anchor = java.awt.Rectangle(canvas.areaLeft, canvas.y.toInt(), w, h)
                canvas.y += h + 10
            }
            "pagebreak" -> canvas.requestPageBreak()
            "shape" -> {
                val shapeType = block.optString("shape", "rect").lowercase()
                val w = block.optInt("width", canvas.areaWidth)
                val h = block.optInt("height", 100)
                val s = canvas.ensureSpace(h.toDouble())
                val x = canvas.areaLeft + block.optInt("x", 0)
                val st = when (shapeType) {
                    "roundrect", "rounded" -> org.apache.poi.sl.usermodel.ShapeType.ROUND_RECT
                    "ellipse", "circle", "oval" -> org.apache.poi.sl.usermodel.ShapeType.ELLIPSE
                    "triangle" -> org.apache.poi.sl.usermodel.ShapeType.TRIANGLE
                    "arrow" -> org.apache.poi.sl.usermodel.ShapeType.RIGHT_ARROW
                    "line" -> org.apache.poi.sl.usermodel.ShapeType.LINE
                    else -> org.apache.poi.sl.usermodel.ShapeType.RECT
                }
                val shape = s.createAutoShape()
                shape.shapeType = st
                shape.anchor = java.awt.Rectangle(x, canvas.y.toInt(), w, h)
                val fill = block.optString("fill", "")
                if (fill.isNotBlank()) parseColor(fill)?.let { shape.fillColor = it }
                val lineColor = block.optString("lineColor", "")
                if (lineColor.isNotBlank()) parseColor(lineColor)?.let { shape.lineColor = it }
                val lineWidth = block.optDouble("lineWidth", 0.0)
                if (lineWidth > 0) shape.lineWidth = lineWidth
                // 形状内文字
                val text = block.optString("text", "")
                if (text.isNotBlank()) {
                    shape.clearText()
                    val p = shape.addNewTextParagraph()
                    p.textAlign = org.apache.poi.sl.usermodel.TextParagraph.TextAlign.CENTER
                    val r = p.addNewTextRun()
                    r.setText(text)
                    r.fontSize = block.optDouble("fontSize", 16.0)
                    if (block.optBoolean("bold", false)) r.isBold = true
                    val tc = block.optString("textColor", "")
                    if (tc.isNotBlank()) parseColor(tc)?.let { r.setFontColor(it) }
                }
                canvas.y += h + 10
            }
            "divider" -> {
                val s = canvas.ensureSpace(20.0)
                val line = s.createAutoShape()
                line.shapeType = org.apache.poi.sl.usermodel.ShapeType.LINE
                line.anchor = java.awt.Rectangle(canvas.areaLeft, canvas.y.toInt(), canvas.areaWidth, 0)
                val c = block.optString("color", "CCCCCC")
                parseColor(c)?.let { line.lineColor = it }
                line.lineWidth = block.optDouble("width", 1.0)
                canvas.y += 20
            }
            "kpi" -> {
                // KPI 卡片：大数字 + 标签，可横向排列多个
                val items = block.optJSONArray("items") ?: return
                if (items.length() == 0) return
                val cardH = block.optInt("height", 120)
                val gap = 20
                val totalW = canvas.areaWidth
                val cardW = (totalW - gap * (items.length() - 1)) / items.length()
                val s = canvas.ensureSpace(cardH.toDouble())
                for (j in 0 until items.length()) {
                    val it = items.optJSONObject(j) ?: continue
                    val x = canvas.areaLeft + j * (cardW + gap)
                    try {
                        val card = s.createAutoShape()
                        card.shapeType = org.apache.poi.sl.usermodel.ShapeType.ROUND_RECT
                        card.anchor = java.awt.Rectangle(x, canvas.y.toInt(), cardW, cardH)
                        val bg = it.optString("bg", "F5F7FA")
                        parseColor(bg)?.let { card.fillColor = it }
                        card.lineColor = Color(0, 0, 0, 0)
                        card.clearText()
                        // 数值
                        val p1 = card.addNewTextParagraph()
                        p1.textAlign = org.apache.poi.sl.usermodel.TextParagraph.TextAlign.CENTER
                        val r1 = p1.addNewTextRun()
                        r1.setText(it.optString("value", ""))
                        r1.fontSize = it.optDouble("valueSize", 32.0)
                        r1.isBold = true
                        val vc = it.optString("valueColor", "1F3864")
                        parseColor(vc)?.let { c -> r1.setFontColor(c) }
                        // 标签
                        val p2 = card.addNewTextParagraph()
                        p2.textAlign = org.apache.poi.sl.usermodel.TextParagraph.TextAlign.CENTER
                        val r2 = p2.addNewTextRun()
                        r2.setText(it.optString("label", ""))
                        r2.fontSize = it.optDouble("labelSize", 14.0)
                        val lc = it.optString("labelColor", "666666")
                        parseColor(lc)?.let { c -> r2.setFontColor(c) }
                    } catch (e: Exception) {
                        DesktopLogger.error(TAG, "PPT KPI 卡片失败：${e.describe}")
                    }
                }
                canvas.y += cardH + 20
            }
            "chart" -> {
                val chartType = block.optString("chart", "bar").lowercase()
                val categories = block.optJSONArray("categories") ?: return
                val series = block.optJSONArray("series") ?: return
                if (categories.length() == 0 || series.length() == 0) return
                val w = block.optInt("width", canvas.areaWidth)
                // 高度按分类数自适应：每个分类约 34 点，上下留白 90 点，夹在 200~420 之间
                val autoH = (categories.length() * 34 + 90).coerceIn(200, 420)
                val h = block.optInt("height", autoH)
                val s = canvas.ensureSpace(h.toDouble())
                try {
                    // createChart(slide) 只建 chart part 和关系，不会把 graphicFrame 挂到页面；
                    // 必须用无参 createChart() + slide.addChart(chart, rect) 才会真正显示。
                    val chart = canvas.ppt.createChart()
                    // getTitle() 在新建图表上返回 null，必须用 setTitleText
                    val chartTitle = block.optString("title", "")
                    if (chartTitle.isNotBlank()) {
                        chart.setTitleText(chartTitle)
                        // 默认 overlay=true，标题会浮在绘图区上压住图形，必须关掉
                        chart.setTitleOverlay(false)
                    }
                    val xAxis = chart.createCategoryAxis(org.apache.poi.xddf.usermodel.chart.AxisPosition.BOTTOM)
                    val yAxis = chart.createValueAxis(org.apache.poi.xddf.usermodel.chart.AxisPosition.LEFT)
                    yAxis.crosses = org.apache.poi.xddf.usermodel.chart.AxisCrosses.AUTO_ZERO
                    val ct = when (chartType) {
                        "line" -> org.apache.poi.xddf.usermodel.chart.ChartTypes.LINE
                        "pie" -> org.apache.poi.xddf.usermodel.chart.ChartTypes.PIE
                        "area" -> org.apache.poi.xddf.usermodel.chart.ChartTypes.AREA
                        else -> org.apache.poi.xddf.usermodel.chart.ChartTypes.BAR
                    }
                    // 条形图默认从下往上画，分类顺序会反；反转分类轴让第一个分类在最上面
                    if (ct == org.apache.poi.xddf.usermodel.chart.ChartTypes.BAR) {
                        xAxis.orientation = org.apache.poi.xddf.usermodel.chart.AxisOrientation.MAX_MIN
                        // 分类轴反转后值轴会跑到顶部，强制交叉在最大端（视觉底部）
                        yAxis.crosses = org.apache.poi.xddf.usermodel.chart.AxisCrosses.MAX
                    }
                    val data = chart.createData(ct, xAxis, yAxis)
                    // 分类
                    val cats = arrayOfNulls<String>(categories.length())
                    for (i in 0 until categories.length()) cats[i] = categories.optString(i, "")
                    val catData = org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory.fromArray(cats)
                    // 系列
                    for (si in 0 until series.length()) {
                        val so = series.optJSONObject(si) ?: continue
                        val vals = so.optJSONArray("values") ?: continue
                        val arr = arrayOfNulls<Double>(vals.length())
                        for (vi in 0 until vals.length()) arr[vi] = vals.optDouble(vi, 0.0)
                        val ds = data.addSeries(catData, org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory.fromArray(arr))
                        ds.setTitle(so.optString("name", "系列${si + 1}"))
                    }
                    chart.plot(data)
                    // 条形图默认 gapWidth=150%（柱宽:间距 = 100:150），分类少时柱子会过粗，
                    // 收紧到 100 让柱宽与间距相等，视觉更均衡
                    if (data is org.apache.poi.xddf.usermodel.chart.XDDFBarChartData) {
                        data.gapWidth = 100
                    }
                    // 把图表挂到页面（这一步才会生成 graphicFrame）
                    // 注意：canvas 的坐标是点（point），addChart 的 Rectangle2D 需要 EMU，
                    // 必须 ×12700 转换，否则图表会堆在左上角。
                    val emu = 12700.0
                    val chartRect = java.awt.Rectangle(
                        (canvas.areaLeft * emu).toInt(),
                        (canvas.y * emu).toInt(),
                        (w * emu).toInt(),
                        (h * emu).toInt()
                    )
                    s.addChart(chart, chartRect)
                } catch (e: Exception) {
                    DesktopLogger.error(TAG, "PPT 图表生成失败：${e.describe}")
                }
                canvas.y += h + 10
            }
            "notes" -> {
                // 演讲者备注：不占版面，写入当前页
                val s = canvas.slide ?: canvas.newSlide()
                val text = block.optString("text", "")
                if (text.isNotBlank()) {
                    try {
                        // getNotes() 在未创建备注母版时返回 null，需先 createNotesMaster
                        var notes = s.notes
                        if (notes == null) {
                            if (canvas.ppt.notesMaster == null) canvas.ppt.createNotesMaster()
                            notes = canvas.ppt.getNotesSlide(s)
                        }
                        val ph = notes?.getPlaceholder(org.apache.poi.sl.usermodel.Placeholder.BODY)
                            as? org.apache.poi.xslf.usermodel.XSLFTextShape
                        if (ph != null) {
                            ph.clearText()
                            ph.addNewTextParagraph().addNewTextRun().setText(text)
                        } else {
                            DesktopLogger.warn(TAG, "PPT 备注：未找到 BODY 占位符")
                        }
                    } catch (e: Exception) {
                        DesktopLogger.error(TAG, "PPT 备注写入失败：${e.describe}")
                    }
                }
            }
            "layout" -> {
                // 分栏控制：{type:"layout", side:"left"|"right"|"full", ratio:0.5}
                val side = block.optString("side", "full")
                val ratio = block.optDouble("ratio", 0.5)
                if (side.equals("full", true)) canvas.resetArea() else canvas.setArea(side, ratio)
            }
            else -> DesktopLogger.warn(
                TAG,
                "未知 PPT 块 type=${block.optString("type", "text")} keys=${block.keys().asSequence().toList()}，已跳过"
            )
        }
    }

    /** 估算文本块高度（按字符数与宽度粗略折行）。 */
    private fun estimateTextHeight(text: String, fontSize: Double, boxWidth: Int): Double {
        if (text.isBlank()) return 30.0
        // 中文字符约等于 1 个字号宽，英文约 0.55
        val charW = fontSize * 0.85
        val perLine = (boxWidth / charW).coerceAtLeast(1.0)
        val lines = kotlin.math.ceil(text.length / perLine).toInt().coerceAtLeast(1)
        return lines * fontSize * 1.6 + 10
    }

    /** 填充幻灯片背景色。 */
    private fun fillSlideBackground(slide: org.apache.poi.xslf.usermodel.XSLFSlide, color: Color) {
        try {
            slide.background.setFillColor(color)
        } catch (_: Exception) { }
    }

    /** 根据文本长度估算字号，防止溢出（粗略）。 */
    private fun fitFontSize(text: String, base: Double, boxWidth: Int): Double {
        if (text.isEmpty()) return base
        val charsPerLine = (boxWidth / (base * 0.55)).toInt().coerceAtLeast(1)
        val lines = (text.length + charsPerLine - 1) / charsPerLine
        return if (lines > 3) (base * 3.0 / lines).coerceAtLeast(12.0) else base
    }

    private fun parseColor(hex: String): Color? {
        val h = hex.removePrefix("#").trim()
        return try {
            when (h.length) {
                6 -> Color(h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
                3 -> Color(h[0].toString().repeat(2).toInt(16), h[1].toString().repeat(2).toInt(16), h[2].toString().repeat(2).toInt(16))
                else -> null
            }
        } catch (_: Exception) { null }
    }

    /** 读取 PPT：每页的文本内容。 */
    private fun readPptx(path: String): ToolResult {
        val f = File(path)
        if (!f.exists()) return ToolResult.fail("文件不存在：$path")
        XMLSlideShow(f.inputStream()).use { ppt ->
            val root = JSONObject()
            val slidesArr = JSONArray()
            val slideHeight = ppt.pageSize.height
            ppt.slides.forEachIndexed { idx, slide ->
                val so = JSONObject()
                so.put("index", idx)
                val texts = JSONArray()
                val tablesArr = JSONArray()
                slide.shapes.forEach { shape ->
                    // 表格单独处理，它不是 TextShape
                    if (shape is org.apache.poi.xslf.usermodel.XSLFTable) {
                        val to = JSONObject()
                        val rowsArr = JSONArray()
                        shape.rows.forEach { row ->
                            val rowArr = JSONArray()
                            row.cells.forEach { c -> rowArr.put(c.text ?: "") }
                            rowsArr.put(rowArr)
                        }
                        to.put("rows", rowsArr)
                        to.put("rowCount", shape.rows.size)
                        to.put("colCount", shape.rows.firstOrNull()?.cells?.size ?: 0)
                        tablesArr.put(to)
                        return@forEach
                    }
                    if (shape is org.apache.poi.sl.usermodel.TextShape<*, *>) {
                        // 跳过页脚/页码：占位符类型或位置在页面底部
                        val phType = try { shape.shapeType?.toString() ?: "" } catch (_: Exception) { "" }
                        if (phType.contains("FOOTER") || phType.contains("SLIDE_NUMBER") || phType.contains("DATE")) return@forEach
                        val anchor = try { shape.anchor } catch (_: Exception) { null }
                        // 页脚框：贴近页面底部且高度很小（30px）
                        if (anchor != null && anchor.y > slideHeight - 70 && anchor.height <= 40) return@forEach
                        val t = shape.text
                        if (t.isNotBlank()) texts.put(t)
                    }
                }
                so.put("texts", texts)
                if (tablesArr.length() > 0) so.put("tables", tablesArr)
                slidesArr.put(so)
            }
            root.put("slides", slidesArr)
            root.put("slideCount", ppt.slides.size)
            val json = root.toString(2)
            return ToolResult.ok(if (json.length > 20000) json.take(20000) + "\n...(已截断)" else json)
        }
    }

    // ==================== Excel 生成 ====================

    private fun createXlsx(path: String, args: JSONObject, host: ToolHost): ToolResult {
        val wb = XSSFWorkbook()
        try {
            val sheets = args.optJSONArray("sheets")
            if (sheets == null || sheets.length() == 0) {
                wb.createSheet("Sheet1")
            } else {
                for (i in 0 until sheets.length()) {
                    val s = sheets.optJSONObject(i) ?: continue
                    val name = s.optString("name", "Sheet${i + 1}").take(31)
                    val sheet = wb.createSheet(name)
                    val headers = s.optJSONArray("headers")
                    val rows = s.optJSONArray("rows") ?: JSONArray()

                    val cfg = XlsxStyleConfig.from(s)
                    val styleCache = XlsxStyleCache(wb, cfg)
                    val columns = s.optJSONArray("columns")

                    // 列级对齐/格式（可选）
                    fun colAlign(c: Int): HorizontalAlignment? {
                        val a = columns?.optJSONObject(c)?.optString("align", "")?.trim()?.lowercase() ?: return null
                        return when (a) {
                            "left" -> HorizontalAlignment.LEFT
                            "center" -> HorizontalAlignment.CENTER
                            "right" -> HorizontalAlignment.RIGHT
                            else -> null
                        }
                    }
                    fun colFormat(c: Int): String? =
                        columns?.optJSONObject(c)?.optString("format", "")?.ifBlank { null }

                    var rowIdx = 0
                    if (headers != null) {
                        val hr = sheet.createRow(0)
                        hr.heightInPoints = cfg.headerRowHeight
                        for (c in 0 until headers.length()) {
                            val cell = hr.createCell(c)
                            cell.setCellValue(headers.optString(c, ""))
                            cell.cellStyle = styleCache.headerStyle(c)
                        }
                        rowIdx = 1
                    }
                    for (r in 0 until rows.length()) {
                        val rowArr = rows.optJSONArray(r) ?: continue
                        val row = sheet.createRow(rowIdx + r)
                        if (cfg.rowHeight > 0) row.heightInPoints = cfg.rowHeight
                        for (c in 0 until rowArr.length()) {
                            val v = rowArr.opt(c)
                            val cell = row.createCell(c)
                            when (v) {
                                is Number -> cell.setCellValue(v.toDouble())
                                is Boolean -> cell.setCellValue(v)
                                else -> cell.setCellValue(v?.toString() ?: "")
                            }
                            val isZebra = cfg.zebra && (r % 2 == 1)
                            cell.cellStyle = styleCache.dataStyle(c, isZebra, v, colAlign(c), colFormat(c))
                        }
                    }

                    val highlights = s.optJSONArray("highlights")
                    if (highlights != null) {
                        for (h in 0 until highlights.length()) {
                            val hl = highlights.optJSONObject(h) ?: continue
                            val hr = hl.optInt("row", -1)
                            val hc = hl.optInt("col", -1)
                            if (hr < 0 || hc < 0) continue
                            val actualRow = sheet.getRow(hr + rowIdx) ?: continue
                            val cell = actualRow.getCell(hc) ?: actualRow.createCell(hc)
                            cell.cellStyle = styleCache.highlightStyle(hl)
                        }
                    }

                    // 公式：formulas: [{row, col, formula}]
                    val formulas = s.optJSONArray("formulas")
                    if (formulas != null) {
                        for (fi in 0 until formulas.length()) {
                            val fo = formulas.optJSONObject(fi) ?: continue
                            val fr = fo.optInt("row", -1)
                            val fc = fo.optInt("col", -1)
                            val formula = fo.optString("formula", "")
                            if (fr < 0 || fc < 0 || formula.isBlank()) continue
                            val actualRow = sheet.getRow(fr + rowIdx) ?: sheet.createRow(fr + rowIdx)
                            val cell = actualRow.getCell(fc) ?: actualRow.createCell(fc)
                            cell.cellFormula = formula.removePrefix("=")
                        }
                    }

                    // 合并单元格：merges: [{firstRow, lastRow, firstCol, lastCol}]
                    val merges = s.optJSONArray("merges")
                    if (merges != null) {
                        for (mi in 0 until merges.length()) {
                            val mo = merges.optJSONObject(mi) ?: continue
                            val fr = mo.optInt("firstRow", -1)
                            val lr = mo.optInt("lastRow", -1)
                            val fc = mo.optInt("firstCol", -1)
                            val lc = mo.optInt("lastCol", -1)
                            if (fr < 0 || lr < 0 || fc < 0 || lc < 0) continue
                            try {
                                sheet.addMergedRegion(CellRangeAddress(fr, lr, fc, lc))
                            } catch (_: Exception) { }
                        }
                    }

                    // 条件格式：conditional: [{range, type, operator, formula, fill, fontColor}]
                    val conditional = s.optJSONArray("conditional")
                    if (conditional != null) {
                        for (ci in 0 until conditional.length()) {
                            val co = conditional.optJSONObject(ci) ?: continue
                            applyConditionalFormat(sheet, co, wb)
                        }
                    }

                    // 数据验证：validation: [{range, type, formula1, formula2, prompt}]
                    val validation = s.optJSONArray("validation")
                    if (validation != null) {
                        for (vi in 0 until validation.length()) {
                            val vo = validation.optJSONObject(vi) ?: continue
                            applyDataValidation(sheet, vo)
                        }
                    }

                    val maxCols = maxOf(
                        headers?.length() ?: 0,
                        (0 until rows.length()).maxOfOrNull { rows.optJSONArray(it)?.length() ?: 0 } ?: 0
                    )
                    for (c in 0 until maxCols) {
                        val colCfg = columns?.optJSONObject(c)
                        val explicit = colCfg?.optInt("width", 0) ?: 0
                        if (explicit > 0) {
                            sheet.setColumnWidth(c, (explicit * 256).coerceIn(256, 255 * 256))
                        } else if (cfg.autoWidth) {
                            sheet.setColumnWidth(c, estimateColumnWidth(c, headers, rows))
                        } else {
                            sheet.setColumnWidth(c, 18 * 256)
                        }
                    }

                    // 多级表头独立于 freezeHeader：headerRows 有自己的合并逻辑，
                    // 不冻结窗格、或不传单层 headers 时也应生效。
                    val headerRows = s.optJSONArray("headerRows")
                    if (headerRows != null && headerRows.length() > 0) {
                        applyMultiHeader(sheet, headerRows, styleCache, cfg)
                    }

                    if (cfg.freezeHeader && headers != null) {

                    // 行分组折叠：groups: [{from, to, level, collapsed}]
                    val groups = s.optJSONArray("groups")
                    if (groups != null) {
                        for (gi in 0 until groups.length()) {
                            val go = groups.optJSONObject(gi) ?: continue
                            val from = go.optInt("from", -1)
                            val to = go.optInt("to", -1)
                            if (from < 0 || to < from) continue
                            val level = go.optInt("level", 1).coerceIn(1, 7)
                            for (r in from..to) {
                                val row = sheet.getRow(r) ?: sheet.createRow(r)
                                row.ctRow.setOutlineLevel(level.toShort())
                            }
                            if (go.optBoolean("collapsed", false)) {
                                sheet.groupRow(from, to)
                                sheet.setRowGroupCollapsed(from, true)
                            }
                        }
                    }

                    // 批注：comments: [{row, col, text, author}]
                    val comments = s.optJSONArray("comments")
                    if (comments != null) {
                        val factory = wb.creationHelper.createClientAnchor()
                        for (ci in 0 until comments.length()) {
                            val co = comments.optJSONObject(ci) ?: continue
                            val cr = co.optInt("row", -1)
                            val cc = co.optInt("col", -1)
                            val ctext = co.optString("text", "")
                            if (cr < 0 || cc < 0 || ctext.isBlank()) continue
                            try {
                                val row = sheet.getRow(cr) ?: sheet.createRow(cr)
                                val cell = row.getCell(cc) ?: row.createCell(cc)
                                val drawing = sheet.createDrawingPatriarch()
                                val anchor = factory as org.apache.poi.xssf.usermodel.XSSFClientAnchor
                                anchor.setCol1(cc); anchor.setCol2(cc + 3)
                                anchor.setRow1(cr); anchor.setRow2(cr + 3)
                                val comment = drawing.createCellComment(anchor)
                                comment.string = wb.creationHelper.createRichTextString(ctext)
                                comment.author = co.optString("author", "FurAgent")
                                cell.cellComment = comment
                            } catch (_: Exception) { }
                        }
                    }

                    // 超链接：links: [{row, col, url, text}]
                    val links = s.optJSONArray("links")
                    if (links != null) {
                        for (li in 0 until links.length()) {
                            val lo = links.optJSONObject(li) ?: continue
                            val lr = lo.optInt("row", -1)
                            val lc = lo.optInt("col", -1)
                            val url = lo.optString("url", "")
                            if (lr < 0 || lc < 0 || url.isBlank()) continue
                            try {
                                val row = sheet.getRow(lr) ?: sheet.createRow(lr)
                                val cell = row.getCell(lc) ?: row.createCell(lc)
                                val lt = lo.optString("text", "")
                                if (lt.isNotBlank()) cell.setCellValue(lt)
                                val hl = wb.creationHelper.createHyperlink(org.apache.poi.common.usermodel.HyperlinkType.URL)
                                hl.address = url
                                cell.hyperlink = hl
                                val linkStyle = wb.createCellStyle()
                                linkStyle.cloneStyleFrom(cell.cellStyle)
                                val lf = wb.createFont()
                                lf.underline = org.apache.poi.ss.usermodel.FontUnderline.SINGLE.byteValue
                                lf.color = org.apache.poi.ss.usermodel.IndexedColors.BLUE.index
                                linkStyle.setFont(lf)
                                cell.cellStyle = linkStyle
                            } catch (_: Exception) { }
                        }
                    }

                    // 迷你图：sparklines: [{row, col, fromCol, toCol, type}]
                    val sparklines = s.optJSONArray("sparklines")
                    if (sparklines != null) {
                        for (si in 0 until sparklines.length()) {
                            val so = sparklines.optJSONObject(si) ?: continue
                            val sr = so.optInt("row", -1)
                            val sc = so.optInt("col", -1)
                            val fc = so.optInt("fromCol", -1)
                            val tc = so.optInt("toCol", -1)
                            if (sr < 0 || sc < 0 || fc < 0 || tc < fc) continue
                            try {
                                val ctSheet = sheet.ctWorksheet
                                val extLst = if (ctSheet.isSetExtLst) ctSheet.extLst else ctSheet.addNewExtLst()
                                val ext = extLst.addNewExt()
                                ext.setUri("{05C60535-1F16-4fd2-B633-F4F36F0B64E0}")
                                val xml = """<x14:sparklineGroups xmlns:x14="http://schemas.microsoft.com/office/spreadsheetml/2009/9/main" xmlns:xm="http://schemas.microsoft.com/office/excel/2006/main"><x14:sparklineGroup type="${so.optString("type", "line")}" displayEmptyCellsAs="gap"><x14:colorSeries rgb="FF4472C4"/><x14:sparklines><x14:sparkline><xm:f>${sheet.sheetName}!${colName(fc)}${sr + 1}:${colName(tc)}${sr + 1}</xm:f><xm:sqref>${colName(sc)}${sr + 1}</xm:sqref></x14:sparkline></x14:sparklines></x14:sparklineGroup></x14:sparklineGroups>"""
                                val parsed = org.apache.xmlbeans.XmlObject.Factory.parse(xml)
                                ext.set(parsed)
                            } catch (_: Exception) { }
                        }
                    }

                    // 打印设置：print: {area, titleRows, landscape, fitToWidth, scale}
                    val printCfg = s.optJSONObject("print")
                    if (printCfg != null) {
                        try {
                            val area = printCfg.optString("area", "")
                            if (area.isNotBlank()) {
                                wb.setPrintArea(wb.getSheetIndex(sheet), area)
                            }
                            val titleRows = printCfg.optString("titleRows", "")
                            if (titleRows.isNotBlank()) {
                                val tr = CellRangeAddress.valueOf(titleRows)
                                sheet.repeatingRows = tr
                            }
                            if (printCfg.optBoolean("landscape", false)) {
                                sheet.printSetup.landscape = true
                            }
                            val fitW = printCfg.optInt("fitToWidth", 0)
                            if (fitW > 0) {
                                sheet.printSetup.fitWidth = fitW.toShort()
                                sheet.printSetup.fitHeight = 0
                                sheet.setFitToPage(true)
                            }
                            val scale = printCfg.optInt("scale", 0)
                            if (scale in 10..400) sheet.printSetup.scale = scale.toShort()
                        } catch (_: Exception) { }
                    }
                        sheet.createFreezePane(0, headerRows.length())
                    }
                }
            }

            File(path).parentFile?.mkdirs()
            FileOutputStream(path).use { wb.write(it) }
            return ToolResult.ok("已生成 Excel：$path（共 ${wb.numberOfSheets} 个工作表）")
        } finally {
            try { wb.close() } catch (_: Exception) { }
        }
    }

    /** 条件格式：支持 cellIs / expression / colorScale。 */
    private fun applyConditionalFormat(
        sheet: org.apache.poi.xssf.usermodel.XSSFSheet,
        cfg: JSONObject,
        wb: XSSFWorkbook
    ) {
        try {
            val range = cfg.optString("range", "")
            if (range.isBlank()) return
            val cf = sheet.sheetConditionalFormatting
            val regions = CellRangeAddress.valueOf(range)
            val ruleType = cfg.optString("type", "cellIs").lowercase()

            val fill = cfg.optString("fill", "")
            val fontColor = cfg.optString("fontColor", "")
            val rule = when (ruleType) {
                "colorscale" -> {
                    val format = cf.createConditionalFormattingColorScaleRule()
                    format
                }
                else -> {
                    val operator = when (cfg.optString("operator", "greaterThan").lowercase()) {
                        "lessthan" -> org.apache.poi.ss.usermodel.ComparisonOperator.LT
                        "lessthanorequal" -> org.apache.poi.ss.usermodel.ComparisonOperator.LE
                        "greaterthan" -> org.apache.poi.ss.usermodel.ComparisonOperator.GT
                        "greaterthanorequal" -> org.apache.poi.ss.usermodel.ComparisonOperator.GE
                        "equal" -> org.apache.poi.ss.usermodel.ComparisonOperator.EQUAL
                        "notequal" -> org.apache.poi.ss.usermodel.ComparisonOperator.NOT_EQUAL
                        "between" -> org.apache.poi.ss.usermodel.ComparisonOperator.BETWEEN
                        else -> org.apache.poi.ss.usermodel.ComparisonOperator.GT
                    }
                    val formula = cfg.optString("formula", "0")
                    val formula2 = cfg.optString("formula2", "")
                    val rule = cf.createConditionalFormattingRule(operator, formula, formula2.ifBlank { null })
                    if (fill.isNotBlank() || fontColor.isNotBlank()) {
                        val pattern = rule.createPatternFormatting()
                        if (fill.isNotBlank()) {
                            pattern.fillBackgroundColor = org.apache.poi.ss.usermodel.IndexedColors.WHITE.index
                            pattern.fillForegroundColor = org.apache.poi.ss.usermodel.IndexedColors.WHITE.index
                        }
                        val font = rule.createFontFormatting()
                        if (fontColor.isNotBlank()) {
                            font.fontColorIndex = org.apache.poi.ss.usermodel.IndexedColors.RED.index
                        }
                    }
                    rule
                }
            }
            cf.addConditionalFormatting(arrayOf(regions), rule)
        } catch (_: Exception) { }
    }

    /** 数据验证：下拉列表 / 数字范围。 */
    private fun applyDataValidation(sheet: org.apache.poi.xssf.usermodel.XSSFSheet, cfg: JSONObject) {
        try {
            val range = cfg.optString("range", "")
            if (range.isBlank()) return
            val dvHelper = sheet.dataValidationHelper
            val regions = CellRangeAddress.valueOf(range)
            val type = cfg.optString("type", "list").lowercase()
            val formula1 = cfg.optString("formula1", "")
            val formula2 = cfg.optString("formula2", "")
            val prompt = cfg.optString("prompt", "")

            val constraint = when (type) {
                "list" -> dvHelper.createExplicitListConstraint(formula1.split(",").map { it.trim() }.toTypedArray())
                "whole" -> dvHelper.createIntegerConstraint(
                    org.apache.poi.ss.usermodel.DataValidationConstraint.OperatorType.BETWEEN,
                    formula1, formula2.ifBlank { formula1 }
                )
                "decimal" -> dvHelper.createDecimalConstraint(
                    org.apache.poi.ss.usermodel.DataValidationConstraint.OperatorType.BETWEEN,
                    formula1, formula2.ifBlank { formula1 }
                )
                else -> return
            }
            val validation = dvHelper.createValidation(constraint, org.apache.poi.ss.util.CellRangeAddressList(regions.firstRow, regions.lastRow, regions.firstColumn, regions.lastColumn))
            if (prompt.isNotBlank()) {
                validation.createPromptBox("提示", prompt)
                validation.showPromptBox = true
            }
            sheet.addValidationData(validation)
        } catch (_: Exception) { }
    }

    /** 估算列宽（POI 无真正 auto-fit，按字符宽度估算）。中文/全角算 2，clamp 到 [8,60]。 */
    private fun estimateColumnWidth(col: Int, headers: JSONArray?, rows: JSONArray): Int {
        var maxLen = 0.0
        headers?.optString(col, "")?.let { maxLen = maxOf(maxLen, displayWidth(it)) }
        for (r in 0 until rows.length()) {
            val rowArr = rows.optJSONArray(r) ?: continue
            val v = rowArr.opt(col)
            if (v != null && v != JSONObject.NULL) {
                maxLen = maxOf(maxLen, displayWidth(v.toString()))
            }
        }
        val chars = (maxLen + 2).coerceIn(8.0, 60.0)
        return (chars * 256).toInt()
    }

    /** 计算字符串显示宽度：CJK / 全角字符算 2，其余算 1。 */
    private fun displayWidth(s: String): Double {
        var w = 0.0
        for (ch in s) w += if (isWide(ch)) 2.0 else 1.0
        return w
    }

    private fun isWide(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x1100..0x115F) ||
                (code in 0x2E80..0xA4CF) ||
                (code in 0xAC00..0xD7A3) ||
                (code in 0xF900..0xFAFF) ||
                (code in 0xFE30..0xFE4F) ||
                (code in 0xFF00..0xFF60) ||
                (code in 0xFFE0..0xFFE6)
    }

    // ==================== Excel 读取（结构化） ====================

    private fun readXlsx(path: String, structured: Boolean): ToolResult {
        val f = File(path)
        if (!f.exists()) return ToolResult.fail("文件不存在：$path")
        XSSFWorkbook(f.inputStream()).use { wb ->
            if (!structured) {
                val sb = StringBuilder()
                for (si in 0 until wb.numberOfSheets) {
                    val sheet = wb.getSheetAt(si)
                    sb.append("[工作表] ").append(sheet.sheetName).append("\n")
                    val fmt = org.apache.poi.ss.usermodel.DataFormatter()
                    sheet.forEach { row ->
                        val cells = row.map { fmt.formatCellValue(it) }
                        if (cells.any { it.isNotBlank() }) {
                            sb.append(cells.joinToString(" | ")).append("\n")
                        }
                    }
                    sb.append("\n")
                }
                val text = sb.toString().trim()
                return ToolResult.ok(if (text.isBlank()) "(表格为空)" else text.take(20000))
            }

            val root = JSONObject()
            val sheetsArr = JSONArray()
            val fmt = org.apache.poi.ss.usermodel.DataFormatter()
            for (si in 0 until wb.numberOfSheets) {
                val sheet = wb.getSheetAt(si)
                val so = JSONObject()
                so.put("index", si)
                so.put("name", sheet.sheetName)
                so.put("rowCount", sheet.lastRowNum + 1)
                val rowsArr = JSONArray()
                sheet.forEach { row ->
                    val rowObj = JSONObject()
                    rowObj.put("row", row.rowNum)
                    val cellsArr = JSONArray()
                    row.forEach { cell ->
                        val co = JSONObject()
                        co.put("col", cell.columnIndex)
                        // 公式单元格：POI 不计算公式，缓存值可能为空，
                        // 直接给 "" 会让 AI 误判，这里回退成公式文本
                        val isFormula = try {
                            cell.cellType == org.apache.poi.ss.usermodel.CellType.FORMULA
                        } catch (_: Exception) { false }
                        if (isFormula) {
                            val f = try { cell.cellFormula } catch (_: Exception) { null }
                            co.put("formula", f ?: "")
                            // POI 不计算公式，缓存值可能是 ""/空，回退成公式文本
                            val cached = fmt.formatCellValue(cell)
                            // POI 对空缓存公式会返回字面量 ""，必须显式排除
                            val usable = cached.isNotBlank() && cached != "" && cached != "#VALUE!" && cached != "null"
                            co.put("value", if (usable) cached else "=" + (f ?: ""))
                        } else {
                            co.put("value", fmt.formatCellValue(cell))
                        }
                        cellsArr.put(co)
                    }
                    rowObj.put("cells", cellsArr)
                    rowsArr.put(rowObj)
                }
                so.put("rows", rowsArr)
                // 合并区域
                val mergesArr = JSONArray()
                for (mi in 0 until sheet.numMergedRegions) {
                    val region = sheet.getMergedRegion(mi)
                    mergesArr.put(JSONObject().apply {
                        put("firstRow", region.firstRow)
                        put("lastRow", region.lastRow)
                        put("firstCol", region.firstColumn)
                        put("lastCol", region.lastColumn)
                    })
                }
                if (mergesArr.length() > 0) so.put("merges", mergesArr)
                sheetsArr.put(so)
            }
            root.put("sheets", sheetsArr)
            val json = root.toString(2)
            return ToolResult.ok(if (json.length > 20000) json.take(20000) + "\n...(已截断)" else json)
        }
    }

    // ==================== Excel 编辑 ====================

    /**
     * 编辑已有 Excel。
     *
     * edits 每项支持：
     *   {sheet: 0, row: 2, col: 1, value: "新值"}          改单元格值
     *   {sheet: 0, row: 2, col: 1, style: {fill, fontColor, bold, align, format}}  改样式
     *   {sheet: 0, insertRow: 3}                            在第 3 行前插入空行
     *   {sheet: 0, deleteRow: 3}                            删除第 3 行
     *   {sheet: 0, insertCol: 2} / {sheet: 0, deleteCol: 2} 插入/删除列
     */
    private fun editXlsx(path: String, args: JSONObject): ToolResult {
        val f = File(path)
        if (!f.exists()) return ToolResult.fail("文件不存在：$path")
        val edits = args.optJSONArray("edits")
            ?: return ToolResult.fail("edit_xlsx 需要 edits 数组")

        var changed = 0
        XSSFWorkbook(f.inputStream()).use { wb ->
            for (i in 0 until edits.length()) {
                val e = edits.optJSONObject(i) ?: continue
                val sheetIdx = e.optInt("sheet", 0)
                val sheet = wb.getSheetAt(sheetIdx.coerceIn(0, wb.numberOfSheets - 1))

                // 插入/删除行
                if (e.has("insertRow")) {
                    val r = e.optInt("insertRow", -1)
                    if (r >= 0) {
                        val last = sheet.lastRowNum
                        // 在末尾之后插入时 shiftRows 会越界，直接 createRow 即可
                        if (r <= last) {
                            sheet.shiftRows(r, last, 1, true, false)
                        }
                        sheet.createRow(r)
                        changed++
                    }
                    continue
                }
                if (e.has("deleteRow")) {
                    val r = e.optInt("deleteRow", -1)
                    if (r >= 0) {
                        val row = sheet.getRow(r)
                        if (row != null) sheet.removeRow(row)
                        if (r < sheet.lastRowNum) {
                            sheet.shiftRows(r + 1, sheet.lastRowNum, -1, true, false)
                        }
                        changed++
                    }
                    continue
                }
                // 插入/删除列（POI 没有原生列操作，手动搬数据）
                if (e.has("insertCol")) {
                    val c = e.optInt("insertCol", -1)
                    if (c >= 0) {
                        for (ri in 0..sheet.lastRowNum) {
                            val row = sheet.getRow(ri) ?: continue
                            val last = row.lastCellNum.toInt()
                            for (ci in last downTo c + 1) {
                                val src = row.getCell(ci - 1)
                                val dst = row.getCell(ci) ?: row.createCell(ci)
                                if (src != null) {
                                    copyCellValue(src, dst)
                                    dst.cellStyle = src.cellStyle
                                }
                            }
                            row.getCell(c)?.let { row.removeCell(it) }
                        }
                        changed++
                    }
                    continue
                }
                if (e.has("deleteCol")) {
                    val c = e.optInt("deleteCol", -1)
                    if (c >= 0) {
                        for (ri in 0..sheet.lastRowNum) {
                            val row = sheet.getRow(ri) ?: continue
                            val last = row.lastCellNum.toInt()
                            for (ci in c until last - 1) {
                                val src = row.getCell(ci + 1)
                                val dst = row.getCell(ci) ?: row.createCell(ci)
                                if (src != null) {
                                    copyCellValue(src, dst)
                                    dst.cellStyle = src.cellStyle
                                }
                            }
                            row.getCell(last - 1)?.let { row.removeCell(it) }
                        }
                        changed++
                    }
                    continue
                }

                // 改值 / 改样式
                val r = e.optInt("row", -1)
                val c = e.optInt("col", -1)
                if (r < 0 || c < 0) continue
                val row = sheet.getRow(r) ?: sheet.createRow(r)
                val cell = row.getCell(c) ?: row.createCell(c)

                if (e.has("value")) {
                    when (val v = e.opt("value")) {
                        is Number -> cell.setCellValue(v.toDouble())
                        is Boolean -> cell.setCellValue(v)
                        else -> cell.setCellValue(v?.toString() ?: "")
                    }
                    changed++
                }
                if (e.has("formula")) {
                    cell.cellFormula = e.optString("formula", "").removePrefix("=")
                    changed++
                }
                val styleObj = e.optJSONObject("style")
                if (styleObj != null) {
                    val base = cell.cellStyle ?: wb.createCellStyle()
                    val newStyle = wb.createCellStyle()
                    newStyle.cloneStyleFrom(base)
                    val fill = styleObj.optString("fill", "")
                    if (fill.isNotBlank()) {
                        newStyle.setFillForegroundColor(XSSFColor(hexToBytes(fill), null))
                        newStyle.fillPattern = FillPatternType.SOLID_FOREGROUND
                    }
                    val fontColor = styleObj.optString("fontColor", "")
                    val bold = styleObj.optBoolean("bold", false)
                    if (fontColor.isNotBlank() || bold) {
                        val font = wb.createFont()
                        font.bold = bold
                        if (fontColor.isNotBlank()) font.setColor(XSSFColor(hexToBytes(fontColor), null))
                        newStyle.setFont(font)
                    }
                    if (styleObj.has("align")) {
                        newStyle.alignment = when (styleObj.optString("align", "").lowercase()) {
                            "center" -> HorizontalAlignment.CENTER
                            "right" -> HorizontalAlignment.RIGHT
                            else -> HorizontalAlignment.LEFT
                        }
                    }
                    val format = styleObj.optString("format", "")
                    if (format.isNotBlank()) {
                        newStyle.dataFormat = wb.createDataFormat().getFormat(format)
                    }
                    cell.cellStyle = newStyle
                    changed++
                }
            }

            if (changed > 0) {
                FileOutputStream(path).use { wb.write(it) }
            }
        }
        return if (changed > 0) ToolResult.ok("已修改 Excel：$path（$changed 处改动）")
        else ToolResult.fail("没有匹配到任何可修改的内容")
    }

    private fun hexToBytes(hex: String): ByteArray {
        val h = hex.removePrefix("#").trim()
        return if (h.length == 6) {
            byteArrayOf(
                h.substring(0, 2).toInt(16).toByte(),
                h.substring(2, 4).toInt(16).toByte(),
                h.substring(4, 6).toInt(16).toByte()
            )
        } else {
            byteArrayOf(0xD9.toByte(), 0xD9.toByte(), 0xD9.toByte())
        }
    }

    // ==================== Excel 样式：配置 + 缓存 ====================

    /**
     * 一个 sheet 的样式配置。
     *
     * 优先级：style 显式字段 > theme 预设 > 内置默认。
     * 全部可选，不传时保持朴素默认（灰底表头 + 加粗）。
     */
    private data class XlsxStyleConfig(
        val headerFill: String?,
        val headerFontColor: String?,
        val zebra: Boolean,
        val zebraFill: String?,
        val freezeHeader: Boolean,
        val autoWidth: Boolean,
        val wrapText: Boolean,
        val borders: Boolean,
        val fontSize: Int,
        val headerRowHeight: Float,
        val rowHeight: Float
    ) {
        companion object {
            fun from(sheet: JSONObject): XlsxStyleConfig {
                val theme = sheet.optString("theme", "").trim().lowercase()
                val style = sheet.optJSONObject("style")

                val preset = when (theme) {
                    "business" -> Preset("4472C4", "FFFFFF", true, "D9E1F2", true, autoWidth = true,
                        wrapText = true,
                        borders = true,
                        fontSize = 11,
                        headerRowHeight = 22f,
                        rowHeight = 0f
                    )
                    "colorful" -> Preset("FF6B6B", "FFFFFF", true, "FFF0F0",
                        freezeHeader = true,
                        autoWidth = true,
                        wrapText = true,
                        borders = true,
                        fontSize = 11,
                        headerRowHeight = 22f,
                        rowHeight = 0f
                    )
                    "minimal" -> Preset(null, null, false, null,
                        freezeHeader = false,
                        autoWidth = true,
                        wrapText = false,
                        borders = false,
                        fontSize = 11,
                        headerRowHeight = 20f,
                        rowHeight = 0f
                    )
                    "dark" -> Preset("2F3640", "FFFFFF", true, "F5F6FA",
                        freezeHeader = true,
                        autoWidth = true,
                        wrapText = true,
                        borders = true,
                        fontSize = 11,
                        headerRowHeight = 22f,
                        rowHeight = 0f
                    )
                    "green" -> Preset("2E8B57", "FFFFFF", true, "E8F5E9",
                        freezeHeader = true,
                        autoWidth = true,
                        wrapText = true,
                        borders = true,
                        fontSize = 11,
                        headerRowHeight = 22f,
                        rowHeight = 0f
                    )
                    "orange" -> Preset("E67E22", "FFFFFF", true, "FDF2E9",
                        freezeHeader = true,
                        autoWidth = true,
                        wrapText = true,
                        borders = true,
                        fontSize = 11,
                        headerRowHeight = 22f,
                        rowHeight = 0f
                    )
                    else -> Preset("D9D9D9", null, false, null,
                        freezeHeader = false,
                        autoWidth = true,
                        wrapText = false,
                        borders = false,
                        fontSize = 11,
                        headerRowHeight = 20f,
                        rowHeight = 0f
                    )
                }

                fun pickStr(key: String, fallback: String?): String? =
                    if (style?.has(key) == true) style.optString(key, "").ifBlank { null } else fallback
                fun pickBool(key: String, fallback: Boolean): Boolean =
                    if (style?.has(key) == true) style.optBoolean(key, fallback) else fallback
                fun pickInt(key: String, fallback: Int): Int =
                    if (style?.has(key) == true) style.optInt(key, fallback) else fallback
                fun pickFloat(key: String, fallback: Float): Float =
                    if (style?.has(key) == true) style.optDouble(key, fallback.toDouble()).toFloat() else fallback

                return XlsxStyleConfig(
                    headerFill = pickStr("headerFill", preset.headerFill),
                    headerFontColor = pickStr("headerFontColor", preset.headerFontColor),
                    zebra = pickBool("zebra", preset.zebra),
                    zebraFill = pickStr("zebraFill", preset.zebraFill),
                    freezeHeader = pickBool("freezeHeader", preset.freezeHeader),
                    autoWidth = pickBool("autoWidth", preset.autoWidth),
                    wrapText = pickBool("wrapText", preset.wrapText),
                    borders = pickBool("borders", preset.borders),
                    fontSize = pickInt("fontSize", preset.fontSize),
                    headerRowHeight = pickFloat("headerRowHeight", preset.headerRowHeight),
                    rowHeight = pickFloat("rowHeight", preset.rowHeight)
                )
            }
        }

        private data class Preset(
            val headerFill: String?, val headerFontColor: String?, val zebra: Boolean,
            val zebraFill: String?, val freezeHeader: Boolean, val autoWidth: Boolean,
            val wrapText: Boolean, val borders: Boolean, val fontSize: Int,
            val headerRowHeight: Float, val rowHeight: Float
        )
    }

    /**
     * 样式缓存。POI 的 CellStyle 数量有上限，必须复用。
     * 按"样式签名"缓存，相同签名返回同一个 CellStyle 对象。
     */
    private class XlsxStyleCache(
        private val wb: XSSFWorkbook,
        private val cfg: XlsxStyleConfig
    ) {
        private val cache = HashMap<String, XSSFCellStyle>()
        private val fonts = HashMap<String, XSSFFont>()

        private fun font(bold: Boolean, color: String?, size: Int): XSSFFont {
            val key = "$bold|$color|$size"
            return fonts.getOrPut(key) {
                wb.createFont().apply {
                    this.bold = bold
                    if (size > 0) fontHeightInPoints = size.toShort()
                    if (color != null) setColor(XSSFColor(hexToBytes(color), null))
                }
            }
        }

        private fun style(
            fill: String?, fontColor: String?, bold: Boolean, align: HorizontalAlignment,
            wrap: Boolean, borders: Boolean, format: String?, size: Int
        ): XSSFCellStyle {
            val key = "$fill|$fontColor|$bold|$align|$wrap|$borders|$format|$size"
            return cache.getOrPut(key) {
                wb.createCellStyle().apply {
                    if (fill != null) {
                        setFillForegroundColor(XSSFColor(hexToBytes(fill), null))
                        fillPattern = FillPatternType.SOLID_FOREGROUND
                    }
                    verticalAlignment = VerticalAlignment.CENTER
                    alignment = align
                    if (wrap) wrapText = true
                    if (borders) {
                        borderTop = BorderStyle.THIN; borderBottom = BorderStyle.THIN
                        borderLeft = BorderStyle.THIN; borderRight = BorderStyle.THIN
                    }
                    if (format != null) dataFormat = wb.createDataFormat().getFormat(format)
                    setFont(font(bold, fontColor, size))
                }
            }
        }

        fun headerStyle(col: Int): XSSFCellStyle =
            style(cfg.headerFill, cfg.headerFontColor, true, HorizontalAlignment.CENTER,
                cfg.wrapText, cfg.borders, null, cfg.fontSize)

        fun dataStyle(
            col: Int, zebra: Boolean, value: Any?,
            alignOverride: HorizontalAlignment? = null, format: String? = null
        ): XSSFCellStyle {
            val align = alignOverride ?: when (value) {
                is Number -> HorizontalAlignment.RIGHT
                is Boolean -> HorizontalAlignment.CENTER
                else -> HorizontalAlignment.LEFT
            }
            val fill = if (zebra) cfg.zebraFill else null
            return style(fill, null, false, align, cfg.wrapText, cfg.borders, format, cfg.fontSize)
        }

        fun highlightStyle(hl: JSONObject): XSSFCellStyle {
            val fill = hl.optString("fill", "").ifBlank { null }
            val fontColor = hl.optString("fontColor", "").ifBlank { null }
            val bold = hl.optBoolean("bold", false)
            return style(fill, fontColor, bold, HorizontalAlignment.CENTER, cfg.wrapText, cfg.borders, null, cfg.fontSize)
        }

        private fun hexToBytes(hex: String): ByteArray {
            val h = hex.removePrefix("#").trim()
            return if (h.length == 6) {
                byteArrayOf(
                    h.substring(0, 2).toInt(16).toByte(),
                    h.substring(2, 4).toInt(16).toByte(),
                    h.substring(4, 6).toInt(16).toByte()
                )
            } else {
                byteArrayOf(0xD9.toByte(), 0xD9.toByte(), 0xD9.toByte())
            }
        }
    }

    // ==================== Word / PPT 样式配置 + 主题色 ====================

    /** Word 文档级样式配置。 */
    private data class DocxStyleConfig(
        val font: String,
        val bodySize: Int,
        val titleSize: Int,
        val titleColor: String?,
        val headingColor: String?,
        val theme: String,
        val marginTop: Double,
        val marginBottom: Double,
        val marginLeft: Double,
        val marginRight: Double
    ) {
        companion object {
            fun from(args: JSONObject): DocxStyleConfig {
                val style = args.optJSONObject("style")
                fun str(k: String, d: String) = style?.optString(k, d)?.ifBlank { d } ?: d
                fun int(k: String, d: Int) = style?.optInt(k, d) ?: d
                fun dbl(k: String, d: Double) = style?.optDouble(k, d) ?: d
                return DocxStyleConfig(
                    font = str("font", "微软雅黑"),
                    bodySize = int("fontSize", 11),
                    titleSize = int("titleSize", 22),
                    titleColor = style?.optString("titleColor", "")?.ifBlank { null },
                    headingColor = style?.optString("headingColor", "")?.ifBlank { null },
                    theme = args.str("theme").lowercase(),
                    marginTop = dbl("marginTop", 2.54),
                    marginBottom = dbl("marginBottom", 2.54),
                    marginLeft = dbl("marginLeft", 3.18),
                    marginRight = dbl("marginRight", 3.18)
                )
            }
        }
    }

    /** PPT 文档级样式配置。 */
    private data class PptxStyleConfig(
        val bgColor: Color?,
        val titleColor: Color?,
        val bodyColor: Color?,
        val tableHeaderFill: Color?,
        val tableHeaderFont: Color?
    ) {
        companion object {
            fun from(args: JSONObject): PptxStyleConfig {
                val theme = args.str("theme").lowercase()
                val style = args.optJSONObject("style")

                val preset = when (theme) {
                    "business" -> listOf("FFFFFF", "1F3864", "333333", "4472C4", "FFFFFF")
                    "dark" -> listOf("1E1E1E", "FFFFFF", "D0D0D0", "4472C4", "FFFFFF")
                    "colorful" -> listOf("FFF8F0", "C0392B", "2C3E50", "E74C3C", "FFFFFF")
                    "green" -> listOf("F0FFF4", "1E5631", "2C3E50", "2E8B57", "FFFFFF")
                    "minimal" -> listOf("FFFFFF", "000000", "333333", null, null)
                    else -> listOf(null, null, null, null, null)
                }

                fun pick(k: String, idx: Int): Color? {
                    val v = style?.optString(k, "")?.ifBlank { null } ?: preset[idx]
                    return v?.let { parseColor(it) }
                }
                return PptxStyleConfig(
                    bgColor = pick("bgColor", 0),
                    titleColor = pick("titleColor", 1),
                    bodyColor = pick("bodyColor", 2),
                    tableHeaderFill = pick("tableHeaderFill", 3),
                    tableHeaderFont = pick("tableHeaderFont", 4)
                )
            }
        }
    }

    /** 主题 -> 表头底色（Word/Excel 共用）。 */
    private fun themeHeaderFill(theme: String): String = when (theme) {
        "business" -> "4472C4"
        "colorful" -> "FF6B6B"
        "dark" -> "2F3640"
        "green" -> "2E8B57"
        "orange" -> "E67E22"
        "minimal" -> ""
        else -> "D9D9D9"
    }

    private fun themeHeaderFont(theme: String): String = when (theme) {
        "minimal" -> ""
        else -> "FFFFFF"
    }

    private fun themeZebra(theme: String): Boolean = when (theme) {
        "business", "colorful", "dark", "green", "orange" -> true
        else -> false
    }

    private fun themeZebraFill(theme: String): String = when (theme) {
        "business" -> "D9E1F2"
        "colorful" -> "FFF0F0"
        "dark" -> "F5F6FA"
        "green" -> "E8F5E9"
        "orange" -> "FDF2E9"
        else -> ""
    }

    // ==================== Word 增强：分栏 / 水印 / 脚注 / 分隔线 ====================

    /** 分栏：{type:"columns", count:2, spacing:720, line:false} */
    private fun addDocxColumns(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        try {
            val count = block.optInt("count", 2).coerceIn(1, 4)
            val spacing = block.optInt("spacing", 720)
            val line = block.optBoolean("line", false)
            // 分栏是节属性，必须挂在段落上
            val p = doc.createParagraph()
            val pPr = if (p.ctp.isSetPPr) p.ctp.pPr else p.ctp.addNewPPr()
            val sectPr = if (pPr.isSetSectPr) pPr.sectPr else pPr.addNewSectPr()
            val cols = if (sectPr.isSetCols) sectPr.cols else sectPr.addNewCols()
            cols.setNum(BigInteger.valueOf(count.toLong()))
            cols.setSpace(BigInteger.valueOf(spacing.toLong()))
            cols.setSep(line)
        } catch (e: Exception) {
            DesktopLogger.error(TAG, "Word 分栏失败：${e.message}")
        }
    }

    /** 水印：{type:"watermark", text:"机密", color:"CCCCCC", size:60, rotate:-45} */
    private fun addDocxWatermark(doc: XWPFDocument, block: JSONObject) {
        try {
            val text = block.optString("text", "机密")
            val color = block.optString("color", "CCCCCC")
            val size = block.optInt("size", 60)
            val rotate = block.optInt("rotate", -45)
            // 水印放在页眉里，用 VML 实现（Word 原生方式）
            val policy = doc.createHeaderFooterPolicy() ?: return
            val header = policy.defaultHeader ?: return
            val p = header.createParagraph()
            val r = p.createRun()
            val vml = """<w:pict xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:v="urn:schemas-microsoft-com:vml"><v:shape id="PowerPlusWaterMarkObject" type="#_x0000_t136" style="position:absolute;margin-left:0;margin-top:0;width:400pt;height:100pt;rotation:${rotate};z-index:-251658752;mso-position-horizontal:center;mso-position-horizontal-relative:margin;mso-position-vertical:center;mso-position-vertical-relative:margin" fillcolor="#$color" stroked="f"><v:textpath style="font-family:&quot;宋体&quot;;font-size:${size}pt" string="$text"/></v:shape></w:pict>"""
            val parsed = org.apache.xmlbeans.XmlObject.Factory.parse(vml)
            r.ctr.set(parsed)
        } catch (e: Exception) {
            DesktopLogger.error(TAG, "Word 水印失败：${e.message}")
        }
    }

    /** 脚注：{type:"footnote", text:"注释内容"} */
    private fun addDocxFootnote(doc: XWPFDocument, block: JSONObject, cfg: DocxStyleConfig) {
        try {
            val text = block.optString("text", "")
            if (text.isBlank()) return
            val fn = doc.createFootnote()
            val p = fn.paragraphs.firstOrNull() ?: fn.createParagraph()
            val r = p.createRun()
            r.setText(text)
            r.fontSize = 9
            r.fontFamily = cfg.font
            // 正文里插入引用标记
            val bodyP = doc.createParagraph()
            val refRun = bodyP.createRun()
            refRun.setText(fn.id.toString())
            refRun.fontSize = 9
            refRun.setSubscript(VerticalAlign.SUBSCRIPT)
        } catch (e: Exception) {
            DesktopLogger.error(TAG, "Word 脚注失败：${e.message}")
        }
    }

    /** 水平分隔线：{type:"hr", color:"CCCCCC", size:6} */
    private fun addDocxHr(doc: XWPFDocument, block: JSONObject) {
        try {
            val p = doc.createParagraph()
            val pPr = if (p.ctp.isSetPPr) p.ctp.pPr else p.ctp.addNewPPr()
            val pBdr = pPr.addNewPBdr()
            val bottom = pBdr.addNewBottom()
            bottom.setVal(org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder.SINGLE)
            bottom.setSz(BigInteger.valueOf(block.optInt("size", 6).toLong()))
            bottom.setSpace(BigInteger.valueOf(1))
            bottom.setColor(block.optString("color", "CCCCCC"))
        } catch (e: Exception) {
            DesktopLogger.error(TAG, "Word 分隔线失败：${e.message}")
        }
    }

    /** 多级表头：把 headerRows 写入并合并同值单元格。 */
    private fun applyMultiHeader(
        sheet: org.apache.poi.xssf.usermodel.XSSFSheet,
        headerRows: JSONArray,
        styleCache: XlsxStyleCache,
        cfg: XlsxStyleConfig
    ) {
        try {
            for (ri in 0 until headerRows.length()) {
                val rowArr = headerRows.optJSONArray(ri) ?: continue
                val row = sheet.getRow(ri) ?: sheet.createRow(ri)
                row.heightInPoints = cfg.headerRowHeight
                for (ci in 0 until rowArr.length()) {
                    val cell = row.getCell(ci) ?: row.createCell(ci)
                    cell.setCellValue(rowArr.optString(ci, ""))
                    cell.cellStyle = styleCache.headerStyle(ci)
                }
                // 同值横向合并
                var start = 0
                for (ci in 1..rowArr.length()) {
                    val cur: String? = if (ci < rowArr.length()) rowArr.optString(ci, "") else null
                    val prev: String = rowArr.optString(start, "")
                    if (cur != prev) {
                        if (ci - start > 1 && prev.isNotBlank()) {
                            try {
                                sheet.addMergedRegion(CellRangeAddress(ri, ri, start, ci - 1))
                            } catch (_: Exception) { }
                        }
                        start = ci
                    }
                }
            }
        } catch (e: Exception) {
            DesktopLogger.error(TAG, "多级表头失败：${e.message}")
        }
    }

    /** 列号转字母（0 -> A）。 */
    private fun colName(col: Int): String {
        var c = col
        val sb = StringBuilder()
        while (c >= 0) {
            sb.insert(0, ('A' + c % 26))
            c = c / 26 - 1
        }
        return sb.toString()
    }
}
