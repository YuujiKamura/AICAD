import java.io.File
import kotlin.test.Test
import kotlin.test.fail

class SwallowGateTest {
    private enum class TokenKind { WORD, SYMBOL, COMMENT }
    private data class Token(val kind: TokenKind, val text: String, val line: Int)
    private data class Finding(val relPath: String, val line: Int, val trimmedLine: String) {
        val key: String get() = "$relPath:$trimmedLine"
    }

    private val ignoreMarker = "intentionally ignored:"

    @Test
    fun `empty catches do not exceed baseline`() {
        val repoRoot = findRepoRoot()
        val baselineFile = File(repoRoot, "desktop/src/test/resources/swallow-baseline.txt")
        if (!baselineFile.exists()) {
            fail("Baseline file not found: ${baselineFile.absolutePath}")
        }

        val baselineCounts = loadBaseline(baselineFile)
        val findings = scanRepo(repoRoot)

        val actualCounts = mutableMapOf<String, Int>()
        for (f in findings) {
            actualCounts[f.key] = (actualCounts[f.key] ?: 0) + 1
        }

        val violations = mutableListOf<String>()
        val reportedPerKey = mutableMapOf<String, Int>()
        for (f in findings) {
            val allowed = baselineCounts[f.key] ?: 0
            val totalActual = actualCounts[f.key] ?: 0
            if (totalActual > allowed) {
                val seen = (reportedPerKey[f.key] ?: 0) + 1
                reportedPerKey[f.key] = seen
                if (seen > allowed) {
                    violations.add("  ${f.relPath}:${f.line}: ${f.trimmedLine}")
                }
            }
        }

        if (violations.isNotEmpty()) {
            val msg = buildString {
                appendLine("新しい例外の握りつぶし(空の catch)が ${violations.size} 件見つかりました:")
                for (v in violations) appendLine(v)
                appendLine()
                appendLine("直し方:")
                appendLine("  1. ログに残す (例: System.err.println / logger)")
                appendLine("  2. 呼び出し元にエラーや失敗結果を返す")
                appendLine("  3. 意図して捨てる場合は理由のコメントを付ける (例: // intentionally ignored: <理由>)")
            }
            fail(msg)
        }
    }

