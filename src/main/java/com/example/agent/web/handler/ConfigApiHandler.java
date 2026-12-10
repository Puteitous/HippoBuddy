package com.example.agent.web.handler;

import com.example.agent.config.Config;
import com.example.agent.config.ConfigLoader;
import com.example.agent.config.LlmConfig;
import com.example.agent.config.ModelSnapshot;
import com.example.agent.config.VisionModelRegistry;
import com.example.agent.core.di.ServiceLocator;
import com.example.agent.llm.client.LlmClientFactory;
import com.example.agent.llm.client.LlmConnectionTester;
import com.example.agent.llm.client.LlmModelFetcher;
import com.example.agent.tools.ToolRegistry;
import com.example.agent.tools.web.WebSearchConfig;
import com.example.agent.tools.web.WebSearchTool;
import com.example.agent.web.orchestrator.WebAgentOrchestrator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LLM 配置读取/保存 API（GET/PUT /api/config/llm）。
 * <p>
 * 前端通过此接口在运行时切换模型、Provider、API Key，无需重启。
 * 支持两种保存场景：
 * 1. 完整保存（来自配置弹窗）→ 包含 provider/model/baseUrl/apiKey 等全部字段
 * 2. 快速切换（来自状态栏下拉框）→ 只带 provider+model，后端从历史快照恢复完整配置
 * </p>
 */
