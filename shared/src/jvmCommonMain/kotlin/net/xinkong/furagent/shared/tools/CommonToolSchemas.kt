package net.xinkong.furagent.shared.tools

import net.xinkong.furagent.shared.util.WaitSubAgentsContract

object CommonToolSchemas {

    val SPECS: List<ToolSpec> = listOf(

        // 1. 时间日期
        ToolSpec(
            name = "time",
            displayName = "时间日期",
            description = "Time and date tool. op=now gets the current time (date/day of week/timezone/timestamp); op=diff computes the number of days between two dates; op=add adds or subtracts N days from a date; op=info returns the day of week and day of year for a date; op=to_date converts a timestamp to a date string; op=to_timestamp converts a date string to a timestamp.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["now","diff","add","info","to_date","to_timestamp"]},"date1":{"type":"string"},"date2":{"type":"string"},"days":{"type":"integer"},"value":{"type":"string"}},"required":["op"]}"""
        ),

        // 2. 计算 + 随机
        ToolSpec(
            name = "calculate",
            displayName = "计算",
            description = "High-precision mathematical computation and random generation. type=expr (default): evaluates expressions, supporting + - * / % ^ and parentheses, functions sqrt/sin/cos/tan/asin/acos/atan/ln/log/exp/abs/floor/ceil/round, constants pi/e, and the percent sign % (50% means 0.5). sin/cos/tan use degrees. Multiple expressions can be passed at once, separated by semicolons or newlines. With type=random, generates random numbers/strings/UUIDs or selects from options.",
            paramsSchema = """{"type":"object","properties":{"type":{"type":"string","enum":["expr","random"]},"expression":{"type":"string"},"precision":{"type":"integer"},"random_type":{"type":"string","enum":["int","float","string","uuid","choice"]},"min":{"type":"number"},"max":{"type":"number"},"length":{"type":"integer"},"charset":{"type":"string"},"options":{"type":"string"}},"required":["type"]}"""
        ),

        // 3. 转换
        ToolSpec(
            name = "convert",
            displayName = "转换",
            description = "Format conversion. type=unit converts units (length/weight/temperature/storage/time/area, supports Chinese unit names such as meter/jin/Celsius); type=base converts between number bases (base 2~36, with optional 0x/0b/0o prefixes auto-detected); type=color converts color formats (input #RRGGBB or rgb(r,g,b), output HEX / RGB / HSL / Android ARGB).",
            paramsSchema = """{"type":"object","properties":{"type":{"type":"string","enum":["unit","base","color"]},"value":{"type":"string"},"from":{"type":"string"},"to":{"type":"string"},"from_base":{"type":"integer"},"to_base":{"type":"integer"},"input":{"type":"string"}},"required":["type"]}"""
        ),

        // 4. 统计
        ToolSpec(
            name = "statistics",
            displayName = "统计",
            description = "Computes statistical metrics for a set of numbers: count, sum, mean, median, min, max, range, sample variance, sample standard deviation. You can pass json_array (e.g. data exported from CSV) and a field name to directly perform statistical analysis on a numeric field in a complex JSON array.",
            paramsSchema = """{"type":"object","properties":{"numbers":{"type":"string","description":"Comma-separated numbers"},"json_array":{"type":"string","description":"JSON array string"},"field":{"type":"string","description":"Numeric field name to extract from the JSON array"}},"required":[]}"""
        ),

        // 5. 文本处理
        ToolSpec(
            name = "text",
            displayName = "文本处理",
            description = "Text processing. op=regex regular-expression matching (mode=find/match_all/replace/split); op=diff compares differences: pass file1+file2 to compare two files directly (large files automatically use unified diff, recommended), or pass text1+text2 to compare two pieces of text; op=url_encode encodes a URL; op=url_decode decodes a URL. Use op=batch_replace with a dir directory, glob file pattern (e.g. *.kt), pattern regex, and replacement content to batch-modify code or text directly on the filesystem (a confirmation prompt is shown first).",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["regex","diff","url_encode","url_decode","batch_replace"]},"text":{"type":"string"},"pattern":{"type":"string"},"mode":{"type":"string"},"replacement":{"type":"string"},"limit":{"type":"integer"},"text1":{"type":"string"},"text2":{"type":"string"},"file1":{"type":"string","description":"First file path to compare for op=diff"},"file2":{"type":"string","description":"Second file path to compare for op=diff"},"component":{"type":"boolean"},"dir":{"type":"string"},"glob":{"type":"string"}},"required":["op"]}"""
        ),

        // 6. JSON
        ToolSpec(
            name = "json",
            displayName = "JSON 处理",
            description = "JSON and CSV processing. op=format pretty-prints JSON; op=minify minifies it; op=validate validates and returns the type; op=extract extracts a field by path (dot-separated); op=csv_to_json converts CSV text to a JSON array; op=json_to_csv converts an array of JSON objects to CSV.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["format","minify","validate","extract","csv_to_json","json_to_csv"]},"text":{"type":"string"},"path":{"type":"string"}},"required":["op","text"]}"""
        ),

        // 7. 哈希
        ToolSpec(
            name = "hash",
            displayName = "哈希计算",
            description = "Computes hashes. Pass text to hash a string, or path to hash a file. Supports md5 / sha1 / sha256 / sha512.",
            paramsSchema = """{"type":"object","properties":{"text":{"type":"string"},"path":{"type":"string"},"algorithm":{"type":"string","enum":["md5","sha1","sha256","sha512"]}}}"""
        ),

        // 8. 浏览 / 搜索文件
        ToolSpec(
            name = "list_files",
            displayName = "浏览/搜索文件",
            description = "Browse/search files. mode=name (default): given a keyword, searches recursively by filename (supports wildcards * and ?, e.g. keyword='*.kt' finds all kt files, 'Test?.kt'); if omitted, lists the directory. mode=content: searches keyword in file contents (supports regex/glob/context). mode=tree: displays the directory tree with each file's size (max_depth controls depth, dirs_only for directories only). When listing directories, with_size=true recursively summarizes each subdirectory's size and file count (large directories are marked + for truncation); sort by size/time with sort_by + descending. To find the newest file pass sort_by='time' and descending=true. After getting a line number, use read_file(offset=line_number) to jump there. All modes use max_results to limit and offset to paginate (responses hint the next-page offset); do not write your own script to traverse directories.",
            paramsSchema = """{"type":"object","properties":{"path":{"type":"string"},"keyword":{"type":"string","description":"In name mode, a filename (supports * and ? wildcards); in content mode, a search regex/text"},"mode":{"type":"string","enum":["name","content","tree"],"description":"name=search/list by filename (default); content=search file contents; tree=show directory structure as a tree"},"glob":{"type":"string","description":"Filename filter in mode=content, e.g. *.kt"},"regex":{"type":"boolean","description":"In mode=content, treat keyword as a regex"},"context":{"type":"integer","description":"In mode=content, include N lines of context before/after each match (0-10)"},"max_file_size_kb":{"type":"integer"},"max_depth":{"type":"integer","description":"Max recursion depth: content defaults to 15, tree to 4."},"dirs_only":{"type":"boolean","description":"In mode=tree, show directories only, not files"},"with_size":{"type":"boolean","description":"Recursively sum subdirectory sizes and file counts when listing, default false"},"sort_by":{"type":"string","enum":["name","time","size"],"description":"Sort key when listing a directory, default name"},"descending":{"type":"boolean","description":"Whether to sort descending, default false"},"max_results":{"type":"integer","description":"Items per page, default 100, max 2000"},"offset":{"type":"integer","description":"Skip the first N items for pagination, default 0"}},"required":["path"]}"""
        ),

        // 9. 读取文件
        ToolSpec(
            name = "read_file",
            displayName = "读取文件",
            description = "Reads files. mode=text reads the full content; outline reads the structural skeleton with nesting depth and line numbers (preferred for large files); tail reads the last N lines; base64/hex reads binary. paths reads multiple files in batch. offset/limit do line-range paging, max 8000 lines per call. max_bytes controls the on-disk size threshold; if omitted, there is no limit.",
            paramsSchema = """{"type":"object","properties":{"path":{"type":"string"},"paths":{"type":"array","items":{"type":"string"},"description":"Read multiple files in batch; mutually exclusive with path"},"mode":{"type":"string","enum":["text","outline","base64","hex","tail"],"description":"text=full content (default); outline=structural skeleton + line numbers; tail=last N lines; base64/hex=binary"},"offset":{"type":"integer","description":"Starting line number, 1-based"},"limit":{"type":"integer","description":"Maximum lines to read"},"tail_lines":{"type":"integer","description":"Line count in mode=tail, default 100"},"length":{"type":"integer","description":"Number of bytes to show in mode=hex"},"max_bytes":{"type":"integer","description":"If the result exceeds this byte count, save to disk. Omit or pass 0 = no limit, return full text"}},"required":[]}"""
        ),

        // 10. 写入文件
        ToolSpec(
            name = "write_file",
            displayName = "写入文件",
            description = "Writes files. mode=text (default) writes content (optionally append=true to append to the end). When several files are involved, pass them all in one files array so the whole batch lands together. Example: write_file(files=[{\"path\":\"A.kt\", \"content\":\"...\"}, {\"path\":\"B.kt\", \"content\":\"...\"}]).",
            paramsSchema = """{"type":"object","properties":{"path":{"type":"string"},"files":{"type":"array","items":{"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"},"append":{"type":"boolean"}}},"description":"List of files to write in batch"},"mode":{"type":"string","enum":["text","base64"]},"content":{"type":"string"},"data":{"type":"string"},"append":{"type":"boolean"}},"required":[]}"""
        ),

        // 11. HTTP 请求（增强版）
        ToolSpec(
            name = "http_request",
            displayName = "HTTP 请求",
            description = "Sends arbitrary HTTP requests. Supports GET/POST/PUT/DELETE/PATCH/HEAD with custom headers and body. Use it to call REST APIs, debug endpoints, fetch JSON data, etc. If urls (an array of strings) is passed, these addresses are requested concurrently and the results are merged and returned, saving considerable time. Large response bodies are truncated at about 256K characters with a notice; for big data use query parameters to narrow the result, or download_file + read_file with offset/limit.",
            paramsSchema = """{"type":"object","properties":{"url":{"type":"string"},"urls":{"type":"array","items":{"type":"string"},"description":"List of URLs to fetch concurrently in batch; mutually exclusive with url"},"method":{"type":"string"},"headers":{"type":"object"},"body":{"type":"string"},"timeout":{"type":"integer"}},"required":[]}"""
        ),

        // 12. 环境变量
        ToolSpec(
            name = "env_store",
            displayName = "环境变量",
            description = "Reads and writes session-level environment variables. operation=get / set / delete / clear. Used to save/read data across different conversation turns.",
            paramsSchema = """{"type":"object","properties":{"operation":{"type":"string","enum":["get","set","delete","clear"]},"key":{"type":"string"},"value":{"type":"string"}},"required":["operation"]}"""
        ),

        // 12.5 内容句柄（用短引用代替复述大段内容）
        ToolSpec(
            name = "handle",
            displayName = "内容句柄",
            description = "Recalls content stored as a handle. Large tool output is kept by the system and tagged with a short handle such as \$v1 plus a one-line description. Use op=info to read a handle's description (source, size, preview) when you need to confirm what it holds; op=read to load its full text, optionally a line range; op=list to see every handle in this session. Handles stay valid for the life of the process; after a restart, the source can be re-read with the original tool.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["info","read","list"],"description":"info=description; read=full text; list=all handles"},"id":{"type":"string","description":"Handle id such as ${'$'}v1 (required for info/read)"},"offset":{"type":"integer","description":"Starting line, 1-based (read only)"},"limit":{"type":"integer","description":"Max lines to return (read only)"}},"required":["op"]}"""
        ),

        // 13. sleep（等待）
        ToolSpec(
            name = "sleep",
            displayName = "等待",
            description = "Makes the Agent wait for a specified duration. Use cases: polling status (e.g. waiting for an app to finish loading before taking a screenshot), rate limiting (avoiding risk controls triggered by frequent API calls), and waiting for asynchronous tasks to complete. Parameters: seconds (seconds, may include decimals) or ms (milliseconds, integer) — choose one. Maximum 300 seconds.",
            paramsSchema = """{"type":"object","properties":{"seconds":{"type":"number"},"ms":{"type":"integer"},"reason":{"type":"string"}}}"""
        ),

        // 14. 等待子代理完成（避免 sleep 猜时长）
        ToolSpec(
            name = "wait_sub_agents",
            displayName = "等待子代理",
            description = WaitSubAgentsContract.DESCRIPTION,
            paramsSchema = WaitSubAgentsContract.parametersSchema()
        ),

        // 15. 运行子会话
        ToolSpec(
            name = "run_sub_session",
            displayName = "运行子会话",
            description = "Starts a new sub-agent or resumes an existing one by session_id (keeps its history). The call returns immediately with SUB_SESSION:<id>; multiple agents run in parallel. A new session gets a fresh context with no conversation history; passing session_id=<id> continues that same agent with all prior messages, which is how you ask a follow-up or send back a decision it escalated. Pass expect to agree on the return format; without it the agent may only describe its plan. Use sub_session(op=list) to find reusable ids.",
            paramsSchema = """{"type":"object","properties":{"task":{"type":"string","description":"Full subtask description; must be self-contained with all context"},"title":{"type":"string","description":"Optional: sub-session title"},"session_id":{"type":"string","description":"Optional sub-session id to resume: keeps that agent's full history for follow-up questions. Omit to start a fresh agent. Use sub_session(op=list) to find ids."},"expect":{"type":"string","description":"Optional: expected return-format convention, appended to the subtask. E.g. 'each item returns file_path|line|status(ok/fail/skip)|note'"}},"required":["task"]}"""
        ),

        // 16. 检索当前会话聊天记录
        ToolSpec(
            name = "chat_history_search",
            displayName = "检索聊天记录",
            description = "Searches the current conversation's message history to recover things said earlier, decisions made, or pitfalls encountered. Use when the context has been compressed or you can't recall what was done before. Parameters: query (keywords, space-separated, any one matching), optional limit (default 8, max 30), optional role (filter by user/assistant/tool). Returns message excerpts + sequence indexes (not full text); searches only the current conversation and won't blow up the context.",
            paramsSchema = """{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer"},"role":{"type":"string","enum":["user","assistant","tool"]}},"required":["query"]}"""
        ),

        // 17. 查询子会话
        ToolSpec(
            name = "sub_session",
            displayName = "查询子会话",
            description = "Queries or controls sub-agents (sub-sessions). Parameter op: status=lists running sub-sessions and their progress (default); list=lists all sub-session records; result=gets the final result of a specified sub-session (requires id); stop=terminates a running sub-session (requires id).",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["status","list","result","stop"],"description":"Defaults to status"},"id":{"type":"string","description":"Required for op=result / op=stop"}}}"""
        )
    )

    val DISPLAY_NAMES: Map<String, String> =
        SPECS.associate { it.name to it.displayName }

    val NAME_TO_SPEC: Map<String, ToolSpec> =
        SPECS.associateBy { it.name }
}