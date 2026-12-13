package com.openminis.app.ui.markdown

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source/asset contracts only: no Android WebView or network is needed. */
class OpenUIIntegrationContractTest {
    private val repo = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "src/android/app/src/main/java/com/openminis/app/ui/markdown/OpenUIView.kt").isFile }
    private val main = File(repo, "src/android/app/src/main")
    private fun source(relative: String) = File(main, "java/com/openminis/app/$relative").readText()

    @Test fun `live and static code blocks route both OpenUI language aliases`() {
        val streaming = source("ui/chat/StreamingMarkdownText.kt")
            .substringAfter("private fun RenderBlock(block: MdBlock)")
            .substringAfter("is MdBlock.CodeBlock -> {")
            .substringBefore("is MdBlock.BlockQuote -> {")
        val static = source("ui/markdown/MarkdownText.kt")
            .substringAfter("private fun CodeBlockView(block: MarkdownParser.Block.CodeBlock)")
            .substringBefore("val context = LocalContext.current")
        for ((name, route) in listOf("streaming" to streaming, "static" to static)) {
            assertTrue(name, route.contains("block.language.trim().lowercase()"))
            assertTrue(name, route.contains("\"openui\"") && route.contains("\"openui-lang\""))
            assertTrue(name, route.contains("OpenUIView(") && route.contains("code = block.code"))
            assertTrue(name, route.contains("KeepLtr {"))
        }
    }

    @Test fun `offline assets and JS height bridge survive release minification`() {
        val assets = File(main, "assets/openui")
        for (name in listOf("openui-render.html", "openui-bundle.min.js", "openui-styles.css")) {
            assertTrue(name, File(assets, name).length() > 0)
        }
        val html = File(assets, "openui-render.html").readText()
        assertTrue(html.contains("src=\"openui-bundle.min.js\""))
        assertTrue(html.contains("href=\"openui-styles.css\""))
        assertTrue(html.contains("window.AndroidBridge.onHeightChange(height)"))
        val host = source("ui/markdown/OpenUIView.kt")
        assertTrue(host.contains("addJavascriptInterface("))
        assertTrue(host.contains("\"AndroidBridge\""))
        assertTrue(Regex("@JavascriptInterface\\s+fun onHeightChange\\(h: Float\\)").containsMatchIn(host))
        val rules = File(repo, "src/android/app/proguard-rules.pro").readText()
        assertTrue(rules.contains("@android.webkit.JavascriptInterface <methods>;"))
        assertTrue(rules.contains("-keep class com.openminis.app.ui.markdown.OpenUIViewKt**"))
    }

    @Test fun `preview is offline and reports content CSS pixels without viewport feedback`() {
        val host = source("ui/markdown/OpenUIView.kt")
        for (guard in listOf("blockNetworkLoads = true", "allowFileAccess = false",
            "allowContentAccess = false", "allowUniversalAccessFromFileURLs = false",
            "shouldInterceptRequest", "shouldOverrideUrlLoading", "JSONObject.quote(code)",
            "contentHeightCssPx.dp.coerceIn(120.dp, 800.dp)", "canScrollVertically(direction)")) {
            assertTrue(guard, host.contains(guard))
        }
        val html = File(main, "assets/openui/openui-render.html").readText()
        assertTrue(html.contains("connect-src 'none'"))
        assertTrue(html.contains("frame-src 'none'"))
        assertTrue(html.contains("container.scrollHeight, container.offsetHeight"))
        assertFalse(html.contains("document.documentElement.scrollHeight"))
        assertTrue(html.contains("error.textContent ="))
    }

    @Test fun `iOS OpenUI hook keeps upstream copy signature and ready page rendering`() {
        val ios = File(repo, "src/ios/Views/Chat/Markdown/Attachments/CodeBlockAttachment.swift").readText()
        assertTrue(ios.contains("return makeOpenUIView(width: width)"))
        assertTrue(ios.contains("let wrapper = CodeBlockWrapperView()"))
        val openUI = ios.substringAfter("private func makeOpenUIView(width: CGFloat)")
            .substringBefore("/// Update the code text")
        assertTrue(openUI.contains("let performCopy: (String) -> Void"))
        assertTrue(openUI.contains("ProcessInfo.processInfo.systemUptime"))
        assertTrue(openUI.contains("wv.navigationDelegate = wrapper"))
        assertTrue(ios.contains("didFinish navigation: WKNavigation!"))
        assertTrue(ios.contains("JSONSerialization.data(withJSONObject: [code])"))
        assertFalse(openUI.contains(".now() + 0.3"))
    }
}
