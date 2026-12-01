package gpu.Heater.coder

import com.google.gson.Gson
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.impl.EditorImpl
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.io.InputStreamReader
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField

private val gson = Gson()

private val supportedLanguages = listOf(
    "ar", "az", "bg", "bn", "cs", "da", "de", "el", "en", "es",
    "fa", "fi", "fr", "he", "hi", "hu", "id", "it", "ja", "kk",
    "ko", "ms", "nl", "no", "pl", "pt", "ro", "ru", "sk", "sr",
    "sv", "sw", "th", "tr", "uk", "ur", "uz", "vi", "zh", "zh-TW"
)

private val textFileExtensions = setOf(
    ".c", ".cc", ".cpp", ".cs", ".css", ".go", ".h", ".hpp", ".html", ".java",
    ".js", ".jsx", ".json", ".md", ".mjs", ".php", ".py", ".rb", ".rs", ".scss",
    ".sh", ".sql", ".svelte", ".toml", ".ts", ".tsx", ".txt", ".vue", ".xml",
    ".yaml", ".yml", ".ini", ".kt", ".kts", ".gradle", ".properties", ".swift",
    ".dart", ".lua", ".ex", ".exs", ".erl", ".hrl", ".clj", ".cljs", ".hs", ".scala"
)

private val ignoredDirectoryNames = setOf(
    ".git", "node_modules", "dist", "build", ".venv", "venv", "__pycache__",
    ".next", "target", "vendor", "coverage", ".idea", ".gradle"
)

private fun apiBaseUrl(): String = HeaterSettings.instance.state.apiBaseUrl.trim().trimEnd('/')

private fun isAllowedApiPath(value: String?): Boolean {
    return value != null && value.startsWith("/api/") &&
            !value.startsWith("//") && !value.contains("..") &&
            !value.contains("://") && !value.contains('\n') && !value.contains('\r')
}

private data class ApiResponse(val status: Int, val body: String) {
    val isSuccessful: Boolean get() = status in 200..299
    fun asMap(): Map<*, *> = try {
        gson.fromJson(body, Map::class.java) as? Map<*, *> ?: emptyMap<Any, Any>()
    } catch (_: Exception) {
        emptyMap<Any, Any>()
    }
}

private object HeaterHttpClient {
    val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    fun request(path: String, method: String = "GET", body: Any? = null): ApiResponse {
        require(isAllowedApiPath(path)) { "Only GPU-Heater API paths are allowed." }
        val normalizedMethod = method.uppercase()
        require(normalizedMethod in setOf("GET", "POST", "PUT", "PATCH", "DELETE")) {
            "Unsupported HTTP method: $normalizedMethod"
        }

        val builder = HttpRequest.newBuilder()
            .uri(URI.create(apiBaseUrl() + path))
            .timeout(Duration.ofMinutes(5))
            .header("Accept", "application/json")

        if (body != null && normalizedMethod !in setOf("GET", "DELETE")) {
            builder.header("Content-Type", "application/json")
                .method(normalizedMethod, HttpRequest.BodyPublishers.ofString(gson.toJson(body)))
        } else if (normalizedMethod == "GET") {
            builder.GET()
        } else {
            builder.method(normalizedMethod, HttpRequest.BodyPublishers.noBody())
        }

        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        return ApiResponse(response.statusCode(), response.body())
    }
}

@State(name = "HeaterSettings", storages = [Storage("HeaterSettings.xml")])
class HeaterSettings : PersistentStateComponent<HeaterSettings.State> {
    class State {
        var apiBaseUrl: String = "http://127.0.0.1:2004"
        var language: String = "en"
        var autoCompleteEnabled: Boolean = false
    }

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
        if (myState.apiBaseUrl.isBlank()) myState.apiBaseUrl = "http://127.0.0.1:2004"
        if (myState.language !in supportedLanguages) myState.language = "en"
    }

    companion object {
        val instance: HeaterSettings
            get() = ApplicationManager.getApplication().getService(HeaterSettings::class.java)
    }
}

class HeaterConfigurable : Configurable {
    private var component: JPanel? = null
    private val apiUrlField = JTextField()
    private val languageCombo = JComboBox(supportedLanguages.toTypedArray())
    private val autoCompleteCheckBox = JCheckBox("Enable FIM auto-completion")