public class ConfigApiHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(ConfigApiHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());

    /** 前端可选 Provider 值，用于返回各厂商默认 base URL（与 LlmClientFactory 保持单一数据源） */
    private static final String[] DEFAULT_PROVIDERS = {
            "deepseek", "deepseek-responses", "dashscope", "openai", "zhipu",
            "moonshot", "minimax", "stepfun", "lingyi", "doubao", "siliconflow",
            "xunfei", "anthropic", "ollama", "local"
    };

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().add("Access-Control-Allow-Methods", "GET, PUT, DELETE, OPTIONS");
        exchange.getResponseHeaders().add("Access-Control-Allow-Headers", "Content-Type");

        if ("OPTIONS".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            return;
        }

        try {
            String path = exchange.getRequestURI().getPath();
            switch (exchange.getRequestMethod()) {
                case "GET":
                    if ("/api/config/llm".equals(path)) {
                        handleGet(exchange);
                    } else if ("/api/config/llm/defaults".equals(path)) {
                        handleDefaults(exchange);
                    } else if ("/api/config".equals(path) || "/api/config/".equals(path)) {
                        handleGetFull(exchange);
                    } else {
                        sendError(exchange, 404, "Not Found");
                    }
                    break;
                case "PUT":
                    if ("/api/config/llm".equals(path)) {
                        handlePut(exchange);
                    } else if ("/api/config".equals(path) || "/api/config/".equals(path)) {
                        handlePutFull(exchange);
                    } else {
                        sendError(exchange, 404, "Not Found");
                    }
                    break;
                case "DELETE":
                    if ("/api/config/llm/history".equals(path)) {
                        handleDeleteHistory(exchange);
                    } else {
                        sendError(exchange, 404, "Not Found");
                    }
                    break;
                case "POST":
                    if ("/api/config/llm/models".equals(path)) {
                        handleLlmModels(exchange);
                    } else if ("/api/config/llm/test".equals(path)) {
                        handleLlmTest(exchange);
                    } else {
                        sendError(exchange, 404, "Not Found");
                    }
                    break;
                default:
                    sendError(exchange, 405, "Method Not Allowed");
            }
        } catch (Exception e) {
            logger.error("ConfigApiHandler 处理失败", e);
            sendError(exchange, 500, e.getMessage());
        }
    }

    private void handleGet(HttpExchange exchange) throws IOException {
        Config config = Config.getInstance();
        LlmConfig llm = config.getLlm();

        ObjectNode node = MAPPER.createObjectNode();
        node.put("provider", llm.getProvider() != null ? llm.getProvider() : "");
        node.put("model", llm.getModel() != null ? llm.getModel() : "");
        node.put("baseUrl", llm.getBaseUrl() != null ? llm.getBaseUrl() : "");
        node.put("apiKeyMasked", llm.maskApiKey());
        node.put("hasApiKey", llm.getApiKey() != null && !llm.getApiKey().isEmpty()
                && !"your-api-key-here".equals(llm.getApiKey()));
        node.put("visionSupported", llm.getVisionSupported() != null ? llm.getVisionSupported() : "");
        // 自定义请求头（Header-Name → Value），用于适配要求额外头部的兼容网关
        node.set("extraHeaders", MAPPER.valueToTree(
                llm.getExtraHeaders() != null ? llm.getExtraHeaders() : new LinkedHashMap<String, String>()));
        // 权威的有效视觉能力结果(用户覆盖值优先,否则走 VisionModelRegistry 自动判断)
        node.put("supportsVision", VisionModelRegistry.supportsVision(llm));

        // 返回模型历史快照列表（每个快照包含完整配置，apiKey 已遮掩）
        ArrayNode history = MAPPER.createArrayNode();
        if (llm.getModelHistory() != null) {
            for (ModelSnapshot snap : llm.getModelHistory()) {
                ObjectNode snapNode = MAPPER.createObjectNode();
                snapNode.put("provider", snap.getProvider() != null ? snap.getProvider() : "");
                snapNode.put("model", snap.getModel() != null ? snap.getModel() : "");
                snapNode.put("baseUrl", snap.getBaseUrl() != null ? snap.getBaseUrl() : "");
                snapNode.put("apiKeyMasked", snap.maskApiKey());
                snapNode.put("maxTokens", snap.getMaxTokens());
                snapNode.put("thinkingEnabled", snap.isThinkingEnabled());
                snapNode.put("reasoningEffort", snap.getReasoningEffort() != null ? snap.getReasoningEffort() : "");
                snapNode.put("visionSupported", snap.getVisionSupported() != null ? snap.getVisionSupported() : "");
                snapNode.set("extraHeaders", MAPPER.valueToTree(
                        snap.getExtraHeaders() != null ? snap.getExtraHeaders() : new LinkedHashMap<String, String>()));
                history.add(snapNode);
            }
        }
        node.set("modelHistory", history);

        String body = MAPPER.writeValueAsString(node);
        sendJson(exchange, 200, body);
    }

    /**
     * GET /api/config/llm/defaults
     * 返回各 Provider 的默认 base URL（{provider: url}），供前端「选厂商时自动填充 Base URL」。
     * 数据源复用 LlmClientFactory.getDefaultBaseUrl()，与后端实际请求地址保持一致。
     */
    private void handleDefaults(HttpExchange exchange) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        for (String provider : DEFAULT_PROVIDERS) {
            node.put(provider, LlmClientFactory.getDefaultBaseUrl(provider));
        }
        sendJson(exchange, 200, MAPPER.writeValueAsString(node));
    }

    /**
     * POST /api/config/llm/models
     * 从指定厂商的 OpenAI 兼容 /v1/models 端点拉取可用模型列表（最小范围）。
     * 请求体: { "provider": "deepseek", "baseUrl": "?", "apiKey": "?" }
     * - baseUrl 为空时回退到 LlmClientFactory 的该厂商默认地址
     * - apiKey 为空或传导遮掩值时回退到已保存配置（当前 provider 或历史快照）
     * 失败（厂商不支持 / 缺 Key / 网络错误）返回非 2xx，前端 toast 展示并保留手动输入。
     */
    private void handleLlmModels(HttpExchange exchange) throws IOException {
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();
        JsonNode json = MAPPER.readTree(reqBytes);

        String provider = json.has("provider") ? json.get("provider").asText() : "";
        if (provider.isBlank()) {
            sendError(exchange, 400, "provider 不能为空");
            return;
        }
        if (!LlmModelFetcher.isSupported(provider)) {
            sendError(exchange, 400, "该厂商不支持从 API 拉取模型");
            return;
        }

        String baseUrl = json.has("baseUrl") && !json.get("baseUrl").asText("").isBlank()
                ? json.get("baseUrl").asText() : LlmClientFactory.getDefaultBaseUrl(provider);
        String apiKey = (json.has("apiKey") && !json.get("apiKey").asText("").isBlank())
                ? json.get("apiKey").asText() : findStoredApiKey(provider);
        // 自定义请求头：未传（或传空）时回退到已保存配置，避免"拉取模型"因缺少必需头而失败
        Map<String, String> extraHeaders = parseExtraHeaders(json);
        if (extraHeaders.isEmpty()) {
            extraHeaders = findStoredExtraHeaders(provider);
        }

        try {
            List<String> models = LlmModelFetcher.fetchModels(baseUrl, apiKey, extraHeaders);
            ObjectNode node = MAPPER.createObjectNode();
            node.put("success", true);
            node.put("provider", provider);
            ArrayNode arr = MAPPER.createArrayNode();
            for (String m : models) {
                arr.add(m);
            }
            node.set("models", arr);
            sendJson(exchange, 200, MAPPER.writeValueAsString(node));
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            sendError(exchange, 400, e.getMessage());
        } catch (Exception e) {
            logger.warn("拉取模型列表失败: provider={}, baseUrl={}, error={}",
                    provider, baseUrl, e.getMessage());
            sendError(exchange, 500, "拉取模型列表失败: "
                    + (e.getMessage() == null ? String.valueOf(e) : e.getMessage()));
        }
    }

    /**
     * POST /api/config/llm/test
     * 用前端填入的 provider/baseUrl/apiKey/model 发起一次最小 chat 请求测试连通。
     * 请求体: { "provider": "deepseek", "baseUrl": "?", "apiKey": "?", "model": "?" }
     * - baseUrl 为空时回退到 LlmClientFactory 的该厂商默认地址
     * - apiKey 为空或已遮掩时回退到已保存配置
     * 恒返回 200：成功 { success:true, latencyMs }，失败 { success:false, message }，
     * 前端据此 toast，无需解析 HTTP 状态。
     */
    private void handleLlmTest(HttpExchange exchange) throws IOException {
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();
        JsonNode json = MAPPER.readTree(reqBytes);

        String provider = json.has("provider") ? json.get("provider").asText() : "";
        String baseUrl = json.has("baseUrl") && !json.get("baseUrl").asText("").isBlank()
                ? json.get("baseUrl").asText() : "";
        String apiKey = (json.has("apiKey") && !json.get("apiKey").asText("").isBlank())
                ? json.get("apiKey").asText() : "";
        if (apiKey.isBlank() && !provider.isBlank()) {
            apiKey = findStoredApiKey(provider);
        }
        String model = json.has("model") ? json.get("model").asText() : "";
        // 自定义请求头：未传（或传空）时回退到已保存配置
        Map<String, String> extraHeaders = parseExtraHeaders(json);
        if (extraHeaders.isEmpty()) {
            extraHeaders = findStoredExtraHeaders(provider);
        }

        LlmConnectionTester.Result result = LlmConnectionTester.test(provider, baseUrl, apiKey, model, extraHeaders);

        ObjectNode node = MAPPER.createObjectNode();
        node.put("success", result.success);
        node.put("message", result.message == null ? "" : result.message);
        if (result.success) {
            node.put("latencyMs", result.latencyMs);
        }
        if (!result.success) {
            logger.info("连接测试失败: provider={}, model={}, reason={}", provider, model, result.message);
        }
        sendJson(exchange, 200, MAPPER.writeValueAsString(node));
    }

    /**
     * 回退取已保存的 API Key：优先当前 LlmConfig（若 provider 匹配），否则从历史快照中
     * 该 provider 的第一条完整配置取值。未找到返回空串（由调用方报"缺 Key"）。
     */
    private String findStoredApiKey(String provider) {        Config config = Config.getInstance();
        LlmConfig llm = config.getLlm();
        if (provider.equalsIgnoreCase(llm.getProvider())) {
            String key = llm.getApiKey();
            if (key != null && !key.isBlank()) {
                return key;
            }
        }
        if (llm.getModelHistory() != null) {
            for (ModelSnapshot snap : llm.getModelHistory()) {
                if (snap.getProvider() != null && provider.equalsIgnoreCase(snap.getProvider())) {
                    String key = snap.getApiKey();
                    if (key != null && !key.isBlank()) {
                        return key;
                    }
                }
            }
        }
        return "";
    }

    /**
     * 解析请求体中的 extraHeaders 对象（{ "Header-Name": "value" }）。
     * 非法键（空/空白）与 null 值会被忽略；非对象类型视为未提供。
     */
    static Map<String, String> parseExtraHeaders(JsonNode json) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (json == null) {
            return headers;
        }
        JsonNode node = json.get("extraHeaders");
        if (node == null || !node.isObject()) {
            return headers;
        }
        node.fields().forEachRemaining(entry -> {
            String name = entry.getKey() != null ? entry.getKey().trim() : null;
            JsonNode valueNode = entry.getValue();
            if (name != null && !name.isEmpty() && valueNode != null && !valueNode.isNull()) {
                headers.put(name, valueNode.asText());
            }
        });
        return headers;
    }

    /**
     * 将自定义请求头转为 YAML 节点（空表输出 {@code {}}，便于用户在配置文件中看到字段）。
     */
    private static ObjectNode toYamlHeaders(Map<String, String> headers) {
        ObjectNode node = YAML_MAPPER.createObjectNode();
        if (headers != null) {
            headers.forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    node.put(k.trim(), v);
                }
            });
        }
        return node;
    }

    /**
     * 回退取已保存的自定义请求头：优先当前 LlmConfig（若 provider 匹配），
     * 否则从历史快照中该 provider 的第一条非空记录取值。未找到返回空表。
     */    private Map<String, String> findStoredExtraHeaders(String provider) {
        if (provider == null || provider.isBlank()) {
            return new LinkedHashMap<>();
        }
        Config config = Config.getInstance();
        LlmConfig llm = config.getLlm();
        if (llm == null) {
            return new LinkedHashMap<>();
        }
        if (provider.equalsIgnoreCase(llm.getProvider())
                && llm.getExtraHeaders() != null && !llm.getExtraHeaders().isEmpty()) {
            return new LinkedHashMap<>(llm.getExtraHeaders());
        }
        if (llm.getModelHistory() != null) {
            for (ModelSnapshot snap : llm.getModelHistory()) {
                if (snap.getProvider() != null && provider.equalsIgnoreCase(snap.getProvider())
                        && snap.getExtraHeaders() != null && !snap.getExtraHeaders().isEmpty()) {
                    return new LinkedHashMap<>(snap.getExtraHeaders());
                }
            }
        }
        return new LinkedHashMap<>();
    }

    /**
     * 判断 PUT 请求是否为「快速切换」（仅 provider+model，无其他配置字段）。
     * <p>
     * 快速切换会从历史快照恢复完整配置；而携带 reasoningEffort / thinkingEnabled / maxTokens
     * 等配置字段的请求（如状态栏调节思考强度）必须走完整保存分支，避免新值被快照覆盖。
     */
    static boolean isQuickSwitch(JsonNode json) {
        return json != null
                && json.has("provider") && json.has("model")
                && !json.has("baseUrl") && !json.has("apiKey")
                && !json.has("maxTokens") && !json.has("thinkingEnabled")
                && !json.has("reasoningEffort") && !json.has("visionSupported")
                && !json.has("extraHeaders");
    }

    private void handlePut(HttpExchange exchange) throws IOException {
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();
        JsonNode json = MAPPER.readTree(reqBytes);

        Config config = Config.getInstance();
        LlmConfig llm = config.getLlm();

        // 判断是否是快速切换（只带了 provider+model，没有其他配置字段）。
        // 注意：带 reasoningEffort / thinkingEnabled / maxTokens 等配置字段时必须走完整保存分支，
        // 否则会被误判为快速切换、从历史快照恢复并覆盖掉新提交的档位。
        boolean isQuickSwitch = isQuickSwitch(json);

        if (isQuickSwitch) {
            // ========== 快速切换：从历史快照恢复完整配置 ==========
            String switchProvider = json.get("provider").asText();
            String switchModel = json.get("model").asText();
            ModelSnapshot snapshot = llm.findSnapshot(switchProvider, switchModel);

            if (snapshot != null) {
                logger.info("快速切换模型（从历史快照恢复）: provider={}, model={}", switchProvider, switchModel);
                snapshot.applyTo(llm);
            } else {
                logger.warn("快速切换模型但未找到历史快照，仅切换 provider/model: {} / {}", switchProvider, switchModel);
                llm.setProvider(switchProvider);
                llm.setModel(switchModel);
            }

            // 快照当前配置到历史
            llm.snapshotToHistory();
        } else {
            // ========== 完整保存（来自配置弹窗） ==========
            // 如果正在编辑历史中的某条记录（前端携带 editingKey = 旧 provider:model），
            // 先移除该旧快照，避免保存后旧条目（尤其改名为新 key 时）与新条目并存
            String editingKey = null;
            if (json.has("editingKey") && !json.get("editingKey").isNull()) {
                editingKey = json.get("editingKey").asText();
            }
            if (editingKey != null && !editingKey.isEmpty()) {
                llm.removeSnapshotByKey(editingKey);
            }

            // 先把当前配置快照到历史（切换前的旧模型保留记录）
            // 仅当前配置有意义的 provider+model 时才保存，防止首次添加模型时产生空记录
            if (llm.getProvider() != null && !llm.getProvider().isEmpty()
                    && llm.getModel() != null && !llm.getModel().isEmpty()) {
                llm.snapshotToHistory();
            }

            if (json.has("provider")) {
                llm.setProvider(json.get("provider").asText());
            }
            if (json.has("model")) {
                llm.setModel(json.get("model").asText());
            }
            if (json.has("baseUrl")) {
                llm.setBaseUrl(json.get("baseUrl").asText());
            }
            if (json.has("apiKey")) {
                String key = json.get("apiKey").asText();
                if (!key.contains("****")) {
                    llm.setApiKey(key);
                }
            }
            if (json.has("maxTokens")) {
                llm.setMaxTokens(json.get("maxTokens").asInt());
            }
            if (json.has("thinkingEnabled")) {
                llm.setThinkingEnabled(json.get("thinkingEnabled").asBoolean());
            }
            if (json.has("reasoningEffort")) {
                llm.setReasoningEffort(json.get("reasoningEffort").asText());
            }
            if (json.has("visionSupported")) {
                // 空串/auto/true/false：空串或 auto 回退到自动判断
                llm.setVisionSupported(json.get("visionSupported").isNull() ? "" : json.get("visionSupported").asText());
            }
            if (json.has("extraHeaders")) {
                // 全量替换：传空对象即清空；未传则保留原值
                llm.setExtraHeaders(parseExtraHeaders(json));
            }

            // 快照当前配置到历史（新模型的配置也保存）
            llm.snapshotToHistory();
        }

        // 写入 YAML
        persistConfig(llm);

        // 通知 Orchestrator：Provider 可能变了，需要重建 LlmClient
        WebAgentOrchestrator.getInstance().refreshClient();

        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("success", true);
        sendJson(exchange, 200, MAPPER.writeValueAsString(resp));
    }

    /**
     * DELETE /api/config/llm/history
     * 从历史记录中删除指定模型快照。
     * 请求体: { "provider": "...", "model": "..." }
     */
    private void handleDeleteHistory(HttpExchange exchange) throws IOException {
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();
        JsonNode json = MAPPER.readTree(reqBytes);

        String provider = json.has("provider") ? json.get("provider").asText() : "";
        String model = json.has("model") ? json.get("model").asText() : "";

        if (provider.isEmpty() || model.isEmpty()) {
            sendError(exchange, 400, "provider 和 model 不能为空");
            return;
        }

        Config config = Config.getInstance();
        LlmConfig llm = config.getLlm();
        List<ModelSnapshot> history = llm.getModelHistory();
        String targetKey = provider + ":" + model;

        boolean removed = history.removeIf(s -> s.getKey().equals(targetKey));
        if (removed) {
            llm.setModelHistory(history);
            persistConfig(llm);
            logger.info("已从历史记录删除模型: {}", targetKey);
        } else {
            logger.warn("未找到要删除的模型: {}", targetKey);
        }

        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("success", true);
        resp.put("removed", removed);
        sendJson(exchange, 200, MAPPER.writeValueAsString(resp));
    }

    // ===== 全量配置读写 =====

    /**
     * GET /api/config — 返回完整配置 JSON（所有配置节）。
     * 敏感字段（如 apiKey）已遮掩。
     */
    private void handleGetFull(HttpExchange exchange) throws IOException {
        Config config = Config.getInstance();
        ObjectNode root = MAPPER.createObjectNode();
        root.set("llm", maskLlmConfig(config.getLlm()));
        root.set("session", MAPPER.valueToTree(config.getSession()));
        root.set("context", MAPPER.valueToTree(config.getContext()));
        root.set("tools", MAPPER.valueToTree(config.getTools()));
        root.set("ui", MAPPER.valueToTree(config.getUi()));
        root.set("workspace", MAPPER.valueToTree(config.getWorkspace()));
        root.set("mcp", MAPPER.valueToTree(config.getMcp()));
        root.set("plugins", MAPPER.valueToTree(config.getPlugins()));
        sendJson(exchange, 200, MAPPER.writeValueAsString(root));
    }

    /**
     * PUT /api/config — 部分更新配置。
     * 请求体: { "values": { "session": { ... }, "tools": { ... }, ... } }
     * 只更新 values 中出现的配置节，未出现的保持不变。
     */
    private void handlePutFull(HttpExchange exchange) throws IOException {
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();
        JsonNode json = MAPPER.readTree(reqBytes);
        JsonNode values = json.get("values");
        if (values == null || !values.isObject()) {
            sendError(exchange, 400, "Missing or invalid 'values' field");
            return;
        }

        Config config = Config.getInstance();

        // 记录热更新开关在本次更新前的状态（仅 tools 节需要）
        boolean webSearchWasEnabled = values.has("tools")
                ? config.getTools().getWebSearch().isEnabled()
                : false;

        if (values.has("session")) {
            MAPPER.readerForUpdating(config.getSession()).readValue(values.get("session"));
        }
        if (values.has("context")) {
            MAPPER.readerForUpdating(config.getContext()).readValue(values.get("context"));
        }
        if (values.has("tools")) {
            MAPPER.readerForUpdating(config.getTools()).readValue(values.get("tools"));
        }
        if (values.has("ui")) {
            MAPPER.readerForUpdating(config.getUi()).readValue(values.get("ui"));
        }
        if (values.has("workspace")) {
            MAPPER.readerForUpdating(config.getWorkspace()).readValue(values.get("workspace"));
        }
        if (values.has("mcp")) {
            MAPPER.readerForUpdating(config.getMcp()).readValue(values.get("mcp"));
        }
        if (values.has("plugins")) {
            MAPPER.readerForUpdating(config.getPlugins()).readValue(values.get("plugins"));
        }
        config.save();

        // 热更新 web_search 工具注册状态（无需重启）
        if (values.has("tools")) {
            syncWebSearchTool(webSearchWasEnabled,
                    config.getTools().getWebSearch().isEnabled(),
                    config.getTools().getWebSearch());
        }

        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("success", true);
        sendJson(exchange, 200, MAPPER.writeValueAsString(resp));
    }

    /**
     * 根据 web_search.enabled 的变化，动态注册/注销 WebSearchTool，无需重启应用。
     * 只在 enabled 状态翻转时生效；provider/apiKey 等字段通过共享的
     * WebSearchConfig 引用被工具自动读取，无需重建工具实例。
     */
    private void syncWebSearchTool(boolean wasEnabled, boolean isEnabled) {
        syncWebSearchTool(wasEnabled, isEnabled, Config.getInstance().getTools().getWebSearch());
    }

    /**
     * 包级可见重载：接受注入的 WebSearchConfig，便于单元测试（避免触碰 Config 单例）。
     */
    void syncWebSearchTool(boolean wasEnabled, boolean isEnabled, WebSearchConfig webSearchConfig) {
        if (wasEnabled == isEnabled) {
            return;
        }

        ToolRegistry toolRegistry = ServiceLocator.get(ToolRegistry.class);
        if (isEnabled) {
            if (toolRegistry.hasTool("web_search")) {
                logger.info("🔄 热更新: web_search 工具已注册，跳过重复注册");
                return;
            }
            toolRegistry.register(new WebSearchTool(webSearchConfig));
            logger.info("🔄 热更新: web_search 工具已启用并注册");
        } else {
            toolRegistry.unregister("web_search");
            logger.info("🔄 热更新: web_search 工具已禁用并注销");
        }
    }

    /** 将 LlmConfig 序列化为 JSON 树，并遮掩 apiKey。 */
    private static ObjectNode maskLlmConfig(LlmConfig llm) {
        ObjectNode node = MAPPER.valueToTree(llm);
        String raw = node.has("api_key") ? node.get("api_key").asText() : "";
        node.put("api_key", maskKey(raw));
        return node;
    }

    /** 遮掩 API Key：只保留前 2 后 2，中间变星号。 */
    private static String maskKey(String key) {
        if (key == null || key.length() <= 4) return "****";
        return key.substring(0, 2) + "****" + key.substring(key.length() - 2);
    }

    /** 将 LlmConfig（含 model_history）持久化到 config.yaml */
    private void persistConfig(LlmConfig llm) throws IOException {
        File configFile = new ConfigLoader().getConfigFile();
        if (configFile.exists()) {
            try {
                JsonNode root = YAML_MAPPER.readTree(configFile);
                if (root instanceof ObjectNode rootObj) {
                    JsonNode llmNode = rootObj.get("llm");
                    if (llmNode instanceof ObjectNode llmObj) {
                        llmObj.put("provider", llm.getProvider());
                        llmObj.put("model", llm.getModel());
                        llmObj.put("base_url", llm.getBaseUrl());
                        if (llm.getApiKey() != null) {
                            llmObj.put("api_key", llm.getApiKey());
                        }
                        llmObj.put("max_tokens", llm.getMaxTokens());
                        llmObj.put("thinking_enabled", llm.isThinkingEnabled());
                        llmObj.put("reasoning_effort", llm.getReasoningEffort());
                        llmObj.put("vision_supported", llm.getVisionSupported());
                        llmObj.set("extra_headers", toYamlHeaders(llm.getExtraHeaders()));

                        // 持久化模型历史快照
                        ArrayNode historyArr = YAML_MAPPER.createArrayNode();
                        if (llm.getModelHistory() != null) {
                            for (ModelSnapshot snap : llm.getModelHistory()) {
                                ObjectNode snapNode = YAML_MAPPER.createObjectNode();
                                snapNode.put("provider", snap.getProvider());
                                snapNode.put("model", snap.getModel());
                                snapNode.put("base_url", snap.getBaseUrl() != null ? snap.getBaseUrl() : "");
                                snapNode.put("api_key", snap.getApiKey() != null ? snap.getApiKey() : "");
                                snapNode.put("max_tokens", snap.getMaxTokens());
                                snapNode.put("thinking_enabled", snap.isThinkingEnabled());
                                snapNode.put("reasoning_effort", snap.getReasoningEffort() != null ? snap.getReasoningEffort() : "");
                                snapNode.put("vision_supported", snap.getVisionSupported());
                                snapNode.set("extra_headers", toYamlHeaders(snap.getExtraHeaders()));
                                historyArr.add(snapNode);
                            }
                        }
                        llmObj.set("model_history", historyArr);

                        rootObj.set("llm", llmObj);
                        YAML_MAPPER.writer().writeValue(configFile, rootObj);
                        logger.info("LLM 配置已持久化: provider={}, model={}", llm.getProvider(), llm.getModel());
                    } else {
                        logger.warn("YAML 中找不到 llm 节点，回退到全量 save");
                        Config.getInstance().save();
                    }
                } else {
                    logger.warn("YAML 根节点不是对象，回退到全量 save");
                    Config.getInstance().save();
                }
            } catch (Exception e) {
                logger.error("直接编辑 YAML 失败，回退到全量 save", e);
                Config.getInstance().save();
            }
        } else {
            Config.getInstance().save();
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendError(HttpExchange exchange, int status, String msg) throws IOException {
        ObjectNode err = MAPPER.createObjectNode();
        err.put("error", msg);
        sendJson(exchange, status, MAPPER.writeValueAsString(err));
    }
}
