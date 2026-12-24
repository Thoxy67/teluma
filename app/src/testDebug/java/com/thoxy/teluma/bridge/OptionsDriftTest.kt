package com.thoxy.teluma.bridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every pref key the code reads or writes is in the bridge's options inventory (assets/bridge/options.json, made by
 * tools/teluma-mcp/gen_options.py): an option added without running the generator fails here.
 */
class OptionsDriftTest {
    private val src = File("src/main/java/com/thoxy/teluma")
    private val inventory = File("src/debug/assets/bridge/options.json")

    @Suppress("UNCHECKED_CAST")
    private fun keys(): Set<String> = ((Json.parse(inventory.readText()) as Map<String, Any?>)["options"] as List<Map<String, Any?>>).map { it["key"] as String }.toSet()

    /** the keys used in the code, as the generator names them */
    private fun used(): Map<String, String> {
        val out = HashMap<String, String>()
        src.walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            f.readLines().forEachIndexed { n, line ->
                val at = "${f.path}:${n + 1}"
                if (f.name == "Prefs.kt") {
                    if ("fun " !in line) Regex("""\b(int|bool|str)\("(\w+)"""").findAll(line).forEach { out[it.groupValues[2]] = at }
                    Regex("""get\(\) = i\("(\w+)"""").findAll(line).forEach { out["ap_" + it.groupValues[1]] = at }
                    if ("\${" !in line) Regex("""p\.get(?:Int|Boolean|String|Long|Float)\("(\w+)"""").findAll(line).forEach { out[it.groupValues[1]] = at }
                }
                Regex("""(?:\bp|prefs|App\.prefs)\.(?:b|i|sv|setB|setI|setSv)\("(\w+)"""").findAll(line).forEach { out["ap_" + it.groupValues[1]] = at }
                Regex("""\bpl(?:Int|Bool|Str|Put)\([\w.]+, "(\w+)"""").findAll(line).forEach { out[it.groupValues[1] + "_<playlist>"] = at }
            }
        }
        return out
    }

    @Test fun everyPrefKeyIsInTheInventory() {
        assertTrue("no inventory: run tools/teluma-mcp/gen_options.py", inventory.isFile)
        val have = keys()
        // keys made of a prefix and a hash (per guide source, validators): the prefix is enough
        val missing = used().filterKeys { k -> k !in have && !(k.endsWith("_") && have.any { it.startsWith(k) }) }
        assertTrue("options missing from the bridge inventory (run tools/teluma-mcp/gen_options.py):\n" +
            missing.entries.joinToString("\n") { "  ${it.key}  (${it.value})" }, missing.isEmpty())
        assertTrue("suspiciously few keys found: ${used().size}", used().size > 100)
    }
}