    override fun getDisplayName(): String = "GPU-Heater"

    override fun createComponent(): JComponent {
        apiUrlField.maximumSize = Dimension(Int.MAX_VALUE, apiUrlField.preferredSize.height)
        languageCombo.maximumSize = Dimension(Int.MAX_VALUE, languageCombo.preferredSize.height)

        val urlLabel = JLabel("Backend API Base URL (e.g., http://127.0.0.1:2004):").apply {
            alignmentX = Component.LEFT_ALIGNMENT
        }
        apiUrlField.alignmentX = Component.LEFT_ALIGNMENT

        val langLabel = JLabel("Panel language (40 languages supported):").apply {
            alignmentX = Component.LEFT_ALIGNMENT
        }
        languageCombo.alignmentX = Component.LEFT_ALIGNMENT
        autoCompleteCheckBox.alignmentX = Component.LEFT_ALIGNMENT

        component = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(urlLabel)
            add(Box.createVerticalStrut(4))
            add(apiUrlField)
            add(Box.createVerticalStrut(12))
            add(langLabel)
            add(Box.createVerticalStrut(4))
            add(languageCombo)
            add(Box.createVerticalStrut(12))
            add(autoCompleteCheckBox)
            add(Box.createVerticalGlue())
        }

        reset()
        return component!!
    }
    override fun isModified(): Boolean {
        val settings = HeaterSettings.instance.state
        return apiUrlField.text.trim() != settings.apiBaseUrl ||
                languageCombo.selectedItem != settings.language ||
                autoCompleteCheckBox.isSelected != settings.autoCompleteEnabled
    }

    override fun apply() {
        val settings = HeaterSettings.instance.state
        val enteredUrl = apiUrlField.text.trim().trimEnd('/')
        settings.apiBaseUrl = enteredUrl.ifBlank { "http://127.0.0.1:2004" }
        settings.language = languageCombo.selectedItem as? String ?: "en"
        settings.autoCompleteEnabled = autoCompleteCheckBox.isSelected
    }

    override fun reset() {
        val settings = HeaterSettings.instance.state
        apiUrlField.text = settings.apiBaseUrl
        languageCombo.selectedItem = settings.language
        autoCompleteCheckBox.isSelected = settings.autoCompleteEnabled
    }

    override fun disposeUIResources() {
        component = null
    }
}

private data class ChatFileSnapshot(
    val activeFile: String,
    val activeFileName: String,
    val activeFileContent: String
)

private fun collectProjectContext(projectPath: String, includeContents: Boolean): String {
    if (projectPath.isBlank()) return ""
    val root = try {
        Paths.get(projectPath).toAbsolutePath().normalize()
    } catch (_: Exception) {
        return ""
    }
    if (!Files.isDirectory(root)) return ""

    val candidates = mutableListOf<Path>()
    try {
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) }
                .filter { file ->
                    val relative = root.relativize(file)
                    relative.none { part -> part.toString() in ignoredDirectoryNames }
                }
                .limit(2500)
                .forEach { candidates.add(it) }
        }
    } catch (_: Exception) {
        return ""
    }

    val sortedFiles = candidates.sortedBy { root.relativize(it).toString().replace('\\', '/') }
    val selectedFiles = sortedFiles.take(if (includeContents) 80 else 150)
    val sections = mutableListOf("Workspace file tree:")
    sections.addAll(selectedFiles.map { root.relativize(it).toString().replace('\\', '/') })

    if (!includeContents) return sections.joinToString("\n")

    var remainingChars = 24_000
    for (file in selectedFiles) {
        if (remainingChars <= 0) break
        val extension = file.fileName.toString().substringAfterLast('.', "").let {
            if (it.isEmpty()) "" else ".$it"
        }.lowercase()
        if (extension !in textFileExtensions) continue

        try {
            val size = Files.size(file)
            if (size > 96 * 1024) continue
            val content = Files.readString(file, StandardCharsets.UTF_8)
            if (content.contains('\u0000')) continue
            val snippet = content.take(minOf(3500, remainingChars))
            if (snippet.isBlank()) continue
            val relative = root.relativize(file).toString().replace('\\', '/')
            sections.add("\n--- $relative ---\n$snippet")
            remainingChars -= snippet.length
        } catch (_: Exception) {
        }
    }

    return sections.joinToString("\n")
}