    private fun findRepoRoot(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() && File(dir, "desktop").isDirectory) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate AICAD repository root.")
    }

    private fun loadBaseline(file: File): Map<String, Int> {
        val counts = mutableMapOf<String, Int>()
        for (raw in file.readLines(Charsets.UTF_8)) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            counts[line] = (counts[line] ?: 0) + 1
        }
        return counts
    }

    private fun scanRepo(repoRoot: File): List<Finding> {
        val results = mutableListOf<Finding>()
        for (sub in listOf("common/src", "desktop/src")) {
            val root = File(repoRoot, sub)
            if (!root.isDirectory) continue
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { f ->
                    val norm = f.relativeTo(repoRoot).invariantSeparatorsPath
                    !norm.contains("/test/") && !norm.contains("/commonTest/") && !norm.contains("/desktopTest/")
                }
                .sortedBy { it.invariantSeparatorsPath }
                .forEach { file ->
                    val relPath = file.relativeTo(repoRoot).invariantSeparatorsPath
                    val text = file.readText(Charsets.UTF_8)
                    val lines = text.split('\n').map { it.trimEnd('\r') }
                    val tokens = tokenizeKotlin(text)
                    findEmptyCatches(relPath, lines, tokens, results)
                }
        }
        return results
    }

    private fun findEmptyCatches(
        relPath: String,
        lines: List<String>,
        tokens: List<Token>,
        results: MutableList<Finding>
    ) {
        val codeIndices = tokens.indices.filter { tokens[it].kind != TokenKind.COMMENT }
        for (ci in codeIndices.indices) {
            val tok = tokens[codeIndices[ci]]
            if (tok.kind != TokenKind.WORD || tok.text != "catch") continue

            var nextCi = ci + 1
            if (nextCi >= codeIndices.size) break

            if (tokens[codeIndices[nextCi]].text == "(") {
                nextCi = skipBalanced(tokens, codeIndices, nextCi, "(", ")")
                if (nextCi < 0 || nextCi >= codeIndices.size) continue
            }

            if (tokens[codeIndices[nextCi]].text != "{") continue

            val openTokIdx = codeIndices[nextCi]
            val closeCi = skipBalanced(tokens, codeIndices, nextCi, "{", "}")
            if (closeCi < 0) continue

            if (closeCi == nextCi + 2) {
                val closeTokIdx = codeIndices[closeCi - 1]
                var hasIgnore = false
                for (ti in (openTokIdx + 1) until closeTokIdx) {
                    if (tokens[ti].kind == TokenKind.COMMENT &&
                        tokens[ti].text.contains(ignoreMarker, ignoreCase = true)
                    ) {
                        hasIgnore = true
                        break
                    }
                }
                if (!hasIgnore) {
                    val catchLine = tok.line
                    for (l in maxOf(1, catchLine - 1)..minOf(lines.size, catchLine)) {
                        if (lines[l - 1].contains(ignoreMarker, ignoreCase = true)) {
                            hasIgnore = true
                            break
                        }
                    }
                }
                if (!hasIgnore) {
                    results.add(Finding(relPath, tok.line, lines[tok.line - 1].trim()))
                }
            }
        }
    }

    private fun skipBalanced(
        tokens: List<Token>,
        codeIndices: List<Int>,
        startCi: Int,
        open: String,
        close: String
    ): Int {
        var depth = 0
        for (ci in startCi until codeIndices.size) {
            when (tokens[codeIndices[ci]].text) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return ci + 1
                }
            }
        }
        return -1
    }

    private fun tokenizeKotlin(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        val n = text.length
        var i = 0
        var line = 1

        while (i < n) {
            val c = text[i]
            if (c == '\n') { line++; i++; continue }
            if (c.isWhitespace()) { i++; continue }

            // Line comment
            if (c == '/' && i + 1 < n && text[i + 1] == '/') {
                val start = i
                while (i < n && text[i] != '\n') i++
                tokens.add(Token(TokenKind.COMMENT, text.substring(start, i), line))
                continue
            }

            // Nested block comment
            if (c == '/' && i + 1 < n && text[i + 1] == '*') {
                val start = i
                val startLine = line
                i += 2
                var depth = 1
                while (i < n && depth > 0) {
                    if (text[i] == '\n') line++
                    if (text[i] == '/' && i + 1 < n && text[i + 1] == '*') {
                        depth++; i += 2; continue
                    }
                    if (text[i] == '*' && i + 1 < n && text[i + 1] == '/') {
                        depth--; i += 2; continue
                    }
                    i++
                }
                tokens.add(Token(TokenKind.COMMENT, text.substring(start, i), startLine))
                continue
            }

            // Raw string """..."""
            if (c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                val startLine = line
                i += 3
                while (i < n) {
                    if (text[i] == '\n') line++
                    if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                        i += 3
                        while (i < n && text[i] == '"') i++
                        break
                    }
                    i++
                }
                tokens.add(Token(TokenKind.SYMBOL, "\"\"", startLine))
                continue
            }

            // Regular string "..."
            if (c == '"') {
                val startLine = line
                i++
                while (i < n) {
                    if (text[i] == '\n') line++
                    if (text[i] == '\\') { i += 2; continue }
                    if (text[i] == '"') { i++; break }
                    i++
                }
                tokens.add(Token(TokenKind.SYMBOL, "\"\"", startLine))
                continue
            }

            // Char literal '...'
            if (c == '\'') {
                val startLine = line
                i++
                while (i < n) {
                    if (text[i] == '\\') { i += 2; continue }
                    if (text[i] == '\'' || text[i] == '\n') { if (text[i] == '\n') line++; i++; break }
                    i++
                }
                tokens.add(Token(TokenKind.SYMBOL, "''", startLine))
                continue
            }

            // Identifier / keyword
            if (c.isLetter() || c == '_') {
                val start = i
                while (i < n && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                tokens.add(Token(TokenKind.WORD, text.substring(start, i), line))
                continue
            }

            tokens.add(Token(TokenKind.SYMBOL, c.toString(), line))
            i++
        }
        return tokens
    }
}
