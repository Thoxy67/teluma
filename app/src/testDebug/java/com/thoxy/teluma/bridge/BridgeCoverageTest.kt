package com.thoxy.teluma.bridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * docs/bridge-coverage.md (made by tools/teluma-mcp/gen_coverage.py) names every screen and every dialog / flow helper
 * of the interface: one added without running the generator fails here.
 */
class BridgeCoverageTest {
    private val ui = File("src/main/java/com/thoxy/teluma")
    private val matrix = File("../docs/bridge-coverage.md")

    @Test fun everyScreenAndHelperIsInTheMatrix() {
        assertTrue("no coverage matrix: run tools/teluma-mcp/gen_coverage.py", matrix.isFile)
        val doc = matrix.readText()
        val names = HashSet<String>()
        ui.walkTopDown().filter { it.extension == "kt" && ("/ui/" in it.path || "/feature/" in it.path) }.forEach { f ->
            val t = f.readText()
            Regex("""(?m)^(?:internal |private )?(?:abstract |open )?class (\w+)\(""").findAll(t).forEach { m ->
                val seg = t.substring(m.range.last + 1, minOf(t.length, m.range.last + 1500)).split(Regex("""\n(?:internal |private )?(?:abstract |open )?class |\{\n"""))[0]
                if (Regex("""\)\s*:\s*(Screen|MobilePage|BrowseScreen|TvDetailScreen|MobileDetailScreen)\(""").containsMatchIn(seg)) names += m.groupValues[1]
            }
            Regex("""(?m)^(?:internal )?fun MainActivity\.(\w+)\(""").findAll(t).forEach { names += it.groupValues[1] }
        }
        val missing = names.filter { "| $it |" !in doc }
        assertTrue("missing from docs/bridge-coverage.md (run tools/teluma-mcp/gen_coverage.py): $missing", missing.isEmpty())
        assertTrue("too few names found: ${names.size}", names.size > 60)
    }
}