class HeaterToolWindowFactory : ToolWindowFactory, DumbAware {
    companion object {
        @Volatile
        var currentBrowser: JBCefBrowser? = null
    }

    private val activeStreams = ConcurrentHashMap<String, StreamSession>()

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        if (!JBCefApp.isSupported()) {
            val unavailable = JPanel().apply { add(JLabel("GPU-Heater requires the JCEF browser runtime.")) }
            toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(unavailable, "", false))
            return
        }

        val browser = JBCefBrowser()
        currentBrowser = browser
        val query = JBCefJSQuery.create(browser as JBCefBrowserBase)

        query.addHandler { request ->
            try {
                val data = gson.fromJson(request, Map::class.java) as? Map<*, *> ?: emptyMap<Any, Any>()
                when (data["type"] as? String) {
                    "getChatContext" -> ApplicationManager.getApplication().executeOnPooledThread {
                        handleChatContext(project, browser, data)
                    }
                    "toggleAutoComplete" -> {
                        HeaterSettings.instance.state.autoCompleteEnabled = data["value"] as? Boolean ?: false
                    }
                    "changeExtLang" -> {
                        val language = data["lang"] as? String ?: "en"
                        HeaterSettings.instance.state.language = language.takeIf { it in supportedLanguages } ?: "en"
                    }
                    "apiRequest" -> ApplicationManager.getApplication().executeOnPooledThread {
                        handleApiRequest(browser, data)
                    }
                    "apiStream" -> startApiStream(browser, data)
                    "apiCancelStream" -> cancelApiStream(data["streamId"]?.toString().orEmpty())
                }
            } catch (e: Exception) {
                postToWebview(browser, mapOf("type" to "bridgeError", "error" to (e.message ?: "Unknown bridge error")))
            }
            null
        }

        val htmlContent = buildHtmlContent(query)
        browser.loadHTML(
            htmlContent.ifEmpty {
                "<html><body><h2>GPU-Heater: webview/ui.html resource was not found.</h2></body></html>"
            }
        )

        val content = ContentFactory.getInstance().createContent(browser.component, "", false)
        toolWindow.contentManager.addContent(content)
    }

    private fun handleChatContext(project: Project, browser: JBCefBrowser, message: Map<*, *>) {
        val scope = message["scope"] as? String ?: "auto"
        val includeFile = scope == "auto" || scope == "file"
        val includeWorkspace = scope == "auto" || scope == "workspace"
        val workspacePath = project.basePath.orEmpty()

        val fileSnapshot = if (includeFile) {
            ApplicationManager.getApplication().runReadAction<ChatFileSnapshot> {
                val editor = FileEditorManager.getInstance(project).selectedTextEditor
                val virtualFile = editor?.virtualFile
                ChatFileSnapshot(
                    activeFile = virtualFile?.path.orEmpty(),
                    activeFileName = virtualFile?.name.orEmpty(),
                    activeFileContent = editor?.document?.text?.take(18_000).orEmpty()
                )
            }
        } else {
            ChatFileSnapshot("", "", "")
        }

        val workspaceContext = if (includeWorkspace) {
            collectProjectContext(workspacePath, includeContents = scope == "workspace")
        } else {
            ""
        }

        postToWebview(
            browser,
            mapOf(
                "type" to "chatContextResponse",
                "workspacePath" to workspacePath,
                "activeFile" to fileSnapshot.activeFile,
                "activeFileName" to fileSnapshot.activeFileName,
                "activeFileContent" to fileSnapshot.activeFileContent,
                "workspaceContext" to workspaceContext
            )
        )
    }

    private fun handleApiRequest(browser: JBCefBrowser, message: Map<*, *>) {
        val requestId = message["requestId"]?.toString().orEmpty()
        val path = message["path"]?.toString()
        if (requestId.isBlank()) return
        if (!isAllowedApiPath(path)) {
            postToWebview(
                browser,
                mapOf(
                    "type" to "apiResponse",
                    "requestId" to requestId,
                    "ok" to false,
                    "error" to "Only GPU-Heater API paths are allowed."
                )
            )
            return
        }

        try {
            val method = message["method"]?.toString() ?: "GET"
            val response = HeaterHttpClient.request(path!!, method, message["body"])
            val parsedData: Any? = try {
                if (response.body.isBlank()) null else gson.fromJson(response.body, Any::class.java)
            } catch (_: Exception) {
                response.body
            }
            val errorText = if (response.isSuccessful) null else {
                try {
                    val parsed = response.asMap()
                    parsed["error"]?.toString() ?: parsed["message"]?.toString()
                    ?: "GPU-Heater API returned ${response.status}."
                } catch (_: Exception) {
                    "GPU-Heater API returned ${response.status}."
                }
            }
            val result = mutableMapOf<String, Any?>(
                "type" to "apiResponse",
                "requestId" to requestId,
                "ok" to response.isSuccessful,
                "status" to response.status,
                "data" to parsedData
            )
            if (errorText != null) result["error"] = errorText
            postToWebview(browser, result)
        } catch (e: Exception) {
            postToWebview(
                browser,
                mapOf(
                    "type" to "apiResponse",
                    "requestId" to requestId,
                    "ok" to false,
                    "error" to (e.message ?: "GPU-Heater API request failed.")
                )
            )
        }
    }

    private class StreamSession {
        val cancelled = AtomicBoolean(false)
        val input = AtomicReference<java.io.InputStream?>(null)

        fun cancel() {
            cancelled.set(true)
            try {
                input.getAndSet(null)?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun startApiStream(browser: JBCefBrowser, message: Map<*, *>) {
        val streamId = message["streamId"]?.toString().orEmpty()
        val path = message["path"]?.toString()
        if (streamId.isBlank()) return
        if (!isAllowedApiPath(path)) {
            postToWebview(
                browser,
                mapOf(
                    "type" to "apiStreamError",
                    "streamId" to streamId,
                    "error" to "Only GPU-Heater API paths are allowed."
                )
            )
            return
        }

        val session = StreamSession()
        activeStreams.put(streamId, session)?.cancel()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val fields = message["fields"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val contentType = message["contentType"]?.toString() ?: "form"
                val requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(apiBaseUrl() + path))
                    .timeout(Duration.ofMinutes(30))
                    .header("Accept", "text/event-stream")

                val requestBody = if (contentType == "json") {
                    requestBuilder.header("Content-Type", "application/json")
                    gson.toJson(fields)
                } else {
                    requestBuilder.header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
                    fields.entries.joinToString("&") { entry ->
                        val key = URLEncoder.encode(entry.key?.toString().orEmpty(), StandardCharsets.UTF_8)
                        val value = URLEncoder.encode(entry.value?.toString().orEmpty(), StandardCharsets.UTF_8)
                        "$key=$value"
                    }
                }

                val response = HeaterHttpClient.client.send(
                    requestBuilder.POST(HttpRequest.BodyPublishers.ofString(requestBody)).build(),
                    HttpResponse.BodyHandlers.ofInputStream()
                )
                val input = response.body()
                session.input.set(input)

                if (session.cancelled.get()) {
                    input.close()
                    postToWebview(
                        browser,
                        mapOf(
                            "type" to "apiStreamError",
                            "streamId" to streamId,
                            "error" to "Generation cancelled.",
                            "aborted" to true
                        )
                    )
                    return@executeOnPooledThread
                }

                if (response.statusCode() !in 200..299) {
                    val errorBody = input.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    val errorMessage = try {
                        val parsed = gson.fromJson(errorBody, Map::class.java) as? Map<*, *>
                        parsed?.get("message")?.toString() ?: parsed?.get("error")?.toString()
                        ?: "GPU-Heater API returned ${response.statusCode()}."
                    } catch (_: Exception) {
                        errorBody.ifBlank { "GPU-Heater API returned ${response.statusCode()}." }
                    }
                    postToWebview(
                        browser,
                        mapOf(
                            "type" to "apiStreamError",
                            "streamId" to streamId,
                            "error" to errorMessage
                        )
                    )
                    return@executeOnPooledThread
                }

                InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                    val buffer = CharArray(4096)
                    while (!session.cancelled.get()) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            postToWebview(
                                browser,
                                mapOf(
                                    "type" to "apiStreamChunk",
                                    "streamId" to streamId,
                                    "chunk" to String(buffer, 0, count)
                                )
                            )
                        }
                    }
                }

                if (session.cancelled.get()) {
                    postToWebview(
                        browser,
                        mapOf(
                            "type" to "apiStreamError",
                            "streamId" to streamId,
                            "error" to "Generation cancelled.",
                            "aborted" to true
                        )
                    )
                } else {
                    postToWebview(browser, mapOf("type" to "apiStreamDone", "streamId" to streamId))
                }
            } catch (e: Exception) {
                val aborted = session.cancelled.get()
                postToWebview(
                    browser,
                    mapOf(
                        "type" to "apiStreamError",
                        "streamId" to streamId,
                        "error" to if (aborted) "Generation cancelled." else (e.message ?: "GPU-Heater stream failed."),
                        "aborted" to aborted
                    )
                )
            } finally {
                activeStreams.remove(streamId, session)
                session.cancel()
            }
        }
    }

    private fun cancelApiStream(streamId: String) {
        if (streamId.isBlank()) return
        activeStreams[streamId]?.cancel()
    }

    private fun postToWebview(browser: JBCefBrowser, message: Any) {
        val js = "window.postMessage(${gson.toJson(message)}, '*');"
        val currentUrl = browser.cefBrowser.url.takeIf { it.isNotBlank() } ?: "about:blank"
        ApplicationManager.getApplication().invokeLater {
            try {
                browser.cefBrowser.executeJavaScript(js, currentUrl, 0)
            } catch (_: Exception) {
            }
        }
    }

    private fun buildHtmlContent(query: JBCefJSQuery): String {
        var htmlContent = getResourceFileAsString("/webview/ui.html")
        if (htmlContent.isEmpty()) return ""

        val settings = HeaterSettings.instance.state
        val apiBase = gson.toJson(settings.apiBaseUrl.trim().trimEnd('/'))
        val language = gson.toJson(settings.language)
        val autoComplete = gson.toJson(settings.autoCompleteEnabled)
        val langJson = getResourceFileAsString("/webview/lang.json").ifEmpty { "{}" }
        val markedJs = getResourceFileAsString("/webview/marked.min.js")
        var codiconCss = getResourceFileAsString("/webview/codicon.min.css").ifEmpty {
            getResourceFileAsString("/webview/codicon.css")
        }

        var fontBytes = getResourceFileAsBytes("/webview/codicon.ttf")
        if (fontBytes.isEmpty()) fontBytes = getResourceFileAsBytes("/codicon.ttf")
        if (fontBytes.isNotEmpty()) {
            val fontBase64 = Base64.getEncoder().encodeToString(fontBytes)
            val embeddedFontFace = """
                @font-face {
                    font-family: "codicon";
                    src: url("data:font/truetype;charset=utf-8;base64,$fontBase64") format("truetype");
                    font-weight: normal;
                    font-style: normal;
                }
            """.trimIndent()
            codiconCss = codiconCss.replace(Regex("(?s)@font-face\\s*\\{.*?\\}"), "")
            codiconCss = "$embeddedFontFace\n$codiconCss"
        }

        val injectedQueryCall = query.inject("JSON.stringify(message)")

        val bridgeScript = """
            <script>
                const API_BASE = $apiBase;
                const EXTENSION_LANGUAGE = $language;
                const AUTO_COMPLETE_ENABLED = $autoComplete;
                window.i18nData = $langJson;
                window.vscode = {
                    postMessage: function(message) {
                        try {
                            $injectedQueryCall
                        } catch (error) {
                            console.error('GPU-Heater IDE bridge error:', error);
                        }
                    }
                };
                window.acquireVsCodeApi = function() { return window.vscode; };
            </script>
        """.trimIndent()

        val injectedHead = buildString {
            append(bridgeScript)
            if (codiconCss.isNotEmpty()) append("\n<style>\n$codiconCss\n</style>\n")
            if (markedJs.isNotEmpty()) append("\n<script>\n$markedJs\n</script>\n")
        }

        htmlContent = htmlContent.replace(
            Regex("(?is)<link[^>]*href=[\"'][^\"']*codicon[^\"']*[\"'][^>]*>"), ""
        )
        htmlContent = htmlContent.replace(
            Regex("(?is)<script[^>]*src=[\"'][^\"']*marked[^\"']*[\"'][^>]*></script>"), ""
        )
        val headRegex = Regex("(?i)<head[^>]*>")
        val headMatch = headRegex.find(htmlContent)
        return if (headMatch != null) {
            htmlContent.replaceRange(headMatch.range, headMatch.value + injectedHead)
        } else {
            "<head>$injectedHead</head>$htmlContent"
        }
    }

    private fun getResourceFileAsString(path: String): String {
        val stream = javaClass.getResourceAsStream(path)
            ?: javaClass.classLoader?.getResourceAsStream(path.removePrefix("/"))
            ?: return ""
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun getResourceFileAsBytes(path: String): ByteArray {
        val stream = javaClass.getResourceAsStream(path)
            ?: javaClass.classLoader?.getResourceAsStream(path.removePrefix("/"))
            ?: return ByteArray(0)
        return stream.use { it.readBytes() }
    }
}

class GhostTextRenderer(private val text: String) : EditorCustomElementRenderer {
    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val font = inlay.editor.colorsScheme.getFont(EditorFontType.ITALIC)
        val metrics = inlay.editor.contentComponent.getFontMetrics(font)
        return metrics.stringWidth(text)
    }

    override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
        val editor = inlay.editor
        val g2 = g.create() as Graphics2D
        try {
            val font = editor.colorsScheme.getFont(EditorFontType.ITALIC)
            g2.font = font
            g2.color = JBColor.GRAY
            val baseline = targetRegion.y + editor.ascent
            g2.drawString(text, targetRegion.x, baseline)
        } finally {
            g2.dispose()
        }
    }
}

class HeaterFimListener : DocumentListener {
    private val gsonForFim = Gson()

    companion object {
        @Volatile
        var currentInlay: Inlay<*>? = null
        @Volatile
        var currentCompletionText: String = ""
    }

    override fun documentChanged(event: DocumentEvent) {
        if (!HeaterSettings.instance.state.autoCompleteEnabled) return
        val document = event.document
        val editor = EditorFactory.getInstance().getEditors(document).firstOrNull() as? EditorImpl ?: return

        currentInlay?.dispose()
        currentInlay = null
        currentCompletionText = ""

        val offset = event.offset + event.newLength
        val prefix = document.getText(TextRange(maxOf(0, offset - 1000), offset))
        val suffix = document.getText(TextRange(offset, minOf(document.textLength, offset + 1000)))

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val payload = mapOf("prefix" to prefix, "suffix" to suffix)
                val response = HeaterHttpClient.request("/api/coder/ide/fim-complete", "POST", payload)
                if (!response.isSuccessful) return@executeOnPooledThread
                val data = response.asMap()
                if (data["success"] == true) {
                    val completion = data["completion"]?.toString()?.trim().orEmpty()
                    if (completion.isNotBlank()) {
                        ApplicationManager.getApplication().invokeLater {
                            try {
                                currentCompletionText = completion
                                currentInlay = editor.inlayModel.addInlineElement(
                                    offset.coerceAtMost(editor.document.textLength),
                                    GhostTextRenderer(completion)
                                )
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }
}

class EditorAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val project = e.project ?: return
        val selectedText = editor.selectionModel.selectedText.orEmpty()
        val actionType = when (e.presentation.text) {
            "Fix Error / Debug" -> "fixError"
            "Explain Code" -> "explain"
            "Generate Tests" -> "tests"
            else -> "refactor"
        }

        if (actionType != "fixError" && selectedText.isBlank()) {
            Messages.showWarningDialog(project, "Select code before running this action.", "GPU-Heater")
            return
        }

        val endpoint = if (actionType == "fixError") {
            "/api/coder/ide/fix-error"
        } else {
            "/api/coder/ide/inline-action"
        }
        val payload = mutableMapOf<String, Any?>(
            "use_knowledge_base" to true,
            "workspace_path" to project.basePath.orEmpty()
        )

        if (actionType == "fixError") {
            val errorText = Messages.showInputDialog("Enter Error Log:", "GPU-Heater Debug", null) ?: return
            payload["error"] = errorText
            payload["file_content"] = editor.document.text
            payload["current_file"] = e.getData(CommonDataKeys.VIRTUAL_FILE)?.path.orEmpty()
        } else {
            payload["selected_code"] = selectedText
            payload["action_type"] = actionType
            payload["language"] = e.getData(CommonDataKeys.VIRTUAL_FILE)?.extension ?: "plaintext"
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val response = HeaterHttpClient.request(endpoint, "POST", payload)
                val data = response.asMap()
                if (!response.isSuccessful || data["success"] != true) {
                    val error = data["error"]?.toString() ?: "GPU-Heater request failed (${response.status})."
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(project, error, "GPU-Heater")
                    }
                    return@executeOnPooledThread
                }

                val result = data["fix"]?.toString() ?: data["result"]?.toString().orEmpty()
                ApplicationManager.getApplication().invokeLater {
                    if (actionType == "explain") {
                        HeaterToolWindowFactory.currentBrowser?.let { browser ->
                            val jsMessage = mapOf(
                                "type" to "addBotResponse",
                                "title" to "Explanation for Selected Code",
                                "content" to result
                            )
                            val js = "window.postMessage(${gson.toJson(jsMessage)}, '*');"
                            browser.cefBrowser.executeJavaScript(js, browser.cefBrowser.url, 0)
                        }
                    } else if (result.isNotBlank()) {
                        val lightFile = LightVirtualFile("GPU-Heater-Result.txt", result)
                        FileEditorManager.getInstance(project).openFile(lightFile, true)
                    } else {
                        Messages.showInfoMessage(project, "GPU-Heater completed the action.", "GPU-Heater")
                    }
                }
            } catch (ex: Exception) {
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, "GPU-Heater API error: ${ex.message}", "GPU-Heater")
                }
            }
        }
    }
}

class InspectFolderAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val virtualFile = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val folderPath = when {
            virtualFile?.isDirectory == true -> virtualFile.path
            virtualFile?.parent != null -> virtualFile.parent.path
            else -> project.basePath.orEmpty()
        }
        if (folderPath.isBlank()) {
            Messages.showWarningDialog(project, "No folder found to inspect.", "GPU-Heater")
            return
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val response = HeaterHttpClient.request("/api/coder/inspect", "POST", mapOf("path" to folderPath))
                val data = response.asMap()
                ApplicationManager.getApplication().invokeLater {
                    if (response.isSuccessful && data["success"] == true) {
                        val resultText = "# Folder Analysis ($folderPath)\n\n${data["data"] ?: ""}"
                        val lightFile = LightVirtualFile("FolderAnalysis.md", resultText)
                        FileEditorManager.getInstance(project).openFile(lightFile, true)
                    } else {
                        Messages.showErrorDialog(
                            project,
                            data["error"]?.toString() ?: "Folder inspection failed (${response.status}).",
                            "GPU-Heater"
                        )
                    }
                }
            } catch (ex: Exception) {
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, "GPU-Heater API error: ${ex.message}", "GPU-Heater")
                }
            }
        }
    }
}

class TrainSnippetAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val project = e.project ?: return
        val virtualFile = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val content = editor.selectionModel.selectedText?.takeIf { it.isNotBlank() } ?: editor.document.text
        if (content.isBlank()) {
            Messages.showWarningDialog(project, "No code/text to train.", "GPU-Heater")
            return
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val response = HeaterHttpClient.request(
                    "/api/coder/ide/train-snippet",
                    "POST",
                    mapOf("content" to content, "filename" to (virtualFile?.name ?: "Snippet"))
                )
                val data = response.asMap()
                ApplicationManager.getApplication().invokeLater {
                    if (response.isSuccessful && data["success"] == true) {
                        Messages.showInfoMessage(project, data["message"]?.toString() ?: "Snippet trained successfully.", "GPU-Heater")
                    } else {
                        Messages.showErrorDialog(
                            project,
                            data["error"]?.toString() ?: "Snippet training failed (${response.status}).",
                            "GPU-Heater"
                        )
                    }
                }
            } catch (ex: Exception) {
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, "GPU-Heater API error: ${ex.message}", "GPU-Heater")
                }
            }
        }
    }
}